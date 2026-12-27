# SDK Compatibility

OlliteRT bundles Google's [LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM) runtime for on-device inference. The SDK version determines which `.litertlm` models the app can run — newer models may require a newer SDK (and therefore an app update) to work. See [LiteRT LM releases](https://github.com/google-ai-edge/LiteRT-LM/releases) for the SDK changelog.


## Version Matrix

| OlliteRT | LiteRT LM SDK |
|:---------|:--------------|
| 0.9.0 – 0.9.5 | 0.10.0 |
| 0.9.6 | 0.11.0 |
| 0.9.7 | 0.20.1 |

## Google Tensor NPU Runtime

The app includes Google's NPU runtime for Tensor chips (Pixel). To use it, import a `.litertlm` model that was compiled for the exact chip, such as Tensor G5. The app detects such files during import and selects the NPU, which Pixel devices show as **TPU**. For the settings of these models, see [Model Variants](MODELS.md#model-variants).

- **Temperature**, **Top-K**, and **Top-P** are disabled, and a `seed` in API requests has no effect.
- The context size is fixed when the model is compiled. The app reads it from the file and locks **Max Tokens** to it. If the file does not show its size, enter the size from the model card.
- If loading on the NPU fails, the app does not try the CPU or GPU.
- A model that was not compiled for the NPU can run slowly on the CPU, even when the NPU is selected.
- Image and audio parts run on the NPU when they were compiled for it. Otherwise, they run on the GPU or CPU.

When you update LiteRT LM, update `litertNpuRuntime` in `Android/src/gradle/libs.versions.toml` in the same change (currently `2.4.1` for LiteRT LM `0.20.1`). Use the `com.google.ai.edge.litert` version listed in the POM of the new `litertlm-android` release. If the versions do not match, model loading can fail with `Failed to allocate tensors`.
