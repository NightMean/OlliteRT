# SDK Compatibility

OlliteRT bundles Google's [LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM) runtime for on-device inference. The SDK version determines which `.litertlm` models the app can run — newer models may require a newer SDK (and therefore an app update) to work. See [LiteRT LM releases](https://github.com/google-ai-edge/LiteRT-LM/releases) for the SDK changelog.


## Version Matrix

| OlliteRT | LiteRT LM SDK |
|:---------|:--------------|
| 0.9.0 – 0.9.5 | 0.10.0 |
| 0.9.6 | 0.11.0 |
| 0.9.7 | 0.16.1 |

## Google Tensor NPU Runtime

The app includes Google's NPU runtime for Tensor chips (Pixel). To use it, import a `.litertlm` model that was compiled for the exact chip, such as Tensor G5, and select **NPU** as a compatible accelerator.

- Temperature, Top-K, Top-P, and seed settings have no effect on the NPU.
- The maximum context size is fixed when the model is compiled. Set **Max Tokens** to that size, not higher.
- If loading on the NPU fails, the app does not try the CPU or GPU.
- A model that was not compiled for the NPU can run slowly on the CPU, even when **NPU** is selected.
- Image and audio parts run on the NPU when they were compiled for it. Otherwise, they run on the GPU or CPU.

When you update LiteRT LM, update `litertNpuRuntime` in `Android/src/gradle/libs.versions.toml` in the same change. Use the `com.google.ai.edge.litert` version listed in the POM of the new `litertlm-android` release. If the versions do not match, model loading can fail with `Failed to allocate tensors`.
