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
package com.ollitert.llm.server.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.ModelType

internal val ModelType.icon: ImageVector
  get() = when (this) {
    ModelType.CHAT -> Icons.Outlined.ViewInAr
    ModelType.EMBEDDING -> Icons.Outlined.FindInPage
    ModelType.SPEECH_TO_TEXT -> Icons.Outlined.Mic
    ModelType.TEXT_TO_SPEECH -> Icons.AutoMirrored.Outlined.VolumeUp
  }

/** The full name, for places with enough space. */
internal val ModelType.labelResId: Int
  get() = when (this) {
    ModelType.CHAT -> R.string.model_type_chat
    ModelType.EMBEDDING -> R.string.capability_embedding
    ModelType.SPEECH_TO_TEXT -> R.string.model_type_speech_to_text
    ModelType.TEXT_TO_SPEECH -> R.string.model_type_text_to_speech
  }

/** The short name, for chips and tags. */
internal val ModelType.shortLabelResId: Int
  get() = when (this) {
    ModelType.CHAT -> R.string.model_type_chat
    ModelType.EMBEDDING -> R.string.capability_embedding
    ModelType.SPEECH_TO_TEXT -> R.string.capability_speech_to_text
    ModelType.TEXT_TO_SPEECH -> R.string.capability_text_to_speech
  }

/** For a sentence, such as "A, B and C". */
@Composable
internal fun namesInText(names: List<String>): String =
  if (names.size < 2) names.joinToString()
  else stringResource(R.string.names_with_last, names.dropLast(1).joinToString(), names.last())
