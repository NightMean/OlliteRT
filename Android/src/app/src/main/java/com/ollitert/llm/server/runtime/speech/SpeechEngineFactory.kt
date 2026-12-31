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

package com.ollitert.llm.server.runtime.speech

import android.content.Context
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber.AudioTranscriberOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.ollitert.llm.server.common.AppStateException
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.configSpeed
import com.ollitert.llm.server.data.prefs.configVoice
import com.ollitert.llm.server.data.storage.runtimeCachePrefix
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.runtime.CpuWeightCache
import com.ollitert.llm.server.runtime.LiteRtEngineFactory
import com.ollitert.llm.server.runtime.NonChatModelLoader
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** Loads speech models. */
internal object SpeechEngineFactory {
  private const val TAG = "OlliteRT.SpeechEngine"
  private const val TEST_TEXT = "Test."

  /**
   * One second of a quiet tone. The runtime loads the main part of the model only for audio that is
   * not silent, and its own warm-up does not do that. A problem would show only at the first request.
   */
  private val TEST_TONE = FloatArray(SPEECH_INPUT_RATE_HZ) { 0.3f * sin(it * 2 * PI * 440 / SPEECH_INPUT_RATE_HZ).toFloat() }

  /** The engine needs a language for texts without a voice. A voice uses its own language. */
  private const val DEFAULT_LOCALE = "en-US"

  /** See [NonChatModelLoader.load]. */
  fun loadSpeechToText(context: Context, model: Model, onCpuFallback: () -> Unit): String =
    load(context, model, "Speech-to-text engine", onCpuFallback) { modelFile, cacheDir, accelerator ->
      val transcriber = NonChatModelLoader.createEngine(
        TAG, "speech-to-text engine", accelerator,
        setup = describe(modelFile, accelerator),
        open = {
          val options = AudioTranscriberOptions.builder()
            .setBaseOptions(baseOptions(modelFile, accelerator))
            .setSampleRateHz(SPEECH_INPUT_RATE_HZ)
            .setEnableInterimResults(false)
          cacheDir?.let { options.setCacheDir(it.path) }
          MediaPipeTranscriber(AudioTranscriber.createFromOptions(context, options.build()))
        },
        test = {
          it.transcribe(TEST_TONE)
          "tested with a tone"
        },
      )
      SpeechToTextInstance(transcriber)
    }

  /** See [NonChatModelLoader.load]. */
  fun loadTextToSpeech(context: Context, model: Model, onCpuFallback: () -> Unit): String =
    load(context, model, "Text-to-speech engine", onCpuFallback) { modelFile, cacheDir, accelerator ->
      fun open(speed: Float, test: (SpeechSynthesizer) -> String): SpeechSynthesizer = NonChatModelLoader.createEngine(
        TAG, "text-to-speech engine", accelerator,
        setup = "${describe(modelFile, accelerator)}, speed=$speed",
        open = {
          MediaPipeSynthesizer(
            TextToSpeech.create(
              TextToSpeechOptions(
                baseOptions = baseOptions(modelFile, accelerator),
                defaultLocale = DEFAULT_LOCALE,
                speakingRate = speed,
                cacheDirectory = cacheDir?.path.orEmpty(),
              ),
            ),
          )
        },
        test = test,
      )

      val speed = model.configValues.configSpeed() ?: DEFAULT_SPEECH_SPEED
      var voice: String? = null
      val first = open(speed) { synthesizer ->
        voice = model.configValues.configVoice()?.takeIf { id -> synthesizer.voices.any { it.id == id } }
        val audio = synthesizer.speak(TEST_TEXT, voice) { false }
        if (audio.isSilent) throw AppStateException("The test text gives no usable audio on $accelerator")
        "${synthesizer.voices.size} voices"
      }
      // Without a test, because a client waits for the new speed.
      TextToSpeechInstance(first, speed, voice) { newSpeed -> open(newSpeed) { "speed $newSpeed" } }
    }

  private fun load(
    context: Context,
    model: Model,
    name: String,
    onCpuFallback: () -> Unit,
    create: (modelFile: File, cacheDir: File?, accelerator: String) -> Any,
  ): String {
    LiteRtEngineFactory.validateModelFile(context, model)?.let { return NonChatModelLoader.refuse(TAG, model, it) }
    val modelFile = File(model.getPath(context = context))
    val cacheDir = cacheDirOf(modelFile)
    return NonChatModelLoader.loadWithCpuFallback(context, model, TAG, name, onCpuFallback) { accelerator ->
      CpuWeightCache.speechStorageError(context, accelerator, modelFile, cacheDir)
        ?.let { return@loadWithCpuFallback NonChatModelLoader.refuse(TAG, model, it) }
      model.instance = create(modelFile, cacheDir, accelerator)
      null
    }
  }

  /**
   * An own directory, because the runtime does not start the names of its caches with the name of the
   * model file. Nothing would then delete the caches together with an imported model.
   */
  internal fun cacheDirOf(modelFile: File): File? {
    val directory = File(modelFile.parentFile ?: return null, "${runtimeCachePrefix(modelFile)}.speech")
    if (directory.isDirectory || directory.mkdirs()) return directory
    Log.w(TAG, "Could not create the cache directory. The runtime chooses its own place")
    return null
  }

  private fun baseOptions(modelFile: File, accelerator: String): BaseOptions = BaseOptions.builder()
    .setModelAssetPath(modelFile.path)
    .setDelegate(if (accelerator == Accelerator.GPU.label) Delegate.GPU else Delegate.CPU)
    .build()

  private fun describe(modelFile: File, accelerator: String) =
    "${modelFile.name} (${modelFile.length()} bytes), accelerator=$accelerator"
}
