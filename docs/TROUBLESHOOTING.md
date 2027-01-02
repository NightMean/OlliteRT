# Troubleshooting

- [Connection Issues](#connection-issues)
- [Performance](#performance)
- [Models](#models)
- [Multimodal](#multimodal)
- [Thinking Mode](#thinking-mode)
- [Server](#server)
- [Model Sources & Updates](#model-sources--updates)
- [Tool Calling](#tool-calling-experimental)
- [Voice Transcription](#voice-transcription)
- [Voice Output](#voice-output)

## Connection Issues

### My client can't connect to OlliteRT

See the [Client Setup Guide](CLIENT_SETUP.md) for step-by-step connection instructions for each client.

1. **Check the IP address** — The Status screen shows the server's IP and port. Make sure your client is using exactly that URL (e.g. `http://192.168.1.100:8000/v1`)
2. **Same network** — Your client and phone must be on the same Wi-Fi network
3. **Server status** — **RUNNING** and **PROCESSING** mean the server is online. **COOLING** and **PAUSED** mean it is online but [thermal protection](#503-thermal-protection-paused-inference) is blocking generation.
4. **Listener scope** — In Settings → Server Configuration, **This device only (loopback)** intentionally rejects connections from other devices. Select **Local network** or a reachable custom address
5. **Client IP access** — Verify the Status screen does not show an allow/block policy that excludes the client
6. **Port not blocked** — Some routers block inter-device communication (AP isolation). Check your router settings
7. **Bearer token** — If authentication is enabled, make sure your client includes the `Authorization: Bearer your-token` header
8. **Firewall** — Your router's firewall may block inter-device communication on the local network

### "Connection refused" error

The server isn't running, is on a different port, or could not bind the selected custom address. Check the Status screen and Logs, then verify **Listen on** and the port in Settings. A custom address must be a numeric IPv4/IPv6 address currently assigned to the phone.

### "401 Unauthorized" error

Bearer token authentication is enabled but your client isn't sending the correct token. Add the `Authorization: Bearer your-token` header to your requests. See the [Security Guide](SECURITY.md) for details on authentication.

### "403 Forbidden" error

The active Client IP access policy rejected the client's direct network address. Check the policy and rule count on the Status screen, then edit the exact IP/CIDR rules under Settings → Server Configuration. If OlliteRT is behind a reverse proxy, rules see the proxy's socket address rather than forwarded-IP headers.

### "503 Model is reloading after idle timeout, please retry"

The model was unloaded by [keep-alive](FAQ.md#what-is-keep-alive--idle-unload) and is currently reloading because another request triggered the reload. Retry after a few seconds — the model will be ready once the reload completes.

### "503 Thermal protection paused inference"

The foreground notification shows **OlliteRT Server Cooling** when the phone is hot or **OlliteRT Server Paused** when a required reading is missing. Expand it to check the reason and the battery temperature needed for recovery, if applicable.

Tap **COOLING** or **PAUSED** in the top bar to see what the server is waiting for. **COOLING** means the battery reached its limit or Android reports severe heat. **PAUSED** means the server needs a usable reading. The server stays online and accepts new requests automatically once the conditions clear. Send interrupted requests again. See [Thermal protection](api/API.md#thermal-protection) for the limits and the `thermal.reason` field in `/health`.

Tap **Settings** in the pop-up to see the current readings in **General → Thermal Protection**. Clear the search to see all settings. The temperature is for the battery. Android reports throttling separately. Some phones always report a normal thermal status. If the battery temperature looks wrong, compare it before and after generation. Settings warns when Android repeatedly reports the same temperature for at least 30 minutes of monitoring. A steady reading can be genuine, so this warning alone does not stop generation.

### "503 No model is currently loaded"

The server is running but no model is available. This can happen in rare edge cases (e.g. model failed to load). Check the Logs screen for details and try reloading the model from the Models screen.

### "400 No model loaded"

A server control endpoint (`/v1/server/reload`, `/v1/server/thinking`, `/v1/server/config`) was called but no model is loaded. Load a model first.

### "400 No embedding model is running"

A client called `/v1/embeddings`, but only a chat model runs. Start an [embedding model](MODELS.md#embedding-models), or load it as the secondary model on the Models screen.

### "400 No speech-to-text model is running" or "400 No text-to-speech model is running"

A client sent a recording or a text to speak, but no model for it runs. Start a [speech model](MODELS.md#speech-models), or load it as a secondary model on the Models screen. A chat model with audio capability can also transcribe, but no chat model can speak.

### "503 The ... model ... is not loaded"

An embedding or speech model could not load next to the main model. The Status screen shows the reason and can load it again. If a speech-to-text model fails to load, a running chat model with audio capability can still transcribe recordings in its supported formats. After a failed auto-start, the first request after five minutes tries to load the failed model again. If there is not enough free RAM, use a smaller chat model. For an embedding model, you can also select **CPU** and a lower **Max Tokens** value in its settings.

### "400 Bad Request" for a long conversation or an image

- **Context window exceeded** — the conversation is too long for the model. Prompt compaction can be enabled in Settings → Context Management to handle this automatically, but it may reduce response quality by dropping older context. See the [FAQ](FAQ.md#what-is-prompt-compaction) for details
- **Image or audio not readable** — the data is damaged, or the client sent a link. OlliteRT does not download images. Send them as base64 data URIs

### "500 Internal Error"

An unexpected error occurred while generating a response. Common causes:
- **Model crash** — the LiteRT runtime encountered an error. Try reloading the model
- Check the Logs screen for the full error message. If the issue persists, [open a bug report](https://github.com/NightMean/OlliteRT/issues/new?template=01_bug_report.yml) — the template includes instructions for exporting logs

## Performance

### Why is it so slow?

Phone GPUs are powerful for their size but much slower than desktop GPUs or cloud AI services. Performance varies significantly between devices — a recent flagship (2023+) with a high-end GPU will generate responses noticeably faster than an older or budget phone.

Tips to improve speed:
- For a chat model, use the GPU accelerator (default) instead of CPU
- Use a smaller model if speed matters more than quality
- Close other apps to free RAM
- Keep the phone cool — thermal throttling reduces performance

### Why is the first response slow?

The first response after starting the server or after a keep-alive unload includes model loading time (5-30 seconds depending on model size and device speed). Subsequent responses are much faster because the model stays in memory.

Larger inputs also slow down responses — the more text sent in a request (whether a long message or accumulated conversation history), the longer the model takes to process it before generating a reply.

## Models

### "Storage Full" but I have space

OlliteRT reserves 3 GB of free space for Android system operations. If you have 5 GB free and try to download a 3 GB model, the check will warn you because only 2 GB would remain after download (below the 3 GB reserve). You can tap "Download Anyway" to bypass this at your own risk.

### The model keeps unloading

The [keep-alive](FAQ.md#what-is-keep-alive--idle-unload) feature automatically unloads the model after a configurable idle period to free RAM. Adjust or disable this in Settings → Auto-Launch & Behavior under "Keep Alive Timeout."

### Model download fails

- **Gated models** may require accepting terms or getting approval on the model's repository page. Add a token in **Settings → Provider Tokens** for Hugging Face or the ModelScope site that owns the repository.
- **Network errors** — after a lost connection, the app connects again for up to 15 minutes and continues from where the download stopped. If the download still fails, start it again: it also continues, unless you canceled it. A download that started on Wi-Fi does not switch to mobile data by itself.
- **No internet** — the app needs an internet connection to download models. After downloading, the app works fully offline.
- **Model size mismatch** — compare the expected byte count with the exact file and revision at the provider before retrying. For a custom list, set `sizeInBytes` to that file's byte count and check that any explicit `url` points to the same revision. Increase `contentVersion` when you publish a corrected list, then refresh the URL source. For a local list, import the edited list and disable the old source. If you have a verified copy, you can import the `.litertlm` file from storage.

### Model import fails

See [Importing Your Own Models](MODELS.md#importing-your-own-models) for the full import guide.

- **Wrong file format** — only `.litertlm` files are supported. GGUF, ONNX, and other formats cannot be used (LiteRT runtime limitation)
- **Not enough storage** — imported models are copied to app storage, so you need at least double the model's file size in free space. The original file can be safely deleted after import
- **Corrupted file** — if the model fails to load after import, the file may be corrupted or incomplete. Try re-downloading it from the source or re-importing it if it was manually imported.

### NPU model doesn't start or gives wrong answers

- **"The NPU libraries could not be downloaded"** — on Snapdragon devices, the first start of an NPU model needs an internet connection. Check the connection and start the model again
- **"Start this model from the Models screen to accept Qualcomm's license"** — the server cannot ask you for the license when it starts a model by itself. Open the Models screen and start the model there once
- **The model does not load** — OlliteRT does not switch to the GPU or CPU by itself. Use the GPU / CPU variant instead
- **The answers are wrong or repeat themselves** — NPU variants can be less accurate. Use the GPU / CPU variant of the same model
- **Temperature, Top-K, or Top-P cannot be changed** — LiteRT does not support them on the NPU yet. See the [proposed fix in LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM/pull/4563)

### Gemma 4 copies numbers wrongly from a long prompt

The Gemma 4 E2B and E4B files from before December 2026 lose or change digits on the GPU when the prompt is longer than about 2,000 tokens. The rest of the answer looks normal.

- Update to OlliteRT 0.9.8 or newer, then tap **Update** on the model in the **Models** tab
- If you imported the file yourself, download it again from [Hugging Face](https://huggingface.co/litert-community) and import the new file
- Until then, set the **Accelerator** of the model to **CPU**, or keep prompts short

### Long conversations fail / context window exceeded

When a conversation exceeds the model's context window, the request may fail with an error. By default, OlliteRT does not automatically handle this. Enable prompt compaction in Settings → Context Management to automatically truncate older messages when the context is full. See the [FAQ](FAQ.md#what-is-prompt-compaction) for details on the two available strategies.

## Multimodal

### Images not working

- **Check model capabilities** — only models with Vision capability support image input. See the [Model Guide](MODELS.md#supported-models) for which models support what
- **Imported models** — capabilities are not auto-detected for imported models. Tap the edit icon on the model card to enable vision. The model itself must actually support the capability
- **Correct API format** — images must be sent as base64-encoded `data:image/...;base64,...` URIs in the API request content array. Clients like Open WebUI handle this automatically, but if you're using a custom client, make sure it sends images in the correct format

### Audio not working

These points are about chat models with audio capability. For speech-to-text models, see [Voice Transcription](#voice-transcription).

- **Check model capabilities** — only models with Audio capability support audio input (Gemma 4, Gemma 3n). See the [Model Guide](MODELS.md#supported-models) for which models support what
- **Imported models** — capabilities are not auto-detected for imported models. Tap the edit icon on the model card to enable audio. The model itself must actually support the capability
- **Supported formats** — WAV, MP3, OGG (Vorbis), and FLAC are supported. WebM and other formats will be rejected with a descriptive error
- **Mono audio only** — the LiteRT runtime only processes mono audio. Stereo WAV files (16-bit PCM) are automatically downmixed to mono. Non-WAV stereo files (MP3, OGG, FLAC) are passed through unchanged — ensure they are mono before sending
- **File size limit** — audio files must be under 50 MB for the `/v1/audio/transcriptions` endpoint (multipart form data). For inline audio in chat completions, use base64-encoded `input_audio` content parts
- **Two ways to send audio** — inline via `input_audio` content parts in `/v1/chat/completions` (for conversational audio — text is optional, audio-only requests are valid), or via the dedicated `/v1/audio/transcriptions` endpoint (for transcription). See the [API Reference](api/API.md#multimodal-content) for format details
- **Model responds instead of transcribing** — multimodal models may reply conversationally to audio instead of transcribing it. This is expected behavior — the model treats audio as conversational input. Enable **Force Transcription** in Settings → Model Behaviour to instruct the model to output only the transcribed text. This is primarily needed for voice assistants (e.g. Home Assistant STT) that expect plain transcription. Note: the setting applies to all clients using the `/v1/audio/transcriptions` endpoint, which may affect non-voice-assistant workflows
- **Log card doesn't show "my voice" / request body** — audio requests send binary audio data, not text. Unlike chat requests where the prompt is readable text, the input for audio endpoints is raw audio bytes that can't be displayed. The log card shows request metadata (file size, format, parameters) instead. The "Response" or "Transcription" section shows the model's text output — this is the only text produced during the request

## Thinking Mode

### Thinking doesn't work / no reasoning output

- **Check model support** — only Gemma 4 E2B and E4B support thinking mode. Other models will ignore the setting
- **Enable per model** — thinking is toggled per model in the inference settings (tap the gear icon on a model card), not in the global Settings screen
- **Responses are slower** — this is expected. The model generates its reasoning process before the final answer, which takes longer. The reasoning appears inside `<think>...</think>` tags in the response

## Server

### The server crashes / stops unexpectedly

Open the app again and look in the **Logs** tab for an entry that starts with "App stopped". It gives the reason that Android recorded, for example low memory or a crash. Android 10 does not record this reason.

- **Out of memory** — Android kills background processes when RAM is low. Try a smaller model or close other apps. A large context window on a device with limited RAM can also trigger OOM kills — reduce the context window size in the model's inference settings if the server keeps getting killed. See [RAM Requirements](MODELS.md#ram-requirements) for per-model recommendations
- **Thermal shutdown** — prolonged heavy use can overheat the phone. In mild cases Android throttles the CPU/GPU (slower responses), in severe cases it shuts down the device entirely to protect the battery
- **Battery optimization** — OlliteRT requests battery optimization exemption during initial setup, but if it was denied or later revoked, Android may kill the server in the background. Re-enable it in Android Settings → Apps → OlliteRT → Battery → Unrestricted

> [!TIP]
> OlliteRT shows a warning banner at the top of the Models screen if battery optimization exemption is missing. Tap the banner to go directly to the setting.

If the problem continues, tap **Export Debug Logs** in Settings → Developer and attach the file to a [bug report](https://github.com/NightMean/OlliteRT/issues/new?template=01_bug_report.yml). The app keeps the necessary data after a crash or a restart, so you do not have to turn on Verbose Debug Mode first.

### "The previous model is still unloading"

The server does not load a model while the previous one is still in memory, because Android can stop the app when both are loaded. This can happen when you start or reload the server while the previous model still loads or answers a request. Wait a moment, then start the server again. If you see this often, increase **Cleanup await** in Settings → Advanced Settings.

### Auto-start on boot doesn't work

1. Make sure the toggle is enabled in OlliteRT Settings
2. Make sure battery optimization is disabled for OlliteRT — the app requests this during initial setup, but if it was denied or revoked, re-enable it in Android Settings → Apps → OlliteRT → Battery → Unrestricted
3. A default model must be selected for auto-start to know which model to load

> [!TIP]
> Some manufacturers (Xiaomi, Huawei, Samsung) have additional app-killing features. Search your phone brand on [Don't kill my app!](https://dontkillmyapp.com/) for device-specific instructions.

With a custom bind address, the server waits up to ten minutes for the network of this address after a restart of the phone.

### Auto-start on boot is delayed or requires unlock

Android encrypts app data with your lock screen credential (PIN, pattern, or password). After a reboot, the model files and server configuration are inaccessible until someone physically unlocks the device. This means:

- **With a lock screen** — the server cannot start until you unlock the phone. If the phone is in a drawer or unattended (e.g. after a power outage), it will sit at the lock screen indefinitely and the server won't come back up.
- **Without a lock screen** — the device boots directly to fully-unlocked state and auto-start works immediately without any interaction.

> [!TIP]
> If the phone is a dedicated server (in a drawer, on a shelf, plugged in permanently), it is recommended to remove the lock screen entirely (Android Settings → Security → Screen Lock → None) so it can recover from power outages automatically.

### Floating monitor on Android 10 (Go edition)

Android 10 (Go edition) blocks new grants of the permission to display over
other apps. The floating monitor requires this permission. Open the **Status**
screen to see live server metrics. [Android 10 overlay rules](https://developer.android.com/about/versions/10/behavior-changes-all#system-alert-window)

### No notification showing

On Android 10 through 12L, use the app's notification switch in Android Settings.
On Android 13 and later, also allow the notification permission if Android
prompts you. [Android notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission)

1. Go to Android Settings → Apps → OlliteRT → Notifications
2. Enable notifications
3. Make sure the server notification channel is not muted

> [!TIP]
> The Models screen shows a warning when app notifications are off. Tap the
> banner to open notification settings. Check individual channels there.

> [!NOTE]
> The server and downloads can still run with notifications off. Server
> controls and download alerts are hidden from the notification drawer.

## Model Sources & Updates

### Custom model source not loading / shows no models

- **Check the URL** — the URL must point directly to a JSON file following the [Model Allowlist Schema](MODEL_ALLOWLIST_SCHEMA.md). If using GitHub, use the **raw** URL (e.g. `https://raw.githubusercontent.com/...`), not the GitHub page URL
- **Check JSON format** — the JSON must have a top-level `models` array. See [MODEL_ALLOWLIST_SCHEMA.md](MODEL_ALLOWLIST_SCHEMA.md) for the required structure
- **Source is disabled** — disabled model sources don't appear on the Models screen. Check Settings → Model Sources and make sure the source is toggled on
- **Network error** — the source URL may be unreachable. OlliteRT shows a banner on the Models screen when sources are offline (e.g. "2 of 3 model sources are unreachable"). Pull-to-refresh to retry

### Model update notifications not appearing

- **Notifications** — enable app notifications and the **Model Updates**
  channel in Android Settings → Apps → OlliteRT → Notifications
- **No updates available** — the background worker checks for updates approximately every 24 hours. If no newer model files exist in the source, no notification is shown
- **Battery optimization** — if OlliteRT is battery-optimized, Android may prevent the background worker from running. See [Auto-start on boot doesn't work](#auto-start-on-boot-doesnt-work) for how to disable battery optimization

### Model update fails

OlliteRT keeps the installed version on disk while it downloads the replacement. If the update fails or you cancel it, you can still use the installed model. Keep enough free storage for both versions during the update. Select **Update** again to retry after resolving a connection, access, or storage error.

### Models from a deleted source still appear

When you delete a model source and navigate back, the Models screen refreshes automatically — models from that source should disappear immediately. If they persist, pull-to-refresh on the Models screen. Downloaded model files are not deleted when a source is removed — only the listing is removed.

## Tool Calling (Experimental)

OlliteRT supports two tool calling modes:

- **Tool Schema Injection (default)** — Tool schemas are injected directly into the model's context via the LiteRT SDK. The model returns structured tool call objects, producing more reliable results. Configurable in Settings → Model Behaviour → Tool Schema Injection.
- **Prompt-based (fallback)** — Tool definitions are embedded in the text prompt and the model's output is parsed for tool call patterns. Used when schema injection is disabled or as a fallback when the model doesn't return structured calls.

### Tool calling doesn't work / returns wrong results

- **Conversation Reset Failed** — if LiteRT rejects the request during conversation setup, the API reports a setup error and the Logs screen shows its cause when available. Check whether a plain chat request works, then try the request with Tool Schema Injection off.
- **Try disabling Tool Schema Injection** — if your model doesn't support SDK-level schema injection, disable it in Settings → Model Behaviour. The app will fall back to prompt-based tool calling
- **Use the right model** — only Gemma 4 E2B and E4B support tool calling reliably. Smaller models (Gemma 3 1B, Qwen 2.5, DeepSeek-R1) may ignore tool instructions entirely or produce malformed output
- **Keep tool definitions simple** — use short, clear names and descriptions. The more tools you define, the more context they consume and the harder it is for the model to follow them correctly
- **Use simple tool names** — use only letters, digits, and `_` in the names of tools and their parameters, and start with a letter. With other names, the model still answers, but it can make more mistakes in its tool calls
- **Too many tools** — large tool sets (e.g. Home Assistant with 20+ device control functions) can exceed the model's context window. Enable **Truncate History** in Settings → Context Management to drop older messages when context is tight. With Schema Injection enabled (default), tools are registered natively with the SDK
- **Lower the temperature** — higher temperatures increase randomness, which can cause the model to include extra text in tool arguments or call the wrong function. If your client limits temperature to 0–1 (Gemma supports 0–2), enable **Ignore Client Sampler Parameters** in Settings → Model Behaviour to use your own inference settings instead
- **Check the Logs screen** — expand the response body to see what the model actually output

### Streaming enabled but response arrives all at once

When tools are present in a request and **Tool Schema Injection is disabled**, responses are **buffered** and sent all at once — even if the client requests streaming. This is because without schema injection, tool call detection can only happen after the full output is available (the server can't tell mid-generation if the output will be a tool call or regular text).

**To get real-time word-by-word streaming with tools present**, enable **Tool Schema Injection** in Settings → Model Behaviour. With schema injection active, the SDK handles tool calls via a separate callback, so text responses stream progressively while tool calls are still detected and emitted correctly.

## Voice Transcription

### Transcription returns a conversational reply instead of transcribed text

Multimodal models treat audio as conversational input by default — they respond to what they hear rather than transcribing it. To get plain transcription output, enable **Force Transcription** in OlliteRT Settings → Model Behaviour. This instructs the model to output only the transcribed text instead of replying conversationally.

> [!NOTE]
> Force Transcription applies to all clients using the `/v1/audio/transcriptions` endpoint, which may affect non-voice-assistant workflows (e.g. Open WebUI audio input).

### Transcription endpoint returns an error

1. **Check the URL** — your client's base URL must point to `http://PHONE_IP:8000/v1`. The client appends `/audio/transcriptions` automatically
2. **Check the model** — a [speech-to-text model](MODELS.md#speech-models) or a chat model with Audio capability must run on OlliteRT. See the [Model Guide](MODELS.md#supported-models) for which models support audio
3. **Bearer auth** — if authentication is enabled, make sure your client sends the `Authorization: Bearer your-token` header
4. **Client-specific setup** — see [Client Setup](CLIENT_SETUP.md#home-assistant) for per-client configuration guides (Home Assistant, Open WebUI, etc.)

### Transcription is empty or garbled

- **Check the language** — a speech-to-text model understands only the languages on its card, and recognizes the language itself
- **Check audio format** — a speech-to-text model accepts WAV, MP3, OGG, FLAC, M4A, and WebM. A chat model does not accept M4A and WebM. See [Multimodal → Audio not working](#audio-not-working) for more details about chat models
- **Try a different model** — transcription quality varies between models. If a chat model transcribes for you, try a speech-to-text model

## Voice Output

### The voice reads the text with a wrong accent or wrong words

Each voice is made for one language, and the model does not recognize the language of the text. Select a voice for that language in your client. If the client sends no voice, or one that the model does not have, OlliteRT uses the default voice in the settings of the model.

### The client asks for MP3, but gets a WAV file

OlliteRT can only create WAV files, or raw samples with `pcm`. Most clients play the WAV file anyway. If yours does not, select WAV as the audio format in its settings.

### The first words come late

The model speaks the complete text before the server sends it. Select an option in your client that sends the text sentence by sentence, or use a smaller model such as Phonon.
