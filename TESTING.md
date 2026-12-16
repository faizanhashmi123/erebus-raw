# Erebus RAW — Real-Device Verification Checklist (`TESTING.md`)

This ordered test checklist targets **OnePlus 9R (`LE2101`, Android 14, `arm64-v8a`)** and other Android devices. Baseline hardware probes, `com.erebus.raw` cold/hot launch, camera-space WB, lens switching, Stage 1 Super-Res burst/shift probes, 10-bit `HEVC Main10` `LOG VIDEO` (24p & 60p), 3-shot burst, and `48 MP+` / `HDR Bracket` captures have been verified on `LE2101`; newly added safety, playback, `RAW+JPEG`/`JPEG`, and `MP4` export checks below mark the remaining real-device validation steps.

---

## Pre-Test Installation

1. Connect the phone over USB debugging (`adb devices`) and install:
   ```bash
   adb install -r Erebus-Android/Erebus/build/outputs/apk/debug/erebus-raw-debug.apk
   ```
   **Expected result:** Package `com.erebus.raw` installs cleanly under label **Erebus – RAW Cinema Camera** with monochrome black disc / thin red ring icon, declaring zero `INTERNET`, `RECEIVE_BOOT_COMPLETED`, location, or analytics permissions (note: `ACCESS_NETWORK_STATE` and `WAKE_LOCK` are transitive entries merged from `androidx.work:work-runtime`).

2. Launch the app from launcher.
   **Expected result:** Static matte white small-caps **EREBUS** wordmark on `#000000` appears briefly with zero animation, transitions through runtime permission prompts (`CAMERA`, `RECORD_AUDIO`), and opens `CinemaCameraActivity` locked to landscape with `FLAG_KEEP_SCREEN_ON`.

---

## 1. First-Run Diagnostics & One-Button Self-Test

3. Tap **`DIAG`** inside `MENU -> SYSTEM -> Diagnostics & Run Self-Test -> OPEN`.
   **Expected result:** `DiagnosticsActivity` opens in matte dark UI showing 13 pending checks and a single amber **`RUN SELF-TEST`** button.

4. Tap **`RUN SELF-TEST`** and wait ~7 seconds without moving/sleeping the device.
   **Expected result:**
   - **Check 1 (`Capability Probe & LOG Encoder`)**: **PASS** (or **WARN** if run on non-RAW secondary camera). Prints all logical & physical camera IDs, `RAW_SENSOR` / `RAW10` / `RAW12` sizes & max FPS per size, `SENSOR_INFO_TIMESTAMP_SOURCE`, black/white levels, CFA pattern, Color/Forward matrices, ISO & exposure ranges, focus range, audio/IMU/GLES stats, plus `LOG VIDEO` `MediaCodec` (`HEVC Main10` vs `AVC 8-bit`) status.
   - **Check 2 (`Storage Write Benchmark`)**: **PASS** with unbuffered sequential `fsync` write speed in MB/s.
   - **Check 3 (`5s RAW + Audio + Gyro Recording`)**: **PASS** creating `self_test_clip.container`, `self_test_clip.wav`, and `self_test_clip.gcsv`.
   - **Check 4 (`Dropped Frames & Real Written FPS`)**: **PASS** (`dropped=0`, `realFps` matching target).
   - **Check 5 (`Single Frame DNG Export & Crop Tags`)**: **PASS** verifying exported `self_test_frame0.dng` (`ActiveArea`, `DefaultCropOrigin`, `DefaultCropSize`, `BlackLevel`, `WhiteLevel`, `CFAPattern2`, matrices, `AsShotNeutral`, `FrameRate`, SMPTE `TimeCodes`).
   - **Check 6 (`MLV v2.0 Export & Block Headers`)**: **PASS** generating `self_test_clip.MLV` and verifying `MLVI`, `RTCI`, `IDNT`, `RAWI`, `EXPO`, `WBAL`, `VIDF`, `[WAVI/AUDF]`, and `XREF` blocks.
   - **Check 7 (`12 Log Curves / Gamut & Orientation`)**: **PASS** confirming 12 curves round-trip within `< 1e-3`.
   - **Check 8 (`Audio Sync & .gcsv`)**: **PASS** (`|wavDuration - videoDuration| <= 0.5s`, valid `GYROFLOW IMU LOG` v1.3 header, monotonic nanosecond timestamps).
   - **Check 9 (`White Balance Neutral & Kelvin Round-Trip`)**: **PASS** (`< 1%` error across 2500K..10000K on probed sensor matrices, smooth gains, 3200K cooler/bluer ratio than 5600K).
   - **Check 10 (`Lens Switch Timing & State Machine`)**: **PASS** (`LensSwitchStateMachine` state transitions valid, hardware warm switches `< 1.5 s` worst case / target median `< 600 ms`).
   - **Check 11 (`Text Layout Fit & Word-Break Self-Check`)**: **PASS** (`0` ellipsis, `0` mid-word breaks, short-label policy verified).
   - **Check 12 (`Auto / Default / Manual State Machine`)**: **PASS** (strict value-derived states and round-trip resets).
   - **Check 13 (`Look Card Reference Photos & Disk Cache`)**: **PASS** (3 CC0 photos decoded + `ASSETS_LICENSES.txt`, `156x140` Rec.709 vs Flat cache files generated off main thread for curves, `.cube` LUTs, and film filters).
   - Overall badge shows **`PASS`**, report auto-saves to `Android/data/com.erebus.raw/files/diagnostics/erebus_selftest_*.txt`.

5. Tap **`EXPORT REPORT`** and **`EXPORT LOGS`**, saving both via Android's document picker.
   **Expected result:** Non-empty text files saved containing the full capability printout, self-test checklist results, and rotating application logs.

---

## 2. Cinema UI, Branding & GPU RAW Preview

6. Return to main camera screen (`BACK`). Inspect branding and layout.
   **Expected result:** Pure `#000000` / `#111111` / `#1A1A1A` matte flat UI, tabular numbers, `#E6E6E6`/`#8A8A8A` text, zero gradients/blur/glow, zero MotionCam/Blackmagic/ARRI text or logos, zero Photo/Night/Denoise controls visible. If hardware RAW exists, no `NO RAW CAMERA – SIMULATED` banner appears and badge reads **`RAW · 24p`** (never `SIM`). Top bar displays real sensor format + `GB/m`, **`REM <mm:ss>`**, center timecode (defaulting to live **`TOD` time-of-day** `HH:MM:SS:FF`, toggleable to **`00:00:00:00`** under `MENU -> RECORDING -> Timecode Mode`), FPS + `DROP 0`, battery `%` + temperature `°C`.

7. Verify preview originates from the GPU RAW shader: cover and uncover lens under bright and warm lighting, toggle **`WB`** (`3200K` -> `6500K`) and **`LUT`** (`Log` -> `Rec.709` -> `Linear` -> `CINEMA 709`).
   **Expected result:** Live viewfinder immediately shifts white balance, tone curve, and `.cube` 3D LUT color smoothly at sensor frame rate with upright landscape orientation in both normal (`ROTATION_90`) and inverted (`ROTATION_270`) landscape rotations.

---

## 3. Manual Camera Controls & Sensor Gating

8. Tap **`FPS`** tile and step through `23.976, 24, 25, 30, 50, 60`.
   **Expected result:** Top badge updates (`RAW · 23.98p`, `RAW · 24p`, etc.) using only frame rates reported supported by `CameraCapabilityProbe` (unsupported rates disabled/omitted). Recording under manual exposure adjusts `SENSOR_FRAME_DURATION` (`~41.7 ms` at 23.976/24p).

9. Tap **`SHUTTER`** tile (`180°`, `90°`, `270°`), then toggle **`FPS`** (`24` -> `30`).
   **Expected result:** `SHUTTER` tile displays BOTH angle and shutter speed (`180°` + `1/48`), automatically recalculating to `1/60` when FPS changes to `30`. Long-pressing **`SHUTTER`** resets to `180°`.

10. Tap **`EI`** tile. Verify ISO steps stop strictly at sensor `isoMin..isoMax`; long-press **`EI`** to revert to Auto Exposure (`A <iso>`).
    **Expected result:** Exposure brightens/darkens predictably in manual mode; long-press restores smooth Camera2 AE updates.

11. Tap **`WB`** (`2800K..7500K`) and **`TINT`** (`-30..+30`); long-press **`WB`** to revert to `AWB`.
    **Expected result:** `CC_MODE_TRANSFORM_MATRIX` + RGGB gains lock cleanly on real hardware; `AWB` long-press restores automatic white balance.

12. Tap anywhere in the active image area, verify amber square reticle appears, toggle **`AF LCK`**, tap **`FOCUS`** tile (`INF`, `1.0m`, `0.5m`, `MACRO`), and toggle **`MAG 2x`**.
    **Expected result:** Tap-to-focus snaps focus reticle and triggers Camera2 AF region; manual focus shifts focal plane smoothly; **`MAG 2x`** punches 2x zoom centered on the tap reticle in GPU shader without hiding HUD/overlays.

---

## 4. GPU Monitoring Overlays

13. Open `MENU -> MONITORING` and test each item individually:
    - Toggle **`RGB Histogram (GPU)`** & **`Luma Waveform (GPU)`**: wave & histogram curves animate smoothly when exposure/lighting/LUT changes.
    - Cycle **`Zebras Threshold`** (`70%`, `80%`, `90%`, `95%`, `100%`): diagonal hatch zebras highlight bright highlights above threshold.
    - Cycle **`Focus Peaking`** (`LOW`, `HIGH`) while racking `FOCUS`: crisp amber edges track the true plane of focus.
    - Toggle **`False Colour`**: scene maps to cinema IRE stop colours (middle grey green, highlights yellow/orange/red).
    - Cycle **`Frame Guides`** (`16:9`, `2.39:1`, `1.85:1`, `4:3`, `2:1`) and **`90% Action Safe Area`**: translucent dark masks and hairline frames draw cleanly over active image.
    - Tap **`LOAD .CUBE`** (or `MENU -> Import Custom .cube LUT`) and select any valid `.cube` file: custom 3D LUT renders in real time; malformed file displays error banner cleanly without crash.
    - Tap **`CLEAN`** (top bar): all bars, tiles, guides, reticle, histogram, and waveform vanish leaving only a tiny corner `HUD` exit hint; tapping screen or `HUD` restores UI.

---

## 5. Recording, Audio, Gyro, Presets, Recovery & Export

14. Select a storage destination via **`MENU -> RECORDING -> Destination Folder`** (test BOTH default app external files dir AND user-picked SAF folder e.g. `Movies/ErebusClips`). Tap the red **`REC`** circle and record a **15-second clip** while panning slowly and speaking near the mic.
    **Expected result:**
    - Top badge turns red (`REC · 24p`), red viewport border appears, timecode advances smoothly, **`BUF`** stays low (`< 25%`), real written FPS matches target (~24.0), and **`DROP 0`** remains zero.
    - Sidecar files `<clipName>.container`, `<clipName>.wav`, `<clipName>.gcsv`, and `<clipName>.json` exist with matching prefix `A001_C001_<MMDD><xx>`.

15. **Crash-Recovery Test**: Start recording a 10-second clip (wait > 3 seconds so periodic index checkpoints flush), then force-stop the app via ADB (`adb shell am force-stop com.erebus.raw`). Reopen app and tap **`CLIPS`**.
    **Expected result:** Interrupted clip appears in Clip Browser; exporting frame(s) auto-triggers container `recover()` and produces valid readable DNGs instead of losing the recording.

16. **CinemaDNG Export, Progress & Cancel Test**: Open **`CLIPS`**, tap **Convert to DNG** on a recorded clip:
    - Confirm progress bar advances and **`Cancel`** button aborts mid-export cleanly when tapped.
    - Export a full clip cleanly to a SAF folder and verify the destination directory contains `frame-000000.dng...`, `<clipName>.wav`, `<clipName>.gcsv`, and `<clipName>.json`.
    - Inspect exported DNGs on PC with `exiftool -TimeCodes -FrameRate -Model -BlackLevel -WhiteLevel -AsShotNeutral frame-000000.dng` and `dng_validate -16 frame-000000.dng`: zero errors/warnings, accurate tags (including chosen manual WB `AsShotNeutral` and TOD SMPTE `TimeCodes`).
    - Load `.container` / DNG sequence + `.gcsv` in **Gyroflow**: verify IMU trace aligns cleanly with motion; open DNGs + WAV in DaVinci Resolve: verify SMPTE timecode matches frame count & FPS.

17. **Presets & Thermal/Battery Guard**: Save a preset (`MENU -> RECORDING -> Save Look / Camera Preset`), change controls, then recall the saved preset (`Load / Delete Saved Preset`). During extended `60p` recording, verify elevated temp displays warning banner cleanly (`43°C`), and if `SEVERE` thermal status occurs, FPS/compression step down cleanly with notice rather than crashing.

---

## 6. Round 2 Checks — Item 0: EI / Inline Picker & Crash Recovery

18. **EI & All Controls Sweep (Portrait & Landscape)**: Launch `CinemaCameraActivity`, tap `FPS`, `SHUTTER`, **`EI`**, `WB`, `TINT`, `FOCUS`, and `LUT` tiles; inside each inline picker tap `-`, `+`, every option chip, `AUTO/RESET`, and long-press every tile. Also cycle every button on `MENU` tabs.
    **Expected result:** Zero crashes across every ISO step and display density/DPI (especially `EI` and `LUT` horizontal scroll sheets clamp cleanly inside viewport width).

19. **Global Crash Notice Banner**: If an unhandled exception occurs anywhere in the app, confirm full stack trace is persisted in `erebus.log`, and on the next cold launch **`Erebus crashed – logs saved`** appears at top center with **`Export Logs`** and **`DISMISS`** buttons; tapping **`Export Logs`** exports the log bundle via SAF and clears the banner.

---

## 7. Round 2 Checks — Item 1: Simpler HUD, All-4-Rotation Support & Redesigned Clip Browser

20. **Default Screen Minimalism & Trays**: Launch camera screen cleanly.
    **Expected result:** Only the top format pill (`RAW · 24p · 10-bit`), battery indicator, live viewfinder, bottom mode selector (`RAW PHOTO | RAW VIDEO | LOG VIDEO`), and shutter/action bar show by default (`timecode`, `manualControlsTray`, `monitorBar` all hidden). Tapping **`MANUAL`** or swiping up opens manual tiles; tapping **`MONITOR`** opens scope/overlay toggle chips and choices persist across app restarts.

21. **Mode Selector & Swipes**: Swipe left/right across the viewfinder or mode strip and tap each label.
    **Expected result:** Active mode highlights amber (`RAW PHOTO`, `RAW VIDEO`, `LOG VIDEO`), format pill updates accordingly, and the last chosen mode restores on reopen.

22. **All 4 Rotations & Lock Orientation**: Rotate physically through Portrait (`0°`), Landscape (`90°`), Reverse Portrait (`180°`), and Reverse Landscape (`270°`); toggle **`MENU -> CAMERA -> Lock orientation`**; record short clips in both Portrait and Landscape.
    **Expected result:** HUD adapts between portrait bottom shutter bar and landscape right-edge rail without restart; live preview stays upright; exported DNGs carry accurate EXIF `Orientation` (`1/3/6/8`) so photos/sequences open upright.

23. **Redesigned Clip Browser**: Tap **`CLIPS`**.
    **Expected result:** Flat `#000000` matte grid (`2` columns portrait, `3` landscape) with zero MotionCam blue colors/labels; cards display thumbnail, clip name, duration, resolution, fps, format, and size; tapping any card opens detail view with **`EXPORT DNG`**, **`EXPORT MLV`**, **`SHARE`**, and **`DELETE`**.

---

## 8. Round 2 Checks — Item 2: Three Modes (`RAW PHOTO | RAW VIDEO | LOG VIDEO`)

24. **RAW PHOTO Capture (`Pictures/Erebus` via MediaStore)**: Switch to **`RAW PHOTO`**, set manual `WB` (`3200K`) and rotate between Portrait and Landscape, open `MANUAL` tray, toggle `1x / 3x / 5x` burst and `2s` timer, tap the white shutter ring.
    **Expected result:** `EREBUS_<yyyyMMdd>_<HHmmss>[_B01..B03].dng` appears immediately in `Pictures/Erebus` (visible in gallery / file manager); `exiftool` and `dng_validate` confirm valid RAW CFA image, manual `AsShotNeutral`, `ColorMatrix1/2`, and matching EXIF `Orientation` (`1/3/6/8`).

25. **LOG VIDEO Capability Gate, Recording & Fallback Banner**: Open `MENU -> CAMERA -> LOG Video Encoder` and switch to **`LOG VIDEO`**.
    **Expected result:** On devices with `HEVC Main10` Surface support (`OnePlus 9R` / Qualcomm), records `*_LOG_HEVC10.mp4` (`hev1`/`hvc1` 10-bit) + `*_LOG_HEVC10.json` + `.gcsv` with synced 48kHz AAC audio; on devices lacking 10-bit HEVC Surface support, shows the visible amber/red fallback banner (`H.264 8-BIT FALLBACK (NO HEVC 10-BIT)`) and records `*_LOG_H264.mp4` honestly leaving PQ/BT.2020 HDR tags unclaimed. In `CLIPS`, `.mp4` Log videos display real resolution, duration, curve/codec badge, thumbnail, `SHARE`, and `DELETE` (RAW export buttons hidden).

---

## 9. Round 2 Checks — Item 3: 12 Log Profiles, Gamuts & Monitor as Rec.709

26. **Log Profile Selection (`Camera` Tab & `LUT` Tile)**: Open `MENU -> CAMERA -> Log / Color Profile` (and `MANUAL -> LUT`) and cycle through `Rec.709`, `Linear`, `Blackmagic Film Gen 5-compatible`, `ARRI LogC3 (EI 800)-compatible`, `Sony S-Log3-compatible`, `Panasonic V-Log-compatible`, `Canon C-Log3-compatible`, `Fujifilm F-Log2-compatible`, `DaVinci Intermediate-compatible`, `Apple Log-compatible`, `ACEScct-compatible`, and `HLG`.
    **Expected result:** GPU preview shifts smoothly to each wide-gamut Log tone curve; all profile labels use plain `-compatible` text with zero vendor logos; `.cube` 3D LUTs apply cleanly downstream of the selected Log curve.

27. **Monitor as Rec.709 (`MON 709`) During LOG VIDEO**: Select **`Sony S-Log3-compatible`**, enable **`MONITOR -> MON 709`** (or `MENU -> CAMERA -> Monitor as Rec.709`), verify normal contrast Rec.709 display on screen, and record a short **`LOG VIDEO`** clip.
    **Expected result:** Screen shows normal Rec.709 viewing contrast while recording, yet the recorded `<clip>_S_LOG3_*.mp4` file (verified in external NLE / Resolve / `CLIPS` preview) carries the pure flat S-Log3 / S-Gamut3.Cine log signal (`Monitor as Rec.709` transform is NOT baked into the file) and sidecar `.json` lists `"logCurveId": "SONY_SLOG3"`, `"gamutName": "Sony S-Gamut3.Cine-compatible"`.

---

## 10. Round 2 Checks — Item 4: Crop Presets, Tags, Masks, Burn-in & Clip Browser Drag

28. **Live Dimmed Crop Mask & Gated Sensor Crop Modes**: Open **`MONITOR -> CROP`** (or `MENU -> RECORDING -> Crop Preset`) and step through `2.39:1`, `16:9`, `1:1`, `9:16`. Check `MENU -> CAMERA -> Sensor Crop Mode`.
    **Expected result:** Live viewfinder overlays a crisp dimmed mask showing the active preset rectangle across portrait and landscape rotations; `Sensor Crop Mode` (`1x`, `1.5x`, `2x`, `1:1` + crop factor) appears ONLY if Camera2 reports multiple distinct RAW sizes on that sensor (hidden cleanly on single-RAW-size sensors such as OnePlus 9R `4000x3000`).

29. **Non-Destructive vs Burned-In Crop (`RAW PHOTO`, `LOG VIDEO` & Clip Browser Drag)**: Capture a `RAW PHOTO` with **`2.39:1`** active and `Burn crop = OFF`, then record a `LOG VIDEO` clip with `Burn crop = ON`, then open **`CLIPS -> DETAIL`** on a recorded RAW clip, pick a crop preset, **drag the amber crop box** over the thumbnail, and export DNG.
    **Expected result:** Non-destructive DNG retains full sensor dimensions in `ActiveArea` while setting real `DefaultCropOrigin` & `DefaultCropSize` (verified via `exiftool` and opened pre-cropped in Resolve/Lightroom); burned-in `LOG VIDEO` `.mp4` encodes at cropped pixel dimensions; Clip Browser dragged crop pan shifts `DefaultCropOrigin` (or slices RAW pixels when `Burn crop into DNG` is checked) cleanly.

---

## 11. Round 2 Checks — Item 5: Magic Lantern MLV v2.0 Export & Mac MLV App

30. **Export Format Choice (`CinemaDNG sequence / MLV / Both`)**: Record a 5-second `RAW VIDEO` clip with audio enabled, open **`CLIPS`**, tap the clip card, then tap **`EXPORT...`**.
    **Expected result:** Dialog offers **`CinemaDNG sequence (+ WAV)`**, **`Magic Lantern MLV (.MLV)`**, and **`Both (CinemaDNG + MLV)`**; free-space check gates insufficient storage cleanly; selecting **`Both`** outputs both `frame-000000.dng...` (+ `.wav`) and `<clipName>.MLV` (with progress bar advancing 0–50% DNG then 50–100% MLV) plus `.gcsv`/`.json` sidecars.

31. **Direct MLV Export & Mac `MLV App` Playback Verification**: In `CLIPS -> DETAIL`, set a crop (or leave Full Sensor), tap **`EXPORT MLV`**, copy `<clipName>.MLV` (and any spanned `.M00`, `.M01` chunks for >4GB clips) onto your Mac, and open `<clipName>.MLV` in **MLV App**.
    **Expected result:** **MLV App** opens the clip directly showing clean debayered RAW frames at the real camera bit depth, black/white levels, CFA pattern, FPS, and WB gains, **with synchronized WAV audio playback** (verified from `RAWI`, `EXPO`, `WBAL`, `IDNT`, `RTCI`, `WAVI`/`AUDF`, `VIDF`, and `XREF` blocks). Also verify `ffprobe <clipName>.MLV` shows two streams (`rawvideo` + `pcm_s16le`).

---

## 12. Reference Cinema UI, Orange Shutter, Tactile Audio & Lens/RAW16 Checks

32. **Reference Home Layout, Top Format Strips & Landscape 3-Zone Rails**: Inspect Portrait and Landscape modes on home launch.
    **Expected result:** Top bar shows Settings gear icon, **`HD` / `FPS` / `Full`** pills, storage remaining (`min`) in amber, and battery percentage; bottom strip shows `1x` (plus other probed rear lenses) above `EI | Shutter | WB | Focus | [Look] | Monitor` tiles, **`RAW PHOTO | RAW VIDEO | LOG VIDEO`** mode strip (selected label in amber with amber dot), `CLIPS` thumbnail button, **`#FF6A00` Hasselblad orange record circle** inside white ring (solid white disc in `RAW PHOTO`; red rounded stop square while recording), and lens-flip button. Tapping **`HD`/`24`/`Full`** drops down an inline sub-strip option bar without covering the viewfinder; rotating to Landscape switches cleanly to the 3-zone left rail / bottom strip / right shutter rail layout.

33. **Tactile Click Audio & Draggable Ruler Dials (`EI`, `Shutter`, `WB`, `Focus`)**: Enable UI sound (default ON; toggleable via `MENU -> SYSTEM -> Shutter & Dial Sounds`), tap shutter, switch modes, switch lens pills, and drag the horizontal `RulerDialView` slider on `EI`, `Shutter`, `WB`, and `Focus`.
    **Expected result:** Crisp short synthesized click / mechanical shutter ticks play audibly without glitching or allocating on the camera frame path; active dial option highlights amber with filled pill presets (e.g. `Daylight`, `Shade`, `Cloudy`, `Tungsten` on `WB`) and an inline **`Auto`** / **`Lock`** pill button.

34. **Multi-Lens Probing, Non-RAW Lens Gating & `RAW16` Container Thumbnails**: Tap each pill (`0.6x`, `1x`, `2x`) in `lensPillsContainer`. Also open **`MONITOR`** 2x4 grid -> toggle **`Horizon Level`**, **`Focus Peaking`** (crisp bright green edges), **`4x Magnify`** pinch/zoom button, and **`Hide all`**. Record a `RAW VIDEO` clip, open **`CLIPS`**, test **`All / RAW / LOG / Photo`** filter pills (including `Pictures/Erebus/*.dng` under `Photo`), open clip detail, scrub timeline, drag crop box, and tap **`Export`** modal sheet.
    **Expected result:** RAW-capable physical lenses switch smoothly (`cameraId` updates cleanly); lenses without `RAW_SENSOR` show dashed border + clear toast (`No RAW on 2x`) without switching into a broken state. Recorded `.container` clips generate sharp decoded thumbnails in both Grid and Detail views (no vertical striping), `Horizon Level` tilts green (`±1.5°` level) / white cleanly, `Export` opens the matte bottom modal sheet with **`CinemaDNG sequence` / `Magic Lantern MLV` / `Both`** cards and live cancel progress.

---

## 13. Final UI, State Machine & Look Card Checks (Device Pending)

35. **Text Fit & Landscape Side Sheets (`font_scale 1.3`)**: Set Android font size to Largest (`1.3x`), open Home, Dial, Look Strip, Monitor, Landscape `MENU` side sheet, `CLIPS`, and `DIAG` in both Portrait and Landscape.
    **Expected result:** Zero ellipsis (`...`), zero mid-word line breaks, every control row grows vertically cleanly (`>= 56dp` menu rows), and `MENU` opens as a `<= 420dp` scrollable side sheet in Landscape.

36. **Auto / Default / Manual States & Reset**: Adjust `EI`, `SHUTTER`, `WB`, `TINT`, and `FOCUS` away from defaults, then drag back to defaults (`180°`, `0` tint) or tap `Reset` / long-press tile. Switch modes and lenses.
    **Expected result:** `11sp` tile label shows `Auto` / `Default` (grey) when at default and `Manual` (amber only when Manual); dragging back to default clears amber immediately; `WB` shows `Auto, locked` while recording; per-mode states survive lens/mode/menu switches.

37. **Look Cards Reference Photos & Hold-to-See-Flat**: In **`LOG VIDEO`** and **`RAW PHOTO`**, tap **`LUT`**/`Filter`, tap **`Photo: Fruit`** pill to cycle **`Fruit -> Skin -> Sky`**, press-and-hold a card, then tap a `.cube` LUT or log curve.
    **Expected result:** Strip opens immediately without stalling UI; default thumbnails show unstretched Rec.709-converted looks with a thick `3dp` amber border on the selected card and caption `"Preview on a test photo. Hold to see it flat."`; holding any card displays its flat un-graded image until released; importing a `.cube` file adds it as a cached card and updates the live viewfinder immediately.

---

## 14. Multi-Frame RAW Burst & Handheld Super-Resolution (`RAW PHOTO` Only)

38. **Resolution Strip & Live Gyro Hold-Time Readout (`12 MP` / `12 MP+` / `48 MP+`)**: Switch to **`RAW PHOTO`**, tap the top **`12 MP`** pill, and switch between **`12 MP`**, **`12 MP+`**, and **`48 MP+`**. Try `Small (8)`, `Medium (16)`, `High (24)`, and `Auto` while holding the phone vs setting it on a table, and test in dim indoor light (`1/15s`).
    **Expected result:** `12 MP+` and `48 MP+` reveal the `Frames` row (`Small (8)`, `Medium (16)`, `High (24)`, `Auto`) and `48 MP+` shows `Size: 2x (48 MP)` (`3x` stays hidden on 8 GB phones); live caption updates with frame count, estimated hold duration, and `"Handheld OK"` (`<= 1.5s`) or `"Use tripod"` (`> 1.5s`). `RAW VIDEO` and `LOG VIDEO` top strips remain untouched.

39. **Handheld `48 MP+` Capture, Immediate Shutter Unlock & Background Merge**: Select **`48 MP+` -> `Medium (16)`**, tap the white shutter button handheld, then tap again or switch to **`RAW VIDEO`** right after the amber ring finishes filling.
    **Expected result:** During capture (~0.6s), the 16-segment amber ring fills around the shutter button; immediately afterward, the shutter unlocks and AE/AWB/AF return to normal while the top-center **`Merging 48 MP+ · XX%`** pill (and system notification) tracks background tile alignment and lossless Linear DNG encoding (~15s). One `8000×6000` `.dng` appears in `Pictures/Erebus`, displays a crisp gallery thumbnail, and opens in Lightroom / Camera Raw / `rawpy`.

40. **50 Hz Anti-Flicker, Ghost Rejection, Active Film LUT & Keep Burst Frames**: Enable **`MENU -> RECORDING -> 50 Hz Anti-Flicker (Burst)`** and **`Keep Burst Frames`** under LED indoor lighting; capture a `48 MP+` burst with a moving hand/person in the frame (and optionally with a 35mm Film Filter active).
    **Expected result:** Individual burst source frames lock shutter/ISO cleanly to `1/100s` multiples without banding; moving subjects do not leave double-exposure ghosts; active Film Filter LUT bakes cleanly into the merged `48 MP+` Linear DNG; source RAW DNGs are preserved in `Android/data/com.erebus.raw/files/bursts/` only when **`Keep Burst Frames`** is ON.
