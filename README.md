<div align="center">
  <img src="assets/Icons/OlliteRT_Logo_Icon_Stable.png" alt="OlliteRT Icon" width="120" />

  <h1>OlliteRT</h1>

  [**Quick Start**](#quick-start) | [**Screenshots**](#screenshots) | 
  [**Features**](#features) | [**Models**](#available-models) | [**Integrations**](#integrations) | [**API**](#api-endpoints) | [**FAQ**](#faq--troubleshooting) | 
  [**Report a bug**](https://github.com/NightMean/ollitert/issues/new?template=01_bug_report.yml) 

  <p><strong>Turn your Android phone into an OpenAI-compatible API LLM server — fully local, private, and open source</strong></p>

  <div>
    <a href="https://github.com/NightMean/ollitert/releases/latest"><img src="https://img.shields.io/github/v/release/NightMean/ollitert?include_prereleases&style=flat" alt="GitHub Release" /></a>
    <a href="https://github.com/NightMean/ollitert/releases"><img src="https://img.shields.io/github/downloads/NightMean/ollitert/total?style=flat" alt="Downloads" /></a>
    <a href="https://www.buymeacoffee.com/nightmean"><img src="https://img.shields.io/badge/Buy_Me_a_Coffee-FFDD00?logo=buymeacoffee&logoColor=black" alt="Buy Me a Coffee" /></a>
    <br />
    <img src="https://img.shields.io/badge/OpenAI_Compatible-412991?logo=openai&logoColor=white" alt="OpenAI Compatible" />
    <img src="https://img.shields.io/badge/Anthropic_Compatible-D97757?logo=anthropic&logoColor=white" alt="Anthropic Compatible" />
    <br />  
    <img src="https://img.shields.io/badge/Android_10%2B-34A853?logo=android&logoColor=white" alt="Android 10+" />
    <img src="https://img.shields.io/badge/Android_10_and_11-experimental-yellow?logo=android&logoColor=white" alt="Android 10 and 11 experimental" />
    <a href="LICENSE"><img src="https://img.shields.io/github/license/NightMean/ollitert?style=flat" alt="License" /></a>
  </div>

</div>
<h1></h1>


## What is OlliteRT?

**Think of it as [Ollama](https://ollama.com) for Android.** Pick a model, tap Start, and your phone becomes an LLM server — runs LLMs on the GPU, CPU, or NPU of your phone via Google's [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) runtime and serves them as a standard [OpenAI-compatible HTTP API](https://platform.openai.com/docs/api-reference) on your local network.

**No cloud. No API keys. No subscriptions. Just your phone.**

## Features
- **Hugging Face & ModelScope** — Search both sites in the app, see which files match your device, and download them directly. You can also import local `.litertlm` files or add your own model lists
- **NPU Acceleration** — Run models on the NPU of supported Google Tensor, Snapdragon, and MediaTek Dimensity chips, often faster and with less battery use
- **Multimodal & Reasoning** — Vision, audio, thinking, streaming support, and tool calling (experimental) for capable models
- **[Embeddings](docs/MODELS.md#embedding-models)** — Run an embedding model alone or next to the chat model, for document search and RAG in your apps
- **[Speech](docs/MODELS.md#speech-models)** — Speech-to-text (STT) and text-to-speech (TTS) models for voice assistants, alone or next to the chat model
- **Benchmark Built-in** — Test and compare models on your device to find the best fit for your hardware
- **Activity Logs** — Detailed request/response logs with search, filtering, and JSON highlighting
- **Always On, Low Power** — Configurable auto-start on boot, sips ~5-10W vs 300W+ for a GPU server — perfect for that old phone in your drawer*
- **Highly Configurable** — Per-model inference settings, GPU/CPU/NPU accelerator, idle model unload, listener scope, client IP access rules, bearer token auth, and more
- **[Thermal Protection](docs/api/API.md#thermal-protection)** — Optionally pause inference when the battery reaches your limit or Android reports severe heat. New requests are accepted automatically after cooling.
- **Model & Server Monitoring** — Live stats dashboard, optional movable floating monitor for live background metrics, [Prometheus metrics](docs/integrations/PROMETHEUS.md) for Grafana, and [Home Assistant REST API](docs/integrations/HOME_ASSISTANT.md) for remote server control
- **Broad Compatibility** — Home Assistant, Open WebUI, OpenClaw, Python, curl — if it talks to OpenAI, it works

> [!NOTE]
> Home Assistant currently requires a custom integration such as [Extended OpenAI Conversation](https://github.com/jekalmin/extended_openai_conversation) or [Local OpenAI LLM](https://github.com/skye-harris/hass_local_openai_llm) and [OpenAI STT](https://github.com/NightMean/OpenAI_STT_HASS) for voice commands — see the [Home Assistant client setup](docs/CLIENT_SETUP.md#home-assistant)

<sub>* I am not responsible for any swollen batteries, crispy phones, or spontaneous pocket warmers. Please don't run your LLM on your phone while it's under your pillow. You've been warned.</sub>


## Screenshots

<p align="center">
  <img src="assets/Screenshots/OlliteRT_Screen_Models.png" width="23%" alt="Models" />
  <img src="assets/Screenshots/OlliteRT_Screen_Models_Inference.png" width="23%" alt="Inference" />  
  <img src="assets/Screenshots/OlliteRT_Screen_Status.png" width="23%" alt="Status" />
  <img src="assets/Screenshots/OlliteRT_Screen_Logs.png" width="23%" alt="Logs" />
</p>

## Quick Start

1. **Download & install** the APK
   <br><a href="https://github.com/NightMean/ollitert/releases/latest"><img src="assets/Github/Download_Get_it_on_Github.png" alt="Get it on GitHub" height="45" /></a>
2. **Download a model** — **Gemma 4 E2B** is recommended for most devices (2.4 GB, runs on 8 GB RAM)
3. **Start the server** — Tap the Start Server button on the downloaded model card
4. **Configure your client** — Use the endpoint shown on the Status screen (e.g. `http://PHONE_IP:8000/v1`) with any OpenAI-compatible client — Open WebUI, OpenClaw, Home Assistant, Python, etc. See **[Client Setup](docs/CLIENT_SETUP.md)** for detailed guides.

> [!IMPORTANT]
> Requires Android 10+ (**Android 10 and 11 are experimental**). Android 12+ is recommended. Use an **arm64-v8a** device with at least 6 GB RAM. For multimodal models, 8 GB+ is recommended (see [model table](#available-models)).

## Available Models

| Model | Size | Min RAM | Context | Capabilities |
|:------|-----:|--------:|--------:|:-------------|
| **Gemma 4 E2B** ⭐ | 2.4 GB | 8 GB | 32K | Text · Vision · Audio · Thinking · Tools · MTP |
| **Gemma 4 E4B** ⭐ | 3.4 GB | 12 GB | 32K | Text · Vision · Audio · Thinking · Tools · MTP |
| **Gemma 3n E2B** | 3.4 GB | 8 GB | 4K | Text · Vision · Audio |
| **Gemma 3n E4B** | 4.6 GB | 12 GB | 4K | Text · Vision · Audio |
| **Gemma 3 1B** | 0.5 GB | 6 GB | 1K | Text |
| **Qwen 2.5 1.5B** | 1.5 GB | 6 GB | 4K | Text |
| **DeepSeek-R1 1.5B** | 1.7 GB | 6 GB | 4K | Text |
| **EmbeddingGemma 2** | 0.5 GB | 6 GB | 2K | Embedding |
| **Parakeet TDT 0.6B v3** | 0.6 GB | 4 GB | — | Speech-to-text |
| **Kokoro 82M** | 0.3 GB | 4 GB | — | Text-to-speech |
| **PocketTTS 100M** | 0.8 GB | 4 GB | — | Text-to-speech |
| **Phonon 31M** | 0.1 GB | 4 GB | — | Text-to-speech |

⭐ Recommended — E2B for most devices, E4B for high-end

> [!NOTE]
> Tool calling is experimental and may not always be reliable due to model limitations.

See the **[Model Guide](docs/MODELS.md)** for recommendations, capability details, and import instructions.

### NPU Support

Gemma 4 E2B, Gemma 4 E4B, and Gemma 3 1B also have variants for the NPU of some Google Tensor and Snapdragon chips. They are often faster and use less battery than the GPU / CPU variant, but their context size can be lower and their answers less accurate. OlliteRT detects your chip and shows the matching variant.

See **[NPU Support](docs/SDK_COMPATIBILITY.md#npu-support)** for the supported chips.

### More Models from Hugging Face and ModelScope

Tap **+** on the Models screen to search [Hugging Face](https://huggingface.co/litert-community) and [ModelScope](https://modelscope.ai) for other `.litertlm` models, including NPU variants for MediaTek Dimensity chips.

## Integrations

- **[Prometheus metrics](docs/integrations/PROMETHEUS.md)** — `/metrics` endpoint with up to 47 metrics (19 counters and 28 gauges) for Grafana, Datadog, etc.
- **[Home Assistant REST API](docs/integrations/HOME_ASSISTANT.md)** — monitor server status, control model, update settings remotely

## Community Projects

Projects by other developers that work with OlliteRT. They are not maintained or reviewed by OlliteRT.

- **[ModelRouter](https://github.com/Vyeche/ModelRouter)** — reduces token costs by letting coding agents hand side jobs, such as drafts and summaries, to your local models

## API Endpoints

<details>
<summary><strong>Available endpoints — click to expand</strong></summary>

| Method | Endpoint | Description |
|:-------|:---------|:------------|
| `POST` | `/v1/chat/completions` | OpenAI Chat Completions API (streaming + non-streaming) |
| `POST` | `/v1/completions` | OpenAI Completions API |
| `POST` | `/v1/responses` | OpenAI Responses API |
| `POST` | `/generate` | Simple text generation (`{"prompt": "..."}`) |
| `POST` | `/v1/messages` | Anthropic Messages API (streaming + non-streaming) |
| `POST` | `/v1/messages/count_tokens` | Anthropic input-token estimator |
| `POST` | `/v1/audio/transcriptions` | Speech to text |
| `POST` | `/v1/audio/speech` | Text to speech |
| `GET`  | `/v1/audio/voices` | Voices of the text-to-speech model |
| `POST` | `/v1/embeddings` | OpenAI Embeddings API |
| `GET`  | `/v1/models` | List available models |
| `GET`  | `/v1/models/{id}` | Get detail for a specific model |
| `GET`  | `/debug/models` | Model list alias for debugging |
| `GET`  | `/`, `/v1`, or `/api/version` | Server info (version, status, endpoints) |
| `GET`  | `/health` or `/v1/health` | Health check (with optional `?metrics=true`) |
| `GET`  | `/metrics` | Prometheus metrics |
| `GET`  | `/ping` | Simple liveness check |
| `HEAD` | `/`, `/v1`, `/ping`, `/health`, `/v1/health` | Liveness probes (headers only) |
| `POST` | `/v1/server/stop` | Stop the server |
| `POST` | `/v1/server/reload` | Reload the current model |
| `POST` | `/v1/server/thinking` | Toggle thinking mode |
| `GET`  | `/v1/server/config` | Read model and server configuration |
| `POST` | `/v1/server/config` | Update model and server configuration |

</details>

Full API docs and examples: **[docs/api/API.md](docs/api/API.md)**

## Limitations

<details>
<summary><strong>Known limitations — click to expand</strong></summary>

- **arm64-v8a only** — OlliteRT supports inference on ARM64 devices only. Other architectures (`armeabi-v7a`, `x86`, `x86_64`) are not supported. The LiteRT runtime includes x86_64 libraries, but native inference fails on Android emulators. Emulators can still be used for Android integration tests.
- **NPU support depends on your chip** — it works only on some Google Tensor, Snapdragon, and MediaTek Dimensity chips, and the model needs a variant for your chip. **Temperature**, **Top-K**, **Top-P**, and `seed` have no effect on the NPU (LiteRT limitation). See [NPU Support](docs/SDK_COMPATIBILITY.md#npu-support).
- **One chat model, one request at a time** — one [embedding model](docs/MODELS.md#embedding-models), one speech-to-text model, and one text-to-speech model can run next to the chat model, but no second chat model. Chat requests run one after another (LiteRT SDK limitation). One request can wait, and more get HTTP 503. On-demand model loading via client requests is planned for a future release.
- **Tool calling is model-dependent** — Native tool calling requires models trained for function calling (such as Gemma 4). For models that don't support native tool calling, you can disable **Tool Schema Injection** in settings to use prompt-based fallback parsing instead.
- **Token counts are estimated** — the LiteRT runtime doesn't expose a tokenizer API, so counts are approximated using character length ÷ 4. Reasonably accurate for English text, less so for code or multilingual content.
- **Imported models are copied to app storage** — when importing a model from your device, the file is copied rather than moved. You can delete the original after import to reclaim space.
- **No GGUF support** — only `.litertlm` models are supported (LiteRT runtime limitation). Models are available on Hugging Face and ModelScope. Advanced users can convert HuggingFace models to `.litertlm` using Google's [`litert-torch`](https://github.com/google-ai-edge/litert-torch) tooling (Linux, 32GB+ RAM required).
- **LiteRT runtime constraints** — OlliteRT is built on Google's [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) runtime, optimized for mobile. Features like logprobs and LoRA adapters are not available.

</details>

## FAQ & Troubleshooting

- **[FAQ](docs/FAQ.md)** — Model support, privacy, battery, architecture, tool calling
- **[Troubleshooting](docs/TROUBLESHOOTING.md)** — Connection issues, performance, crashes, auto-start, storage

## Privacy & Security

- **[Privacy Policy](docs/PRIVACY_POLICY.md)** — no data is collected, no telemetry, no analytics
- **[Security Guide](docs/SECURITY.md)** — bearer token auth, network exposure, HTTPS, securing your server

## Contributing

- Found a bug? [Report it here](https://github.com/NightMean/ollitert/issues/new?template=01_bug_report.yml)
- Want to request a feature? [Open an issue](https://github.com/NightMean/ollitert/issues/new)

## Building from Source

- **[Building](docs/BUILDING.md)** — build instructions, signing setup, lint, and tests
- **[Architecture](docs/ARCHITECTURE.md)** — package structure, request flow, and dependency list

Product flavors — all installable side-by-side:

| Flavor | Icon | Purpose |
|:-------|:----:|:--------|
| `stable` | <img src="assets/Icons/OlliteRT_Logo_Icon_Stable.png" width="28" /> | Stable release |
| `beta` | <img src="assets/Icons/OlliteRT_Logo_Icon_Beta.png" width="28" /> | Beta testing |
| `dev` | <img src="assets/Icons/OlliteRT_Logo_Icon_Dev.png" width="28" /> | Local development |

## Support this project

What happens on your phone stays on your phone. If that matters to you, consider supporting OlliteRT.

<p align="center"><sub><sub>
  <a href="https://github.com/sponsors/NightMean"><img src="https://raw.githubusercontent.com/NightMean/NightMean/main/assets/sponsors/sponsor-github.png" width="184" height="37" alt="Sponsor NightMean on GitHub"></a>
  <a href="https://www.buymeacoffee.com/nightmean"><img src="https://raw.githubusercontent.com/NightMean/NightMean/main/assets/sponsors/sponsor-buy-me-a-coffee.png" width="132" height="37" alt="Buy me a coffee"></a>
  <a href="https://ko-fi.com/nightmean"><img src="https://raw.githubusercontent.com/NightMean/NightMean/main/assets/sponsors/sponsor-ko-fi.png" width="184" height="37" alt="Support me on Ko-fi"></a>
</sub></sub></p>

## Credits

- **[Google AI Edge Gallery](https://github.com/google-ai-edge/gallery)** — Original project this was built upon
- **[LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM)** — Google's on-device AI runtime
- **[Ktor](https://ktor.io/)** — Coroutine-based HTTP server framework

## License

Licensed under the [Apache License 2.0](LICENSE).
