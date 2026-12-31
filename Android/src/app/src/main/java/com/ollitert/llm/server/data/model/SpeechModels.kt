/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ollitert.llm.server.data.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.util.Locale

internal const val DEFAULT_SPEECH_SPEED = 1f

/** The limits of the OpenAI API. */
internal const val MIN_SPEECH_SPEED = 0.25f
internal const val MAX_SPEECH_SPEED = 4f

/** A voice of a text-to-speech model. It speaks only one language. */
@Immutable
data class Voice(
  /** The name that a client sends. */
  val id: String,
  /** A language tag such as "en-US", or empty if it is not known. */
  val language: String = "",
)

/** The ID without the letters that stand for the language and for female or male. */
val Voice.name: String
  get() = (if (KOKORO_VOICE.matches(id)) id.substringAfter('_') else id).replaceFirstChar { it.uppercase(Locale.ROOT) }

/** Null if the ID does not tell it. */
val Voice.isFemale: Boolean? get() = if (KOKORO_VOICE.matches(id)) id[1] == 'f' else null

/** The part of a model list entry that makes it a speech-to-text model. */
@Serializable
data class SpeechToTextInfo(
  /** Language tags such as "en". */
  val languages: List<String> = emptyList(),
)

/** The part of a model list entry that makes it a text-to-speech model. */
@Serializable
data class TextToSpeechInfo(
  /** The voice IDs of each language tag. An empty tag stands for an unknown language. */
  val voices: Map<String, List<String>> = emptyMap(),
) {
  fun toVoices(): List<Voice> = voices.flatMap { (language, ids) -> ids.map { Voice(it, language.trim()) } }.distinctBy { it.id }

  companion object {
    fun of(voices: List<Voice>) = TextToSpeechInfo(voices.groupBy({ it.language }, { it.id }))
  }
}

internal fun List<Voice>.languages(): List<String> = map { it.language }.filter { it.isNotEmpty() }.distinct()

/** What the user hears if neither the user nor the model list chose a voice. */
internal fun defaultVoiceOf(voices: List<Voice>, wanted: String? = null): String {
  fun id(name: String?) = voices.firstOrNull { it.id == name }?.id
  return id(wanted) ?: id(KOKORO_DEFAULT_VOICE) ?: voices.firstOrNull()?.id.orEmpty()
}

/** The language of a voice that a file names without its language. Empty if the voice is not known. */
internal fun knownVoiceLanguage(id: String): String =
  if (KOKORO_VOICE.matches(id)) KOKORO_LANGUAGES[id.first()].orEmpty()
  else OTHER_VOICES.entries.firstOrNull { id in it.value }?.key.orEmpty()

/** Kokoro voices start with one letter for the language and one for female or male, as in "af_heart". */
internal val KOKORO_VOICE = Regex("[a-z][fm]_[a-z0-9]+")

private const val KOKORO_DEFAULT_VOICE = "af_heart"

private val KOKORO_LANGUAGES = mapOf(
  'a' to "en-US", 'b' to "en-GB", 'e' to "es", 'f' to "fr", 'h' to "hi", 'i' to "it", 'j' to "ja", 'p' to "pt-BR", 'z' to "zh-CN",
)

/** The voices of PocketTTS and Phonon. */
private val OTHER_VOICES = mapOf(
  "en-US" to setOf(
    "alba", "marius", "javert", "jean", "fantine", "cosette", "eponine", "azelma",
    "freya", "claire", "lukas", "sofia", "lucas",
  ),
  "fr" to setOf("estelle"),
  "de" to setOf("juergen"),
  "es" to setOf("lola"),
  "it" to setOf("giovanni"),
  "pt-BR" to setOf("rafael"),
  "nl" to setOf("daan"),
)
