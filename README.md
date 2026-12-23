# Road Capture

Road Capture records video and synchronized sensor data from a phone mounted in a car, for 3D road reconstruction. Accuracy matters more than looks.

The app stays on the phone. It has no accounts, ads, analytics, or uploads, and it does not request internet access. Drive folders are excluded from Android backup.

Android 11 (API 30) or newer is required.

## Install

1. Open this repository's Releases page.
2. Download `RoadCapture-vX.Y.Z.apk`.
3. On the phone, open the file and allow installation from this source if Android asks.
4. Grant camera, precise location, and notifications when the app asks. `HIGH_SAMPLING_RATE_SENSORS` is a normal permission and is granted at install so the app may request sensor rates above 200 Hz when a phone allows it.

Updates install over the existing app. Every release is signed with the same key, and `versionCode` increases with each stable tag (it is the count of `vMAJOR.MINOR.PATCH` tags).

You can also build it yourself. You need JDK 17 and Android SDK 35.

```bash
export ANDROID_HOME="$ANDROID_SDK_ROOT"
export KEYSTORE_FILE=/path/to/road-capture-release.jks
export KEYSTORE_PASSWORD=...
export KEY_ALIAS=roadcapture
export KEY_PASSWORD=...
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

The signed APK is `app/build/outputs/apk/release/app-release.apk`. Release builds on GitHub rename it to `RoadCapture-vX.Y.Z.apk`.

Do not commit the keystore, its passwords, recordings, or location logs. Those patterns are in `.gitignore`.

## Use

Mount the phone rigidly so the **rear camera** looks forward through the windshield. Landscape is the usual mount. The recorded pixels stay in the sensor's native orientation. There is no rotation flag in the MP4, because a silent rotate would change the mapping to the lens intrinsics. The orientation is in `metadata.json`.

1. Open the app and wait until GPS accuracy is shown. Green means 5 m or better.
2. Use the preview to aim, then press **START**. If GPS is worse than 5 m, location is off, storage is low, or the battery is already warm, the app warns you. You can start anyway. It refuses to start only when free space is under about two minutes of 4K video, or when camera or precise location permission is missing.
3. While driving you should not need to touch the phone. The screen stays on. A foreground service of type camera and location keeps the capture running, with a partial wake lock. **MARK** writes a timestamp and the latest fix. **STOP** ends the drive and writes the check.
4. If the phone reaches thermal status critical (or the battery temperature reaches 47 °C), or free space falls below 500 MB, the app stops and saves.
5. Open **Drives**, then **Check**, to see frame count, dropped frames, GPS points, accelerometer rate, and gaps. **Export** copies that folder with the system folder picker. Copy it to a computer over USB from the exported location, or from:

```text
Android/data/com.roadcapture.app/files/drives/<yyyyMMdd_HHmmss>/
```

The folder name is local time. `metadata.json` also stores the UTC start time and the time zone.

## What a drive contains

| File | Contents |
| --- | --- |
| `video_000.mp4`, `video_001.mp4`, ... | Video, split on a keyframe about every 5 minutes so frames are not dropped between files. |
| `frames.csv` | One row per camera frame. |
| `gps.csv` | Fused high-accuracy location, or GPS on Android 11. |
| `imu.csv` | Accelerometer, gyroscope, uncalibrated gyroscope, gravity, rotation vector. |
| `baro.csv` | Pressure, if the phone has a barometer. Header only otherwise. |
| `mag.csv` | Magnetometer, if present. |
| `gnss_raw.csv` | Raw GNSS measurements, if the phone and location provider allow them. |
| `markers.csv` | Each MARK press. |
| `metadata.json` | Device, camera, actual settings, intrinsics, what was unavailable. |
| `report.json` | The check written at the end of the drive. |

All timestamps named `elapsed_realtime_ns` or `sensor_timestamp_ns` use the `SystemClock.elapsedRealtimeNanos()` family (nanoseconds since boot, including deep sleep), not wall-clock time. Wall-clock UTC milliseconds are a separate column where a location fix has one.

CSV numbers always use `.` as the decimal mark.

### frames.csv

```text
frame_index,sensor_timestamp_ns,elapsed_realtime_ns,exposure_time_ns,iso,focus_distance_diopters,focal_length_mm,rolling_shutter_skew_ns
```

`sensor_timestamp_ns` is the camera's raw `SENSOR_TIMESTAMP`. If `SENSOR_INFO_TIMESTAMP_SOURCE` is `REALTIME`, it is already in the elapsed-realtime timebase and `elapsed_realtime_ns` is the same value. Otherwise the camera clock is treated as `CLOCK_MONOTONIC`, and `elapsed_realtime_ns = sensor_timestamp_ns + clockOffsetNs`. The offset is the median of `elapsedRealtimeNanos - uptimeMillis * 1_000_000` sampled at start. It is only millisecond-precise because Android does not expose uptime in nanoseconds. Both values are stored so you can undo the correction. The method is in `metadata.json` under `clock`.

Exposure, ISO, focus distance, focal length, and rolling-shutter skew come from the capture result for that frame. Empty fields were not reported.

### gps.csv

```text
elapsed_realtime_ns,utc_time_ms,latitude_deg,longitude_deg,altitude_m,speed_mps,bearing_deg,accuracy_m,vertical_accuracy_m,speed_accuracy_mps,bearing_accuracy_deg,provider
```

The provider is `fused` on Android 12+ when the platform fused provider exists, otherwise `gps`. Updates are requested at the fastest interval the platform accepts. Empty accuracy fields were not reported by that fix.

### imu.csv

```text
elapsed_realtime_ns,sensor,x,y,z,w,bias_x,bias_y,bias_z
```

`sensor` is `accel`, `gyro`, `gyro_uncal`, `gravity`, or `rotation_vector`.

- Accelerometer values are m/s² and include gravity.
- Gyroscope values are rad/s.
- `gyro_uncal` is the uncalibrated rate in x,y,z and the estimated drift in `bias_x,bias_y,bias_z` (rad/s).
- Gravity is m/s².
- Rotation vector x,y,z,w is the Android rotation-vector quaternion (`x,y,z` are the vector part, `w` is the scalar).

The app requests 200 Hz, or the fastest rate the sensor advertises when that is slower. Gravity and rotation vector are fused sensors and are often slower than 200 Hz. The rate actually delivered is in the post-drive check.

### baro.csv and mag.csv

```text
elapsed_realtime_ns,pressure_hpa
elapsed_realtime_ns,x_ut,y_ut,z_ut
```

### gnss_raw.csv

```text
elapsed_realtime_ns,clock_time_ns,clock_full_bias_ns,clock_bias_ns,svid,constellation,state,cn0_dbhz,pseudorange_rate_mps,received_sv_time_ns,received_sv_time_uncertainty_ns,accumulated_delta_range_m,accumulated_delta_range_uncertainty_m,carrier_frequency_hz,multipath_indicator
```

`constellation` is a name such as `GPS` or `GALILEO`. `state` is the Android measurement state bitmask. Accumulated delta range is written only when `ADR_STATE_VALID` is set; otherwise those two columns are empty. Pseudorange itself is not reconstructed here; the raw clock and received SV time are stored so it can be computed later.

### markers.csv

```text
elapsed_realtime_ns,utc_time_ms,latitude_deg,longitude_deg,altitude_m,accuracy_m
```

Location columns are empty when MARK is pressed before a fix.

### metadata.json

Includes the phone model, Android version, app version, camera ids, resolution, codec, bitrate, the exposure mode actually used, stabilization and focus locks, lens intrinsics and distortion when the camera reports them, sensor names and requested rates, the UTC start time, and `unavailable` for features the phone did not provide.

Lens numbers use the Android camera2 models, not the OpenCV models:

- `intrinsicCalibration` is `[fx, fy, cx, cy, s]` in pixels of the active array.
- `lensDistortion` is the five Android `LENS_DISTORTION` coefficients.
- `activeArray` is `[left, top, right, bottom]`.

Video is 4K (3840×2160) at 30 fps, HEVC, with a target around 80–100 Mb/s, when the camera and the encoder both allow it. Otherwise the app drops the bitrate, then falls back to AVC, then to the next best size, and records what it actually used. Focus is locked at 0 diopters (infinity) when manual focus exists. White balance and zoom (full active array, zoom ratio 1) are locked for the recording. Electronic and optical stabilization are turned off when those switches exist. The stream is pinned to one physical rear camera so a logical multi-camera cannot change lenses mid-recording.

Shutter: if the camera supports manual sensor control, the app meters, then sets exposure to 1/1000 s or the metered exposure when that is already faster, and sets ISO to compensate. ISO may then move slowly to hold mid-grey when a small YUV stream is available. The exposure time stays put. If manual control is missing, auto exposure is used and `exposure.mode` is `auto`.

Files are flushed continuously. Sensor CSVs are fsynced about once a second, so a crash loses about a second of rows. Each video file is a normal MP4 and is only finalized when the 5-minute segment ends or the drive stops cleanly. A hard kill can lose the open video segment (up to about 5 minutes) even though the CSVs survive. That is a limit of Android's MP4 muxer, which writes the file index at stop.

## Releases

Pushing a tag `vMAJOR.MINOR.PATCH` runs `.github/workflows/release.yml`. The workflow runs unit tests and lint, builds a signed release APK, checks the signature, and attaches `RoadCapture-vMAJOR.MINOR.PATCH.apk` to a GitHub Release.

`versionCode` is the number of stable version tags at build time, so it increases on every release even if `version.properties` was not edited. `versionName` is the tag without the leading `v`.

The signing key and passwords are GitHub Actions secrets:

- `KEYSTORE_BASE64` — the `.jks` file, standard base64
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS` — `roadcapture`
- `KEY_PASSWORD`

They are not in the git history. Keep your own copy of the keystore. Without that same key, a later APK will not install as an update.

## What depends on the phone

- Whether 4K at 30 fps and HEVC at 80–100 Mb/s exist. Many phones will fall back to a lower bitrate, AVC, or 1080p. The real mode is on screen and in `metadata.json`.
- Manual exposure, manual focus, OIS off, and EIS off. Missing controls are listed in `unavailable` and the app keeps recording.
- `SENSOR_INFO_TIMESTAMP_SOURCE`. Only `REALTIME` is directly aligned to `elapsedRealtimeNanos`.
- Lens intrinsics, distortion, and pose. Some phones leave these null.
- IMU rate. 200 Hz is requested; the hardware may deliver less, especially for gravity and rotation vector. The check reports the accelerometer rate.
- Barometer, magnetometer, and uncalibrated gyroscope. Missing sensors leave a header-only file.
- Fused location versus GPS-only, the fix rate, and whether raw GNSS measurements are supported.
- How hot the phone gets at 4K. The app will stop to save the drive rather than let the system kill it.
- Preview can fail on some multi-camera devices. Recording does not depend on the preview.
- A logical camera that refuses a pinned physical stream falls back to the logical camera. That is recorded in `fallbacks`. On those phones a lens switch is still possible if the platform insists; the app never asks for a zoom change.
- Video files are sensor-native. Reconstruction must use `sensorOrientationDegrees` and the active array, not an assumed display rotation.

## Tests

`./gradlew :app:testDebugUnitTest` covers exposure planning, ISO adjustment, frame-gap counting, the 5-minute keyframe split rule, camera ranking, codec choice, CSV and JSON encoding, the post-drive checker, and version numbering.

Camera2, location, and the encoder need a real phone. An emulator does not provide a rear camera, thermal status, or a meaningful GNSS or IMU stream, so those paths are not covered by the unit tests.
