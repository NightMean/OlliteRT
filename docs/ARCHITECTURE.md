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
- [Android Compatibility Boundary](#android-compatibility-boundary)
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
├── common/          # Logic shared by ≥2 layers (error suggestions, SemVer,
│                    #   server lifecycle state machine, metrics)
├── data/            # Persistence layer
│   ├── repository/  # Repository-facing interfaces + Default implementations
│   └── db/          # Room database, DAOs, log persistence
├── di/              # Hilt dependency injection modules + dispatcher qualifiers
├── runtime/         # LiteRT SDK bridge (ServerLlmModelHelper, GPU probe)
├── service/         # Foreground service, HTTP server, request handling, inference
│   └── formats/ http/ inference/ routes/
├── ui/              # Feature-first presentation layer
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
└── worker/          # Background work (downloads, update checks, allowlist refresh)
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
| `KtorServer.kt` | Ktor CIO HTTP server — routing, CORS plugin, bearer auth, response dispatch |
| `routes/ServerControlRoutes.kt` | Protected Ktor routes for server lifecycle and configuration control |
| `http/ServerControlHandler.kt` | Validates and applies `/v1/server/*` lifecycle and configuration requests |
| `KtorRequestAdapter.kt` | Adapts Ktor `ApplicationCall` to the internal request model |
| `KtorSseWriter.kt` | SSE streaming writer — wraps Ktor's `Writer` from `respondTextWriter` |
| `SseWriter.kt` | SSE writer interface — abstracts streaming output for testability |
| `HttpResponse.kt` | Sealed class for response types (JSON, Binary, PlainText, SSE) |
| `RouteResolver.kt` | URL → handler mapping for all endpoints |
| `EndpointHandlers.kt` | Inference API endpoints (`/v1/chat/completions`, `/v1/completions`, `/v1/responses`) |
| `InferenceRequest.kt` | Internal request data class — wraps prompt, images, audio, config for inference |
| `InferenceRunner.kt` | Inference execution — streaming, non-streaming, tool call detection |
| `InferenceGateway.kt` | Per-request terminal ownership, serialized native dispatch, cancellation, timeout, and recovery |
| `RequestCancellationBridge.kt` | Race-safe handoff from UI cancellation to the exact inference request |
| `ConversationCachePublication.kt` | Success-only publication of reusable conversation history |
| `PayloadBuilders.kt` | JSON response construction (health, models, server info, configuration) |
| `ResponseRenderer.kt` | Renders LLM responses to JSON with capabilities metadata |
| `FinishReason.kt` | Infers finish reason (`stop`, `length`, `tool_calls`) from token counts |
| `ApiModels.kt` | Kotlin data classes for OpenAI API request/response format |
| `AudioTranscriptionHandler.kt` | Audio transcription endpoint (`/v1/audio/transcriptions`) |
| `TranscriptionFormatter.kt` | Formats transcription output (json, text, verbose_json) |
| `AudioPreprocessor.kt` | Audio format detection and stereo-to-mono downmix |
| `SchemaInjectionBridge.kt` | SDK tool schema injection — converts OpenAI tool specs to LiteRT `ToolProvider`, builds native `Message` history, converts native `ToolCall` objects back to API format |
| `ToolCallParser.kt` | Fallback text-based [tool call](TROUBLESHOOTING.md#tool-calling-experimental) detection — 5 single-call patterns (`tool_call` wrapper, `<tool_call>` XML, native Gemma `<\|tool_call>`, `function` wrapper, bare `name`+`arguments` JSON) and 3 multi-call patterns (multiple XML blocks, multiple Gemma blocks, JSON array) |
| `PromptBuilder.kt` | Prompt building, tool schema injection (prompt-based fallback), image/audio extraction, tool_choice resolution |
| `PromptCompactor.kt` | Context window overflow handling |
| `PrometheusRenderer.kt` | Prometheus `/metrics` exposition format |
| `ModelLifecycle.kt` | Model load/unload/reload, request admission, keep-alive idle timeout |
| `ModelFactory.kt` | Builds `Model` instances from allowlist and imported sources |
| `AllowlistLoader.kt` | Loads and caches the allowed model list |
| `NotificationHelper.kt` | Foreground notification building |
| `BridgeUtils.kt` | Utility functions for ID generation, model normalization, authorization, SSE escaping, and base64 compaction |
| `TokenEstimation.kt` | Estimates token count from character length |
| `ServerMetrics.kt` | Singleton metrics accumulator (counters, gauges, timing) |
| `RequestLogStore.kt` | In-memory log store for the Logs screen |
| `BootReceiver.kt` | Auto-starts the server on device boot if configured |
| `CopyUrlReceiver.kt` | Copies server endpoint URL to clipboard from notification |

### Runtime Layer (`runtime/`)

| File | Responsibility |
|:-----|:---------------|
| `ServerLlmModelHelper.kt` | Bridge to LiteRT LM SDK — model initialization, inference, cleanup, conversation management. Type aliases for inference callbacks |

### Data Layer (`data/`)

| File | Responsibility |
|:-----|:---------------|
| `Model.kt` | Model data class with config, capabilities, state |
| `Config.kt` | Per-model inference config keys, types, and defaults |
| `Consts.kt` | Shared constants (WorkManager keys, UI dimensions, storage thresholds) |
| `Types.kt` | Enums for hardware accelerators (CPU, GPU, NPU) |
| `Repository.kt` | Repository data class with proto serialization — represents a model source |
| `RepositoryManager.kt` | Coordinates multiple model sources — per-source allowlist loading, deduplication, CRUD |
| `ModelAllowlist.kt` | Data classes for model allowlist definitions — see [JSON schema](MODEL_ALLOWLIST_SCHEMA.md) |
| `ModelAllowlistJson.kt` | JSON parser for model allowlist |
| `ModelBadge.kt` | Badge sealed class (`BestOverall`, `New`, `Fastest`, `Other`) |
| `ModelStorageUtils.kt` | Temp file cleanup and storage requirement checks |
| `RepositoryNameFallback.kt` | Derives human-readable names for model sources when metadata is unavailable |
| `BoundedHttpFetcher.kt` | Size-limited HTTP fetcher for model source JSON (10 MB cap) |
| `ServerPrefs.kt` | SharedPreferences accessor for server config and user-provided tokens |
| `ProtoDataStoreRepository.kt` | Interface for persisting structured user data (imported models, benchmarks, model sources, onboarding) to Proto DataStore |
| `DownloadRepository.kt` | Manages model downloads with progress tracking |
| `SettingsSerializer.kt` | Proto DataStore serializer for user settings |
| `BenchmarkResultsSerializer.kt` | Proto DataStore serializer for benchmark results |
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

Requests are processed one at a time. The inference lock serializes all model interactions.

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
3. **Tool result workaround** — when the last messages are `assistant` (with tool_calls) followed by `tool` (with results), these are formatted into a synthetic user message describing the function return values, because the SDK doesn't support multi-turn tool result injection directly
4. **Native tool calls → API response** — when the model produces tool calls via the SDK callback (`onMessage` with `toolCalls`), `SchemaInjectionBridge` converts them back to OpenAI `ToolCall` objects (with generated call IDs, serialized arguments)

The SDK handles tool schema formatting internally — tool definitions don't appear in the text prompt.

### Prompt-based fallback

When Schema Injection is disabled, `PromptBuilder` injects tool schemas directly into the conversation text with explicit formatting instructions. `ToolCallParser` then attempts to parse tool calls from the model's raw text output using pattern matching (JSON wrappers, XML tags, Gemma-native format). This mode works with any model but is less reliable since the model must follow the formatting instructions exactly.

For `/v1/chat/completions`, the enabled per-model prompt remains the native `systemInstruction`; client messages, including `system` and `developer`, are rendered into the conversation text, usually with role labels (a single message without a template has no role label). This also applies when there are no tools or `tool_choice` is `none`, even if the schema-injection setting is enabled. No numeric weights or deterministic conflict resolution are applied.

The Anthropic `/v1/messages` endpoint converts its system field to a chat system message and uses this same pipeline. When the request explicitly supplies `system`, it suppresses the per-model prompt. The `/v1/responses` endpoint has a separate prompt pipeline; the chat-specific behavior above does not describe it.

## Android Compatibility Boundary

Android 10 (API 29) is the minimum. Android 10 and 11 support is experimental.
The app builds with `compileSdk=36` and `targetSdk=35` and packages the
official ARM64 inference runtime.

- `common/DeviceUtils.kt` is the single SoC lookup. It reads `Build.SOC_MODEL`
  only on API 31+, otherwise returns `Build.UNKNOWN`. `data/prefs/Consts.kt`
  re-exports that value for existing callers.
- `data/allowlist/ModelAllowlist.kt` uses the identifier for exact per-SoC file
  overrides, while `ui/modelmanager/AllowlistLoadCoordinator.kt` filters
  unmatched NPU-only models. Unknown metadata keeps generic CPU/GPU artifacts;
  `Build.HARDWARE` and `Build.BOARD` are not treated as SoC identifiers.
- `runtime/GpuAvailability.kt` uses the same guarded identifier in diagnostics.
  Its OpenCL probe checks driver access. `LiteRtEngineFactory.kt` selects
  model-dependent CPU fallback when available.
- The floating monitor uses full display bounds from its window manager on
  Android 10. Update notifications use the platform's installer-of-record
  lookup for the current Android version.
- Splash screens use AndroidX compatibility APIs. Notification permissions,
  newer memory APIs, and newer foreground-service behavior retain their SDK
  guards. `DownloadWorker.getForegroundInfo()` supplies the notification needed
  for expedited WorkManager downloads before Android 12.

[Instrumented tests](BUILDING.md#automated-coverage) cover platform integration
on API 29 through 37.
Use the [physical-device checklist](BUILDING.md#physical-device-acceptance-checklist)
before claiming support for a device/backend.

## Dependencies

| Library | Purpose |
|:--------|:--------|
| **[LiteRT LM](https://github.com/google-ai-edge/LiteRT-LM)** | On-device LLM inference runtime (see [SDK Compatibility](SDK_COMPATIBILITY.md)) |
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
| **[Splash Screen](https://developer.android.com/develop/ui/views/launch/splash-screen)** | AndroidX splash screen compatibility, including Android 11 |
| **[OSS Licenses](https://developers.google.com/android/guides/opensource)** | Open source license display |
