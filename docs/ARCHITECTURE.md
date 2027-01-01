# Architecture

This document describes OlliteRT's internal architecture for contributors and anyone interested in how the app works.

## Table of Contents

- [High-Level Overview](#high-level-overview)
- [Package Structure](#package-structure)
- [Dependency Rules](#dependency-rules)
- [Key Components](#key-components)
- [Threading Model](#threading-model)
- [Persistence](#persistence)
- [Request Flow](#request-flow)
- [Tool Calling](#tool-calling)
- [Android Compatibility](#android-compatibility)
- [Dependencies](#dependencies)

---

## High-Level Overview

```
┌──────────────────────────────────────────────────────┐
│                    Android App                       │
│                                                      │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐            │
│  │  Models  │  │  Status  │  │   Logs   │  ← UI      │
│  │  Screen  │  │  Screen  │  │  Screen  │            │
│  └────┬─────┘  └────┬─────┘  └────┬─────┘            │
│       │             │             │                  │
│  ┌────┴─────────────┴─────────────┴─────┐            │  
│  │            ViewModels (Hilt)         │ ← State    │
│  └────────────────┬─────────────────────┘            │
│                   │                                  │
│  ┌────────────────┴───────────────────────┐          │
│  │        ServerService (Foreground)     │ ← Server │
│  │  ┌─────────────┐  ┌─────────────────┐  │          │
│  │  │  Ktor CIO   │  │  LiteRT Engine  │  │          │
│  │  │  HTTP Server│  │  (GPU/CPU)      │  │          │
│  │  └──────┬──────┘  └───────┬─────────┘  │          │
│  │         │                 │            │          │
│  │    Routes & Handlers   Inference       │          │
│  └────────────────────────────────────────┘          │
│                                                      │
│  ┌────────────────────────────────────────┐          │
│  │          Data Layer                    │ ← Persist│
│  │  SharedPrefs · Proto DataStore · Room  │          │
│  └────────────────────────────────────────┘          │
└──────────────────────────────────────────────────────┘
         │
         ▼ HTTP on port 8000
   OpenAI-compatible API
```

## Package Structure

```
com.ollitert.llm.server/
├── common/             # Logic shared by ≥2 layers (error suggestions, SemVer,
│                       #   server lifecycle state machine, ServerMetrics)
├── data/               # Persistence and catalog layer
│   ├── allowlist/      # Allowlist schema/JSON, loader/contracts, ModelFactory,
│   │                   #   RepositoryManager, HF/ModelScope catalogs, list import
│   ├── db/             # Room database, DAOs, log persistence
│   ├── model/          # Domain models (Model, ModelBadge, Repository, Types, LogModels)
│   ├── prefs/          # SharedPreferences (ServerPrefs), inference Config, Consts, serializers
│   ├── repository/     # Repository-facing interfaces + Default implementations, RequestLogStore
│   └── storage/        # Local model file management, DownloadConstants, storage utils
├── di/                 # Hilt dependency injection modules + dispatcher qualifiers
├── floatingmonitor/    # Optional movable overlay monitor (controller, model section, permission, state, view)
├── runtime/            # LiteRT SDK bridge (ServerLlmModelHelper, LiteRtEngineFactory, GPU probe)
│   ├── npu/            # NPU libraries of the device
│   └── speech/         # Speech-to-text and text-to-speech models (MediaPipe)
├── service/            # Foreground service, HTTP server, request handling, inference
│   ├── formats/        # Streaming & protocol format encoders
│   ├── http/           # Ktor CIO server, middleware, endpoint handlers, payload builders, metrics
│   ├── inference/      # Inference runner/gateway, prompt building/compaction, tool calling, lifecycle
│   ├── routes/         # Ktor routing DSL definitions (management, models, chat, audio, speech, embeddings, control)
│   └── speech/         # Speech endpoints, audio file decoding, WAV output
├── ui/                 # Feature-first presentation layer
│   ├── benchmark/      # Model benchmarking screen
│   ├── gettingstarted/ # One-time onboarding screen
│   ├── modelmanager/   # Models screen + download management (+ components/)
│   ├── modelrepos/     # Model Sources screens (list + detail), ViewModel
│   ├── navigation/     # Bottom nav, app scaffold, routing
│   ├── server/         # Status screen
│   │   └── logs/       # Logs screen, event parsing, card rendering
│   ├── settings/       # Settings cards, coordinators, definitions, validators
│   ├── theme/          # Colors, typography, design tokens
│   └── common/         # Shared UI components (dialogs, search bar, tooltips)
└── worker/             # Background work (downloads, update checks, allowlist refresh)
```

## Dependency Rules

These boundaries are enforced by review; violations were removed in a dedicated
boundary-cleanup pass and should not be reintroduced.

1. **UI → ViewModel → repository interface.** Composables read state and emit
   callbacks; they never import Room DAOs, DataStore accessors, or storage
   implementation classes.
2. **No service/runtime internals in UI.** The only intentional exception is
   the static `ServerService.start/stop/reload` control surface that ViewModels
   call to drive the foreground service. Shared logic that both the server and
   UI need (e.g. `ErrorSuggestions`) lives in `common/`.
3. **Repository-facing interfaces live in `data/repository/`**, next to their
   sibling interfaces — never beside their implementations.
4. **Two preference boundaries with no overlap:** `PreferencesRepository`
   (SharedPreferences-backed server/inference settings via `ServerPrefs`) and
   `ProtoDataStoreRepository` (imported models, benchmarks, model sources,
   onboarding flag).
5. **No domain/use-case layer by design.** ViewModels consume repositories
   directly; complex orchestration lives in tested collaborators under
   `service/inference/`. Large ViewModels delegate to focused feature
   coordinators (e.g. `LogRetentionCoordinator`, `NetworkPolicyCoordinator`).

## Key Components

### Service Layer (`service/`)

The heart of the app. Runs as an Android foreground service with a persistent notification.

| File | Responsibility |
|:-----|:---------------|
| `ServerService.kt` | Service lifecycle — start, stop, model loading, intent handling |
| `http/KtorServer.kt` | Ktor CIO HTTP server — routing setup, CORS plugin, client IP policy, bearer auth, response dispatch |
| `http/KtorMiddleware.kt` | Request logging, auth checks, anonymous origin/Host validation, body admission, CORS setup |
| `routes/ServerControlRoutes.kt` | Protected Ktor routes for server lifecycle and configuration control |
| `http/ServerControlHandler.kt` | Validates and applies `/v1/server/*` lifecycle and configuration requests |
| `http/KtorRequestAdapter.kt` | Adapts Ktor `ApplicationCall` to the internal request model |
| `http/KtorSseWriter.kt` | SSE streaming writer — wraps Ktor's `Writer` from `respondTextWriter` |
| `http/SseWriter.kt` | SSE writer interface — abstracts streaming output for testability |
| `http/HttpResponse.kt` | Sealed class for response types (JSON, Binary, PlainText, SSE) |
| `http/RouteResolver.kt` | Pre-routing path classification helpers (Anthropic API path detection and descriptive messages for unsupported OpenAI endpoints); route registration lives in `service/routes/` |
| `http/EndpointHandlers.kt` | Facade coordinating OpenAI inference handlers (`ChatCompletionsHandler.kt`, `CompletionsHandler.kt`, `ResponsesHandler.kt`, `GenerateHandler.kt`); Anthropic endpoints live in `http/AnthropicEndpointHandlers.kt` |
| `inference/InferenceRunner.kt` | Inference execution — streaming, non-streaming, tool call detection |
| `inference/InferenceGateway.kt` | Per-request terminal ownership, serialized native dispatch, cancellation, timeout, and recovery |
| `inference/RequestCancellationBridge.kt` | Race-safe handoff from UI cancellation to the exact inference request |
| `inference/ConversationCachePublication.kt` | Success-only publication of reusable conversation history |
| `http/PayloadBuilders.kt` | JSON response construction (health, models, server info, configuration) |
| `http/ResponseRenderer.kt` | Renders LLM responses to JSON with capabilities metadata |
| `http/FinishReason.kt` | Infers finish reason (`stop`, `length`, `tool_calls`) from token counts |
| `http/ApiModels.kt` | Kotlin data classes for OpenAI API request/response format |
| `inference/AudioTranscriptionHandler.kt` | Audio transcription endpoint (`/v1/audio/transcriptions`) with a chat model |
| `speech/SpeechToTextHandler.kt` | The same endpoint with a speech-to-text model |
| `speech/TextToSpeechHandler.kt` | Speech endpoint (`/v1/audio/speech`) and the list of voices (`/v1/audio/voices`) |
| `speech/AudioFileRecording.kt` | Decodes an uploaded audio file in parts, as mono audio with the rate that speech models need |
| `http/NonChatRequestRunner.kt` | Runs a request to an embedding or speech model until its answer, a stop, or an error |
| `http/EmbeddingsHandler.kt` | Embeddings endpoint (`/v1/embeddings`); request parsing and response format live in `http/EmbeddingApi.kt` |
| `SecondaryModelSlots.kt` | One slot for each model type that can run next to the main model: embedding, speech-to-text, and text-to-speech |
| `SecondaryModelSlot.kt` | Holds one model that runs next to the main model: load, idle unload, reload, and retry. Outlives changes of the main model |
| `LiteRtSecondaryModelRuntime.kt` | Connects `SecondaryModelSlot` to the model list, settings, and LiteRT runtime |
| `inference/ModelAccess.kt` | Reserves the model that answers an embedding or speech request: the main model or a secondary one |
| `inference/TranscriptionFormatter.kt` | Formats transcription output (json, text, verbose_json) |
| `inference/AudioPreprocessor.kt` | Audio format detection and stereo-to-mono downmix |
| `inference/SchemaInjectionBridge.kt` | SDK tool schema injection — converts OpenAI tool specs to LiteRT `ToolProvider`, builds native `Message` history, converts native `ToolCall` objects back to API format |
| `inference/ToolCallParser.kt` | Fallback text-based [tool call](TROUBLESHOOTING.md#tool-calling-experimental) detection — 5 single-call patterns (`tool_call` wrapper, `<tool_call>` XML, native Gemma `<\|tool_call>`, `function` wrapper, bare `name`+`arguments` JSON; `parameters` also works in place of `arguments`) and 3 multi-call patterns (multiple XML blocks, multiple Gemma blocks, several JSON objects, also in an array or a `tool_calls` list) |
| `inference/PromptBuilder.kt` | Prompt building, tool schema injection (prompt-based fallback), image/audio extraction, tool_choice resolution |
| `inference/PromptCompactor.kt` | Context window overflow handling |
| `http/PrometheusRenderer.kt` | Prometheus `/metrics` exposition format |
| `inference/ModelLifecycle.kt` | Model load/unload/reload, request admission, keep-alive idle timeout |
| `NotificationHelper.kt` | Foreground notification building |
| `inference/BridgeUtils.kt` | Utility functions for ID generation, model normalization, authorization, SSE escaping, and base64 compaction |
| `inference/TokenEstimation.kt` | Estimates token count from character length |
| `BootReceiver.kt` | Auto-starts the server on device boot if configured |
| `CopyUrlReceiver.kt` | Copies server endpoint URL to clipboard from notification |

### Common & Floating Monitor (`common/`, `floatingmonitor/`)

| File | Responsibility |
|:-----|:---------------|
| `common/ServerMetrics.kt` | Singleton metrics accumulator (counters, gauges, timing, active model/accelerator state) |
| `common/ServerLifecycleStateMachine.kt` | Shared server lifecycle state transitions |
| `common/ErrorSuggestions.kt` | User-facing error suggestions shared by service and UI |
| `floatingmonitor/FloatingMonitorController.kt` | Manages the optional movable overlay window showing live server metrics |

### Runtime Layer (`runtime/`)

| File | Responsibility |
|:-----|:---------------|
| `ServerLlmModelHelper.kt` | Bridge to LiteRT LM SDK — model initialization, inference, cleanup, conversation management. Type aliases for inference callbacks |
| `EmbeddingEngineFactory.kt` | Creates the LiteRT LM engine of an embedding model and checks that its accelerator returns usable vectors |
| `EmbeddingModelInstance.kt` | A loaded embedding model |
| `speech/SpeechEngineFactory.kt` | Loads speech-to-text and text-to-speech models |
| `speech/SpeechToTextInstance.kt` | A loaded speech-to-text model |
| `speech/SpeechPieces.kt` | Splits a recording at pauses into pieces that fit into the model |
| `speech/TextToSpeechInstance.kt` | A loaded text-to-speech model and its voices |
| `ModelTurns.kt` | Lets requests use a model that is not a chat model one after the other, with a timeout and safe closing |
| `npu/NpuRuntime.kt` | Provides the NPU libraries of the device. The libraries for Google Tensor and MediaTek chips are in the APK. Qualcomm libraries are downloaded after the user accepts their license |
| `npu/NpuLibraryStore.kt` | Downloads single files out of published packages, checks them, and stores them |

### Data Layer (`data/`)

| File | Responsibility |
|:-----|:---------------|
| `model/Model.kt` | Model data class with config, capabilities, state |
| `model/Types.kt` | Enums for hardware accelerators (CPU, GPU, NPU, TPU) |
| `model/Repository.kt` | Repository data class with proto serialization — represents a model source |
| `model/ModelBadge.kt` | Badge sealed class (`BestOverall`, `New`, `Fastest`, `Other`) |
| `prefs/Config.kt` | Per-model inference config keys, types, and defaults |
| `prefs/Consts.kt` | UI timer/debounce constants, log persistence/trimming caps, and byte conversion helpers |
| `prefs/ServerPrefs.kt` | SharedPreferences accessor for server config and user-provided tokens |
| `prefs/SettingsSerializer.kt` | Proto DataStore serializer for user settings |
| `prefs/BenchmarkResultsSerializer.kt` | Proto DataStore serializer for benchmark results |
| `allowlist/RepositoryManager.kt` | Coordinates multiple model sources — per-source allowlist loading, deduplication, CRUD |
| `allowlist/ModelAllowlist.kt` | Data classes for model allowlist definitions — see [JSON schema](MODEL_ALLOWLIST_SCHEMA.md) |
| `allowlist/ModelAllowlistJson.kt` | JSON parser for model allowlist |
| `allowlist/ModelAllowlistContracts.kt` | `AllowlistLoader` interface contract for asset and disk cache access |
| `allowlist/ModelAllowlistLoader.kt` | Loads and caches the allowed model list from assets and disk |
| `allowlist/ModelFactory.kt` | Builds `Model` instances from allowlist and imported sources |
| `allowlist/RepositoryNameFallback.kt` | Derives human-readable names for model sources when metadata is unavailable |
| `allowlist/BoundedHttpFetcher.kt` | Size-limited HTTP fetcher for model source JSON (10 MB cap) |
| `storage/DownloadConstants.kt` | WorkManager input/output keys, temporary/staging file suffixes, and download progress intervals |
| `storage/ModelStorageUtils.kt` | Temp file cleanup and storage requirement checks |
| `repository/ProtoDataStoreRepository.kt` | Interface for persisting structured user data (imported models, benchmarks, model sources, onboarding) to Proto DataStore |
| `repository/DownloadRepository.kt` | Manages model downloads with progress tracking |
| `repository/RequestLogStore.kt` | In-memory log store for the Logs screen |
| `db/OlliteDatabase.kt` | Room database definition |
| `db/RequestLogDao.kt` | Room DAO for querying and persisting request logs |
| `db/RequestLogEntity.kt` | Room entity with indexed columns and JSON extras |
| `db/RequestLogPersistence.kt` | Log entry persistence to Room with pruning |

### Worker Layer (`worker/`)

Background tasks managed by WorkManager with Hilt integration (`@HiltWorker`).

| File | Responsibility |
|:-----|:---------------|
| `AllowlistRefreshWorker.kt` | Periodic allowlist refresh (~24h) — fetches each enabled model source's list, detects model updates, fires notifications |
| `UpdateCheckWorker.kt` | Periodic app update check — queries GitHub Releases API for newer OlliteRT versions |
| `DownloadWorker.kt` | Model file download with progress tracking |
| `FileTransfer.kt` | Receives the files of a download, and connects again after a lost or very slow connection |
| `UpdateDismissReceiver.kt` | Suppresses re-posting update notification after user dismisses it |

### UI Layer (`ui/`)

All screens use Jetpack Compose with Material 3. State is managed via `@HiltViewModel` classes. Settings uses a data-driven `SettingEntry<T>` model with Compose `mutableStateOf`; other ViewModels expose `StateFlow`.

| Screen | Files | Description |
|:-------|:------|:------------|
| Getting Started | `gettingstarted/` | One-time onboarding |
| Models | `modelmanager/` | Model list, download, import, delete |
| Status | `server/StatusScreen.kt` | Live metrics dashboard |
| Logs | `server/LogsScreen.kt` + `server/logs/` | Request/response logs with event parsing |
| Settings | `settings/SettingsScreen.kt`, `SettingsViewModel.kt`, `InferenceSettingsSheet.kt` (in modelmanager) + `settings/` cards, coordinators, definitions, dialogs, renderers, validators | Server configuration, per-model inference settings bottom sheet |
| Model Sources | `modelrepos/RepositoryListScreen.kt`, `RepositoryDetailScreen.kt`, `RepositoryViewModel.kt` | Model source management — add, remove, enable/disable model sources |
| Benchmark | `benchmark/` | Model performance benchmarking |

## Threading Model

- **Main thread** — Compose UI, Android lifecycle callbacks
- **`Dispatchers.IO`** — File I/O, SharedPreferences, network calls
- **`Dispatchers.Default`** — JSON parsing, search filtering
- **Single-thread executor** — All LiteRT inference (SDK is not thread-safe)

Each model processes one request at a time. The inference lock serializes all interactions with the chat model. Embedding and speech models have their own order of requests, so they can work while the chat model answers.

## Persistence

| Mechanism | Used For | Why |
|:----------|:---------|:----|
| **SharedPreferences** | Server config, user-provided tokens, per-model settings, feature toggles | Synchronous reads needed by the service and download flows |
| **Proto DataStore** | Imported model registry, onboarding state, benchmarks, model source configuration | Typed schemas and async API |
| **Room** | Request log history | Queryable, prunable, survives process death |

## Request Flow

```
Client HTTP request
  → Ktor CIO (KtorServer)
    → CORS plugin (automatic preflight + headers)
    → Bearer auth (constant-time token validation)
    → Route resolution (KtorServer routing DSL)
    → Request adaptation (KtorRequestAdapter → internal request model)
    → Endpoint orchestration (EndpointHandlers)
      → Prompt building (PromptBuilder — tool schema injection, image/audio extraction)
      → Prompt compaction (PromptCompactor — history truncation, context fitting)
      → Inference (InferenceRunner → InferenceGateway → ServerLlmModelHelper → LiteRT Engine)
      → Tool call detection (SchemaInjectionBridge native calls, ToolCallParser fallback)
      → Response building (PayloadBuilders / ResponseRenderer)
    → HTTP response to client (JSON, SSE stream, or binary)
```

Model-using routes hold a `ModelLifecycle.RequestAdmission` from model selection until
the complete HTTP response is written, including SSE streams. Idle unload therefore cannot
close native state selected by an accepted request. Conversation-cache metadata is claimed
atomically when serialized native preparation begins and published again only after inference
and protocol response processing succeed. Generation ownership prevents delayed streams from
mutating newer state, while full-history/system/sampler checks prevent unsafe reuse; cancellation,
errors, unsupported modalities, and stop-sequence truncation leave the cache invalidated.

## Tool Calling

OlliteRT supports OpenAI-compatible tool calling via two modes:

### Schema Injection (default)

The client sends tools in OpenAI format (`tools` array with JSON Schema parameters). `SchemaInjectionBridge` translates this into the LiteRT LM SDK's native tool calling interface:

1. **Tool specs → ToolProviders** — each OpenAI `ToolSpec` is converted to a LiteRT `ToolProvider` object (name + parameter schema as `JsonObjectSchema`)
2. **Instructions and history → native conversation** — for `/v1/chat/completions`, nonblank per-model prompt text (when enabled) is followed by client `system` and `developer` messages in request order in one native `systemInstruction`, separated by blank lines. Other prior messages are converted to native messages, and the last conversation message becomes the inference input. An instruction-only request also uses its last message as input for compatibility.
3. **Tool result workaround** — `tool` messages (with results), the last ones and those in the history, are formatted into a synthetic user message describing the function return values, because the native tool results of the SDK are not reliable yet. Both use the same text, so a conversation that is built again reads like the live one
4. **Native tool calls → API response** — when the model produces tool calls via the SDK callback (`onMessage` with `toolCalls`), `SchemaInjectionBridge` converts them back to OpenAI `ToolCall` objects (with generated call IDs, serialized arguments)

The SDK handles tool schema formatting internally — tool definitions don't appear in the text prompt.

### Prompt-based fallback

When Schema Injection is disabled, `PromptBuilder` injects tool schemas directly into the conversation text with explicit formatting instructions. `ToolCallParser` then attempts to parse tool calls from the model's raw text output using pattern matching (JSON wrappers, XML tags, Gemma-native format). This mode works with any model but is less reliable since the model must follow the formatting instructions exactly.

For `/v1/chat/completions`, the enabled per-model prompt remains the native `systemInstruction`; client messages, including `system` and `developer`, are rendered into the conversation text, usually with role labels (a single message without a template has no role label). This also applies when there are no tools or `tool_choice` is `none`, even if the schema-injection setting is enabled. No numeric weights or deterministic conflict resolution are applied.

The Anthropic `/v1/messages` endpoint converts its system field to a chat system message and uses this same pipeline. When the request explicitly supplies `system`, it suppresses the per-model prompt. The `/v1/responses` endpoint has a separate prompt pipeline; the chat-specific behavior above does not describe it.

## Android Compatibility

Android 10 and 11 use the same server and LiteRT-LM runtime as later versions.
The app handles Android version differences at the point where it calls the
platform API.

- **Model selection.** `DeviceUtils` reads `Build.SOC_MODEL` on Android 12 and
  later. On Android 10 and 11 it reports an unknown chipset. The catalog keeps
  generic CPU and GPU model options and shows NPU-only models only when it has
  an exact chipset match. Board and hardware names do not substitute for the
  chipset in that decision.
- **Downloads.** `DownloadWorker` provides foreground notification details
  for expedited work on Android 10 and 11, where WorkManager can run the
  download in a foreground service. The app requests the notification
  permission only on Android 13 and later.
  [WorkManager documentation](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work#backwards-compatibility-and-foreground-services)

## Dependencies

| Library | Purpose |
|:--------|:--------|
| **[LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM)** | On-device LLM inference runtime (see [SDK Compatibility](SDK_COMPATIBILITY.md)) |
| **[MediaPipe Tasks Audio](https://github.com/google-ai-edge/mediapipe)** | Speech-to-text and text-to-speech models |
| **[Ktor CIO](https://ktor.io/)** | Coroutine-based HTTP server (CORS, content negotiation, status pages plugins) |
| **[Hilt](https://dagger.dev/hilt/)** | Dependency injection |
| **[Jetpack Compose](https://developer.android.com/compose)** | UI framework (Material 3) |
| **[Room](https://developer.android.com/training/data-storage/room)** | SQLite database for request log persistence |
| **[Proto DataStore](https://developer.android.com/topic/libraries/architecture/datastore)** | Typed key-value storage (settings, benchmarks, imports) |
| **[Protobuf Java Lite](https://protobuf.dev/)** | Serialization format for DataStore schemas |
| **[WorkManager](https://developer.android.com/topic/libraries/architecture/workmanager)** | Background tasks (downloads, update checks, allowlist refresh) |
| **[Coil](https://coil-kt.github.io/coil/)** | Async image loading (model source icons) |
| **[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)** | JSON serialization for API models |
| **[Multiplatform Markdown Renderer](https://github.com/mikepenz/multiplatform-markdown-renderer)** | Markdown rendering in Compose (Material 3) |
| **[Splash Screen](https://developer.android.com/develop/ui/views/launch/splash-screen)** | AndroidX splash screen compatibility |
| **[OSS Licenses](https://developers.google.com/android/guides/opensource)** | Open source license display |
