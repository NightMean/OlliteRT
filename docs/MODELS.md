# Model Guide

## Table of Contents

- [Supported Models](#supported-models)
- [Which Model Should I Pick?](#which-model-should-i-pick)
- [Capabilities Explained](#capabilities-explained)
- [RAM Requirements](#ram-requirements)
- [Context Window](#context-window)
- [Embedding Models](#embedding-models)
- [Speech Models](#speech-models)
- [Model Variants](#model-variants)
- [Favorite Models](#favorite-models)
- [Importing Your Own Models](#importing-your-own-models)
- [Model Sources](#model-sources)
- [Model Updates](#model-updates)
- [Model Storage](#model-storage)

---

## Supported Models

| Model | Size | Context | Capabilities | Min RAM | Best For |
|:------|-----:|--------:|:-------------|--------:|:---------|
| **Gemma 4 E2B** | 2.3 GB | 32K | Text · Vision · Audio · Thinking · Tools · MTP | 8 GB | All-rounder — chat, vision, audio, tool calling |
| **Gemma 4 E4B** | 3.2 GB | 32K | Text · Vision · Audio · Thinking · Tools · MTP | 12 GB | Higher quality than E2B, same capabilities, needs more RAM |
| **Gemma 3n E2B** | 3.4 GB | 4K | Text · Vision · Audio | 8 GB | Vision and audio tasks on 8 GB devices |
| **Gemma 3n E4B** | 4.6 GB | 4K | Text · Vision · Audio | 12 GB | Higher quality vision/audio on 12 GB+ devices |
| **Gemma 3 1B** | 0.5 GB | 1K | Text | 6 GB | Smallest model, fastest responses, text-only |
| **Qwen 2.5 1.5B** | 1.5 GB | 4K | Text | 6 GB | Good text quality for its size, longer context than Gemma 3 1B |
| **DeepSeek-R1 1.5B** | 1.7 GB | 4K | Text | 6 GB | Reasoning-focused, includes chain-of-thought |
| **EmbeddingGemma 2** | 0.5 GB | 2K | Embedding | 6 GB | Document search and RAG, alone or next to a chat model |
| **Parakeet TDT 0.6B v3** | 0.6 GB | — | Speech-to-text | 4 GB | Fast transcription in 25 European languages |
| **Kokoro 82M** | 0.3 GB | — | Text-to-speech | 4 GB | The most voices: 54, in 8 languages (English with US and UK voices) |
| **PocketTTS 100M** | 0.8 GB | — | Text-to-speech | 4 GB | 14 voices in 7 languages, runs on the CPU |
| **Phonon 31M** | 0.1 GB | — | Text-to-speech | 4 GB | Smallest speech model, 5 English voices, runs on the CPU |

The models in this table are downloaded from Hugging Face ([litert-community](https://huggingface.co/litert-community) and [google](https://huggingface.co/google) for Gemma 3n). OlliteRT runs `.litertlm` files on the device with Google's [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) runtime.

## Which Model Should I Pick?

**Start with Gemma 4 E2B.** It's the best balance of quality, speed, and capability — multimodal (vision + audio), tool calling (experimental), thinking mode, and a 32K context window.

| Your Use Case | Recommended Model | Why |
|:--------------|:------------------|:----|
| Chat UI (e.g. Open WebUI) | Gemma 4 E2B or E4B | Best conversational quality, thinking mode for complex questions |
| Image/audio analysis | Gemma 4 E2B or Gemma 3n E2B | Both support vision and audio input |
| Voice assistant (e.g. Home Assistant) | Parakeet and Phonon next to Gemma 4 E2B | Parakeet understands your voice, Gemma answers, Phonon speaks. For other languages than English, use Kokoro or PocketTTS |
| Low-RAM device (6 GB) | Gemma 3 1B or Qwen 2.5 1.5B | Only text-capable models fit in 6 GB |
| Fastest possible responses | Gemma 3 1B | Smallest model, lowest latency |
| Longer conversations | Gemma 4 E2B/E4B | 32K context vs 1K–4K on smaller models |
| Reasoning tasks | Gemma 4 E2B or Gemma 4 E4B | Both support chain-of-thought reasoning |

## Capabilities Explained

| Capability | What It Means |
|:-----------|:--------------|
| **Text** | Standard text chat and completions |
| **Vision** | Send images in API requests — the model can describe, analyze, and answer questions about them |
| **Audio** | Send audio in API requests — the model can transcribe and respond via text to spoken content |
| **Thinking** | Chain-of-thought reasoning mode — the model shows its reasoning process before answering (toggle per model in inference settings) |
| **Tools** | **Experimental.** Function/tool calling via SDK schema injection (default) or prompt-based fallback. With schema injection enabled, tool schemas are registered directly with the LiteRT SDK for structured output. Best with Gemma 4 models, smaller models may not follow tool instructions reliably. See [Troubleshooting → Tool Calling](TROUBLESHOOTING.md#tool-calling-experimental) for tips |
| **Embedding** | Turns text into vectors for document search and RAG. The model cannot chat. See [Embedding Models](#embedding-models) |
| **Speech-to-text (STT)** | Turns recordings into text. The model cannot chat. See [Speech Models](#speech-models) |
| **Text-to-speech (TTS)** | Reads text aloud. The model cannot chat. See [Speech Models](#speech-models) |
| **MTP** | Multi-Token Prediction (speculative decoding) — the model predicts multiple tokens at once for faster decode speed without quality loss. Requires a model file that includes an MTP draft head. Toggle per model in inference settings. See [FAQ → What is speculative decoding?](FAQ.md#what-is-speculative-decoding--mtp) |

## RAM Requirements

The "Min RAM" column refers to your device's total RAM, not available RAM. These values come from Google's official model specifications in the [LiteRT community](https://huggingface.co/litert-community) model cards.

> [!NOTE]
> The model file is loaded into memory alongside the Android OS and other apps. A device with exactly the minimum RAM may experience slow performance or out-of-memory (OOM) kills — Android forcefully closing apps to free RAM. See [Troubleshooting → Server crashes](TROUBLESHOOTING.md#the-server-crashes--stops-unexpectedly) if this happens.

In practice:
- 8 GB+ is recommended for a smooth experience with most models
- 12 GB+ is recommended for Gemma 4 E4B and Gemma 3n E4B

## Context Window

The context window determines how much conversation history the model can "see" at once.

| Context | Roughly Equivalent To |
|--------:|:----------------------|
| 1K | ~750 words — a few message exchanges |
| 4K | ~3,000 words — a medium conversation |
| 32K | ~24,000 words — a long conversation or very long message |

> [!NOTE]
> The word counts in the table above are approximate, based on ~0.75 words per token. Actual numbers vary depending on language, content type, and vocabulary — code and non-English text typically use more tokens per word.

When a conversation exceeds the context window, OlliteRT can automatically compact older messages to fit. Two compaction strategies (**Truncate Conversation History** and **Trim Prompt**) are available in Settings → Context Management (both disabled by default). See the [FAQ](FAQ.md#what-is-prompt-compaction) for details, or [Troubleshooting](TROUBLESHOOTING.md#long-conversations-fail--context-window-exceeded) if conversations are failing.

## Embedding Models

An embedding model turns a text into a list of numbers, called a **vector**. Texts with a similar meaning get similar vectors. Apps such as Open WebUI use this to find the right parts of your documents, and then give them to the chat model.

- An embedding model can run alone, or as the secondary model next to a chat model. On the card of the model, tap **Load as Secondary** to keep the chat model running, or **Switch Model** to replace it.
- If you stop the chat model, the server stops, and the embedding model stops too.
- Both models need RAM at the same time. OlliteRT warns you when the free RAM is probably not enough.
- An embedding model starts on the CPU. You can select the GPU in its settings. It is faster for long texts, but the model then needs several times more RAM, so a chat model often does not fit next to it.
- To start both models automatically, select a **Secondary Embedding Model** in Settings → Auto-Launch & Behavior. If there is not enough free RAM at that time, only the chat model starts.
- [Keep-alive](FAQ.md#what-is-keep-alive--idle-unload) unloads each model after its own idle time.

These models have two settings of their own instead of a context window:

- **Max Tokens** — the longest text for one vector. OlliteRT refuses longer texts, so your app must split a document into shorter parts. Long texts need much more time and RAM: twice the length needs about four times as much of both on the CPU. The default of 1024 is enough for most apps.
- **Vector Size** — how many numbers a vector has. A smaller vector needs less storage in your app but finds the right texts less often. If you change it, your app must create the vectors of all documents again.

OlliteRT shows only the sizes that the model file supports. For the API, see [Embeddings](api/API.md#embeddings--post-v1embeddings).

## Speech Models

A **speech-to-text (STT)** model, also called ASR, turns a recording into text. A **text-to-speech (TTS)** model reads a text aloud. Together with a chat model, they give you a voice assistant that runs completely on your phone. See [Client Setup](CLIENT_SETUP.md#home-assistant) for Home Assistant and Open WebUI.

- Speech models run alone or next to a chat model, in the same way as an [embedding model](#embedding-models). One model of each type can run at the same time: chat, embedding, STT, and TTS.
- To start them automatically, select a **Secondary Speech-to-Text (STT) Model** and a **Secondary Text-to-Speech (TTS) Model** in Settings → Auto-Launch & Behavior.
- The card of a speech model shows its languages.

**Speech-to-text:**

- The model recognizes the language of a recording itself. If an app sends a language, the model does not use it.
- It accepts WAV, MP3, OGG, FLAC, M4A, and WebM files.
- Gemma 4 and Gemma 3n can also transcribe. An STT model is faster, and it does not answer the question in your recording by mistake.

**Text-to-speech:**

- Each voice is made for one language. Select a voice for the language of your texts, because the model does not recognize the language.
- Open the settings of the model to select its default voice and speed. Tap the play button to hear a voice, and the copy button to copy its ID for an app.
- PocketTTS loads each language when it is used for the first time. That text takes longer, and each language needs more RAM. OlliteRT keeps two languages loaded.
- An app can send its own voice and speed. The server uses the default values when the app sends none, or a voice that the model does not have.
- The audio is always WAV. Most apps play it also when they ask for MP3.

For the API, see [Audio Transcriptions](api/API.md#audio-transcriptions--post-v1audiotranscriptions) and [Speech](api/API.md#speech--post-v1audiospeech).

## Model Variants

Some models have more than one variant, such as **GPU / CPU** and **NPU**. They share one card. Tap **Download** to choose a variant. If only one variant works on your device, the download starts directly.

- Each downloaded variant has its own row with its own settings, and its own model name in the API.
- The list shows the download size. Tap the info icon next to a variant to see what it is and when to choose it.
- An **NPU** badge on the card means that an NPU variant runs on your device. An NPU file works only on the chip that it was made for, or on Snapdragon chips with the same NPU generation. Pixel devices show **TPU** instead, which is Google's name for the NPU.
- An NPU variant has a fixed **context size**, which can be smaller than the one of the GPU / CPU variant. The app shows it before you download the file.
- An NPU variant is often faster, but its answers can be less accurate, and some settings are disabled. See [NPU Support](SDK_COMPATIBILITY.md#npu-support).
- On Snapdragon devices, OlliteRT asks you to accept a license from Qualcomm when you download your first NPU variant. See [Qualcomm Snapdragon](SDK_COMPATIBILITY.md#qualcomm-snapdragon).
- In the list of variants, tap **Show unsupported variants** to see those for other chips.

## Favorite Models

Tap the star on a model card to add it to Favorites. Favorite models appear at the top of Models, and the Favorites filter appears when at least one model is marked. Tap the star again to remove a favorite. Deleting a downloaded file keeps its favorite if the model remains in the catalog.

## Importing Your Own Models

Tap the **+** button on the Models screen to explore Hugging Face or ModelScope, or import your own models.

**Explore Hugging Face:**
- Search and sort LiteRT-LM repositories, then select a repository and a `.litertlm` file. The link button also accepts a repository ID, model page, or direct file URL.
- A direct file link selects that file. If it is already imported, choose another file manually. When a provider is offline, you can manage saved files. Connect to the provider to import a variant.
- Check the model card for device compatibility. Select the accelerators and capabilities that the file supports, then tap **Import Model**. The model appears on Models, where you can start its download when ready.
- OlliteRT reads a small part of each file to find the chip it was made for, and compares the file size with your device's memory. If a file cannot be read, for example because its repository is gated, OlliteRT uses the filename instead. When the filename and size show no problem, the file is marked **Compatibility unknown**. Some NPU files do not name their chip. OlliteRT then uses the filename to decide, and also marks the file **Compatibility unknown**.
- OlliteRT supports the NPU of Google Tensor chips, and of some Snapdragon and MediaTek chips. See [NPU Support](SDK_COMPATIBILITY.md#npu-support).
- For an NPU file, OlliteRT also reads its context size and locks **Default max tokens** to it. This also works when you import a file from your device. If the file does not show its size, enter the size from the model card. A file that was made for an NPU cannot run on the GPU or CPU, so these accelerators are disabled.
- Most GPU / CPU files contain a context size that their author suggests. The file list shows it, and the import form uses it for **Default max tokens**. OlliteRT starts with 4,096 tokens at most to save memory. You can enter a larger value.
- Tap **Show unsupported variants** to see the files that need other hardware or more memory. You can still import them. These checks do not test whether a file will run.
- LiteRT Community repositories appear first within the results returned by Hugging Face. Check each model card for device compatibility.
- Results load page by page. If a page does not load, **Retry** continues from there. If a search has too many results, use a more specific one.
- Some repositories require a Hugging Face token and acceptance of their terms before download. Configure the token in Settings and accept the terms on the model card if required.
- The selected revision stays fixed. To select another revision or change the selected capabilities, delete its downloaded file, remove the entry from Models, and add it again. Added models are independent of model sources and their automatic updates.
- The search only includes repositories tagged `litert-lm`. A matching file is not guaranteed to support chat or to run on your device. Web model files are excluded.

**From ModelScope:**
- Browse and search repositories tagged `litert-lm`, or open a ModelScope repository or file link with the link button.
- Choose International (`modelscope.ai`, the default) or China (`modelscope.cn`) in the browser. The sites have separate catalogs, so results can differ. Imported models keep their original site when you change the choice.
- Select a `.litertlm` file and configure its capabilities and accelerators. The model is added to Models; start its download there when ready.
- ModelScope lists downloads, likes, and update dates. File variants appear after opening a repository because search results do not include its files.
- Each selection is pinned to the file's revision. Files are checked in the same way as on Hugging Face, which does not guarantee that a model will run. Check the model card and its license before downloading.
- Public repositories can be opened without a token. For private or gated repositories, add a read token in **Settings → Provider Tokens** for the matching site and complete any access approval on ModelScope. The two sites use separate tokens. ModelScope can rate-limit requests even with a token; retry later if needed.

**From a local `.litertlm` file:**
- Select a `.litertlm` model file from your device storage

**From a model list file (`.json`):**
- Select a JSON file from your device that follows the [Model Allowlist Schema](MODEL_ALLOWLIST_SCHEMA.md) — saves it as an enabled local model source and adds its models to your Models screen

**From a model list URL (`.json`):**
- Enter a URL pointing to a JSON model list (e.g. a raw GitHub link) — fetches the list, saves it as an enabled tracked model source, and adds its models to your Models screen

> [!TIP]
> JSON URL imports are saved as enabled tracked model sources that participate in automatic refresh (~24 hours) and update detection. JSON file imports are saved as local model sources (no remote URL to auto-refresh). You can enable, disable, or remove either type at any time under **Settings → Model Sources**.

### Import Dialog

When importing a `.litertlm` file, the import dialog lets you configure the model before adding it:

- **Model type** — chat, embedding, speech-to-text, or text-to-speech. OlliteRT finds it in the file. Models of the last three types have [their](#embedding-models) [own](#speech-models) settings instead of the ones below
- **Name** — editable model name (file extension is preserved automatically). If the name conflicts with an existing imported model, you're prompted to replace it. Names that conflict with built-in models and names with only periods are rejected
- **Default max tokens** — sets the model's context window size (prompt and output combined). For NPU files, this is locked to the compiled context size when detected from the file
- **Sampling & accelerators** — configure default Top-K, Top-P, temperature, and compatible accelerators (sampling controls are disabled for NPU-only models)
- **Capabilities** — toggle vision, audio, thinking, tools, and speculative decoding (MTP) support. These tell OlliteRT what to advertise — the model itself must actually support the capability

You can also edit all of these settings after import via the model's inference settings (tap the gear icon on the model card). If you rename a model, it keeps its settings and stays a favorite.

> [!IMPORTANT]
> - Only `.litertlm` format is supported — **GGUF files cannot be used** (LiteRT runtime limitation)
> - Imported models are copied to app storage (Android scoped storage requirement), so the file will temporarily use double the disk space
>
> If import fails, see [Troubleshooting → Model import fails](TROUBLESHOOTING.md#model-import-fails).

## Model Sources

OlliteRT uses a model source system for managing where models come from — similar to how F-Droid manages app repositories. Each model source is a JSON URL that provides a list of models available for download.

### Built-in Source

The **Official** model source is included by default and points to the [LiteRT community](https://huggingface.co/litert-community) models on HuggingFace. It cannot be removed.

### Custom Model Sources

You can add custom model sources to make additional models available:

1. Go to **Settings → Model Sources**
2. Tap the **+** button
3. Choose how to add the source:
   - **From a model list file** — select a local JSON file from your device
   - **From a URL** — enter the URL of a model list JSON file (e.g. a raw GitHub link)

The JSON file must follow the [Model Allowlist Schema](MODEL_ALLOWLIST_SCHEMA.md).

Custom model sources can be enabled, disabled, or removed at any time. Disabled sources are hidden from the Models screen but their configuration is preserved.

When enabled sources list the same model ID, the Official source takes precedence. Disable it to use a custom entry for that model. In a custom model list, `url` must be a direct URL to the model file, not a mirror's homepage; `sizeInBytes` must match the file's exact size.

### Host Models in Your Own Network

You can put a model list and `.litertlm` files on a computer or NAS in your network. HTTPS is not necessary there:

- Add the list with its address, for example `http://192.168.1.10:8080/models.json`
- Set `url` of each model to the direct address of the file, for example `http://192.168.1.10:8080/model.litertlm`

`http://` works only for addresses in your own network, such as `192.168.x.x`, `10.x.x.x`, or Tailscale addresses. A host name also works when all its addresses are private. If OlliteRT refuses a name, use the IP address. All other addresses need `https://`.

A model with an `http://` link on the internet stays in the list, but it is greyed out. You can still stop and remove a download that already started. If the link of a new version is such a link, you can keep using the version on your phone, but you cannot update it. OlliteRT does not add a list when all its models have such a link.

> [!NOTE]
> The phone must be in the same network to refresh the list or download a model. Use HTTP only in a network you trust, because other devices in it can read or change the data.

### Community Model Sources

OlliteRT can browse Hugging Face directly: open **Models → + → Explore Hugging Face** to search for and add `.litertlm` models.

Community-made sources:

- [john-rocky LiteRT models](https://github.com/john-rocky/awesome-litert/tree/main/ollitert) — LiteRT-LM chat models from [litert-community](https://huggingface.co/litert-community): `https://raw.githubusercontent.com/john-rocky/awesome-litert/main/ollitert/models.json`

> [!WARNING]
> Community model sources are maintained by their authors and are not reviewed or verified by OlliteRT. Check the source and each model's card and license before downloading. Only add sources you trust. You are responsible for the models you choose to download and use.

### Incompatible Models

The Model Sources detail screen shows all models in a source, including those incompatible with your device (shown greyed out with the reason, e.g. "Requires app version X.Y.Z"). The source list shows the count as "N models · M hidden" when some models are filtered out.

### Automatic Refresh

Model sources are automatically refreshed approximately every 24 hours in the background to check for new models and updates. You can also pull-to-refresh on the Models screen to trigger an immediate refresh.

> [!TIP]
> If you want to create your own model source, see the [Model Allowlist Schema](MODEL_ALLOWLIST_SCHEMA.md) for the JSON format.

## Model Updates

OlliteRT can detect when a newer version of a downloaded model is available in a model source:

- A background worker periodically checks each enabled model source for updated model files
- When an update is found, a notification is shown and the model card displays an update indicator
- The `/v1/models` API response includes an `update_available` field per model
- To update, download the new version — it replaces the existing model file

## Model Storage

Models are stored in the app's private storage directory. You can manage them from the Models screen:

- **Download** — one-tap download from HuggingFace (or from custom model sources)
- **Delete** — removes the model file and frees storage
- **Storage indicator** — the bottom bar shows available vs used storage

## SDK Compatibility

The LiteRT SDK version bundled with OlliteRT determines which models can run. Some newer models may require an app update even if they appear in a model source. See [SDK Compatibility](SDK_COMPATIBILITY.md) for the full compatibility table.

