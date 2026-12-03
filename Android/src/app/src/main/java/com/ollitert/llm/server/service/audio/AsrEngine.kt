package com.ollitert.llm.server.service.audio

/**
 * Unified interface for an on-device ASR engine. Implementations are mutually exclusive and
 * loaded one at a time by [AudioServiceManager] (via [loadAsr]).
 *
 * Implementations are stateful — one clip at a time. Concurrent callers must serialize through
 * [AudioServiceManager].
 */
interface AsrEngine : AutoCloseable {

  /** Prepares the engine (loads weights / initializes backends). Idempotent. */
  fun prepare()

  /**
   * Transcribes a 16-bit PCM WAV clip (mono or stereo, any source rate) and returns the final
   * transcript. Each engine owns its own decode + sample-rate conversion (Parakeet/Qwen3 = 16 kHz,
   * VibeVoice = 24 kHz), so the caller passes the raw WAV bytes through unmodified.
   * Must be called after [prepare]. One clip at a time.
   */
  suspend fun transcribe(wavBytes: ByteArray): String
}
