#!/usr/bin/env python3
"""Converts Adobe 3D .cube LUTs to compact ELUT binary .lut files.

Binary format (little-endian):
  4 bytes: magic b"ELUT"
  int32:   size (N)
  6x f32:  domainMin[3], domainMax[3]
  N^3*3 u16: interleaved RGB scaled by 65535 (clamped to 0..1)
"""
import pathlib
import struct
import numpy as np

FILM_DIR = pathlib.Path(__file__).resolve().parent.parent / "Erebus-Android/Erebus/src/main/assets/luts/film"


def parse_cube(path: pathlib.Path):
    size = -1
    dmin = [0.0, 0.0, 0.0]
    dmax = [1.0, 1.0, 1.0]
    rows = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        parts = line.split()
        k = parts[0].upper()
        if k == "TITLE":
            continue
        if k == "LUT_3D_SIZE":
            size = int(parts[1])
            continue
        if k == "DOMAIN_MIN":
            dmin = [float(parts[1]), float(parts[2]), float(parts[3])]
            continue
        if k == "DOMAIN_MAX":
            dmax = [float(parts[1]), float(parts[2]), float(parts[3])]
            continue
        if len(parts) >= 3:
            rows.append((float(parts[0]), float(parts[1]), float(parts[2])))
    assert size >= 2, f"Missing LUT_3D_SIZE in {path}"
    arr = np.asarray(rows, dtype=np.float32)
    assert arr.shape == (size ** 3, 3), f"Expected {(size**3, 3)}, got {arr.shape} in {path}"
    return size, dmin, dmax, arr


def main():
    cube_files = sorted(FILM_DIR.glob("*.cube"))
    if not cube_files:
        print(f"No .cube files in {FILM_DIR}")
        return
    in_total = 0
    out_total = 0
    for cube in cube_files:
        size, dmin, dmax, arr = parse_cube(cube)
        q = np.rint(np.clip(arr, 0.0, 1.0) * 65535.0).astype("<u2")
        out_path = cube.with_suffix(".lut")
        header = struct.pack("<4si6f", b"ELUT", size, *dmin, *dmax)
        out_path.write_bytes(header + q.tobytes())
        in_total += cube.stat().st_size
        out_total += out_path.stat().st_size
        print(f"{cube.name} -> {out_path.name} ({cube.stat().st_size:,} -> {out_path.stat().st_size:,} B)")
        cube.unlink()
    print(f"Converted {len(cube_files)} LUTs: {in_total/1e6:.2f} MB -> {out_total/1e6:.2f} MB")


if __name__ == "__main__":
    main()
