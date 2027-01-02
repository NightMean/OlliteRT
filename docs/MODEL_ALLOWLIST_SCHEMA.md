# Model Allowlist JSON Schema

This document describes the JSON format for the model allowlist file (`model_allowlists/v1/model_allowlist.json`). The app loads this file from bundled assets (offline fallback) or fetches it from GitHub (latest version).

Parsed by `ModelAllowlistJson.decode()` → `ModelAllowlist` / `AllowedModel` data classes.

## Table of Contents

- [Top-Level Structure](#top-level-structure)
- [AllowedModel Object](#allowedmodel-object)
  - [Required Fields](#required-fields)
  - [Optional Fields](#optional-fields)
  - [Variants](#variants)
  - [Embedding Models](#embedding-models)
  - [Speech Models](#speech-models)
  - [Badge Values](#badge-values)
- [DefaultConfig Object](#defaultconfig-object)
- [SocModelFile Object](#socmodelfile-object)
- [ModelFile Object](#modelfile-object)
- [Example](#example)
- [Backward Compatibility](#backward-compatibility)
- [Related Files](#related-files)

---

## Top-Level Structure

```json
{
  "schemaVersion": 1,
  "contentVersion": 1,
  "sourceName": "Official",
  "sourceDescription": "The official OlliteRT model source.",
  "sourceIconUrl": "https://example.com/icon.png",
  "models": [ ... ]
}
```

| Field | Type | Required | Default | Description |
|:------|:-----|:---------|:--------|:------------|
| `schemaVersion` | `int` | No | `1` | Schema format version. App rejects lists with unsupported versions |
| `contentVersion` | `int` | No | `0` | Monotonically increasing content revision. When the network is unavailable, the app compares the disk cache's `contentVersion` against the bundled asset's and uses whichever is higher. **Bump this on every content change** (new models, changed fields, etc.) |
| `sourceName` | `string` | No | `""` | Human-readable name for this model source (e.g. `"Official"`, `"Community"`). Used to identify the source when multiple repositories are configured |
| `sourceDescription` | `string` | No | `""` | Human-readable description of the model source. Shown on the model source detail screen |
| `sourceIconUrl` | `string` | No | `""` | URL to a model source icon image (PNG or JPEG, recommended 128x128). Loaded with Coil and shown on the model source list and detail screens |
| `models` | `AllowedModel[]` | Yes | — | Array of model definitions |

---

## `AllowedModel` Object

Each entry in the `models` array.

### Required Fields

| Field | Type | Description |
|:------|:-----|:------------|
| `name` | `string` | Unique model identifier (no `/` characters). Used as display name |
| `modelId` | `string` | HuggingFace repo ID (e.g. `litert-community/gemma-4-E2B-it-litert-lm`) |
| `modelFile` | `string` | Filename of the `.litertlm` model file in the repo |
| `description` | `string` | Model description (Markdown supported) |
| `sizeInBytes` | `long` | Exact model file size in bytes; downloads with a different size are rejected |
| `defaultConfig` | `DefaultConfig` | Inference configuration defaults (see below) |

### Optional Fields

| Field | Type | Default | Description |
|:------|:-----|:--------|:------------|
| `commitHash` | `string` | `""` | HuggingFace commit hash for download URL construction |
| `displayName` | `string` | `null` | Optional human-friendly display name shown in the UI (defaults to `name` when omitted) |
| `llmSupportImage` | `boolean` | `null` | Model supports vision/image input |
| `llmSupportAudio` | `boolean` | `null` | Model supports audio input |
| `llmSupportThinking` | `boolean` | `null` | Model supports extended thinking mode |
| `llmSupportTools` | `boolean` | `null` | Model supports tool calling (shows "Tools" capability chip) |
| `llmSupportSpeculativeDecoding` | `boolean` | `null` | Model supports Multi-Token Prediction (speculative decoding) for faster inference |
| `badge` | `string` | `null` | Badge key for UI display. Known keys: `best_overall`, `new`, `fastest`. Unknown keys render as title-cased text |
| `minDeviceMemoryInGb` | `int` | `null` | Minimum device RAM in GB (shows warning dialog if insufficient) |
| `localModelFilePathOverride` | `string` | `null` | Override path for local testing |
| `url` | `string` | `null` | Complete direct model file download URL (overrides HuggingFace URL construction); a mirror's homepage is not a download URL. `http://` is accepted only for addresses in the user's own network |
| `runtimeType` | `string` | `null` | Runtime type: `litert_lm` or `unknown` |
| `socToModelFiles` | `object` | `null` | Per-SoC model file overrides (see below) |
| `pinned` | `boolean` | `null` | Pin model to top of the list |
| `minAppVersion` | `string` | `null` | Minimum app version required (semver, e.g. `"1.0.0"`) |
| `maxAppVersion` | `string` | `null` | Maximum app version supported (semver). See [Different Files for Older Apps](#different-files-for-older-apps) |
| `updatableModelFiles` | `ModelFile[]` | `null` | Previous model file versions. When the app finds a downloaded file matching one of these (by `commitHash`) but not the current `commitHash`, the model is marked as updatable |
| `updateInfo` | `string` | `null` | Changelog text shown in the UI update dialog |
| `parentModelName` | `string` | `null` | `name` of the entry in the same list that this one is a variant of (see [Variants](#variants)) |
| `embedding` | `object` | `null` | Sizes of an embedding model (see [Embedding Models](#embedding-models)) |
| `speechToText` | `object` | `null` | Marks a speech-to-text model (see [Speech Models](#speech-models)) |
| `textToSpeech` | `object` | `null` | Marks a text-to-speech model (see [Speech Models](#speech-models)) |

An entry without `embedding`, `speechToText`, and `textToSpeech` is a chat model. Use only one of these fields in an entry.

### Different Files for Older Apps

When a new model file needs a newer app, keep the old entry for the older apps and add a second entry with the same `name` and `modelId`:

- The old entry comes first and gets a `maxAppVersion`. Apps up to 0.9.7 use the first entry of a `modelId`, so another order hides the model from them.
- The new entry gets the next version as its `minAppVersion`, and lists the old file in `updatableModelFiles`.

### Variants

Use `parentModelName` to list another version of a model, such as one compiled for the NPU of a device. The app shows the parent and its variants on one card, and **Download** lets the user choose.

- Give the variant its own `name`. The API uses it as the model name.
- Give the variant its own `modelFile` name. The app stores the settings of a model by its file name.
- Use the same `modelId` for the parent and the variant. App versions without variant support keep only the first entry of a `modelId`, so put the parent first. If a file is in another repository, set its `url`, and set `commitHash` to the revision in that repository.
- Set `accelerators` to `npu` and list one file per chip in `socToModelFiles` for an NPU variant. The app offers the file for the device's chip. The key must be the exact chip name in lowercase, such as `sm8650`, also when the file was compiled for another chip of the same NPU generation. The other chips are listed under **Show unsupported variants**, but only when the device has more than one version to choose from.
- Set `maxContextLength` to the context size that the NPU file was compiled for. The app shows it as set by the model, and users cannot change it. If the files for some chips have another size, set `maxContextLength` for those chips in `socToModelFiles`.
- The app ignores a variant if another source already provides its parent. A variant whose parent is not in the list is shown as a separate model.

### Embedding Models

Add `embedding` to an entry whose file is an embedding model. The app then offers only these sizes in the settings of the model:

```json
"embedding": {
  "maxTokens": [256, 512, 1024, 2048],
  "vectorSizes": [128, 256, 512, 768]
}
```

- `maxTokens` lists the input sizes that the file contains. No other size works.
- `vectorSizes` lists the vector sizes that the model was trained for. The largest one is its full vector.
- Set the defaults with `maxTokens` and `vectorSize` in `defaultConfig`. Without them, the app uses the largest input size up to 1024 tokens and the full vector.

### Speech Models

Add `speechToText` to a speech-to-text (STT) model, and `textToSpeech` to a text-to-speech (TTS) model:

```json
"speechToText": {
  "languages": ["en", "de", "sk"]
}
```

```json
"textToSpeech": {
  "voices": {
    "en-US": ["af_heart", "am_adam"],
    "es": ["ef_dora"]
  }
}
```

- `languages` lists the languages that the model understands. The app shows them on the model card.
- `voices` lists the voice IDs of the file for each language. The app shows the languages on the model card, and the user selects a voice in the settings of the model.
- Write a language as a tag, such as `en` or `pt-BR`. Use `""` as the language of a voice if you do not know it.
- Set the defaults with `voice` and `speed` in `defaultConfig`. Without `voice`, the app uses the first voice of the list, or `af_heart` if the model has it.

### Badge Values

The `badge` field drives a data-driven chip displayed on model cards (icon + label for known keys, text-only for unknown keys):

| Key | Icon | Color | Label |
|:----|:-----|:------|:------|
| `best_overall` | Star | Gold (#FCC934) | "Best overall" |
| `new` | NewReleases | Green (#4CAF50) | "New" |
| `fastest` | Speed | Blue (#2196F3) | "Fastest" |
| *(any other)* | None | Default | Title-cased key (e.g. `low_memory` → "Low Memory") |

---

## `DefaultConfig` Object

| Field | Type | Default | Description |
|:------|:-----|:--------|:------------|
| `topK` | `int` | `64` | Top-K sampling parameter |
| `topP` | `float` | `0.95` | Top-P (nucleus) sampling parameter |
| `temperature` | `float` | `1.0` | Sampling temperature |
| `accelerators` | `string` | `"gpu"` | Comma-separated list of accelerators: `cpu`, `gpu`, `npu`, `tpu` |
| `visionAccelerator` | `string` | `"gpu"` | Accelerator for vision encoder: `cpu`, `gpu`, `npu`, `tpu` |
| `maxContextLength` | `int` | `null` | Maximum context window size in tokens. For an `npu` entry, the size that the file was compiled for |
| `maxTokens` | `int` | `1024` | Default context window size in tokens (prompt and output combined) |
| `vectorSize` | `int` | Full vector | Default vector size of an embedding model |
| `voice` | `string` | First voice | Default voice of a text-to-speech model |
| `speed` | `float` | `1.0` | Default speed of a text-to-speech model, from `0.25` to `4.0` |

---

## `SocModelFile` Object

Per-SoC overrides inside `socToModelFiles`. The key is the SoC identifier string. All fields are optional. A missing field uses the value of the model entry. OlliteRT 0.9.7 and older cannot read a list in which `modelFile`, `url`, `commitHash`, or `sizeInBytes` is missing here, so write `null` instead if your list is also for those versions.

| Field | Type | Description |
|:------|:-----|:------------|
| `modelFile` | `string` | SoC-specific model filename |
| `url` | `string` | SoC-specific download URL |
| `commitHash` | `string` | SoC-specific commit hash. An empty value without a `url` counts as missing |
| `sizeInBytes` | `long` | SoC-specific file size |
| `maxContextLength` | `int` | SoC-specific context size, for an NPU file that was compiled for another size than the one in `defaultConfig` |

---

## `ModelFile` Object

Represents a previous model file version. Used in `updatableModelFiles` to detect stale downloads.

| Field | Type | Description |
|:------|:-----|:------------|
| `fileName` | `string` | The `.litertlm` filename for this version |
| `commitHash` | `string` | HuggingFace commit hash identifying this version. The app ignores an entry with an empty value |

---

## Example

```json
{
  "schemaVersion": 1,
  "contentVersion": 1,
  "sourceName": "Official",
  "sourceDescription": "The official OlliteRT model source.",
  "sourceIconUrl": "",
  "models": [
    {
      "name": "Gemma-4-E2B-it",
      "modelId": "litert-community/gemma-4-E2B-it-litert-lm",
      "modelFile": "gemma-4-E2B-it.litertlm",
      "description": "Gemma 4 E2B with multimodal support and 32K context.",
      "sizeInBytes": 2583085056,
      "minDeviceMemoryInGb": 8,
      "commitHash": "7fa1d78473894f7e736a21d920c3aa80f950c0db",
      "llmSupportImage": true,
      "llmSupportAudio": true,
      "llmSupportThinking": true,
      "llmSupportTools": true,
      "llmSupportSpeculativeDecoding": true,
      "badge": "best_overall",
      "updatableModelFiles": [
        {
          "fileName": "gemma-4-E2B-it.litertlm",
          "commitHash": "old_commit_hash_here"
        }
      ],
      "updateInfo": "Improved reasoning and reduced hallucination.",
      "defaultConfig": {
        "topK": 64,
        "topP": 0.95,
        "temperature": 1.0,
        "maxContextLength": 32000,
        "maxTokens": 4000,
        "accelerators": "gpu",
        "visionAccelerator": "gpu"
      }
    }
  ]
}
```

---

## Backward Compatibility

- **`kotlinx.serialization` ignores unknown fields** (`ignoreUnknownKeys = true`) — adding new optional fields to the JSON won't break older app versions.
- **Kotlin defaults apply for missing fields** — omitting an optional field uses the default value from the `@Serializable` data class constructor.
- **`contentVersion` defaults to `0`** — old JSON files without this field get version 0, so any bundled asset with `contentVersion >= 1` will correctly win over a stale disk cache.

---

## Related Files

| File | Role |
|:-----|:-----|
| `data/allowlist/ModelAllowlist.kt` | `AllowedModel` and `ModelAllowlist` data classes |
| `data/allowlist/ModelAllowlistJson.kt` | JSON decoder with `kotlinx.serialization` |
| `data/model/ModelBadge.kt` | `ModelBadge` sealed class and `fromKey()` factory |
| `data/model/Model.kt` | Domain `Model` class (output of `AllowedModel.toModel()`) |
| `ui/modelmanager/components/ModelBadgeChip.kt` | Badge chip composable |
| `data/allowlist/ModelAllowlistLoader.kt` | Asset/disk/network loader for the allowlist |
| `worker/AllowlistRefreshWorker.kt` | Periodic background worker that fetches allowlist updates and fires model update notifications |
