# API Reference

OlliteRT exposes an OpenAI-compatible HTTP API. The listener address, client IP access policy, and default port `8000` are configurable in Settings.

## Table of Contents

- [Endpoints](#endpoints)
- [Authentication](#authentication)
- [Chat Completions](#chat-completions--post-v1chatcompletions)
- [Text Completions](#text-completions--post-v1completions)
- [Simple Generation](#simple-generation--post-generate)
- [Responses API](#responses-api--post-v1responses)
- [Anthropic Messages](#anthropic-messages--post-v1messages)
- [Anthropic Token Counter](#anthropic-token-counter--post-v1messagescount_tokens)
- [Audio Transcriptions](#audio-transcriptions--post-v1audiotranscriptions)
- [Speech](#speech--post-v1audiospeech)
- [Embeddings](#embeddings--post-v1embeddings)
- [Models](#models--get-v1models)
- [Model Detail](#model-detail--get-v1modelsid)
- [Health](#health--get-health)
- [Server Configuration](#server-configuration--get--post-v1serverconfig)
- [Error Responses](#error-responses)
- [Server Info](#server-info--get--get-v1-or-get-apiversion)
- [Prometheus Metrics](#prometheus-metrics--get-metrics)

---

## Endpoints

| Method | Endpoint | Description |
|:-------|:---------|:------------|
| `POST` | `/v1/chat/completions` | OpenAI Chat Completions API (streaming + non-streaming) |
| `POST` | `/v1/completions` | OpenAI Text Completions API |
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
| `GET`  | `/health` or `/v1/health` | Health check (add `?metrics=true` for detailed JSON stats) |
| `GET`  | `/metrics` | Prometheus metrics (exposition format) |
| `GET`  | `/ping` | Simple liveness check — returns `{"status":"ok"}` |
| `HEAD` | `/`, `/v1`, `/ping`, `/health`, `/v1/health` | Liveness probes (headers only) |
| `POST` | `/v1/server/stop` | Stop the server (requires REST API Integration) |
| `POST` | `/v1/server/reload` | Reload the current model (requires REST API Integration) |
| `POST` | `/v1/server/thinking` | Toggle thinking mode (requires REST API Integration) |
| `GET`  | `/v1/server/config` | Read model and server configuration (requires REST API Integration) |
| `POST` | `/v1/server/config` | Update model and server configuration (requires REST API Integration) |

At most two requests to the chat model, including token-count and audio requests,
may be in flight at once. Additional requests receive HTTP 503 with `Retry-After`
and can be retried. A streaming request occupies its slot until the stream ends.
Requests to an embedding, speech-to-text, or text-to-speech model have their own
limit of two for each of these types. More of them wait for up to five minutes
instead of an immediate `503`.
While the main model starts, requests for it can return `503` immediately.
A request for a secondary model that has started loading waits up to two minutes.
If the load fails or the wait expires, the server returns `503`.
Server-control requests have a separate single-request limit. Request body reads
time out after two minutes; this does not limit inference or stream duration.

JSON inference POSTs require `Content-Type: application/json`; audio
transcriptions use multipart form data. When bearer authentication is disabled,
browser-origin inference and audio requests must be same-origin or match a
specific origin in CORS Allowed Origins. The `*` setting does not authorize
anonymous cross-origin writes. Native clients without browser origin headers are
unchanged. Browser clients can enable bearer authentication or list a trusted
origin. Origin checks do not authenticate native clients.

## Authentication

Bearer token authentication is **optional** and disabled by default. When disabled, all endpoints are open — no API key or header is needed.

To enable authentication, go to Settings → Server Configuration and toggle **Require Bearer Token**. When enabled, include the token in the `Authorization` header:

```
Authorization: Bearer your-token
```

Anthropic SDK clients (Claude Code, the official Python/TypeScript SDKs) send credentials in `x-api-key` instead. OlliteRT accepts either header — `x-api-key` carries the raw token with no `Bearer` prefix:

```
x-api-key: your-token
```

In every example below the literal string `your-token` is purely a placeholder — when auth is disabled (the default) OlliteRT ignores the header value entirely, so any non-empty string works. When auth is enabled, the value must match the token configured in **Settings → Server Configuration**. The phone never relays credentials to the real OpenAI or Anthropic APIs.

See the [Security Guide](../SECURITY.md) for details on network exposure and credential storage.

> [!TIP]
> Each inference endpoint accepts its own parameter set — see the tables below (for example, `/v1/completions` does not accept `top_k`, `/v1/responses` uses `max_output_tokens`, and `/generate` accepts only `prompt`). NPU models ignore `temperature`, `top_p`, `top_k`, and `seed`. Passing `max_tokens <= 0` (or `max_completion_tokens <= 0` / `max_output_tokens <= 0`), or sending new images or audio to a model that does not support vision or audio, returns HTTP `400`.

## Chat Completions — `POST /v1/chat/completions`

### Request Body

| Parameter | Type | Required | Description |
|:----------|:-----|:--------:|:------------|
| `model` | string | No | Model name (e.g. `Gemma-4-E2B-it`). Optional — defaults to the active model if omitted |
| `messages` | array | Yes | Array of message objects (`role` + `content`) |
| `stream` | boolean | No | Enable SSE streaming (default: `false`) |
| `stream_options` | object | No | Streaming options. `{"include_usage": true}` requests a usage chunk before `[DONE]`. By default, OlliteRT always sends it |
| `temperature` | number | No | Sampling temperature (0.0 - 2.0) |
| `top_p` | number | No | Nucleus sampling threshold |
| `top_k` | integer | No | Top-k sampling |
| `seed` | integer | No | Deterministic sampling seed (32-bit; overridden when a server-wide default seed is configured, and ignored on NPU models) |
| `frequency_penalty` | number | No | Native repetition penalty (`-2.0` to `2.0`; ignored when **Ignore Client Sampler Parameters** is enabled) |
| `presence_penalty` | number | No | Native repetition penalty (`-2.0` to `2.0`; ignored when **Ignore Client Sampler Parameters** is enabled) |
| `max_tokens` | integer | No | Maximum tokens to generate (must be `> 0`; values `<= 0` return HTTP `400`) |
| `max_completion_tokens` | integer | No | Alias for `max_tokens` (must be `> 0`; values `<= 0` return HTTP `400`) |
| `stop` | string or array | No | Stop sequence(s) |
| `n` | integer | No | Number of completions to generate; must be `1` if provided (other values return HTTP `400`) |
| `tools` | array | No | Tool/function definitions for [tool calling](../TROUBLESHOOTING.md#tool-calling-experimental) |
| `tool_choice` | string or object | No | Tool selection strategy (`auto`, `none`, `required`, or specific tool) |
| `response_format` | object | No | Response format: `{"type": "json_object"}` for JSON mode, or `{"type": "json_schema", "json_schema": {"name": "...", "schema": {...}}}` for native JSON-schema constrained decoding |
| `chat_template_kwargs` | object | No | Values for the chat template of the model, such as the languages of a translation model. See [Chat template values](#chat-template-values) |

### Chat Template Values

Some models need more than messages. For example, a PLaMo Translate model needs the target language, and its request fails with HTTP `400` without it. Send such values in `chat_template_kwargs`. The names and the allowed values are in the description of the model, where they can have the name `extra_context`.

```json
{
  "messages": [{"role": "user", "content": "The weather is nice today."}],
  "chat_template_kwargs": {"target_lang": "de", "source_lang": "en"}
}
```

- The field is not part of the OpenAI or Anthropic API. vLLM and the llama.cpp server use the same name and format.
- `/v1/responses` and `/v1/messages` accept the same field.
- A value can be a string, number, boolean, array, or object. `null` is the same as no value.
- `enable_thinking` (`true` or `false`) turns thinking on or off for one request. It has no effect on a model without thinking support.
- `messages`, `tools`, and `add_generation_prompt` return HTTP `400`, because the server sets them.
- If the chat contains images or audio, or the request has `tools` while **Tool Schema Injection** is off, the model gets the chat as one text with role names. A translation model then also translates these names.

> [!TIP]
> In a client with a field for custom parameters, add the object there. In ChatterUI, turn on **Enable Custom Fields** in the menu of the **Connections** screen, then edit the connection and add one line for each value, such as `chat_template_kwargs.target_lang=de`. The OpenAI and Anthropic libraries for Python send the object in `extra_body`.

### Message Object

| Field | Type | Description |
|:------|:-----|:------------|
| `role` | string | `system`, `user`, `assistant`, or `tool` |
| `content` | string or array | Text content, or array of content parts for multimodal |
| `tool_call_id` | string | Required for `role: "tool"` — references the tool call being responded to |
| `name` | string | Function name (for tool messages) |

### Multimodal Content

For vision and audio input, use content parts:

**Image:**
```json
{
  "role": "user",
  "content": [
    {"type": "text", "text": "What's in this image?"},
    {"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}
  ]
}
```

**Audio:**
```json
{
  "role": "user",
  "content": [
    {"type": "input_audio", "input_audio": {"data": "<base64-encoded-audio>", "format": "wav"}}
  ]
}
```

Supported image formats: JPEG, PNG, GIF, BMP, and WebP. AVIF needs Android 12 or later. Another format returns HTTP `400`. Supported audio formats: `wav`, `mp3`, `ogg`, `flac`. Audio must be mono — stereo is automatically downmixed. Sending images or audio to a model that does not support vision or audio returns HTTP `400`. This applies only to the current turn: in earlier turns the model gets a short note in place of such media, so a chat can continue after a change to a text-only model. A request can use at most 16 images and audio clips. More than 16 in the current turn return HTTP `400`. In a longer chat, the oldest ones are replaced with the same note. A request body larger than 50 MB returns HTTP `413`. Media that the app must convert, such as WebP images, can become larger. If all images and audio clips of the chat are then larger than 50 MB together, the oldest ones are also replaced. If the current turn alone is then larger, the request returns HTTP `400`.

> [!TIP]
> For dedicated audio transcription, use the [`/v1/audio/transcriptions`](#audio-transcriptions--post-v1audiotranscriptions) endpoint instead.

### Response

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1234567890,
  "model": "Gemma-4-E2B-it",
  "system_fingerprint": null,
  "choices": [{
    "index": 0,
    "message": {
      "role": "assistant",
      "content": "Hello! How can I help you?"
    },
    "finish_reason": "stop"
  }],
  "usage": {
    "prompt_tokens": 10,
    "completion_tokens": 8,
    "total_tokens": 18
  },
  "timings": {
    "prompt_n": 10,
    "prompt_ms": 420.0,
    "prompt_per_token_ms": 42.0,
    "prompt_per_second": 23.81,
    "predicted_n": 8,
    "predicted_ms": 510.0,
    "predicted_per_token_ms": 63.75,
    "predicted_per_second": 15.69
  }
}
```

`finish_reason` values: `"stop"` (natural end or stop sequence), `"length"` (cut off by `max_tokens` or by a full context window; with speculative decoding also for a complete answer that ends up to a few tokens before `max_tokens`), `"tool_calls"` (model invoked a tool).

The optional non-standard `timings` object reports per-request prefill and decode performance (matching the llama.cpp / Open WebUI convention) and is omitted when timing data is unavailable. Non-streaming `/v1/completions` and `/generate` responses also include `timings` when available.

> **Note:** The `system_fingerprint` field is always `null`. The LiteRT runtime does not expose a tokenizer or model configuration hash, so there is no meaningful fingerprint to generate. Clients that check this field should treat `null` as "unknown configuration."

### Streaming Response

When `stream: true`, the response is sent as Server-Sent Events:

```
data: {"id":"chatcmpl-...","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}

data: {"id":"chatcmpl-...","choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":null}]}

data: {"id":"chatcmpl-...","choices":[{"index":0,"delta":{"content":"!"},"finish_reason":null}]}

data: {"id":"chatcmpl-...","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

data: [DONE]
```

If a request fails before its first output, the response has the HTTP status and the JSON error of a request without streaming. If the first output takes longer than 10 seconds, the server sends the status `200` at that time, and a later error is an `error` object in the stream. This also applies to `/v1/completions`, `/v1/responses` and `/v1/messages`.

If the server stops or changes the model during a stream, the stream ends with an `error` object and no `finish_reason`. The text before it is not complete, so send the request again. This also applies to `/v1/completions`, `/v1/responses` and `/v1/messages` (`event: error`). Without streaming, or before the first output, the response is a `500` with the same error message. If you stop one request in the Logs screen, its stream ends normally.

A usage chunk is emitted before `[DONE]`. Its `choices` array is empty, so check it before you read `choices[0]`:

```
data: {"id":"chatcmpl-...","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":8,"total_tokens":18}}

data: [DONE]
```

To get this chunk only when the request has `stream_options: {"include_usage": true}`, turn off **Always Send Usage in Streaming** in Settings.

## Text Completions — `POST /v1/completions`

Does not accept `top_k`. Non-streaming responses include the optional `timings` object when timing data is available.

| Parameter | Type | Required | Description |
|:----------|:-----|:--------:|:------------|
| `model` | string | No | Model name (optional — defaults to the active model if omitted) |
| `prompt` | string | Yes | Text prompt |
| `stream` | boolean | No | Enable SSE streaming (default: `false`) |
| `stream_options` | object | No | Streaming options (`{"include_usage": true}` requests a usage chunk before `[DONE]`) |
| `temperature` | number | No | Sampling temperature (0.0 - 2.0) |
| `top_p` | number | No | Nucleus sampling threshold |
| `max_tokens` | integer | No | Maximum tokens to generate (must be `> 0`; values `<= 0` return HTTP `400`) |
| `stop` | string or array | No | Stop sequence(s) |
| `seed` | integer | No | Deterministic sampling seed |
| `frequency_penalty` | number | No | Native repetition penalty (`-2.0` to `2.0`) |
| `presence_penalty` | number | No | Native repetition penalty (`-2.0` to `2.0`) |
| `n` | integer | No | Number of completions; must be `1` if provided (other values return HTTP `400`) |
| `best_of` | integer | No | Must be `1` if provided (values `> 1` return HTTP `400`) |

## Simple Generation — `POST /generate`

Minimal non-streaming text generation endpoint against the currently loaded model. Accepts only `prompt` — no sampler overrides or streaming parameters:

| Parameter | Type | Required | Description |
|:----------|:-----|:--------:|:------------|
| `prompt` | string | Yes | Raw text prompt |

Returns `{"text": "...", "usage": {"prompt_tokens": ..., "completion_tokens": ..., "total_tokens": ...}, "timings": {...}}`.

## Responses API — `POST /v1/responses`

Alternative API format. Each request must contain the complete conversation, because the server does not store responses: `previous_response_id` is ignored.

| Parameter | Type | Required | Description |
|:----------|:-----|:--------:|:------------|
| `model` | string | No | Model name (optional — defaults to the active model if omitted) |
| `input` | string or array | Yes | Input text, or an array of messages, `function_call`, and `function_call_output` items. Message content can contain `input_text` and `input_image` parts (a new image requires a vision-capable model; otherwise HTTP `400`). `messages` is accepted as another name |
| `instructions` | string | No | System instruction |
| `stream` | boolean | No | Enable SSE streaming |
| `tools` | array | No | Tool definitions |
| `tool_choice` | string or object | No | Tool selection strategy (`auto`, `none`, `required`, or specific tool) |
| `temperature` | number | No | Sampling temperature |
| `top_p` | number | No | Nucleus sampling threshold |
| `top_k` | integer | No | Top-k sampling |
| `seed` | integer | No | Deterministic sampling seed |
| `max_output_tokens` | integer | No | Maximum tokens to generate (must be `> 0`; values `<= 0` return HTTP `400`) |
| `chat_template_kwargs` | object | No | See [Chat template values](#chat-template-values) |

### Streaming Response

When `stream: true`, the Responses API uses typed Server-Sent Events with an `event:` prefix (unlike Chat Completions which uses `data:`-only lines). Each SSE frame has the format:

```
event: <event-type>
data: <JSON payload>
```

The full event sequence for a text response:

```
event: response.created
data: {"type":"response.created","response":{"id":"resp-...","object":"response","created_at":1234567890,"status":"in_progress","model":"Gemma-4-E2B-it","output":[]}}

event: response.in_progress
data: {"type":"response.in_progress","response":{"id":"resp-...","object":"response","created_at":1234567890,"status":"in_progress","model":"Gemma-4-E2B-it","output":[]}}

event: response.output_item.added
data: {"type":"response.output_item.added","item":{"id":"msg-...","type":"message","status":"in_progress","content":[],"role":"assistant"},"output_index":0,"sequence_number":0}

event: response.content_part.added
data: {"type":"response.content_part.added","content_index":0,"item_id":"msg-...","output_index":0,"part":{"type":"output_text","annotations":[],"logprobs":[],"text":""}}

event: response.output_text.delta
data: {"type":"response.output_text.delta","content_index":0,"delta":"Hello","item_id":"msg-...","output_index":0}

event: response.output_text.delta
data: {"type":"response.output_text.delta","content_index":0,"delta":"!","item_id":"msg-...","output_index":0}

event: response.output_text.done
data: {"type":"response.output_text.done","content_index":0,"item_id":"msg-...","output_index":0,"text":"Hello!"}

event: response.content_part.done
data: {"type":"response.content_part.done","content_index":0,"item_id":"msg-...","output_index":0,"part":{"type":"output_text","annotations":[],"logprobs":[],"text":"Hello!"}}

event: response.output_item.done
data: {"type":"response.output_item.done","item":{"id":"msg-...","type":"message","status":"completed","content":[{"type":"output_text","annotations":[],"logprobs":[],"text":"Hello!"}],"role":"assistant"},"output_index":0}

event: response.completed
data: {"type":"response.completed","response":{"id":"resp-...","object":"response","created_at":1234567890,"status":"completed","model":"Gemma-4-E2B-it","output":[...],"usage":{"input_tokens":10,"output_tokens":2,"total_tokens":12}}}

data: [DONE]
```

The final `data: [DONE]` line has no `event:` prefix — it signals the end of the stream (same as Chat Completions).

## Anthropic Messages — `POST /v1/messages`

Anthropic-compatible Messages API. Lets Claude Code and the official Anthropic SDKs (Python, TypeScript) target the phone directly with no proxy. The handler translates the Anthropic request into the internal chat-completion pipeline and re-shapes the response into Anthropic's `content`-block format.

> [!WARNING]
> **Experimental.** Wire-level support for the Messages API is implemented and stable, but on-device models in the Gemma-4-E2B / 3n class do not have the context budget or instruction-following headroom to drive Claude Code (large system prompt, dense tool surface) reliably. Expect long prefill and frequent tool-call mistakes. Use the OpenAI-compatible endpoints for production workflows; treat this surface as a smoke test for the Anthropic API.

### Request Body

| Parameter | Type | Required | Description |
|:----------|:-----|:--------:|:------------|
| `model` | string | Yes | Model name (e.g. `Gemma-4-E2B-it`) |
| `messages` | array | Yes | Array of message objects (`role` + `content`) |
| `max_tokens` | integer | Yes | Maximum tokens to generate (must be `> 0`; values `<= 0` return HTTP `400`) |
| `system` | string or array | No | System prompt — string for the simple form, or an array of `{type:"text", text:"..."}` blocks |
| `stream` | boolean | No | Enable SSE streaming (default: `false`) |
| `temperature` | number | No | Sampling temperature |
| `top_p` | number | No | Nucleus sampling threshold |
| `top_k` | integer | No | Top-k sampling |
| `stop_sequences` | array | No | Stop strings |
| `tools` | array | No | Tool definitions in Anthropic shape (`{name, description, input_schema}`) |
| `tool_choice` | object | No | `{type:"auto"}`, `{type:"any"}`, `{type:"none"}`, or `{type:"tool", name:"..."}` |
| `thinking` | object | No | `{type:"enabled", budget_tokens?: integer}` / `{type:"disabled"}` — per-request override of the model's persisted thinking setting and optional reasoning token budget (only applied when the model supports thinking) |
| `chat_template_kwargs` | object | No | See [Chat template values](#chat-template-values). `thinking` has priority over `enable_thinking` |

The following Anthropic features are accepted on the wire but silently dropped because LiteRT-LM has no equivalent: `metadata`, `service_tier`, `cache_control`, `parallel_tool_calls`, echoed `thinking` blocks. New URL-sourced images, new images sent to a model without vision capability, document blocks, and `computer_*` / `text_editor_*` / `bash_*` tool types return HTTP 400.

### Response (non-streaming)

```json
{
  "id": "msg_...",
  "type": "message",
  "role": "assistant",
  "model": "Gemma-4-E2B-it",
  "content": [
    {"type": "text", "text": "Hello!"}
  ],
  "stop_reason": "end_turn",
  "stop_sequence": null,
  "usage": {
    "input_tokens": 12,
    "output_tokens": 4,
    "cache_creation_input_tokens": 0,
    "cache_read_input_tokens": 0
  }
}
```

`usage.cache_creation_input_tokens` and `usage.cache_read_input_tokens` are always `0` because prompt caching is not implemented.

`stop_reason` is one of `end_turn`, `max_tokens`, `stop_sequence`, or `tool_use`. When `stop_sequence` fires, `stop_sequence` echoes the matched string. Tool calls produce `{type:"tool_use", id, name, input}` content blocks.

### Streaming

When `stream: true`, the response is a Server-Sent Events stream that follows Anthropic's documented event sequence:

```
event: message_start
data: {"type":"message_start","message":{...}}

event: content_block_start
data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

event: content_block_delta
data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello"}}

event: content_block_stop
data: {"type":"content_block_stop","index":0}

event: message_delta
data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{...}}

event: message_stop
data: {"type":"message_stop"}
```

OlliteRT also emits `event: ping` events every 10 s while the model is still in prefill so SDK clients don't time out on long on-device prefill (Gemma-4-E2B routinely takes 30–60 s to first token). Errors mid-stream surface as `event: error` with `{"type":"error","error":{"type","message"}}`.

### Example (curl, non-streaming)

```bash
curl http://PHONE_IP:8000/v1/messages \
  -H "x-api-key: your-token" \
  -H "anthropic-version: 2023-06-01" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "Gemma-4-E2B-it",
    "max_tokens": 256,
    "messages": [{"role": "user", "content": "Say hello"}]
  }'
```

### Example (Claude Code)

```bash
ANTHROPIC_BASE_URL=http://PHONE_IP:8000 \
ANTHROPIC_AUTH_TOKEN=your-token \
ANTHROPIC_MODEL=local \
ANTHROPIC_DEFAULT_HAIKU_MODEL=local \
claude
```

`local` selects the loaded model. Without the two model variables, Claude Code asks for a Claude model, and OlliteRT answers `400` because that model is not loaded.

Claude Code maps `ANTHROPIC_AUTH_TOKEN` to the `x-api-key` header. The `/v1` segment is appended automatically.

## Anthropic Token Counter — `POST /v1/messages/count_tokens`

Estimates the input-token count for a Messages-shaped request without running inference. Works even when no model is loaded.

The body accepts the same fields as `/v1/messages`; `max_tokens` is optional here. The response is:

```json
{"input_tokens": 1042}
```

Counts are estimated as `chars / 4` (the same heuristic OlliteRT uses across the request log). This is not a tokenizer-exact count — there is no public LiteRT tokenizer API — but it tracks within ±20% of the runtime count for English chat traffic.

## Audio Transcriptions — `POST /v1/audio/transcriptions`

Accepts an audio file via multipart/form-data and returns a text transcription.

It needs one of these models:

- **A speech-to-text (STT) model**, such as Parakeet. See [Speech Models](../MODELS.md#speech-models). It takes priority over a chat model.
- **A chat model with audio capability**, such as Gemma 4 or Gemma 3n. It answers if there is no STT model or a secondary STT model failed to load. After a failed auto-start, the first request after five minutes retries the STT model.

If a model starts or stops during the upload, the server can return `503`.
Wait for the number of seconds in `Retry-After` and send the recording again.

The complete multipart request is limited to 50 MB, 32 parts, one file, and
65,536 characters per form field, including uploads using chunked transfer
encoding. Requests exceeding these limits receive HTTP 413.

### Request Body (multipart/form-data)

| Field | Type | Required | Description |
|:------|:-----|:--------:|:------------|
| `file` | file | Yes | Audio file to transcribe (max 50 MB) |
| `model` | string | No | Model name (ignored — uses the model that runs) |
| `language` | string | No | Language hint (e.g. `en`, `de`, `ja`). An STT model finds the language itself |
| `prompt` | string | No | Context hint to guide transcription. No effect on an STT model |
| `temperature` | number | No | Sampling temperature override. No effect on an STT model |
| `response_format` | string | No | `json` (default), `text`, or `verbose_json` |

| Model | Audio formats |
|:------|:--------------|
| STT model | WAV, MP3, OGG, FLAC, M4A, WebM, mono or stereo, up to 4 hours |
| Chat model | WAV, MP3, OGG (Vorbis), FLAC. Stereo WAV (16-bit PCM) is automatically downmixed to mono; other formats should be mono before sending |

### Response Formats

**`json`** (default) — `Content-Type: application/json`

```json
{"text": "The transcribed text from the audio file."}
```

**`text`** — `Content-Type: text/plain`

```
The transcribed text from the audio file.
```

**`verbose_json`** — `Content-Type: application/json`

```json
{
  "task": "transcribe",
  "language": "en",
  "duration": 3.456,
  "text": "The transcribed text from the audio file.",
  "segments": [{
    "id": 0,
    "seek": 0,
    "start": 0.0,
    "end": 3.456,
    "text": "The transcribed text from the audio file."
  }]
}
```

> `duration` is the length of the recording in seconds. A chat model reports this value for PCM WAV files and `0` when the duration is unknown. The models return text without word-level timing, so the output contains a single segment spanning the full duration. `language` repeats the value of the request.

> **Note:** `srt` and `vtt` formats are not supported — the LiteRT runtime does not provide word-level timing data required for subtitle generation. Requesting these formats returns HTTP 400.

### Example (curl)

```bash
curl http://PHONE_IP:8000/v1/audio/transcriptions \
  -H "Authorization: Bearer your-token" \
  -F file=@recording.wav \
  -F response_format=json
```

## Speech — `POST /v1/audio/speech`

Speaks a text. It needs a text-to-speech (TTS) model that runs alone or next to a chat model. See [Speech Models](../MODELS.md#speech-models).

| Parameter | Type | Default | Description |
|:----------|:-----|:--------|:------------|
| `input` | string | *required* | The text, up to 4096 characters. Send a longer text in several requests |
| `voice` | string or object | **Default Voice** of the model | ID of a voice, in upper or lower case, or an object with the `id`. If the model does not have this voice, for example `alloy`, it speaks with its default voice |
| `speed` | number | **Default Speed** of the model | `0.25` to `4.0` |
| `response_format` | string | `wav` | `wav`, or `pcm` for 16-bit little-endian mono samples without a header. `mp3`, `opus`, `aac`, and `flac` also give a WAV file |
| `stream_format` | string | `audio` | Only `audio`. `sse` returns `400` |
| `model` | string | TTS model | Ignored — uses the model that runs |

```bash
curl http://PHONE_IP:8000/v1/audio/speech \
  -H "Content-Type: application/json" \
  -d '{"input": "The washing machine is done.", "voice": "af_heart"}' \
  --output speech.wav
```

- The answer arrives when the complete text is spoken, not while the model speaks. Send long texts sentence by sentence to hear the first one sooner.
- The voice decides the language. A voice for English cannot read a German text correctly.
- Markdown and emojis are not spoken, so you can send the answer of a chat model unchanged. From a link, the voice reads only its text, or the name of the site. A text without anything to say, such as `👍`, gives a short silence.
- The sample rate depends on the model. It is in the header of the WAV file.
- If the generated audio exceeds 15 minutes, the server returns `400`. Split the text into shorter requests.

### Voices — `GET /v1/audio/voices`

Returns the voices of the TTS model. This endpoint is not a part of the OpenAI API, but clients such as Open WebUI use it. If the server is starting or the TTS model is not ready, it returns `503`. A running server without a TTS model returns `400`.

```json
{
  "voices": [
    {"id": "af_heart", "name": "Heart (en-US, female)", "language": "en-US"},
    {"id": "ef_dora", "name": "Dora (es-ES, female)", "language": "es-ES"}
  ]
}
```

`language` is omitted if it is not known.

## Embeddings — `POST /v1/embeddings`

Turns texts into vectors, for example for document search or RAG. It needs an embedding model that runs alone or next to a chat model. See [Embedding Models](../MODELS.md#embedding-models).

| Parameter | Type | Default | Description |
|:----------|:-----|:--------|:------------|
| `input` | string or array | *required* | One text, or a list of up to 2048 texts. Token numbers are not supported |
| `model` | string | embedding model | Name of the embedding model that runs. Another name returns `400` |
| `dimensions` | integer | **Vector Size** of the model | Size of each vector. Only the sizes of the model work, and other values return `400` |
| `encoding_format` | string | `float` | `float` for a list of numbers, or `base64` for 32-bit little-endian numbers |

```bash
curl http://PHONE_IP:8000/v1/embeddings \
  -H "Content-Type: application/json" \
  -d '{"input": ["The garden needs water.", "Rain is expected tomorrow."]}'
```

```json
{
  "object": "list",
  "data": [
    {"object": "embedding", "index": 0, "embedding": [0.0123, -0.0456, "..."]},
    {"object": "embedding", "index": 1, "embedding": [0.0789, 0.0012, "..."]}
  ],
  "model": "embedding-model-name",
  "usage": {"prompt_tokens": 13, "total_tokens": 13}
}
```

- You can compare only vectors of the same model and the same size. If you change the model or its vector size, create the vectors of your documents again.
- The model does not know if a text is a question or a document. If the model card asks for a prefix, such as `task: search result | query: `, add it to the text yourself.
- A text that is longer than **Max Tokens** of the model returns `400`. The server does not cut it, because the vector would then miss a part of the text.
- The number of tokens in `usage` is an estimate.

## Models — `GET /v1/models`

Returns the running models with their capabilities and update status. If other models run next to the chat model, the list has all of them, and the chat model comes first.

```json
{
  "object": "list",
  "data": [{
    "id": "Gemma-4-E2B-it",
    "object": "model",
    "created": 1234567890,
    "owned_by": "ollitert",
    "capabilities": {
      "image": true,
      "audio": true,
      "thinking": true,
      "speculative_decoding": true,
      "embedding": false,
      "speech_to_text": false,
      "text_to_speech": false
    },
    "update_available": false
  }]
}
```

| Field | Type | Description |
|:------|:-----|:------------|
| `id` | string | Model name |
| `object` | string | Always `"model"` |
| `created` | integer | Unix timestamp |
| `owned_by` | string | Always `"ollitert"` |
| `capabilities` | object | `image`, `audio`, `thinking`, `speculative_decoding` booleans. `thinking` indicates the model supports chain-of-thought AND it is currently enabled in settings (not just model capability). `speculative_decoding` indicates MTP is supported AND enabled. `embedding`, `speech_to_text`, and `text_to_speech` indicate a model that cannot chat. It answers only `/v1/embeddings`, `/v1/audio/transcriptions`, or `/v1/audio/speech`. |
| `update_available` | boolean | `true` if the allowlist has a newer version of this model that the app can download |

## Model Detail — `GET /v1/models/{id}`

Returns detail for a specific model by name. The model ID is case-insensitive. Returns `404` if the model is not loaded (or not idle-unloaded by keep-alive).

The response has the same shape as a single entry from the `/v1/models` list. Requests with an `anthropic-version` header get the Anthropic format, also for the `404` error. They show only chat models.

## Health — `GET /health`

Returns server health status. Also available at `/v1/health`.

### Base Response

```json
{
  "status": "ok",
  "model": "Gemma-4-E2B-it",
  "uptime_seconds": 3600,
  "update_available": false
}
```

| Field | Type | Description |
|:------|:-----|:------------|
| `status` | string | `ok`, `idle` (keep-alive unloaded), `loading`, `stopped`, `error` |
| `model` | string | Currently loaded (or idle-unloaded) model name. Omitted if no model. |
| `embedding_model` | string | Embedding model, alone or next to the chat model. Omitted if there is none. |
| `embedding_model_status` | string | State of the embedding model, with the values of `status` |
| `speech_to_text_model` | string | Speech-to-text model, alone or next to the chat model. Omitted if there is none. |
| `speech_to_text_model_status` | string | State of the speech-to-text model, with the values of `status` |
| `text_to_speech_model` | string | Text-to-speech model, alone or next to the chat model. Omitted if there is none. |
| `text_to_speech_model_status` | string | State of the text-to-speech model, with the values of `status` |
| `uptime_seconds` | integer | Seconds since server entered RUNNING state. Omitted if not running. |
| `update_available` | boolean | `true` if a newer OlliteRT version exists |
| `thermal` | object | Present when [Thermal Protection](#thermal-protection) is enabled. Check `thermal.accepting` before sending work. |

### Extended Response — `GET /health?metrics=true`

Appends server info and a `metrics` object to the base response:

| Field | Type | Description |
|:------|:-----|:------------|
| `version` | string | OlliteRT version string |
| `thinking_enabled` | boolean | Whether chain-of-thought mode is active |
| `speculative_decoding_enabled` | boolean | Whether speculative decoding (MTP) is active |
| `accelerator` | string | `"GPU"`, `"CPU"`, `"NPU"`, `"TPU"`, or `"unknown"` |
| `is_idle_unloaded` | boolean | `true` if model was unloaded by keep-alive timeout |
| `metrics.requests_total` | integer | Total requests processed |
| `metrics.errors_total` | integer | Total request errors |
| `metrics.prompt_tokens_total` | integer | Total prompt tokens (estimated) |
| `metrics.generation_tokens_total` | integer | Total generated tokens (estimated) |
| `metrics.requests_text` | integer | Total text-only requests |
| `metrics.requests_image` | integer | Total image multimodal requests |
| `metrics.requests_audio` | integer | Total audio requests to a chat model |
| `metrics.requests_embedding` | integer | Total embedding requests that returned vectors |
| `metrics.embedding_tokens_total` | integer | Total tokens in embedding requests (estimated) |
| `metrics.embedding_latency_last_ms` | integer | Time for the last embedding request (ms) |
| `metrics.embedding_latency_avg_ms` | integer | Average time for an embedding request (ms) |
| `metrics.requests_speech_to_text` | integer | Total transcriptions by a speech-to-text model |
| `metrics.speech_to_text_audio_seconds_total` | number | Total length of the recordings (seconds) |
| `metrics.speech_to_text_latency_last_ms` | integer | Time for the last transcription (ms) |
| `metrics.speech_to_text_latency_avg_ms` | integer | Average time for a transcription (ms) |
| `metrics.requests_text_to_speech` | integer | Total texts that a text-to-speech model spoke |
| `metrics.text_to_speech_audio_seconds_total` | number | Total length of the spoken audio (seconds) |
| `metrics.text_to_speech_latency_last_ms` | integer | Time for the last spoken text (ms) |
| `metrics.text_to_speech_latency_avg_ms` | integer | Average time for a spoken text (ms) |
| `metrics.ttfb_last_ms` | number | Last request time to first token (ms) |
| `metrics.ttfb_avg_ms` | number | Average time to first token (ms) |
| `metrics.decode_tokens_per_second` | number | Last request decode throughput (tokens/s) |
| `metrics.decode_tokens_per_second_peak` | number | Peak decode throughput since start |
| `metrics.prefill_tokens_per_second` | number | Last request prefill throughput (tokens/s) |
| `metrics.inter_token_latency_ms` | number | Last inter-token latency (ms) |
| `metrics.request_latency_last_ms` | number | Last request total latency (ms) |
| `metrics.request_latency_avg_ms` | number | Average request latency (ms) |
| `metrics.request_latency_peak_ms` | number | Peak request latency (ms) |
| `metrics.context_utilization_percent` | number | Last request context window usage (%) |
| `metrics.model_load_time_seconds` | number | Model load/warmup time (seconds) |
| `metrics.is_inferring` | boolean | `true` if a request is currently being processed |

## Server Configuration — `GET` / `POST /v1/server/config`

This management endpoint is available when **REST API Integration** is enabled
in Settings → Home Assistant; otherwise it returns `404`. It requires bearer
authentication when bearer authentication is enabled, and requires a loaded or
idle-unloaded model context.

All server-control `POST` requests require `Content-Type: application/json`,
including requests with an empty body. Missing or other content types return 415.

Use `GET` to read the active model's effective configuration. `POST` with an
empty body is retained as a compatibility read. Send any subset of the
following fields in a non-empty `POST` body to update them:

| Field | Type | Access | Description |
|:------|:-----|:------:|:------------|
| `temperature` | number | Read/write | Sampling temperature. Not used on the NPU: a new value returns `400` |
| `max_tokens` | integer | Read/write | Context size of the model (prompt and answer together). A new value applies after a reload, for example with `POST /v1/server/reload`. Set by the model file for NPU models: another value returns `400` |
| `top_k` | integer | Read/write | Top-k sampling. Not used on the NPU: a new value returns `400` |
| `top_p` | number | Read/write | Nucleus sampling threshold. Not used on the NPU: a new value returns `400` |
| `default_seed` | integer or `null` | Read/write | Server-wide non-negative seed override; `null` restores random seeding |
| `accelerator` | string | Read-only | Active model accelerator (`"CPU"`, `"GPU"`, `"NPU"`, or `"TPU"`) |
| `thinking_enabled` | boolean | Read/write | Chain-of-thought mode when the model supports it |
| `thinking_budget` | integer | Read/write | Token budget for thinking; `0` clears the override |
| `speculative_decoding_enabled` | boolean | Read-only | Whether speculative decoding is enabled |
| `vector_size` | integer | Read-only | Vector size of an embedding model. Omitted for other models |
| `auto_truncate_history` | boolean | Read/write | Drop older messages to fit context |
| `auto_trim_prompts` | boolean | Read/write | Hard-trim prompts when context overflows |
| `warmup_enabled` | boolean | Read/write | Run warmup inference after model load |
| `keep_alive_enabled` | boolean | Read/write | Unload the model after `keep_alive_minutes` without a request |
| `keep_alive_minutes` | integer | Read/write | Idle unload timeout, from 1 to 7200 minutes |
| `custom_prompts_enabled` | boolean | Read/write | Enable custom system prompts |
| `system_prompt` | string | Read/write | Per-model system instruction text |

`default_seed` is always present in a configuration response: it is a number
when configured and `null` when random seeding is active. Configuration updates
are validated as a unit; an invalid request changes no configuration fields.

This endpoint is about the main model, not about the models next to it.
If the main model is an embedding model, `max_tokens` takes only the sizes of the
model, and the settings for sampling, thinking, and the system prompt return `400`.

```json
{
  "model": "Gemma-4-E2B-it",
  "model_loaded": true,
  "accelerator": "CPU",
  "temperature": 1.0,
  "default_seed": null,
  "keep_alive_minutes": 5
}
```

## Server Info — `GET /`, `GET /v1`, or `GET /api/version`

Returns server identity, version, status, update availability, and the full list of supported endpoints. Does not require authentication.

```json
{
  "name": "OlliteRT",
  "version": "1.2.0",
  "build": 42,
  "git_hash": "abc1234",
  "status": "running",
  "inference_available": true,
  "model": "Gemma-4-E2B-it",
  "uptime_seconds": 3600,
  "update_available": false,
  "allowlist_content_version": 3,
  "allowlist_source": "asset",
  "model_update_available": false,
  "compatibility": "openai",
  "endpoints": ["/v1/models", "/v1/completions", "/v1/chat/completions", "..."]
}
```

| Field | Type | Description |
|:------|:-----|:------------|
| `name` | string | Always `"OlliteRT"` |
| `version` | string | App version (e.g. `"1.2.0"`) |
| `build` | integer | Version code |
| `git_hash` | string | Build git commit hash |
| `status` | string | `running`, `idle` (keep-alive unloaded), `loading`, `stopped`, `error` |
| `inference_available` | boolean | `false` while the server refuses every new generation: no model is loaded, the model is recovering from an error, or [Thermal Protection](#thermal-protection) paused inference. Being busy or `idle` does not by itself make it `false`. |
| `model` | string | Currently loaded model name (omitted if none) |
| `uptime_seconds` | integer | Seconds since RUNNING state (omitted if not running) |
| `update_available` | boolean | `true` if a newer OlliteRT version exists |
| `latest_version` | string | Newest available version (only present when `update_available` is `true`) |
| `release_url` | string | GitHub release URL (only present when `update_available` is `true`) |
| `allowlist_content_version` | integer | Version number of the model allowlist currently cached |
| `allowlist_source` | string | Source of the active allowlist: `"asset"`, `"external:<path>"`, `"empty"`, or `"error"` |
| `model_update_available` | boolean | `true` if the allowlist has a newer version of a running model that the app can download |
| `compatibility` | string | Always `"openai"` |
| `endpoints` | array | List of supported endpoint paths |

## Error Responses

> [!NOTE]
> OpenAI and management endpoints return the standard OpenAI error format below. Anthropic endpoints (`/v1/messages`, `/v1/messages/count_tokens`, and `/v1/models/{id}` when called with an `anthropic-version` header) return the Anthropic error envelope (`{"type": "error", "error": {"type": "...", "message": "..."}}`).

**OpenAI error format:**

```json
{
  "error": {
    "message": "Model is not loaded",
    "type": "server_error",
    "param": null,
    "code": null
  }
}
```

The `type` is `invalid_request_error`, `authentication_error` (`401`), `permission_error` (`403`), `not_found_error` (`404`), or `server_error` (`5xx`).

**Anthropic error format (`/v1/messages*` and Anthropic-header `/v1/models/{id}`):**

```json
{
  "type": "error",
  "error": {
    "type": "invalid_request_error",
    "message": "max_tokens: required"
  }
}
```

| Status | When |
|:-------|:-----|
| `400` | Malformed request, missing required fields, invalid parameter values (such as `max_tokens <= 0` or `n != 1`), new media sent to a model without vision/audio capability, new audio sent to `/v1/responses`, an image or audio part that cannot be read (image links are not supported), or a prompt that is longer than the context of the model |
| `401` | Missing or invalid bearer token or `x-api-key` |
| `403` | Client IP access policy rejected the direct network peer, or an anonymous browser request came from an untrusted origin / invalid Host |
| `404` | Not Found — model or endpoint doesn't exist (or server control endpoint called while REST API Integration is disabled) |
| `405` | Method Not Allowed — wrong HTTP method for endpoint |
| `408` | Request Timeout — request body read timed out after 2 minutes |
| `413` | Payload Too Large — request body exceeds size/part limit or chunked transfer-encoding used on a JSON POST |
| `415` | Unsupported Media Type — missing or non-`application/json` `Content-Type` header on a JSON POST endpoint (including `/v1/server/*`) |
| `500` | Internal server error |
| `503` | Model not loaded or still loading, server not ready, too many in-flight requests, or [thermal protection](#thermal-protection) active |

A `500` after a timeout, a stop in the app, or a server stop, reload or model switch has the header `x-should-retry: false`, so that client libraries do not start the same generation again.

See [Troubleshooting → Connection Issues](../TROUBLESHOOTING.md#connection-issues) for detailed explanations of each error code.

## Prometheus Metrics — `GET /metrics`

Returns server metrics in [Prometheus exposition format](https://prometheus.io/docs/instrumenting/exposition_formats/) (`text/plain; version=0.0.4`). Includes up to 39 metrics (13 counters and 26 gauges) covering throughput, latency, token counts, memory, thermal state, and more.

For the full list of metrics and Grafana setup, see the [Prometheus Integration Guide](../integrations/PROMETHEUS.md).

## Thermal protection

Open **Settings → General → Thermal Protection** to check the battery temperature and Android thermal status. These readings update while Settings is open, even when the server is stopped. Protection is off by default. Turn it on and save to apply it to a running server.

- Choose a battery limit from 35 to 45 °C. The default is 42 °C. After reaching the limit, the battery must cool to **below** the limit minus 3 °C. With the default limit, 39 °C still counts as paused.
- Android can also pause inference at severe thermal throttling or higher. Inference becomes available again when Android reports a lower level and the battery condition has cleared.
- With only one usable reading, protection uses that reading. The battery limit is disabled if the battery reading is unavailable. You need at least one usable reading to turn on protection. If both disappear while it is on, inference pauses until a reading returns.
- Android can report zero when a battery read fails. The server ignores 0 °C, values below −50 °C and readings from an absent battery. None of these can clear a battery heat pause. A reading above 100 °C still triggers the limit.

The server stays online. A new generation or an interrupted blocking request returns `503` with `Retry-After` in seconds. A stream that already started ends with an error event. The message explains what caused the pause and when to retry. For example, “Thermal protection paused inference. Battery at 36.1 °C (limit 35 °C). Retry when the battery is below 32 °C.”

Check `thermal.accepting` before sending a new request. The [server info](#server-info--get--get-v1-or-get-apiversion) and the [Prometheus metrics](#prometheus-metrics--get-metrics) also show the pause. The retry interval does not predict how long cooling will take. Interrupted answers do not continue automatically. Token counting, health checks and server controls remain available.

Both `/health` and `/v1/health` include the following object while protection is on. These endpoints require no bearer token. A server with `status: "ok"` can still have `thermal.accepting` set to `false`.

```json
{
  "thermal": {
    "accepting": false,
    "reason": "battery",
    "battery_limit_c": 42,
    "resume_below_c": 39,
    "battery_c": 42.1,
    "android_status": 0
  }
}
```

`reason` appears only while paused and is `battery`, `android`, or `unavailable`. Missing readings are omitted. `android_status` uses the [Android thermal status codes](https://developer.android.com/reference/android/os/PowerManager#THERMAL_STATUS_SEVERE).
