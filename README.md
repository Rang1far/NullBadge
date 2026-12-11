<h1 align="center">
  <img src="assets/icon.svg" alt="NullBadge" width="96" /><br>
  NullBadge
</h1>

<p align="center">
  An open-source Android controller for Bluetooth smart badges and alternative to the stock "ZRun" app.<br>
  Built and tested on <strong>E87 / CyberBadge</strong> (JieLi RCSP) - turn videos, GIFs, photos, slideshows, and scrolling text into badge-ready loops.
</p>

<p align="center">
  <a href="https://github.com/Rang1far/NullBadge/releases">
    <img src="https://img.shields.io/github/v/release/Rang1far/NullBadge?style=for-the-badge&label=Download&color=111111&logo=android&logoColor=white" alt="Download Latest Release" />
  </a>
</p>

<div align="center">
  <table>
    <tr>
      <td align="center"><img src="assets/showcase/encode_video.png" width="185" alt="File Creation Studio" /><br><sub><strong>File Creation Studio</strong></sub></td>
      <td align="center"><img src="assets/showcase/demo_upload.gif" width="185" alt="Main Screen and Live Upload" /><br><sub><strong>Main Screen and Live Upload</strong></sub></td>
      <td align="center"><img src="assets/showcase/storage.png" width="185" alt="On-Badge Storage" /><br><sub><strong>On-Badge Storage</strong></sub></td>
    </tr>
  </table>
</div>

## Features

- **Badge Storage & Live Status**
  - **Browse On-Badge Files:** See every clip currently stored on your badge (`BAG/`), with its name and cluster slot.
  - **Delete Directly From Badge Memory:** Remove old files straight from badge storage to free up space, with automatic storage refresh.
  - **Live Hardware Readouts:** Check remaining free memory (in KB), badge screen resolution (`368×368`), stored clip count, and live **battery percentage**.
- **Built-In Media Studio**
  - **Videos & GIFs:** Trim start/end points with live frame scrubbing, adjust frame rate (`8–24 fps`) and JPEG quality (`Low / Med / High`), toggle OLED contrast boost, and keep or strip audio.
  - **Pictures & Slideshows:** Encode still images efficiently, or turn up to 12 photos into a slideshow with **individual crop/framing per slide** and adjustable display duration (`0.5s–5.0s` per photo).
  - **Marquee & Static Text:** Create scrolling banners or centered static text with custom font size, scroll speed, and dark or light themes.
- **Dedicated Framing Studio & Exact Preview**
  - **Crop & Fit Modes:** Pinch to zoom and drag in a full-screen round badge editor using **Crop (Lock)** (keeps edges filled) or **Fit (Free)** (zoom out and pan anywhere over black), with a quick **Center** reset.
  - **Size Prediction & Rendered Preview:** See an estimate of how many KB the clip will take in badge memory before encoding, and watch/listen to an exact rendered preview on your phone before uploading.
- **Flexible Pairing & Diagnostics**
  - **Quick Reconnect & Auto-Retry:** Connect via nearby BLE scan, camera QR scanner, or direct MAC address; remembers your last badge for one-tap pairing, automatically retries flaky BLE links, and shows diagnostics if a device isn't compatible.
- **Smart Transfers & Local Clip Library**
  - **Safe Upload & Mid-Transfer Cancel:** Track real-time progress during Bluetooth transfer and cancel safely mid-upload if needed.
  - **Automatic Low-Space Cleanup:** If a clip won't fit in remaining badge memory, a cleanup prompt lets you pick old badge files to delete and upload immediately once enough space is freed.
  - **Offline Clip Library & Defaults:** Save encoded clips locally with circular previews, rename target `.avi` filenames, delete clips, and customize your default encoding presets.

## Supported Hardware & Communication

- **Tested Badges**
  - **E87 / CyberBadge (Cyber Badge)** (`368×368` MJPEG display, JieLi `AC697`-class Bluetooth chip, ZRun-compatible firmware).
- **Supported Communication**
  - **JieLi RCSP (`0000ae00-0000-1000-8000-00805f9b34fb`):** BLE authentication handshake, `BAG/` file browsing and deletion, and chunked file transfer.
  - **Badge Control Channel (`c2e6fd00-e966-1000-8000-bef9c223df6a`):** `0x9E`-framed hardware telemetry (screen size, free storage KB), battery reporting, and badge upload mode switching.
  - **Media Format:** Standard even-aligned `RIFF`/`AVI` containers (`MJPG` frames + optional 16 kHz mono PCM audio).

## Requirements & Building

### Phone Requirements
- **Minimum Android Version:** Android 9.0 (`minSdk 28`) with Bluetooth Low Energy
- **Permissions:**
  - **Android 12+:** Nearby devices (`BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`)
  - **Android 9–11:** Location access (required by Android to scan for Bluetooth devices)
  - **Camera** *(optional, only needed when scanning a badge QR code)*

### Development & Building
- **Requirements:** Android Studio (Java 17 toolchain, Gradle `9.6.0`, AGP `9.4.1`, Kotlin `2.2.20`, compileSdk `37` / targetSdk `36`)
- Open the project in **Android Studio** and run directly on a physical Android phone with BLE, or use the Gradle wrapper:

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest --no-daemon

# Build debug APK
.\gradlew.bat assembleDebug --no-daemon
```

```bash
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
```

> **Note:** NullBadge intentionally omits firmware OTA flashing UI/commands to avoid risking a bricked badge.

## Project Structure

```text
app/src/main/java/org/nullbadge/app/
├── MainActivity.kt                  # Edge-to-edge host, Photo Picker & runtime permission flow
├── ble/
│   ├── BadgeBleClient.kt            # Session-isolated GATT/RCSP/0x9E state machine & file transfer
│   └── QrMacParser.kt               # Extract BLE MAC addresses from raw strings/URLs
├── data/
│   ├── BadgePreferences.kt          # Remembered badge & default encoding settings
│   └── ClipRepository.kt            # Thread-safe atomic local clip library (index.json/.bak)
├── media/
│   ├── AviMuxer.kt                  # Pure-Kotlin MJPG + 16kHz PCM RIFF/AVI muxer
│   ├── AviSizeEstimator.kt          # Exact AVI & 4 KB flash cluster size prediction
│   ├── FastVideoFrameExtractor.kt   # Hardware MediaCodec + GLES circular crop extractor
│   ├── FastAudioExtractor.kt        # Hardware MediaCodec PCM decoder + 16kHz mono resampler
│   ├── GifDecoder.kt                # Bounded GIF87a/89a LZW frame & timing decoder
│   └── MediaConverter.kt            # Video, GIF/image, slideshow, marquee & preview pipelines
├── protocol/
│   ├── Crc16Xmodem.kt               # CRC-16/XMODEM checksum for RCSP transfers
│   ├── Legacy9eCodec.kt             # 0x9E telemetry & control codec
│   ├── RcspAuth.kt                  # AES challenge-response authenticator
│   └── RcspCodec.kt                 # FE DC BA RCSP packet & file struct codec
└── ui/
    ├── NullBadgeViewModel.kt        # App state, encoding orchestration & BLE coordination
    ├── screens/
    │   ├── CreatorSheets.kt         # Media & Text/Marquee creator sheets + rendered preview player
    │   ├── FramingStudioDialog.kt   # Full-screen circular Crop/Fit & video trim studio
    │   ├── FreeSpaceDialog.kt       # Over-budget badge file cleanup modal
    │   ├── MainScreen.kt            # Home Studio & Badge Storage tabs
    │   ├── QrScannerDialog.kt       # Camera2 + ZXing QR tracker overlay
    │   ├── QrTrackerMath.kt         # Sensor-to-viewport QR quad mapping
    │   └── ScannerSheet.kt          # BLE scan, QR launch & strict direct MAC connect sheet
    └── theme/
        └── NullBadgeTheme.kt        # Monochrome Material 3 Expressive theme
```

## License

Licensed under the terms in [LICENSE](LICENSE).
Third-party open-source attributions are listed in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

