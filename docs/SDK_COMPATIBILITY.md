# SDK Compatibility

OlliteRT bundles Google's [LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM) runtime for on-device inference. The SDK version determines which `.litertlm` models the app can run — newer models may require a newer SDK (and therefore an app update) to work. See [LiteRT LM releases](https://github.com/google-ai-edge/LiteRT-LM/releases) for the SDK changelog.


## Version Matrix

| OlliteRT | LiteRT LM SDK |
|:---------|:--------------|
| 0.9.0 – 0.9.5 | 0.10.0 |
| 0.9.6 | 0.11.0 |
| 0.9.7 | 0.20.1 |

## NPU Support

Some devices have an NPU (Neural Processing Unit), which is designed for AI tasks. A model that runs on it is often faster and uses less battery than on the GPU or CPU. Google calls the NPU of Pixel devices a TPU (Tensor Processing Unit).

- An NPU variant works only on the chip that it was made for. OlliteRT detects your chip and shows the matching variants, both for the models in its official list and when you browse Hugging Face.
- The context size is set by the model file and cannot be changed (it can be lower than in the GPU / CPU variant).
- **Temperature**, **Top-K**, and **Top-P** are disabled, and a `seed` in API requests has no effect. This is a current limitation of LiteRT on Android and might be fixed in the future. See the [proposed fix in LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM/pull/4563).
- If an NPU variant does not load, OlliteRT does not switch to the GPU or CPU. Download the GPU / CPU variant instead.

> [!NOTE]
> An NPU variant can give less accurate answers than the GPU / CPU variant of the same model. If the quality is not good enough, use the GPU / CPU variant.

### Google Tensor

OlliteRT includes Google's NPU library, so you do not need to set up anything.

| Chip | Devices |
|:-----|:--------|
| Tensor G3 | Pixel 8, 8 Pro, and 8a |
| Tensor G4 | Pixel 9, 9 Pro, 9 Pro XL, 9 Pro Fold, 9a, and 10a |
| Tensor G5 | Pixel 10, 10 Pro, 10 Pro XL, and 10 Pro Fold |
| Tensor G6 | Pixel 11, 11 Pro, 11 Pro XL, and 11 Pro Fold |

### MediaTek Dimensity

OlliteRT includes the NPU library and uses the NPU software that is already on the device.

| Chip | Product names |
|:-----|:--------------|
| MT6989 | Dimensity 9300, 9300+, and 9400e |
| MT6991 | Dimensity 9400 and 9400+ |
| MT6993 | Dimensity 9500 |
| MT6895, MT6897, MT6983, MT6985 | Older Dimensity 8000 and 9000 chips |

### Qualcomm Snapdragon

> [!IMPORTANT]
> Qualcomm's NPU libraries have their own license, so OlliteRT does not include them. The app asks you to accept the license, and then downloads the libraries for your chip (about 9 MB).

| NPU generation | Chips |
|:---------------|:------|
| Hexagon V73 | SM8550 (Snapdragon 8 Gen 2), SM8635 (8s Gen 3), SM7675 (7+ Gen 3) |
| Hexagon V75 | SM8650 (Snapdragon 8 Gen 3) |
| Hexagon V79 | SM8750 (Snapdragon 8 Elite) |
| Hexagon V81 | SM8850 (Snapdragon 8 Elite Gen 5), SM8845 (8 Gen 5) |

A file also works on other chips with the same NPU generation, if their NPU has enough memory. For example, a file for QCS8275 runs on SM8650.
