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

private const val TAG = "VibeVoiceAsrEngine"

/**
 * On-device ASR engine backed by the raw LiteRT-LM Conversation API (CPU) for the
 * VibeVoice-ASR-Streaming model — a `generic_model`, not a MediaPipe AudioTranscriber Omni
 * bundle (which is what Parakeet / Qwen3 use).
 *
 * The input WAV is passed directly to the runtime as a file path via [Content.AudioFile] —
 * exactly like the CLI's [BuildContentList] which expands `[audio:path]` into
 * `{"type":"audio","path":...}`. No decoding, no windowing, no re-encoding. The CLI
 * transcribes at WER 0.0 with this exact path; the previous windowing + re-encode approach
 * corrupted the audio and produced empty or hallucinated output.
 *
 * CPU-only by design (the GPU delegate corrupts/empty output for this bundle — see LiteRT-LM
 * #3684 and the Qwen3 A/B). Uses a dedicated cache directory so it never clobbers the chat
 * engine or MediaPipe ASR cache.
 */
class VibeVoiceAsrEngine(
  private val context: Context,
  private val modelFile: File,
  private val spec: AudioModelSpec,
) : AsrEngine {

  private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "VibeVoiceAsrEngine").apply { isDaemon = true }
  }
  private val engineDispatcher = executor.asCoroutineDispatcher()

  @Volatile private var engine: Engine? = null
  private val inFlight = AtomicBoolean(false)

  @Volatile private var modelName = ""

  override fun prepare() {
    if (engine != null) return
    val cacheDir = File(context.cacheDir, CACHE_DIRECTORY_NAME).apply { mkdirs() }
    val config = EngineConfig(
      modelPath = modelFile.absolutePath,
      backend = Backend.CPU(),
      visionBackend = null,
      audioBackend = Backend.CPU(),
      // Use the MODEL's default KV-cache size (null), matching the CLI which does not set
      // --max_num_tokens.
      maxNumTokens = null,
      cacheDir = cacheDir.absolutePath,
    )
    val e = Engine(config)
    e.initialize()
    engine = e
    modelName = spec.displayName
    Log.i(TAG, "VibeVoice engine initialized (CPU) for $modelName")
  }

  /**
   * Transcribes [wavBytes] by writing the original WAV to a temp file and sending it as a
   * single turn via [Content.AudioFile] — matching the CLI's exact content list.
   */
  override suspend fun transcribe(wavBytes: ByteArray): String {
    prepare()
    if (!inFlight.compareAndSet(false, true)) {
      throw IllegalStateException("VibeVoice ASR engine is already processing another clip.")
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
   * No decoding, no windowing, no re-encoding.
   */
  private suspend fun transcribeDirect(wavBytes: ByteArray): String {
    val eng = engine ?: throw IllegalStateException("VibeVoice ASR engine not prepared.")
    val workDir = File(context.cacheDir, "${CACHE_DIRECTORY_NAME}_tmp").apply { mkdirs() }
    val tempWav = File(workDir, "vb_${System.nanoTime()}.wav")
    tempWav.writeBytes(wavBytes)
    // Calculate duration from WAV data size (16-bit PCM mono 24kHz).
    val dataSize = (wavBytes.size - 44).coerceAtLeast(0)
    val durationSeconds = dataSize / 2.0 / SAMPLE_RATE_HZ
    val prompt = "This is a ${String.format("%.2f", durationSeconds)} seconds audio, please transcribe it."
    Log.i(TAG, "Transcribing: ${wavBytes.size} bytes, ${String.format("%.2f", durationSeconds)}s")
    val conv = eng.createConversation(
      ConversationConfig(
        enableResponseFormat = false,
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
        systemInstruction = null,
        applyPromptTemplateInSession = false,
        tools = emptyList(),
        initialMessages = emptyList(),
        automaticToolCalling = false,
      ),
    )
    try {
      val contents = Contents.of(
        listOf(
          Content.Text(prompt),
          Content.AudioFile(tempWav.absolutePath),
        ),
      )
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
        ?: throw IllegalStateException("VibeVoice transcription timed out after ${RESPONSE_TIMEOUT_MS}ms")
      Log.i(TAG, "Raw result: $result")
      return SPEAKER_PREFIX_PATTERN.matcher(result)
        .replaceAll("")
        .let { BRACKET_TAG_PATTERN.matcher(it).replaceAll("") }
        .trim()
    } finally {
      runCatching { conv.close() }.onFailure { Log.w(TAG, "VibeVoice conversation close failed", it) }
      runCatching { tempWav.delete() }
    }
  }

  override fun close() {
    val e = engine
    engine = null
    runCatching { e?.close() }.onFailure { Log.w(TAG, "VibeVoice engine close failed", it) }
    runCatching { executor.shutdown() }.onFailure { Log.w(TAG, "VibeVoice executor close failed", it) }
  }

  companion object {
    const val CACHE_DIRECTORY_NAME = "litertlm_vibevoice_cache"

    /** The model's fixed input sample rate — 24 kHz, NOT the 16 kHz the MediaPipe ASR path uses. */
    const val SAMPLE_RATE_HZ = 24_000

    const val MODEL_ID = "vibevoice-asr-streaming-1.5b"

    private const val RESPONSE_TIMEOUT_MS = 60_000L

    /** The model prefixes each answer with a speaker label ("Speaker 0: …") — strip it. */
    private val SPEAKER_PREFIX_PATTERN = Pattern.compile("Speaker\\s*\\d+\\s*:?")

    /** The model also emits bracketed audio tags ("[Lyric]", "[Music]", …) — strip those too. */
    private val BRACKET_TAG_PATTERN = Pattern.compile("\\[[A-Za-z]+\\]")
  }
}
