# Building OlliteRT

## Table of Contents

- [Prerequisites](#prerequisites)
- [Quick Start](#quick-start)
- [Product Flavors](#product-flavors)
- [App Icons](#app-icons)
- [Versioning](#versioning)
- [Signing Release Builds](#signing-release-builds)
- [Lint & Tests](#lint--tests)
- [Translations](#translations)
- [Model Allowlist](#model-allowlist)
- [NPU Libraries](#npu-libraries)
- [R8 & ProGuard](#r8--proguard)

---

## Prerequisites

- **Android Studio** (latest stable) or the Android SDK command-line tools
- **JDK 25** — use it for the JVM unit tests because LiteRT-LM contains Java 25 bytecode. OlliteRT app code targets Java 11.
- **Android SDK** — API level 36 (`compileSdk 36`), target SDK 35
- **Gradle** 9.4.1 (bundled via wrapper)
- **Git** — required at build time to embed the commit hash in the app and for auto-versioning (`APP_VERSION_CODE=auto`)
- **LiteRT LM SDK** — bundled via Gradle dependency (see [SDK Compatibility](SDK_COMPATIBILITY.md) for version mapping)
- **Minimum SDK** — Android 10 (API 29). Android 10 and 11 are experimental. Android 12+ is recommended.

### `local.properties`

Android Studio creates this file automatically. If you're building from the command line without Android Studio, create `Android/src/local.properties` manually:

```properties
sdk.dir=/path/to/your/Android/Sdk
```

This file is gitignored — every developer sets their own path.

For the internal architecture, package structure, threading model, and request flow, see **[ARCHITECTURE.md](ARCHITECTURE.md)**.

## Quick Start

> [!IMPORTANT]
> These instructions use Linux/macOS shell syntax. On **Windows**, use `gradlew.bat` instead of `./gradlew`, and set environment variables with `set JAVA_HOME=...` (cmd) or `$env:JAVA_HOME = "..."` (PowerShell) instead of `export`.

```bash
cd Android/src

# Debug build (uses debug signing, no R8 minification)
./gradlew :app:assembleStableDebug

# Compile check only (fastest verification)
./gradlew :app:compileStableDebugKotlin
```

If your Java or Android SDK paths differ from the defaults, override them:

```bash
JAVA_HOME="/path/to/jbr" ANDROID_HOME="/path/to/sdk" ./gradlew :app:assembleStableDebug
```

### APK Output

After building, APKs are in:

```
Android/src/app/build/outputs/apk/{flavor}/{buildType}/
├── OlliteRT-{flavor}-arm64-v8a-debug.apk
└── OlliteRT-{flavor}-{gitHash}-arm64-v8a-release.apk

# For the Quick Start command (assembleStableDebug):
#   OlliteRT-stable-arm64-v8a-debug.apk
#
# Other examples:
#   OlliteRT-stable-3b93b24-arm64-v8a-release.apk
#   OlliteRT-beta-3b93b24-arm64-v8a-release.apk
#   OlliteRT-dev-arm64-v8a-debug.apk
```

> [!NOTE]
> OlliteRT APKs require **arm64-v8a** for inference.

## Product Flavors

| Flavor | Application ID | Icon | Purpose |
|:-------|:---------------|:----:|:--------|
| `stable` | `com.ollitert.llm.server` | <img src="../assets/Icons/OlliteRT_Logo_Icon_Stable.png" width="28" /> | Stable release |
| `beta` | `com.ollitert.llm.server.beta` | <img src="../assets/Icons/OlliteRT_Logo_Icon_Beta.png" width="28" /> | Beta testing |
| `dev` | `com.ollitert.llm.server.dev` | <img src="../assets/Icons/OlliteRT_Logo_Icon_Dev.png" width="28" /> | Local development |

All three flavors can be installed side-by-side on the same device.

Build variants follow the pattern `{flavor}{Debug|Release}` — e.g. `stableDebug`, `betaRelease`.

## App Icons

Source icon files (1024x1024 PNG) are in `assets/Icons/`:

| File | Flavor | |
|:-----|:-------|:---:|
| `OlliteRT_Logo_Icon_Stable.png` | `stable` — blue hexagon | <img src="../assets/Icons/OlliteRT_Logo_Icon_Stable.png" width="28" /> |
| `OlliteRT_Logo_Icon_Beta.png` | `beta` — yellow hexagon + BETA badge | <img src="../assets/Icons/OlliteRT_Logo_Icon_Beta.png" width="28" /> |
| `OlliteRT_Logo_Icon_Dev.png` | `dev` — red hexagon + DEV badge | <img src="../assets/Icons/OlliteRT_Logo_Icon_Dev.png" width="28" /> |

Flavor-specific Android resources are in:
- `Android/src/app/src/main/res/` — stable (default)
- `Android/src/app/src/dev/res/` — dev overrides
- `Android/src/app/src/beta/res/` — beta overrides

## Versioning

Version is defined in `gradle.properties`:

```properties
APP_VERSION_NAME=0.8.0
APP_VERSION_CODE=auto
```

When `APP_VERSION_CODE=auto`, the version code of a release build is derived from `git rev-list --count HEAD` at build time. Debug builds use the fixed version code `1000000`, so that a commit does not make Gradle build everything again. Outside a git repo, pass `-PAPP_VERSION_CODE=N` for release builds. CI can override both values via Gradle project properties:

```bash
./gradlew :app:assembleStableRelease \
  -PAPP_VERSION_CODE=42 \
  -PAPP_VERSION_NAME=1.0.0
```

The short git commit hash is automatically captured at build time. The build writes it to the asset `git_hash.txt`, and the app reads it through `BuildInfo.gitHash`. Do not put values that change with every commit in `BuildConfig` or in the manifest of debug builds, because they make Gradle compile, test, and lint the whole app again.

## Signing Release Builds

Release builds **require** a signing keystore — they will fail without one. Debug builds are not affected and always use the debug keystore.

The build validates the signing config at configuration time:
- Missing or blank properties → warning with the specific missing fields
- Keystore file doesn't exist at the given path → warning with the path
- No signing config at all → release build fails at the signing step

> [!IMPORTANT]
> Use **forward slashes** in paths, even on Windows (`C:/Users/you/keystore.jks`). Java's `Properties.load()` treats backslashes as escape characters and silently strips them.

### Option A: Local `keystore.properties` file (recommended for local dev)

Create `Android/src/keystore.properties` (gitignored):

```properties
storeFile=/path/to/your-keystore.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

All four fields are required. The `storeFile` path can be absolute or relative to the `app/` module directory.

### Option B: Environment variables (CI)

The GitHub Actions release workflow uses this method with repository secrets:

```bash
export KEYSTORE_FILE=/path/to/keystore.jks
export STORE_PASSWORD=...
export KEY_ALIAS=...
export KEY_PASSWORD=...
```

### Building

```bash
# Signed release build
./gradlew :app:assembleStableRelease

# Android App Bundle (for Play Store)
./gradlew :app:bundleStableRelease
```

> [!NOTE]
> If you see `WARNING: Release keystore not configured` during a debug build, this is informational only — debug builds are not affected. You only need the keystore for release variants.

## Lint & Tests

```bash
# Lint check (flavor-specific)
./gradlew :app:lintStableDebug

# Lint check with the slow thread check that CI also runs
./gradlew :app:lintStableDebug -PFULL_LINT=true

# Unit tests
./gradlew :app:testStableDebugUnitTest

# Compile the instrumented tests without a device
./gradlew :app:compileStableDebugAndroidTestKotlin

# All at once
./gradlew :app:compileStableDebugKotlin :app:lintStableDebug :app:testStableDebugUnitTest :app:compileStableDebugAndroidTestKotlin
```

### Instrumented Tests

Run on a connected device or x86_64 emulator from `Android/src`:

```bash
./gradlew :app:connectedStableDebugAndroidTest -PDISABLE_ABI_SPLITS=true
```

> [!NOTE]
> Instrumented tests cover Android integration, not inference. Use an **arm64-v8a** device for inference testing.

The **Instrumented tests — Android emulator** GitHub Actions workflow can also run the suite on API 29–37. Running it manually requires write access to the repository.

## Translations

Open **Settings → Language** above **Developer** to change the app language.
Android 13 and later use Android's app language settings when available.
Earlier versions use OlliteRT's picker. The screen may refresh when the
language changes. **Reset to Defaults** keeps the selected language.

The default English text is in `Android/src/app/src/main/res/values/strings.xml`
relative to the repository root. Add translations in a locale-qualified
`values-*` directory. Keep resource names and numbered format placeholders.
Use Android plurals for text that changes with quantity. Leave fixed labels
marked `translatable="false"` in the default resources.

When a translation is ready to ship, add its BCP 47 language tag to
`Android/src/app/src/main/res/xml/app_locales.xml`. Both Android's system picker
and OlliteRT's in-app picker use this list.

Run `:app:lintStableDebug` to check the translation resources before submitting
changes.

## Model Allowlist

The model allowlist source of truth is:

```
model_allowlists/v1/model_allowlist.json   ← edit this file
```

A Gradle `syncAllowlist` task (defined in `app/build.gradle.kts`) copies it to `Android/src/app/src/main/assets/model_allowlist.json` during `preBuild`. **Never edit the assets copy directly** — it will be overwritten on the next build.

See [MODEL_ALLOWLIST_SCHEMA.md](MODEL_ALLOWLIST_SCHEMA.md) for the full field reference.

## NPU Libraries

When you update LiteRT LM, update the NPU libraries in the same change:

1. Set `litertNpuRuntime` in `Android/src/gradle/libs.versions.toml` (currently `2.5.0` for LiteRT LM `0.21.0`). Use the `com.google.ai.edge.litert` version from the POM of the new `litertlm-android` release. If the versions do not match, model loading can fail with `Failed to allocate tensors`. This version applies to the libraries for Google Tensor and MediaTek chips.
2. For Qualcomm chips, run this script in `Android/src` with a version of [`qnn-runtime`](https://central.sonatype.com/artifact/com.qualcomm.qti/qnn-runtime). LiteRT rejects a version that is older than the one it was built with (`2.53.0` for LiteRT `2.5.0`). A unit test fails until the script has run.

   ```bash
   python scripts/update_qualcomm_npu_libraries.py 2.53.0
   ```

LiteRT loads the first NPU library that it finds in a folder. `NpuRuntime.kt` therefore gives it a folder with only the library for the device.

For the supported chips, see [NPU Support](SDK_COMPATIBILITY.md#npu-support).

## Speech Library

`mediapipeTasksAudio` in `Android/src/gradle/libs.versions.toml` runs the speech models. From version `1.5.0` on, it uses the LiteRT core inside LiteRT LM instead of its own. Update it only together with LiteRT LM, and test a speech-to-text and a text-to-speech model on a device after each update of one of them.

## R8 & ProGuard

Release builds (`*Release` variants) are minified and shrunk with R8. ProGuard rules are in `Android/src/app/proguard-rules.pro` with keep rules for kotlinx.serialization, Kotlin Reflect, Ktor CIO, Protobuf Lite, Hilt/Dagger, LiteRT LM, and Compose.

If you add a new library that uses reflection or serialization, you may need to add ProGuard keep rules to that file — otherwise R8 will strip classes that are only accessed via reflection, causing runtime crashes in release builds only.
