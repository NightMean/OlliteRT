# SDK Compatibility

OlliteRT bundles Google's [LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM) runtime for on-device inference. The SDK version determines which `.litertlm` models the app can run — newer models may require a newer SDK (and therefore an app update) to work. See [LiteRT LM releases](https://github.com/google-ai-edge/LiteRT-LM/releases) for the SDK changelog.


## Version Matrix

| OlliteRT | LiteRT LM SDK |
|:---------|:--------------|
| 0.9.0 – 0.9.5 | 0.10.0 |
| 0.9.6 | 0.11.0 |
| 0.9.7 | 0.20.1 |

## Google Tensor NPU Runtime

The app includes Google's NPU runtime for Tensor chips (Pixel). Some models in the official list have a version for Tensor G3, G4, G5, or G6. You can also import a `.litertlm` model that was compiled for the exact chip. The app detects such files during import and selects the NPU, which Pixel devices show as **TPU**. For the settings of these models, see [Model Variants](MODELS.md#model-variants).

- **Temperature**, **Top-K**, and **Top-P** are disabled, and a `seed` in API requests has no effect.
- The context size is fixed when the model is compiled. The app reads it from the file and locks **Max Tokens** to it. If the file does not show its size, enter the size from the model card.
- If loading on the NPU fails, the app does not try the CPU or GPU.
- A model that was not compiled for the NPU can run slowly on the CPU, even when the NPU is selected.
- Image and audio parts run on the NPU when they were compiled for it. Otherwise, they run on the GPU or CPU.

When you update LiteRT LM, update `litertNpuRuntime` in `Android/src/gradle/libs.versions.toml` in the same change (currently `2.4.1` for LiteRT LM `0.20.1`). Use the `com.google.ai.edge.litert` version listed in the POM of the new `litertlm-android` release. If the versions do not match, model loading can fail with `Failed to allocate tensors`.

## Qualcomm NPU Runtime

The APK does not include Qualcomm's NPU libraries, because they have their own license. When you download an NPU model on a supported Snapdragon device, the app shows the license. If you imported the model from a file, the app shows the license when you start it. After you accept it, the first start downloads the libraries for the chip (about 9 MB) from the Maven repositories of Google and Sonatype, and checks their checksums.

| NPU generation | Chips |
|:---------------|:------|
| Hexagon V73 | SM8550 (Snapdragon 8 Gen 2), SM8635 (8s Gen 3), SM7675 (7+ Gen 3) |
| Hexagon V75 | SM8650 (Snapdragon 8 Gen 3) |
| Hexagon V79 | SM8750 (Snapdragon 8 Elite) |
| Hexagon V81 | SM8850 (Snapdragon 8 Elite Gen 5), SM8845 (8 Gen 5) |

Only SM8650 was tested on a device.

- A model file also runs on other chips with the same NPU generation, if their NPU has enough memory. For example, a file for QCS8275 runs on SM8650.
- An app update can need newer libraries. The app then downloads them when it loads the model, also without a user. If Qualcomm changed the license, start the model from the Models screen to accept the new one.
- The points about settings, context size, and image and audio parts in the section above also apply here.

After you update `litertNpuRuntime`, run this script in `Android/src` with a version of [`qnn-runtime`](https://central.sonatype.com/artifact/com.qualcomm.qti/qnn-runtime). LiteRT rejects a version that is older than the one it was built with (`2.52.0` for LiteRT `2.4.1`). A unit test fails until the script has run.

```bash
python scripts/update_qualcomm_npu_libraries.py 2.52.0
```
