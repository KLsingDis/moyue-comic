<div align="center">

# Moyue Comic (墨阅漫画)

**A minimalist, offline-first local comic reader crafted for E-Ink Android devices.**

[![Release](https://img.shields.io/github/v/release/KLsingDis/moyue-comic?style=flat-square)](https://github.com/KLsingDis/moyue-comic/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-black.svg?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%207.0%2B%20(API%2024%2B)-lightgrey.svg?style=flat-square)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF.svg?style=flat-square)](https://kotlinlang.org)
[![Offline Only](https://img.shields.io/badge/Network-No%20INTERNET%20Permission-000000.svg?style=flat-square)](app/src/main/AndroidManifest.xml)

**English** | [简体中文](README_zh.md)

</div>

---

## Overview

**Moyue Comic** is an open-source local comic and manga reader built specifically for E-Ink Android tablets and e-readers (e.g., Onyx BOOX, iReader, Meebook, Bigme). It reads directly from comic archives without extracting or repacking files onto storage, enforces a high-contrast pure black-and-white UI with animations disabled, and declares **no `INTERNET` permission** at the manifest level.

## Features

- **Virtual Series Splitting (`U1`)**: Automatically splits multi-work anthology archives into separate bookshelf cards using top-level subdirectories (`P1`) or filename prefix clustering (`P2`), tracking reading progress independently per series.
- **Cover-Overlay Progress Bar (`U2`)**: Renders a compact progress bar directly at the bottom of each cover thumbnail without consuming extra vertical layout space.
- **In-Archive File Tree Browser (`U3`)**: Browse archive directories and files sequentially with natural sorting, breadcrumbs, and read badges—without unpacking (`ArchiveTreeActivity`, toggleable in Settings, enabled by default).
- **Zero-Extraction Random Access**:
  - **ZIP / CBZ**: Direct Central Directory random access for millisecond-level indexing even on multi-hundred-MB archives.
  - **CBR / RAR4**: Powered by `junrar 7.5.5` with per-volume merging (supporting `.rar + .r00`, `.partN.rar`, and `.000.rar` split archives), solid-archive hints, and in-memory password prompt with instant retry.
  - **PDF**: Built-in rendering support via `PdfRenderer`.
- **Scoped Storage & On-Demand SAF Import**: Supports both All Files Access (`MANAGE_EXTERNAL_STORAGE`) and Storage Access Framework (SAF). In SAF mode, lazy on-demand import (`SafIndexer`) is enabled by default so initial bookshelf scans finish instantly with placeholder cards.
- **E-Ink Display Optimization**: Pure black/white palette, zero transition animations, reflection-based Onyx/BOOX EPD full-refresh strategies (`off` / `n10` / `n6` / `each`), and optional black-screen flash fallback.
- **E-Ink Reading Quality (`1.3.1`)**: Fixed top-bar overlay clipping, PPI-normalized typography/spacing with manual scale presets, target-size bitmap sampling with precise pre-scaling (1:1 blit, no Canvas resampling), optional auto white-margin cropping and `ColorMatrix` contrast boost, plus an on-device diagnostics panel (panel vs. window size, dpi, effective scale, decode latency).
- **Multi-Language Support (i18n)**: Supports **English**, **Simplified Chinese (简体中文)**, **Traditional Chinese (繁體中文)**, and **Japanese (日本語)** with an in-app language switcher in Settings.
- **Privacy by Design**: Zero network permissions (`INTERNET` is not requested). Local diagnostic telemetry is stored strictly in app-private `events.log` using a strict field allowlist (no filenames or paths) and can only be exported manually via `FileProvider`.

## Tech Stack

| Component | Specification |
|---|---|
| Application ID | `com.moyue.comic` |
| Version | `1.3.1` (`versionCode = 6`) |
| Language | Kotlin `1.9.24` (100% programmatic UI, no XML layouts or ViewBinding) |
| Android SDK | `minSdk = 24` / `targetSdk = 34` / `compileSdk = 34` |
| Build System | Android Gradle Plugin `8.5.2` / Gradle `8.7` / JDK `17` |
| Libraries | AndroidX (`core-ktx`, `appcompat`, `material`, `recyclerview`, `documentfile`), `kotlinx-coroutines-android`, `junrar 7.5.5` |

## Getting Started

### Download APK

Pre-built signed release APKs are available on the [Releases](https://github.com/KLsingDis/moyue-comic/releases) page.

### Build from Source

#### Prerequisites
- **JDK 17**
- **Android SDK** (Platform 34 & Build-Tools 34.0.0)

#### 1. Clone the repository
```bash
git clone https://github.com/KLsingDis/moyue-comic.git
cd moyue-comic
```

#### 2. Configure local SDK path
Create `local.properties` in the project root:
```properties
sdk.dir=/path/to/your/android-sdk
```

#### 3. Run unit tests
```bash
# Run built-in JVM tests (58 archive tests + 25 rendering-quality tests; 4 real-sample tests skip by default)
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test"

# Optional: include real-archive regression tests (4 additional tests) by pointing to a local comic directory
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test" -PsamplesDir="/path/to/your/comics"
```

#### 4. Build Release APK
```bash
# Optional: configure your own signing credentials for release builds
cp keystore.properties.example keystore.properties

./gradlew assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk
```
> Without `keystore.properties`, `assembleRelease` produces an unsigned release APK cleanly so forks can build out of the box.

Maintainers can sign with environment variables instead of a properties file (`MOYUE_RELEASE_KEYSTORE`, `MOYUE_RELEASE_STORE_PASSWORD`, `MOYUE_RELEASE_KEY_ALIAS`, `MOYUE_RELEASE_KEY_PASSWORD`) and publish with `.\scripts\release.ps1 -VersionName x.y.z -VersionCode n`, which also verifies the certificate fingerprint against previous releases. See [`AGENTS.md`](AGENTS.md) for the full build and release contract used by this repository's maintainers.

## Project Structure

```text
moyue-comic/
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml       # App registration & FileProvider (no INTERNET permission)
│       │   ├── java/com/moyue/comic/
│       │   │   ├── App.kt
│       │   │   ├── model/Models.kt       # Series, entry, progress & error models
│       │   │   ├── data/                 # Scanning, PageSource (ZIP/RAR/PDF), RarVolumes, SAF, CoverLoader, ProgressStore, Analytics
│       │   │   └── ui/                   # 8 programmatic Activities + CoverView + EinkRefresh
│       │   └── res/                      # Black & white E-Ink theme, strings, icons & FileProvider paths
│       └── test/                         # Unit tests & RAR4/RAR5 test fixtures
├── docs/                                 # Product spec (PRD), interactive prototype, telemetry & competitive analysis
├── tools/make_rar4.py                    # Standalone RAR4 comic fixture generator
├── CHANGELOG.md
├── keystore.properties.example
└── LICENSE
```

## Verification & Testing

- **JVM Unit Tests (62 total)**:
  - `ArchiveSplitTest` (11): P1/P2/P3 splitting rules, thresholds, leftover preservation, CJK entries, and numeric volume clustering.
  - `PixelMathTest` (25): fit-size, `inSampleSize` invariants (never undersample, never above 2x target), white-margin detection, and contrast matrix bounds.
  - `RarChainTest` (15): Plain, solid, file-encrypted, header-encrypted, wrong password, RAR5 detection, damaged headers, split volumes, and missing-volume detection.
  - `RarMangaTest` (7): End-to-end CBR reading, natural page sorting, `.r00` & `.000.rar` split extraction, and cross-volume entry reading.
  - `RealArchiveTest` (4, skipped by default): Zero missing pages, index speed, natural ordering, and image header verification against external sample packs.
- **Android 14 Runtime Verification**:
  - Verified bookshelf multi-work virtual splitting, cover thumbnail caching, U2 progress bar overlay, and progress persistence across cold restarts.
  - Verified rapid page-flipping decoding, U3 in-archive tree browsing, Android-side `junrar` CBR/RAR decoding, settings UI, and local `events.log` persistence.
  - *Note*: Hardware EPD reflection hit rate on physical Onyx/BOOX devices requires verification on actual E-Ink hardware.

## Known Limitations

1. **RAR5 Archives**: `junrar 7.5.5` does not support RAR5. Moyue detects RAR5 signatures upfront (`UNSUPPORTED`) and advises converting to CBZ instead of misreporting corruption.
2. **Split RAR in SAF Mode**: Because SAF materializes only the currently selected document URI, sibling volumes are unavailable in SAF cache. Use All Files Access mode for multi-volume RAR archives, with all volume parts in the same directory.
3. **Encrypted ZIP Archives**: Standard Java `ZipFile` does not support encrypted ZIPs; encrypted archives are currently supported only for RAR4/CBR.
4. **Vendor Full-Refresh**: Reflection-based EPD refresh targets Onyx/BOOX APIs; other devices fall back to standard invalidation or optional black-screen flash.

## Documentation

- [Product Requirements Document (PRD v2)](docs/PRD-v2.md) *(Chinese)*
- [Interactive Prototype (L3)](docs/原型-L3.html) *(Chinese)*
- [Telemetry & Verification Plan](docs/埋点与验证方案-v1.md) *(Chinese)*
- [Competitive Analysis](docs/竞品分析-v1.md) *(Chinese)*

## Contributing

Contributions, bug reports, and pull requests are welcome! Please feel free to open an issue to discuss bugs or feature ideas before submitting a PR.

## License

This project is licensed under the [MIT License](LICENSE).
