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

package com.ollitert.llm.server.ui.modelmanager

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.fromHtml
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.isNpuOnly
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.ui.common.WarningBanner
import com.ollitert.llm.server.ui.common.buildTrackableUrlAnnotatedString
import com.ollitert.llm.server.ui.theme.OlliteRTWarningText
import com.ollitert.llm.server.ui.theme.customColors

/** The open LiteRT-LM issue about sampling on the NPU. */
private const val NPU_SAMPLING_ISSUE_URL = "https://github.com/google-ai-edge/LiteRT-LM/issues/5240"

/** Explains the settings that are disabled for a model on the NPU. */
@Composable
internal fun NpuSettingsNote(fixedContextTokens: Int?, usesSampling: Boolean) {
  val context = fixedContextTokens?.let { AnnotatedString.fromHtml(stringResource(R.string.npu_note_context, it)) }
  val sampling = if (usesSampling) null else npuSamplingLimitation(linkColor = OlliteRTWarningText)
  if (context == null && sampling == null) return
  WarningBanner(
    buildAnnotatedString {
      context?.let { append(it) }
      if (context != null && sampling != null) append("\n")
      sampling?.let { append(it) }
    },
  )
}

/**
 * Says that the NPU does not use the sampling settings, with a link to the issue.
 *
 * LiteRT-LM uses greedy sampling on the NPU unless `enable_npu_non_greedy_sampling` is set, and its
 * Android library has no way to set it.
 */
@Composable
internal fun npuSamplingLimitation(linkColor: Color = MaterialTheme.customColors.linkColor): AnnotatedString =
  AnnotatedString.fromHtml(stringResource(R.string.npu_sampling_limitation)) +
    AnnotatedString(" ") +
    buildTrackableUrlAnnotatedString(NPU_SAMPLING_ISSUE_URL, stringResource(R.string.npu_sampling_issue_link), linkColor)

/** True when the values of an import form select only the NPU. */
internal fun selectsOnlyNpu(values: Map<String, Any>): Boolean {
  val labels = values[ConfigKeys.COMPATIBLE_ACCELERATORS.id].toString().split(",")
  return Accelerator.entries.filter { it.label in labels }.isNpuOnly
}
