/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.data.prefs
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.MAX_SPEECH_SPEED
import com.ollitert.llm.server.data.model.MIN_SPEECH_SPEED
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.model.isNpuOnly
import com.ollitert.llm.server.data.model.Model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import com.ollitert.llm.server.R
import kotlin.math.abs

/** The data types of configuration values. */
enum class ValueType {
  INT,
  FLOAT,
  STRING,
  BOOLEAN,
}

@Immutable
data class ConfigKey(val id: String, val label: String, @param:StringRes val labelResId: Int)

object ConfigKeys {
  val MAX_TOKENS = ConfigKey("max_tokens", "Max tokens", R.string.config_label_max_tokens)
  val VECTOR_SIZE = ConfigKey("vector_size", "Vector size", R.string.config_label_vector_size)
  val VOICE = ConfigKey("voice", "Default voice", R.string.config_label_voice)
  val SPEED = ConfigKey("speed", "Default speed", R.string.config_label_speed)
  val TOPK = ConfigKey("topk", "TopK", R.string.config_label_topk)
  val TOPP = ConfigKey("topp", "TopP", R.string.config_label_topp)
  val TEMPERATURE = ConfigKey("temperature", "Temperature", R.string.config_label_temperature)
  val DEFAULT_MAX_TOKENS = ConfigKey("default_max_tokens", "Default max tokens", R.string.config_label_default_max_tokens)
  val DEFAULT_TOPK = ConfigKey("default_topk", "Default TopK", R.string.config_label_default_topk)
  val DEFAULT_TOPP = ConfigKey("default_topp", "Default TopP", R.string.config_label_default_topp)
  val DEFAULT_TEMPERATURE = ConfigKey("default_temperature", "Default temperature", R.string.config_label_default_temperature)
  val SUPPORT_IMAGE = ConfigKey("support_image", "Support image", R.string.config_label_support_image)
  val SUPPORT_AUDIO = ConfigKey("support_audio", "Support audio", R.string.config_label_support_audio)
  val SUPPORT_THINKING = ConfigKey("support_thinking", "Support thinking", R.string.config_label_support_thinking)
  val SUPPORT_TOOLS = ConfigKey("support_tools", "Support tools", R.string.config_label_support_tools)
  val SUPPORT_SPECULATIVE_DECODING = ConfigKey("support_speculative_decoding", "Support speculative decoding", R.string.config_label_support_speculative_decoding)
  val ENABLE_THINKING = ConfigKey("enable_thinking", "Enable thinking", R.string.config_label_enable_thinking)
  val THINKING_BUDGET = ConfigKey("thinking_budget", "Thinking budget", R.string.config_label_thinking_budget)
  val ENABLE_SPECULATIVE_DECODING = ConfigKey("enable_speculative_decoding", "Speculative decoding", R.string.config_label_enable_speculative_decoding)
  val ACCELERATOR = ConfigKey("accelerator", "Accelerator", R.string.config_label_accelerator)
  val VISION_ACCELERATOR = ConfigKey("vision_accelerator", "Vision accelerator", R.string.config_label_vision_accelerator)
  val COMPATIBLE_ACCELERATORS = ConfigKey("compatible_accelerators", "Compatible accelerators", R.string.config_label_compatible_accelerators)
  val NAME = ConfigKey("name", "Name", R.string.config_label_name)
  val MODEL_TYPE = ConfigKey("model_type", "Model type", R.string.config_label_model_type)
  val PREFILL_TOKENS = ConfigKey("prefill_tokens", "Prefill tokens", R.string.config_label_prefill_tokens)
  val DECODE_TOKENS = ConfigKey("decode_tokens", "Decode tokens", R.string.config_label_decode_tokens)
  val NUMBER_OF_RUNS = ConfigKey("number_of_runs", "Number of runs", R.string.config_label_number_of_runs)
}

/** Internal per-request sampler key. Not persisted or shown in model settings. */
const val SAMPLER_SEED_CONFIG_KEY = "seed"

/** Read [ConfigKeys.MAX_TOKENS] from a config values map as [Int], or null if absent/non-numeric. */
fun Map<String, Any>.maxTokensInt(): Int? = maxTokensLong()?.toInt()

/** Read [ConfigKeys.MAX_TOKENS] from a config values map as [Long], or null if absent/non-numeric. */
fun Map<String, Any>.maxTokensLong(): Long? = when (val value = this[ConfigKeys.MAX_TOKENS.id]) {
  is Number -> value.toLong()
  // A model without a known context limit has a [LabelConfig], which keeps the number as text.
  is String -> value.toLongOrNull()
  else -> null
}

/** Read [ConfigKeys.VECTOR_SIZE] as [Int], or null if absent/non-numeric. */
fun Map<String, Any>.vectorSizeInt(): Int? = (this[ConfigKeys.VECTOR_SIZE.id] as? Number)?.toInt()

/** Read [ConfigKeys.VOICE], or null if absent. */
fun Map<String, Any>.configVoice(): String? = (this[ConfigKeys.VOICE.id] as? String)?.takeIf { it.isNotEmpty() }

/** Read [ConfigKeys.SPEED] as [Float], or null if absent/non-numeric. */
fun Map<String, Any>.configSpeed(): Float? = (this[ConfigKeys.SPEED.id] as? Number)?.toFloat()

/** Read [ConfigKeys.TEMPERATURE] as [Float], or null if absent/non-numeric. */
fun Map<String, Any>.configTemperature(): Float? =
  (this[ConfigKeys.TEMPERATURE.id] as? Number)?.toFloat()

/** Read [ConfigKeys.TOPK] as [Int], or null if absent/non-numeric. */
fun Map<String, Any>.configTopK(): Int? =
  (this[ConfigKeys.TOPK.id] as? Number)?.toInt()

/** Read [ConfigKeys.TOPP] as [Float], or null if absent/non-numeric. */
fun Map<String, Any>.configTopP(): Float? =
  (this[ConfigKeys.TOPP.id] as? Number)?.toFloat()

/** Read [ConfigKeys.ENABLE_THINKING] as [Boolean], or null if absent/non-boolean. */
fun Map<String, Any>.configThinkingEnabled(): Boolean? =
  this[ConfigKeys.ENABLE_THINKING.id] as? Boolean

/** Read [ConfigKeys.THINKING_BUDGET] as [Int], or null if absent/non-numeric. */
fun Map<String, Any>.thinkingBudgetTokens(): Int? =
  (this[ConfigKeys.THINKING_BUDGET.id] as? Number)?.toInt()

/** Default and bounds for [ConfigKeys.THINKING_BUDGET] across UI and API surfaces. */
const val DEFAULT_THINKING_BUDGET_TOKENS = 1024
const val MIN_THINKING_BUDGET_TOKENS = 128
const val MAX_THINKING_BUDGET_TOKENS = 32_000

/** Read [ConfigKeys.ENABLE_SPECULATIVE_DECODING] as [Boolean], or null if absent/non-boolean. */
fun Map<String, Any>.configSpeculativeDecodingEnabled(): Boolean? =
  this[ConfigKeys.ENABLE_SPECULATIVE_DECODING.id] as? Boolean

/**
 * Base class for configuration settings.
 *
 * @param key The unique key for the configuration setting.
 * @param defaultValue The default value for the configuration setting.
 * @param valueType The data type of the configuration value.
 * @param needReinitialization Indicates whether the model needs to be reinitialized after changing
 *   this config.
 */
@Stable
open class Config(
  open val key: ConfigKey,
  open val defaultValue: Any,
  open val valueType: ValueType,
  // Changes on any configs with this field set to true will automatically trigger a model
  // re-initialization.
  open val needReinitialization: Boolean = true,
  open val requiresModelUpdate: Boolean = false,
) {
  var subtitle: String? = null
  var enabled: Boolean = true
}

/** Configuration setting for a label. */
class LabelConfig(override val key: ConfigKey, override val defaultValue: String = "") :
  Config(
    key = key,
    defaultValue = defaultValue,
    valueType = ValueType.STRING,
  )

/** Configuration setting for an editable text field. */
class EditableTextConfig(
  override val key: ConfigKey,
  override val defaultValue: String = "",
  /** Optional read-only suffix displayed after the text field (e.g. file extension). */
  val suffix: String = "",
  override val needReinitialization: Boolean = true,
) :
  Config(
    key = key,
    defaultValue = defaultValue,
    valueType = ValueType.STRING,
  )

/**
 * Configuration setting for a number slider.
 *
 * @param sliderMin The minimum value of the slider.
 * @param sliderMax The maximum value of the slider.
 */
class NumberSliderConfig(
  override val key: ConfigKey,
  val sliderMin: Float,
  val sliderMax: Float,
  override val defaultValue: Float,
  override val valueType: ValueType,
  override val needReinitialization: Boolean = true,
  val allowAboveMax: Boolean = false,
) :
  Config(
    key = key,
    defaultValue = defaultValue,
    valueType = valueType,
  )

/**
 * Configuration setting for a number that can only have one of the [options]. Without options, the
 * possible values are not known, and 0 stands for the value that the model itself uses.
 */
class NumberChoiceConfig(
  override val key: ConfigKey,
  val options: List<Int>,
  override val defaultValue: Int,
  override val needReinitialization: Boolean = true,
) :
  Config(
    key = key,
    defaultValue = defaultValue,
    valueType = ValueType.INT,
  ) {
  fun accepts(value: Int): Boolean = value in options || options.isEmpty()
}

/** Configuration setting for a boolean switch. */
class BooleanSwitchConfig(
  override val key: ConfigKey,
  override val defaultValue: Boolean,
  override val needReinitialization: Boolean = true,
  override val requiresModelUpdate: Boolean = false,
) :
  Config(
    key = key,
    defaultValue = defaultValue,
    valueType = ValueType.BOOLEAN,
    requiresModelUpdate = requiresModelUpdate,
  )

/** Configuration setting for a segmented button. */
class SegmentedButtonConfig(
  override val key: ConfigKey,
  override val defaultValue: String,
  val options: List<String>,
  val allowMultiple: Boolean = false,
  val description: String? = null,
) :
  Config(
    key = key,
    defaultValue = defaultValue,
    // The emitted value will be comma-separated labels when allowMultiple=true.
    valueType = ValueType.STRING,
  )

fun convertValueToTargetType(value: Any, valueType: ValueType): Any {
  return when (valueType) {
    ValueType.INT ->
      when (value) {
        is Int -> value
        is Float -> value.toInt()
        is Double -> value.toInt()
        is String -> value.toIntOrNull() ?: 0
        is Boolean -> if (value) 1 else 0
        else -> 0
      }

    ValueType.FLOAT ->
      when (value) {
        is Int -> value.toFloat()
        is Float -> value
        is Double -> value.toFloat()
        is String -> value.toFloatOrNull() ?: 0f
        is Boolean -> if (value) 1f else 0f
        else -> 0f
      }


    ValueType.BOOLEAN ->
      when (value) {
        is Int -> value != 0
        is Boolean -> value
        is Float -> abs(value) > 1e-6  // avoid floating-point rounding treating 0.0f as true
        is Double -> abs(value) > 1e-6
        is String -> value.isNotEmpty()
        else -> false
      }

    ValueType.STRING -> value.toString()
  }
}

fun preferredAcceleratorOrder(acc: Accelerator): Int = when (acc) {
  Accelerator.NPU, Accelerator.TPU -> 0
  Accelerator.GPU -> 1
  Accelerator.CPU -> 2
}

fun createLlmChatConfigs(
  defaultMaxToken: Int = DEFAULT_MAX_TOKEN,
  defaultMaxContextLength: Int? = null,
  defaultTopK: Int = DEFAULT_TOPK,
  defaultTopP: Float = DEFAULT_TOPP,
  defaultTemperature: Float = DEFAULT_TEMPERATURE,
  accelerators: List<Accelerator> = DEFAULT_ACCELERATORS,
  supportThinking: Boolean = false,
  supportSpeculativeDecoding: Boolean = false,
): List<Config> {
  var maxTokensConfig: Config =
    LabelConfig(key = ConfigKeys.MAX_TOKENS, defaultValue = "$defaultMaxToken")
  if (accelerators.isNpuOnly) {
    maxTokensConfig = fixedMaxTokensConfig(defaultMaxToken)
  } else if (defaultMaxContextLength != null) {
    maxTokensConfig =
      NumberSliderConfig(
        key = ConfigKeys.MAX_TOKENS,
        sliderMin = MIN_MAX_TOKENS.toFloat(),
        sliderMax = defaultMaxContextLength.toFloat(),
        defaultValue = defaultMaxToken.toFloat(),
        valueType = ValueType.INT,
      )
  }
  val configs =
    listOf(
        maxTokensConfig,
        NumberSliderConfig(
          key = ConfigKeys.TOPK,
          sliderMin = MIN_TOPK.toFloat(),
          sliderMax = MAX_TOPK.toFloat(),
          defaultValue = defaultTopK.toFloat(),
          valueType = ValueType.INT,
          needReinitialization = false, // Applied per-conversation via resetConversation()
        ),
        NumberSliderConfig(
          key = ConfigKeys.TOPP,
          sliderMin = MIN_TOPP,
          sliderMax = MAX_TOPP,
          defaultValue = defaultTopP,
          valueType = ValueType.FLOAT,
          needReinitialization = false, // Applied per-conversation via resetConversation()
        ),
        NumberSliderConfig(
          key = ConfigKeys.TEMPERATURE,
          sliderMin = MIN_TEMPERATURE,
          sliderMax = MAX_TEMPERATURE,
          defaultValue = defaultTemperature,
          valueType = ValueType.FLOAT,
          needReinitialization = false, // Applied per-conversation via resetConversation()
        ),
        SegmentedButtonConfig(
          key = ConfigKeys.ACCELERATOR,
          defaultValue = accelerators.sortedBy { preferredAcceleratorOrder(it) }.first().label,
          options = accelerators.sortedBy { preferredAcceleratorOrder(it) }.map { it.label },
        ),
      )
      .toMutableList()

  if (supportThinking) {
    configs.add(enableThinkingConfig())
  }
  if (supportSpeculativeDecoding) {
    configs.add(BooleanSwitchConfig(key = ConfigKeys.ENABLE_SPECULATIVE_DECODING, defaultValue = false, requiresModelUpdate = true))
  }
  return configs
}

/** Creates the settings of an embedding model. It writes no text, so it has no sampling settings. */
fun createEmbeddingConfigs(
  sizes: EmbeddingSizes,
  maxTokens: Int?,
  vectorSize: Int?,
  accelerators: List<Accelerator>,
): List<Config> {
  fun choice(key: ConfigKey, options: List<Int>, wanted: Int?, fallback: Int?, reload: Boolean) = NumberChoiceConfig(
    key, options,
    defaultValue = wanted?.takeIf { it > 0 && (it in options || options.isEmpty()) } ?: fallback ?: 0,
    needReinitialization = reload,
  )
  return listOf(
    choice(ConfigKeys.MAX_TOKENS, sizes.maxTokens, maxTokens, sizes.defaultMaxTokens, reload = true),
    // The engine always makes the full vector. Each request cuts it to this size.
    choice(ConfigKeys.VECTOR_SIZE, sizes.vectorSizes, vectorSize, sizes.defaultVectorSize, reload = false),
    // On the GPU, an embedding model needs so much RAM that a chat model often does not fit next to it.
    acceleratorConfig(accelerators, preferred = Accelerator.CPU),
  )
}

/** On the GPU, the known speech-to-text models are slower, and a chat model has less memory next to them. */
fun createSpeechToTextConfigs(accelerators: List<Accelerator>): List<Config> =
  listOf(acceleratorConfig(accelerators, preferred = Accelerator.CPU))

/** The voice and the speed are only for clients that send none, and each request reads them again. */
fun createTextToSpeechConfigs(voices: List<Voice>, voice: String?, speed: Float?, accelerators: List<Accelerator>): List<Config> = listOf(
  EditableTextConfig(ConfigKeys.VOICE, defaultVoiceOf(voices, voice), needReinitialization = false),
  NumberSliderConfig(
    key = ConfigKeys.SPEED,
    sliderMin = MIN_SPEECH_SPEED,
    sliderMax = MAX_SPEECH_SPEED,
    defaultValue = speed?.takeIf { it in MIN_SPEECH_SPEED..MAX_SPEECH_SPEED } ?: DEFAULT_SPEECH_SPEED,
    valueType = ValueType.FLOAT,
    needReinitialization = false,
  ),
  acceleratorConfig(accelerators, preferred = null),
)

private fun acceleratorConfig(accelerators: List<Accelerator>, preferred: Accelerator?): Config {
  val sorted = accelerators.ifEmpty { DEFAULT_ACCELERATORS }.sortedBy(::preferredAcceleratorOrder).map { it.label }
  return SegmentedButtonConfig(ConfigKeys.ACCELERATOR, defaultValue = preferred?.label?.takeIf { it in sorted } ?: sorted.first(), options = sorted)
}

/** Read at request time, not during Engine init. */
private fun enableThinkingConfig(): Config =
  BooleanSwitchConfig(key = ConfigKeys.ENABLE_THINKING, defaultValue = false, needReinitialization = false)

/** Shows the context size of an NPU file. It is set when the file is compiled, so it cannot change. */
private fun fixedMaxTokensConfig(tokens: Int): Config =
  NumberSliderConfig(
    key = ConfigKeys.MAX_TOKENS,
    sliderMin = tokens.toFloat(),
    sliderMax = tokens.toFloat(),
    defaultValue = tokens.toFloat(),
    valueType = ValueType.INT,
  ).apply { enabled = false }

/**
 * Creates the configuration settings for an LLM model that only supports NPU.
 *
 * For now NPU models don't support setting topK, topP, and temperature.
 */
fun createLlmChatConfigsForNpuModel(
  defaultMaxToken: Int = DEFAULT_MAX_TOKEN,
  accelerators: List<Accelerator> = DEFAULT_ACCELERATORS,
  supportThinking: Boolean = false,
): List<Config> {
  return listOfNotNull(
    fixedMaxTokensConfig(defaultMaxToken),
    SegmentedButtonConfig(
      key = ConfigKeys.ACCELERATOR,
      defaultValue = accelerators.sortedBy { preferredAcceleratorOrder(it) }.first().label,
      options = accelerators.sortedBy { preferredAcceleratorOrder(it) }.map { it.label },
    ),
    if (supportThinking) enableThinkingConfig() else null,
  )
}
