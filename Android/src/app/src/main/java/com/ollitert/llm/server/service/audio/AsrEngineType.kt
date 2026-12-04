package com.ollitert.llm.server.service.audio

/** Which native backend an ASR model uses. */
enum class AsrEngineType {
  /** LiteRT-LM AAR Conversation API (VibeVoice, Qwen3-ASR, etc.). */
  LITERTLM,
  /** MediaPipe AudioTranscriber Omni (Parakeet TDT). */
  MEDIAPIPE,
  /**
   * Infer from the bundle at load time: LiteRT-LM when the flatbuffer header parses
   * (ModelInfo.from succeeds) AND declares an audio input modality; MediaPipe otherwise
   * (failed parse, OR parseable-but-no-audio-modality — e.g. the Parakeet TDT Omni
   * bundle, on which the Conversation API cannot create an engine). Used by dynamic
   * (imported) models whose ingest config leaves the engine on "auto".
   */
  AUTO,
}
