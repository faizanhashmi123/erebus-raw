#!/usr/bin/env python3
"""
Automated computer-side validation suite for Erebus RAW host outputs:
- Adobe dng_validate
- exiftool metadata verification
- rawpy/LibRaw Bayer pattern, black/white level, WB, matrices, gradient, color patches & motion
- Gyroflow .gcsv format & monotonic clock verification
"""

import json
import math
import os
import subprocess
import sys
import wave
import numpy as np
import rawpy


def run(cmd):
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0:
        print("CMD FAILED:", " ".join(cmd))
        print("STDOUT:", res.stdout)
        print("STDERR:", res.stderr)
        sys.exit(res.returncode)
    return res.stdout


def parse_matrix_str(val):
    if isinstance(val, list):
        return [float(x) for x in val]
    return [float(x) for x in str(val).split()]


def validate_dngs(out_dir, dng_validate_bin):
    dng_dir = os.path.join(out_dir, "dngs")
    dngs = sorted(os.path.join(dng_dir, f) for f in os.listdir(dng_dir) if f.endswith(".dng"))
    assert len(dngs) == 12, f"Expected 12 DNG frames, found {len(dngs)}"

    validated_dir = os.path.join(out_dir, "dng_validate_out")
    os.makedirs(validated_dir, exist_ok=True)

    # 1. Adobe dng_validate check across every exported DNG + direct raw DNG
    direct_dng = os.path.join(out_dir, "direct_raw.dng")
    for dng in dngs + ([direct_dng] if os.path.exists(direct_dng) else []):
        out = run([dng_validate_bin, "-16", dng])
        assert "*** Error" not in out and "*** Warning" not in out, f"dng_validate failed on {dng}: {out}"

    # 2. Exiftool check on direct raw DNG (exact sensor offsets) and converted frame 0
    if os.path.exists(direct_dng):
        raw_meta = json.loads(run(["exiftool", "-j", "-n", direct_dng]))[0]
        assert parse_matrix_str(raw_meta["BlackLevel"]) == [64.0, 64.0, 64.0, 64.0]
        assert float(raw_meta["WhiteLevel"]) == 1023.0
        assert abs(float(raw_meta["ExposureTime"]) - (1.0 / 48.0)) < 1e-4

    exif_json = run(["exiftool", "-j", "-n", dngs[0]])
    meta = json.loads(exif_json)[0]
    print("ExifTool frame-0 summary:", json.dumps({
        "UniqueCameraModel": meta.get("UniqueCameraModel"),
        "BlackLevel": meta.get("BlackLevel"),
        "WhiteLevel": meta.get("WhiteLevel"),
        "CFAPattern2": meta.get("CFAPattern2"),
        "AsShotNeutral": meta.get("AsShotNeutral"),
        "ColorMatrix1": meta.get("ColorMatrix1"),
        "ColorMatrix2": meta.get("ColorMatrix2"),
        "ForwardMatrix1": meta.get("ForwardMatrix1"),
        "ForwardMatrix2": meta.get("ForwardMatrix2"),
        "ExposureTime": meta.get("ExposureTime"),
        "ISO": meta.get("ISO"),
        "FrameRate": meta.get("FrameRate"),
        "TimeCodes": meta.get("TimeCodes"),
    }, indent=2))

    assert meta.get("UniqueCameraModel") == "Erebus RAW", f"Unexpected UniqueCameraModel: {meta.get('UniqueCameraModel')}"
    assert meta.get("LocalizedCameraModel") == "Erebus RAW"
    bl = parse_matrix_str(meta["BlackLevel"])
    # MotionCam::convertVideoToDNG remaps dynamic range to 0..16384 via Halide build_bayer
    assert bl == [0.0, 0.0, 0.0, 0.0], f"Unexpected BlackLevel: {bl}"
    assert float(meta["WhiteLevel"]) == 16384.0, f"Unexpected WhiteLevel: {meta['WhiteLevel']}"
    cfa = parse_matrix_str(meta["CFAPattern2"])
    assert cfa == [0.0, 1.0, 1.0, 2.0], f"Expected RGGB [0,1,1,2], got {cfa}"
    wb = parse_matrix_str(meta["AsShotNeutral"])
    assert abs(wb[0] - 0.65) < 0.01 and abs(wb[1] - 1.0) < 0.01 and abs(wb[2] - 0.80) < 0.01, f"Bad AsShotNeutral: {wb}"
    cm2 = parse_matrix_str(meta["ColorMatrix2"])
    assert len(cm2) == 9 and any(abs(x) > 0.1 for x in cm2)
    fm2 = parse_matrix_str(meta["ForwardMatrix2"])
    assert len(fm2) == 9 and abs(sum(fm2[0:3]) - 0.96422) < 0.01
    assert int(meta["ISO"]) == 400
    assert abs(float(meta["ExposureTime"]) - (1.0 / 48.0)) < 1e-4
    assert abs(float(meta["FrameRate"]) - 24.0) < 0.005, f"Bad FrameRate: {meta.get('FrameRate')}"
    assert meta.get("TimeCodes") == "00.00.00.00.00.00.00.00", f"Bad frame-0 TimeCodes: {meta.get('TimeCodes')}"

    meta5_raw = json.loads(run(["exiftool", "-j", "-n", dngs[5]]))[0]
    assert meta5_raw.get("TimeCodes") == "05.00.00.00.00.00.00.00", f"Bad raw TimeCodes on frame 5: {meta5_raw.get('TimeCodes')}"
    meta5_fmt = json.loads(run(["exiftool", "-j", dngs[5]]))[0]
    assert meta5_fmt.get("TimeCodes") == "00:00:00.05", f"Expected 00:00:00.05 on frame 5, got {meta5_fmt.get('TimeCodes')}"

    # 3. LibRaw/rawpy Bayer pixel + gradient + color patches + moving bar verification
    moving_centroids = []
    for idx, dng in enumerate(dngs[:6]):
        with rawpy.imread(dng) as raw:
            assert list(raw.black_level_per_channel) == [0, 0, 0, 0]
            assert raw.white_level == 16384
            # raw.raw_pattern uses 0=R,1=G,2=B,3=G2; top-left 2x2 matches RGGB
            pat = raw.raw_pattern.tolist()
            assert pat[0][0] == 0 and pat[1][1] == 2, f"Bad raw_pattern: {pat}"
            bayer = raw.raw_image_visible.copy()
            h, w = bayer.shape
            assert (w, h) == (640, 360)

            # Check gradient row mean increases smoothly left -> right in top band (G pixels)
            g_left = float(bayer[20:40:2, 20:100:2].mean())
            g_mid = float(bayer[20:40:2, 280:360:2].mean())
            g_right = float(bayer[20:40:2, 520:600:2].mean())
            assert g_left < g_mid < g_right, f"Non-monotonic gradient: {g_left}, {g_mid}, {g_right}"

            # Check white patch vs red patch in middle band
            rgb = raw.postprocess(use_camera_wb=True, output_bps=16)
            # Row 0 Col 0 is Red patch (~y in 35..55% => 126..198, x in 10..95)
            red_patch = rgb[145:175, 30:75, :].mean(axis=(0, 1))
            assert red_patch[0] > red_patch[1] * 2.0 and red_patch[0] > red_patch[2] * 2.0, f"Red patch failed: {red_patch}"

            # Bottom band bright moving marker (rows 90%..height-8 => 324..352)
            band = bayer[326:350, :].astype(np.float64)
            col_profile = band.mean(axis=0)
            cx = int(np.argmax(col_profile))
            moving_centroids.append(cx)

    # Verify moving bar shifts ~18px per frame
    deltas = [moving_centroids[i + 1] - moving_centroids[i] for i in range(len(moving_centroids) - 1)]
    print("Moving bar X peaks:", moving_centroids, "deltas:", deltas)
    assert all(14 <= d <= 22 for d in deltas), f"Unexpected motion deltas: {deltas}"
    print("[PASS] DNG validation (dng_validate + exiftool + rawpy) passed across all frames!")


def validate_tod_and_manual_wb_dngs(out_dir, dng_validate_bin):
    dng_dir = os.path.join(out_dir, "dngs_tod")
    dngs = sorted(os.path.join(dng_dir, f) for f in os.listdir(dng_dir) if f.endswith(".dng"))
    assert len(dngs) == 6, f"Expected 6 TOD DNG frames, found {len(dngs)}"
    for dng in dngs:
        out = run([dng_validate_bin, "-16", dng])
        assert "*** Error" not in out and "*** Warning" not in out, f"dng_validate failed on {dng}: {out}"

    m0 = json.loads(run(["exiftool", "-j", "-n", dngs[0]]))[0]
    m0_fmt = json.loads(run(["exiftool", "-j", dngs[0]]))[0]
    m5_fmt = json.loads(run(["exiftool", "-j", dngs[5]]))[0]
    wb = parse_matrix_str(m0["AsShotNeutral"])
    # dng_sdk scales AsShotNeutral so max component == 1.0; verify R/G and B/G ratios for 3200K warm WB
    r_over_g = wb[0] / wb[1]
    b_over_g = wb[2] / wb[1]
    assert r_over_g > 1.15 and b_over_g < 0.45, f"Expected 3200K manual AsShotNeutral ratios, got {wb} (R/G={r_over_g}, B/G={b_over_g})"
    assert float(m0["FrameRate"]) == 24.0, f"Expected 24fps, got {m0['FrameRate']}"
    assert m0_fmt.get("TimeCodes") == "14:32:05.12", f"Expected 14:32:05.12 on TOD frame 0, got {m0_fmt.get('TimeCodes')}"
    assert m5_fmt.get("TimeCodes") == "14:32:05.17", f"Expected 14:32:05.17 on TOD frame 5, got {m5_fmt.get('TimeCodes')}"
    print("[PASS] Manual 3200K AsShotNeutral + TOD SMPTE TimeCodes (14:32:05.12 -> .17) verified!")


def validate_wav(wav_path):
    with wave.open(wav_path, "rb") as wf:
        ch = wf.getnchannels()
        sr = wf.getframerate()
        n = wf.getnframes()
        sw = wf.getsampwidth()
        assert ch == 2 and sr == 48000 and sw == 2
        dur_s = n / float(sr)
        assert abs(dur_s - 0.5) < 0.02, f"Unexpected WAV duration {dur_s}s"
    print(f"[PASS] WAV verified: {sr}Hz, {ch}ch, {n} frames ({dur_s:.3f}s)")


def validate_gcsv(gcsv_path):
    lines = [ln.strip() for ln in open(gcsv_path, "r").read().splitlines() if ln.strip()]
    assert lines[0] == "GYROFLOW IMU LOG"
    headers = {}
    data_start = None
    for idx, ln in enumerate(lines[1:], start=1):
        if ln.startswith("t,"):
            data_start = idx + 1
            break
        k, v = ln.split(",", 1)
        headers[k] = v
    assert data_start is not None
    assert headers.get("version") == "1.3"
    assert abs(float(headers["tscale"]) - 1e-9) < 1e-12
    assert float(headers["gscale"]) > 0
    assert float(headers["ascale"]) > 0

    prev_t = -1
    count = 0
    for ln in lines[data_start:]:
        parts = ln.split(",")
        assert len(parts) == 7
        t = int(parts[0])
        vals = [float(p) for p in parts[1:]]
        assert all(math.isfinite(v) for v in vals)
        assert t > prev_t
        prev_t = t
        count += 1
    assert count >= 95
    print(f"[PASS] .gcsv verified: {count} samples, duration={(prev_t * 1e-9):.4f}s")


def validate_hdr_and_lut_bayer_dngs(out_dir, dng_validate_bin):
    hdr_path = os.path.join(out_dir, "hdr_bracket_2x.dng")
    if os.path.exists(hdr_path):
        out = run([dng_validate_bin, "-16", hdr_path])
        assert "*** Error" not in out and "*** Warning" not in out, f"dng_validate failed on {hdr_path}: {out}"
        meta = json.loads(run(["exiftool", "-j", "-n", hdr_path]))[0]
        assert int(meta["PhotometricInterpretation"]) == 34892, f"Expected LinearRaw 34892 on {hdr_path}"
        baseline_ev = float(meta.get("BaselineExposure", 0.0))
        assert baseline_ev > 2.5, f"Expected positive BaselineExposure (> 2.5 EV) on {hdr_path}, got {baseline_ev}"
        assert meta.get("PreviewImage") is not None, f"Expected embedded JPEG PreviewImage in {hdr_path}"

    lut_path = os.path.join(out_dir, "lut_bayer_raw.dng")
    assert os.path.exists(lut_path), f"Missing {lut_path}"
    out = run([dng_validate_bin, "-16", lut_path])
    assert "*** Error" not in out and "*** Warning" not in out, f"dng_validate failed on {lut_path}: {out}"

    meta = json.loads(run(["exiftool", "-j", "-n", lut_path]))[0]
    # 32803 = Color Filter Array (true Bayer RAW!)
    assert int(meta["PhotometricInterpretation"]) == 32803, f"Expected true Bayer CFA (32803), got {meta.get('PhotometricInterpretation')}"
    assert meta.get("ProfileLookTableDims") == "30 12 8", f"Missing ProfileLookTableDims: {meta.get('ProfileLookTableDims')}"
    assert meta.get("ProfileToneCurve"), "Missing ProfileToneCurve"
    assert meta.get("PreviewImage"), "Missing embedded LUT PreviewImage"
    with rawpy.imread(lut_path) as raw:
        assert raw.raw_image.shape == (480, 640), f"Unexpected Bayer raw shape: {raw.raw_image.shape}"
    print("[PASS] HDR 2x Linear DNG & LUT-tagged true Bayer RAW DNG (CFA + LookTable + ToneCurve + JPEG Preview) passed dng_validate, exiftool, rawpy.")


def main():
    if len(sys.argv) < 4:
        print("Usage: validate_outputs.py <host_bin> <out_dir> <dng_validate_bin>")
        sys.exit(2)
    host_bin, out_dir, dng_validate_bin = sys.argv[1:4]
    os.makedirs(out_dir, exist_ok=True)
    dng_dir = os.path.join(out_dir, "dngs")
    if os.path.exists(dng_dir):
        for fn in os.listdir(dng_dir):
            if fn.endswith(".dng"):
                os.remove(os.path.join(dng_dir, fn))
    dng_tod_dir = os.path.join(out_dir, "dngs_tod")
    if os.path.exists(dng_tod_dir):
        for fn in os.listdir(dng_tod_dir):
            if fn.endswith(".dng"):
                os.remove(os.path.join(dng_tod_dir, fn))
    out = run([host_bin, out_dir])
    print(out)
    validate_dngs(out_dir, dng_validate_bin)
    validate_tod_and_manual_wb_dngs(out_dir, dng_validate_bin)
    validate_hdr_and_lut_bayer_dngs(out_dir, dng_validate_bin)
    validate_wav(os.path.join(out_dir, "fake_clip.wav"))
    validate_gcsv(os.path.join(out_dir, "fake_clip.gcsv"))
    print("ALL_COMPUTER_VALIDATION_PASSED")


if __name__ == "__main__":
    main()
