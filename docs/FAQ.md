# Frequently Asked Questions

- [What are the minimum requirements?](#what-are-the-minimum-requirements)
- [Does this replace dedicated AI hardware?](#does-this-replace-a-coral-tpu--jetson--dedicated-ai-hardware)
- [Which model should I pick?](#which-model-should-i-pick)
- [Can I use GGUF models?](#can-i-use-gguf-models)
- [How do I connect my client?](#how-do-i-connect-my-client)
- [Is my data private / does it work offline?](#is-my-data-private--does-it-work-offline)
- [What's the difference between GPU, CPU, and NPU?](#whats-the-difference-between-gpu-cpu-and-npu)
- [Why don't I see an NPU variant for my device?](#why-dont-i-see-an-npu-variant-for-my-device)
- [Can I run multiple models at once?](#can-i-run-multiple-models-at-once)
- [Can multiple clients connect simultaneously?](#can-multiple-clients-connect-simultaneously)
- [Can I access it from outside my home network?](#can-i-access-it-from-outside-my-home-network)
- [How do I secure the API?](#how-do-i-secure-the-api)
- [Will it damage my phone / how much battery does it use?](#will-it-damage-my-phone--how-much-battery-does-it-use)
- [What do the benchmark numbers mean?](#what-do-the-benchmark-numbers-mean)
- [Why does importing a model use double the storage?](#why-does-importing-a-model-use-double-the-storage)
- [What is keep-alive / idle unload?](#what-is-keep-alive--idle-unload)
- [Can I auto-start the server on boot?](#can-i-auto-start-the-server-on-boot)
- [Why does OlliteRT show a persistent notification?](#why-does-ollitert-show-a-persistent-notification)
- [What is thinking / reasoning mode?](#what-is-thinking--reasoning-mode)
- [Can I change inference settings per model?](#can-i-change-inference-settings-per-model)
- [Can I set a custom system prompt?](#can-i-set-a-custom-system-prompt)
- [What is prompt compaction?](#what-is-prompt-compaction)
- [How does tool calling work?](#how-does-tool-calling-work)
- [Can I use OlliteRT with Home Assistant?](#can-i-use-ollitert-with-home-assistant)
- [How do I monitor OlliteRT from Home Assistant?](#how-do-i-monitor-ollitert-from-home-assistant)
- [How do I add or create a custom model source?](#how-do-i-add-or-create-a-custom-model-source)
- [What do the log card footer badges mean?](#what-do-the-log-card-footer-badges-mean)
- [What is speculative decoding / MTP?](#what-is-speculative-decoding--mtp)
- [How do I update a downloaded model?](#how-do-i-update-a-downloaded-model)
- [Why am I not seeing new app updates?](#why-am-i-not-seeing-new-app-updates)

---

### What are the minimum requirements?

OlliteRT requires **Android 10+** (API 29) on an **arm64-v8a** device with at least **6 GB RAM**. Multimodal models need more memory, with 8 GB+ recommended. Android 10 and 11 are experimental. Android 12+ is recommended.

On Android 10 and 11, start with a small text model on CPU. See the [Model Guide](MODELS.md) for per-model RAM requirements.

---

### Does this replace a Coral TPU / Jetson / dedicated AI hardware?

No, and it's not trying to. OlliteRT was built around a simple idea — **the best computer is the one you already have.** Rather than buying dedicated AI hardware, repurpose that old phone in a drawer, a device with a cracked screen, or a cheap second-hand phone.

Real-time tasks like continuous camera feed analysis (e.g. Home Assistant Frigate) are better suited for dedicated AI hardware. OlliteRT is designed for conversational AI, text generation, and on-demand image analysis where a few seconds of latency is acceptable.

---

### Which model should I pick?

See the [Model Guide](MODELS.md) for detailed recommendations.

---

### Can I use GGUF models?

No. OlliteRT uses Google's [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) runtime, which only supports `.litertlm` model files. GGUF (used by llama.cpp/Ollama) is a completely different format. See the [Model Guide](MODELS.md) for supported models and how to import `.litertlm` files.

---

### How do I connect my client?

Point any OpenAI-compatible client at the endpoint shown on the Status screen (e.g. `http://PHONE_IP:8000/v1`). Works with Home Assistant, Open WebUI, OpenClaw, Python, curl, and anything else that supports custom OpenAI base URLs.

See the [Client Setup Guide](CLIENT_SETUP.md) for step-by-step instructions for each client.

---

### Is my data private / does it work offline?

Inference runs on your device. After you download or import a model, you can run it offline. The app uses the network for provider browsing, token checks, downloads, and update checks. See the [Privacy Policy](PRIVACY_POLICY.md#network-connections).

---

### What's the difference between GPU, CPU, and NPU?

**GPU** (default for chat models) uses your phone's graphics processor for model processing — significantly faster. **CPU** uses the main processor and is noticeably slower. Stick with GPU unless you're experiencing issues, in which case try CPU as a fallback. [Embedding models](MODELS.md#embedding-models) and most [speech models](MODELS.md#speech-models) start on the CPU. See [Troubleshooting → Performance](TROUBLESHOOTING.md#performance) for speed tips.

**NPU** (TPU on Pixel devices) is often faster than the GPU and uses less battery, but it needs a model variant that was made for your chip. Its answers can be less accurate. If quality matters more than speed, use the GPU / CPU variant.

---

### Why don't I see an NPU variant for my device?

Only some chips are supported, and not every model has a variant for each of them. See [NPU Support](SDK_COMPATIBILITY.md#npu-support) for the supported chips. If your chip is in the list, search for more models with **+** on the Models screen. To see the files for other chips, tap **Show unsupported variants**.

---

### Can I run multiple models at once?

Yes, one of each type: a chat model, an [embedding model](MODELS.md#embedding-models), a [speech-to-text model, and a text-to-speech model](MODELS.md#speech-models). They all need RAM at the same time, and OlliteRT warns you when the free RAM is probably not enough.

Two chat models at the same time are not possible. If you switch to another chat model, OlliteRT unloads the current one first.

---

### Can multiple clients connect simultaneously?

Yes, but requests are processed one at a time. One more request can wait for the current one to finish. Other requests get HTTP 503 with a `Retry-After` header, so the client can send them again.

---

### Can I access it from outside my home network?

OlliteRT only serves on your local network. For remote access, use a VPN (e.g. [WireGuard](https://www.wireguard.com/), [Tailscale](https://tailscale.com/)).

> [!WARNING]
> **Do not** expose OlliteRT to the internet via port forwarding — there's no HTTPS and the authentication is basic bearer token. See the [Security Guide](SECURITY.md) for details.

---

### How do I secure the API?

Enable bearer token authentication in Settings → Server Configuration. When enabled, OlliteRT generates a random token that clients must include in the `Authorization: Bearer <token>` header. Requests without a valid token are rejected with `401 Unauthorized`.

See the [Security Guide](SECURITY.md) for more details.

---

### Will it damage my phone / how much battery does it use?

Running an LLM puts your GPU under load, comparable to playing a demanding game — roughly 5-10W (depending on phone model) while the model is generating responses, near-zero when idle with keep-alive unload enabled.

For unattended use, you can turn on [Thermal Protection](api/API.md#thermal-protection) in **Settings → General**. Tap **COOLING** or **PAUSED** in the top bar to see when the server can accept new requests.

> [!CAUTION]
> For continuous use: keep the phone plugged in, remove the case for better heat dissipation, and place it on a cool, hard surface. Check the phone periodically for heat or battery swelling — especially older devices. Don't run OlliteRT on a phone that already has battery issues.

If the server stops unexpectedly during heavy use, see [Troubleshooting → Server crashes](TROUBLESHOOTING.md#the-server-crashes--stops-unexpectedly).

---

### What do the benchmark numbers mean?

| Metric | What It Measures | Higher or Lower? |
|:-------|:-----------------|:-----------------|
| **Prefill Speed** (tokens/sec) | How fast the model processes your input prompt | Higher is better |
| **Decode Speed** (tokens/sec) | How fast the model generates output text | Higher is better |
| **Time to First Token (TTFB)** | Delay before the first word appears — includes prompt processing | Lower is better |
| **Init Time** | How long the model takes to load into memory | Lower is better |

**Decode speed** is the most noticeable metric in daily use — it determines how fast text appears on screen.

**Prefill speed** matters more for long prompts (e.g. Home Assistant system prompts with many tool definitions). Higher prefill speed means lower TTFB.

---

### Why does importing a model use double the storage?

Android's scoped storage prevents LiteRT from reading files directly from outside app storage, so OlliteRT copies local imports to its private directory. Models downloaded from Hugging Face or ModelScope go directly to app storage.

> [!TIP]
> The original imported file can be safely deleted after import to reclaim storage.

OlliteRT also reserves 3 GB of free space as a system buffer — downloads are blocked if there isn't enough room for the model plus this reserve. This prevents the device from running out of space for OS operations. A "Download Anyway" option is available if you want to bypass the check.

If import fails, see [Troubleshooting → Model import fails](TROUBLESHOOTING.md#model-import-fails).

---

### What is keep-alive / idle unload?

When enabled in Settings, OlliteRT automatically unloads the model from memory after a configurable idle timeout (e.g. 5 minutes with no requests). This frees RAM for other apps. The next incoming request automatically reloads the model — this adds a one-time delay (cold start) but keeps the phone usable between requests.

If the model unloads unexpectedly, see [Troubleshooting → The model keeps unloading](TROUBLESHOOTING.md#the-model-keeps-unloading).

---

### Can I auto-start the server on boot?

Yes. In Settings → Auto-Launch & Behavior:

1. Select a **Default Model** — the model to load automatically upon app startup
2. Optional: select secondary models — an [embedding](MODELS.md#embedding-models), [speech-to-text, or text-to-speech](MODELS.md#speech-models) model that loads after the default model
3. Enable **Start on Boot** — the server starts when the device boots. Useful when phone restarts or loses power.

> [!IMPORTANT]
> Disable battery optimization for OlliteRT (Android Settings → Apps → OlliteRT → Battery → Unrestricted). Without this, Android may kill the server in the background or prevent it from starting on boot. See [Troubleshooting](TROUBLESHOOTING.md#auto-start-on-boot-doesnt-work) for device-specific instructions.

> [!TIP]
> **Dedicated server setup:** If the phone lives in a drawer or on a shelf as a headless server, it is recommended to remove the lock screen (Android Settings → Security → Screen Lock → None). With a lock screen enabled, the server cannot start after a reboot until someone physically unlocks the device. See [Troubleshooting](TROUBLESHOOTING.md#auto-start-on-boot-is-delayed-or-requires-unlock) for details.

---

### Why does OlliteRT show a persistent notification?

OlliteRT uses a foreground service notification to keep the HTTP server running in the background. It shows when [Thermal Protection](api/API.md#thermal-protection) pauses generation and why. You can still use **Stop Server** and **Copy URL** while generation is paused.

---

### What is thinking / reasoning mode?

Supported models (Gemma 4 E2B/E4B) can show their step-by-step reasoning process before giving a final answer. Enable it per model in the inference settings (tap the gear icon on a model card). When enabled, responses include a `<think>...</think>` block with the model's reasoning, followed by the actual answer.

If thinking mode isn't producing reasoning output, see [Troubleshooting → Thinking Mode](TROUBLESHOOTING.md#thinking-mode).

---

### Can I change inference settings per model?

Yes. Tap the gear icon on any model card to open inference settings. You can configure temperature, top-K, top-P, and max tokens individually for each model. Settings are saved per model and persist across server restarts.

> [!TIP]
> Some API clients send their own sampler values (e.g. temperature capped at 1.0) that may override your per-model settings. Enable **Ignore Client Sampler Parameters** in Settings → Model Behaviour to discard client-sent values and always use your own inference settings instead.

> [!TIP]
> For imported models, you can configure capabilities (vision, audio, thinking, tools) and inference parameters during the import dialog, or edit them afterwards in the model's inference settings (tap the gear icon on the model card). Enabling a capability only tells OlliteRT to advertise and use it — the model itself must actually support it, otherwise requests using that capability will fail or produce garbage output.

---

### Can I set a custom system prompt?

Yes. Enable **Custom System Prompt** in Settings → Model Behaviour, then set a per-model system prompt in the inference settings (tap the gear icon on a model card → expand "Custom System Prompt"). It applies to requests using that model, including requests from other clients and to `/generate` and `/v1/completions`. Audio transcription does not use it.

If a client sends its own system prompt to `/v1/chat/completions`, the model gets both. Make sure that they do not contradict each other, because the model can follow either one. On `/v1/messages`, the system prompt of the client replaces yours for that request.

For the technical details, see [Architecture](ARCHITECTURE.md#tool-calling).

---

### What is prompt compaction?

When a conversation exceeds the model's context window, OlliteRT can automatically reduce the prompt to fit. Two strategies are available in Settings → Context Management, both **disabled by default**:

- **Truncate History** — drop older messages, keeping system prompts and the most recent messages
- **Trim Prompt** — last resort, hard-cuts the prompt to fit the context window. If tools (with Tool Schema Injection) or system prompts leave no room for the message, the message is sent complete and the request can fail with a context error

When enabled, compaction happens transparently — the client doesn't need to handle it.

See also [Troubleshooting → Context window exceeded](TROUBLESHOOTING.md#long-conversations-fail--context-window-exceeded).

---

### How does tool calling work?

OlliteRT supports two tool calling modes:

- **Tool Schema Injection (default)** — Tool schemas are injected directly into the model's context via the LiteRT SDK, and the model returns structured tool call objects. This produces more reliable results with compatible models (Gemma 4).
- **Prompt-based (fallback)** — Tool definitions are embedded in the conversation text, and the model's output is parsed for tool call patterns using regex/bracket matching.

You can switch between modes in **Settings → Model Behaviour → Tool Schema Injection**. If schema injection doesn't work with your model, disable the toggle to fall back to prompt-based injection.

> [!NOTE]
> Tool calling works best with **Gemma 4** models. Smaller models may not follow tool calling instructions reliably regardless of the mode used.

See [Troubleshooting → Tool Calling](TROUBLESHOOTING.md#tool-calling-experimental) if tool calls aren't working as expected.

---

### Can I use OlliteRT with Home Assistant?

Yes. You need a custom integration — either [Extended OpenAI Conversation](https://github.com/jekalmin/extended_openai_conversation) or [Local OpenAI LLM](https://github.com/skye-harris/hass_local_openai_llm) — installed via HACS. 

See the [Client Setup Guide](CLIENT_SETUP.md#home-assistant) for the full setup walkthrough.

---

### How do I monitor OlliteRT from Home Assistant?

Use the built-in REST API to monitor and control the server. See [HOME_ASSISTANT.md](integrations/HOME_ASSISTANT.md) for the full guide.

---

### How do I add or create a custom model source?

**To add an existing model source:** Go to **Settings → Model Sources**, tap **+**, and choose to add from a local JSON file or enter a URL (e.g. a raw GitHub link). The source is refreshed automatically (~24 hours) to check for new models. You can enable, disable, or remove it at any time.

**To create your own model source:** Host a JSON file following the [Model Allowlist Schema](MODEL_ALLOWLIST_SCHEMA.md) — for example, in a GitHub repository. The JSON defines model names, download URLs, capabilities, and metadata. Once hosted, add the raw URL as a model source in OlliteRT.

See the [Model Guide → Model Sources](MODELS.md#model-sources) for more details. You can also import a local JSON file or URL directly from the **+** button on the Models screen — URL imports are saved as enabled tracked model sources that auto-refresh, and file imports are saved as local sources manageable under **Settings → Model Sources** (see [Importing Your Own Models](MODELS.md#importing-your-own-models)).

---

### What do the log card footer badges mean?

Each log card on the Logs screen has a footer row showing request metadata at a glance:

| Badge | Meaning |
|:------|:--------|
| **200 OK** / **400 Bad Request** / etc. | HTTP status code and reason. Color-coded: green for success, red for errors. Context overflow shows as "Context Exceeded" instead of "400 Bad Request". |
| **123ms** | Total request latency from receipt to response. |
| **SSE** | The response was streamed via Server-Sent Events (streaming mode). |
| **Thinking** | The model used reasoning/thinking mode for this request. |
| **Cancelled** | The client disconnected before the response completed. |
| **~258 / 1024 ctx** | Estimated input tokens vs. model context window. Color-coded: white ≤50%, yellow 50–80%, red >80%. The `~` prefix means the count is estimated; exact counts (when available) omit it. |
| **model-name · 14:32:07** | The model that handled the request and the timestamp, always shown at the end. |

When prompt compaction was applied, strategy badges (**Compacted**, **Truncated**, **Trimmed**) appear above the response section rather than in the footer.

> [!TIP]
> The footer row is **horizontally scrollable** — swipe left to reveal badges that don't fit on screen, especially on smaller devices or with larger font sizes.

---

### What is speculative decoding / MTP?

Multi-Token Prediction (MTP) is a speculative decoding technique where the model predicts multiple tokens at once instead of one at a time. This can **significantly speed up decoding** without any loss in output quality — the model produces the same text, just faster.

**How it works:** The model file includes an MTP "draft head" that speculates several tokens ahead in parallel. If the speculations are correct (they usually are), multiple tokens are accepted in a single step. Incorrect speculations are discarded and the model falls back to normal single-token generation.

**Requirements:**
- A model file that includes the MTP draft head (indicated by the "MTP" capability)
- Enabled in the model's inference settings (gear icon on the model card → Speculative Decoding toggle)

**Currently supported:** Gemma 4 E2B and Gemma 4 E4B (requires the latest model file version — if your model was downloaded before MTP support was added, update the model to get the new file with the draft head included).

> [!TIP]
> If the toggle shows "Requires model update to take effect", download the latest version of the model to get MTP support. The toggle will become active after the update.

For a deeper technical explanation, see Google Research's [Looking Back at Speculative Decoding](https://research.google/blog/looking-back-at-speculative-decoding/) blog post.

---

### How do I update a downloaded model?

OlliteRT checks your model sources periodically (~24 hours) for updated model files. When an update is available:

- A notification appears on your device
- The model card on the Models screen shows an update indicator
- The `/v1/models` API response includes `"update_available": true` for that model

To update, tap the model card and download the new version — it replaces the existing file. You can also pull-to-refresh on the Models screen to check for updates immediately.

---

### Why am I not seeing new app updates?

OlliteRT has three release channels: **stable**, **beta**, and **dev**. Each build checks for updates within its own channel scope by default:

| Install channel | Default update scope | Notify About Other Channels default |
|:----------------|:---------------------|:------------------------------------|
| **stable** | Stable releases only | Off (opt-in toggle) |
| **beta** | Beta and stable releases | On (can be toggled off) |
| **dev** | Dev, beta, and stable releases | Always on (dev already sees all releases) |

Under **Settings → App Updates**, **Notify About Other Channels** lets you receive notifications when releases become available on other channels (stable, beta, or dev):

- On **stable**, this toggle is **off by default** — turn it on if you want to be notified about beta or dev pre-releases.
- On **beta**, this toggle is **on by default** — turn it off if you only want beta and stable notifications.
- On **dev**, builds already receive notifications for all release channels, so the toggle stays on.

**To switch channels**, install the desired flavor from GitHub Releases. All three flavors can be installed side-by-side (they have different package IDs), so you can try a beta build without losing your stable install. Your current channel is shown under **Settings → App Updates → Check for Updates**.
