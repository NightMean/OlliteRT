# SDK Compatibility

OlliteRT bundles Google's [LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM) runtime for on-device inference. The SDK version determines which `.litertlm` models the app can run — newer models may require a newer SDK (and therefore an app update) to work. See [LiteRT LM releases](https://github.com/google-ai-edge/LiteRT-LM/releases) for the SDK changelog.


## Version Matrix

| OlliteRT | LiteRT LM SDK |
|:---------|:--------------|
| 0.9.0 – 0.9.5 | 0.10.0 |
| 0.9.6 | 0.11.0 |
| 0.9.7 | 0.16.1 |

For source builds, `Android/src/gradle/libs.versions.toml` is authoritative.

## Android Version Compatibility

The official LiteRT-LM runtime is bundled for ARM64. Android 10 (API 29) and
Android 11 (API 30) support is experimental. Android 12+ is recommended.

Static inspection of the published
[`com.google.ai.edge.litertlm:litertlm-android:0.16.1` AAR](https://dl.google.com/dl/android/maven2/com/google/ai/edge/litertlm/litertlm-android/0.16.1/litertlm-android-0.16.1.aar)
found:

| Artifact property | Observed value |
|:------------------|:---------------|
| AAR manifest minimum SDK | API 24 |
| ARM64 `liblitertlm_jni.so` Android build note | API 26, NDK r29 |
| Versioned native imports | `LIBC`, `LIBC_O` (no `LIBC_S` requirement observed) |
| AAR SHA-256 | `e407719c1a29f2685fcb6aa3feea0b9f7155fe316c66dae053c1b5b2f54cda73` |

Inference depends on CPU instruction support, dynamically loaded vendor
libraries, GPU kernels, and available memory. Verify each backend on the
intended device.

The original app-level `minSdk=31` gate and unguarded `Build.SOC_MODEL` reads
are separate from the runtime dependency. The compatibility attempt addresses
those app-level constraints and starts validation with CPU inference; GPU and
multimodal support remain device-specific. See the
[device acceptance checklist](BUILDING.md#experimental-android-10-and-11-support).
