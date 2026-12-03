package com.ollitert.llm.server.service.audio

/** Which native backend an ASR model uses. */
enum class AsrEngineType {
  /** LiteRT-LM AAR Conversation API (VibeVoice, Qwen3-ASR, etc.). */
  LITERTLM,
  /** MediaPipe AudioTranscriber Omni (Parakeet TDT). */
  MEDIAPIPE,
}
