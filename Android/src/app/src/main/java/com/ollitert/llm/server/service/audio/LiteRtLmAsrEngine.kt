package com.ollitert.llm.server.service.audio

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "LiteRtLmAsrEngine"

/**
 * On-device ASR engine backed by the raw LiteRT-LM Conversation API for `generic_model`
 * ASR bundles — VibeVoice-ASR, Qwen3-ASR, and any future LiteRT-LM speech-recognition model.
 *
 * The input WAV is passed directly to the runtime as a file path via [Content.AudioFile] —
 * exactly like the CLI's [BuildContentList] which expands `[audio:path]` into
 * `{"type":"audio","path":...}`. No decoding, no windowing, no re-encoding.
 *
 * Backend: [accelerator] (per-load `accelerator` field on /v1/server/audio/load, or the
 * model's Accelerator setting) picks the LiteRT-LM backend — CPU, GPU, or NPU — with an
 * automatic CPU fallback when the preferred backend fails to initialize. Null keeps the
 * spec's tuned default ([AudioModelSpec.supportsGpu]). The Qwen3 GPU-corruption bug
 * (google-ai-edge/LiteRT-LM#3684, empty/garbage transcripts on Mali/Adreno) is fixed in
 * the bundled runtime, but GPU stays opt-in until re-validated per device. Uses a dedicated
 * cache directory so it never clobbers the chat engine or MediaPipe ASR cache.
 *
 * The prompt template and sample rate are taken from [AudioModelSpec] so each model can
 * use its own format.
 */
class LiteRtLmAsrEngine(
  private val context: Context,
  private val modelFile: File,
  private val spec: AudioModelSpec,
  private val accelerator: AudioAccelerator? = null,
) : AsrEngine {

  private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "LiteRtLmAsrEngine").apply { isDaemon = true }
  }
  private val engineDispatcher = executor.asCoroutineDispatcher()

  @Volatile private var engine: Engine? = null
  private val inFlight = AtomicBoolean(false)

  @Volatile private var modelName = ""

  /** "gpu", "cpu" or "npu" — which backend [prepare] actually initialized. */
  @Volatile var activeBackendLabel: String = "cpu"
    private set

  override fun prepare() {
    if (engine != null) return
    val cacheDir = File(context.cacheDir, CACHE_DIRECTORY_NAME).apply { mkdirs() }
    modelName = spec.displayName
    var lastError: Throwable? = null
    for ((label, backend) in backendCandidates()) {
      try {
        val candidate = Engine(engineConfig(cacheDir, backend))
        candidate.initialize()
        activeBackendLabel = label
        Log.i(TAG, "LiteRT-LM ASR engine initialized ($label) for $modelName @ ${spec.sampleRateHz}Hz")
        engine = candidate
        return
      } catch (t: Throwable) {
        Log.w(TAG, "$label backend init failed for $modelName — trying next backend", t)
        lastError = t
      }
    }
    throw lastError ?: IllegalStateException("No ASR backend candidates available")
  }

  /**
   * Backend candidates in preference order (label reported via [activeBackendLabel]). An
   * explicit [accelerator] always wins over the spec's supportsGpu; GPU and NPU chains end
   * with CPU so a backend that cannot initialize on this device degrades instead of failing
   * the load. NPU needs the app's native library dir (the runtime's NPU libs), mirroring the
   * chat engine's Accelerator mapping in LiteRtEngineFactory. The audio executor always stays
   * on CPU — same split the chat engine uses.
   */
  private fun backendCandidates(): List<Pair<String, Backend>> {
    val nativeLibDir = context.applicationInfo.nativeLibraryDir
    return when (accelerator) {
      AudioAccelerator.NPU -> listOf(
        "npu" to Backend.NPU(nativeLibraryDir = nativeLibDir),
        "cpu" to Backend.CPU(),
      )
      AudioAccelerator.GPU -> listOf(
        "gpu" to Backend.GPU(),
        "cpu" to Backend.CPU(),
      )
      AudioAccelerator.CPU -> listOf("cpu" to Backend.CPU())
      null -> if (spec.supportsGpu) {
        listOf("gpu" to Backend.GPU(), "cpu" to Backend.CPU())
      } else {
        listOf("cpu" to Backend.CPU())
      }
    }
  }

  private fun engineConfig(cacheDir: File, backend: Backend) = EngineConfig(
    modelPath = modelFile.absolutePath,
    backend = backend,
    visionBackend = null,
    audioBackend = Backend.CPU(),
    maxNumTokens = null,
    cacheDir = cacheDir.absolutePath,
  )

  override suspend fun transcribe(wavBytes: ByteArray): String {
    prepare()
    if (!inFlight.compareAndSet(false, true)) {
      throw IllegalStateException("LiteRT-LM ASR engine is already processing another clip.")
    }
    try {
      return withContext(engineDispatcher) {
        transcribeDirect(wavBytes)
      }
    } finally {
      inFlight.set(false)
    }
  }

  /**
   * Writes the original WAV bytes to a temp file and sends it as a single turn via
   * [Content.AudioFile] — exactly like the CLI's [BuildContentList].
   */
  private suspend fun transcribeDirect(wavBytes: ByteArray): String {
    val eng = engine ?: throw IllegalStateException("LiteRT-LM ASR engine not prepared.")
    val workDir = File(context.cacheDir, "${CACHE_DIRECTORY_NAME}_tmp").apply { mkdirs() }
    val tempWav = File(workDir, "asr_${System.nanoTime()}.wav")
    tempWav.writeBytes(wavBytes)

    // Calculate duration from WAV data size (16-bit PCM mono).
    val dataSize = (wavBytes.size - 44).coerceAtLeast(0)
    val durationSeconds = dataSize / 2.0 / spec.sampleRateHz
    val prompt = spec.promptTemplate.replace("{duration}", String.format("%.2f", durationSeconds))
    Log.i(TAG, "Transcribing: ${wavBytes.size} bytes, ${String.format("%.2f", durationSeconds)}s, prompt: $prompt")

    val conv = eng.createConversation(
      ConversationConfig(
        enableResponseFormat = false,
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
        systemInstruction = null,
        // NOTE: no applyPromptTemplateInSession here — that ConversationConfig knob exists only
        // in the custom 0.20.0-e79d349-raw1 AAR (added to explicitly pass `false` for VibeVoice,
        // since the 0.20.x native default applies the chat template in-session and corrupts
        // generic_model audio input). litertlm 0.19.1 has no such knob and its default behavior
        // is verified correct: vv_clips battery WER 0.056 / 11-12 exact, identical to the raw1
        // build (2026-12-05). If the pin ever moves back to a 0.20.x generation, re-add
        // `applyPromptTemplateInSession = spec.applyPromptTemplate` (raw1 AAR) — do NOT use
        // official 0.20.0/0.20.1 (param absent, VibeVoice audio path unverified there).
        tools = emptyList(),
        initialMessages = emptyList(),
        automaticToolCalling = false,
      ),
    )
    try {
      val contentItems = mutableListOf<Content>(
        Content.AudioFile(tempWav.absolutePath),
      )
      if (prompt.isNotBlank()) {
        contentItems.add(0, Content.Text(prompt))
      }
      val contents = Contents.of(contentItems)
      val deferred = CompletableDeferred<String>()
      val sb = StringBuilder()
      conv.sendMessageAsync(
        contents,
        object : MessageCallback {
          override fun onMessage(message: Message) {
            sb.append(message.toString())
          }
          override fun onDone() {
            deferred.complete(sb.toString())
          }
          override fun onError(throwable: Throwable) {
            deferred.completeExceptionally(throwable)
          }
        },
      )
      val result = withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { deferred.await() }
        ?: throw IllegalStateException("ASR transcription timed out after ${RESPONSE_TIMEOUT_MS}ms")
      Log.i(TAG, "Raw result: $result")
      return cleanResult(result)
    } finally {
      runCatching { conv.close() }.onFailure { Log.w(TAG, "Conversation close failed", it) }
      runCatching { tempWav.delete() }
    }
  }

  /** Strips model-specific output wrappers from the raw result. */
  private fun cleanResult(result: String): String {
    var text = result
    // Qwen3-ASR: "language English<asr_text>transcript</asr_text>"
    text = QWEN_LANG_PREFIX.matcher(text).replaceAll("")
    text = QWEN_ASR_TAG.matcher(text).replaceAll("")
    text = QWEN_ASR_CLOSE_TAG.matcher(text).replaceAll("")
    // VibeVoice: "Speaker 0: …" and "[Lyric]", "[Music]", etc.
    text = SPEAKER_PREFIX_PATTERN.matcher(text).replaceAll("")
    text = BRACKET_TAG_PATTERN.matcher(text).replaceAll("")
    return text.trim()
  }

  override fun close() {
    val e = engine
    engine = null
    runCatching { e?.close() }.onFailure { Log.w(TAG, "Engine close failed", it) }
    runCatching { executor.shutdown() }.onFailure { Log.w(TAG, "Executor close failed", it) }
  }

  companion object {
    const val CACHE_DIRECTORY_NAME = "litertlm_asr_cache"

    private const val RESPONSE_TIMEOUT_MS = 60_000L

    /** The model prefixes each answer with a speaker label ("Speaker 0: …") — strip it. */
    private val SPEAKER_PREFIX_PATTERN = Pattern.compile("Speaker\\s*\\d+\\s*:?")

    /** The model also emits bracketed audio tags ("[Lyric]", "[Music]", …) — strip those too. */
    private val BRACKET_TAG_PATTERN = Pattern.compile("\\[[A-Za-z]+\\]")

    /** Qwen3-ASR: "language English" prefix. */
    private val QWEN_LANG_PREFIX = Pattern.compile("^language\\s+\\w+", Pattern.CASE_INSENSITIVE)

    /** Qwen3-ASR: <asr_text> opening tag. */
    private val QWEN_ASR_TAG = Pattern.compile("<asr_text>")

    /** Qwen3-ASR: </asr_text> closing tag. */
    private val QWEN_ASR_CLOSE_TAG = Pattern.compile("</asr_text>")
  }
}
