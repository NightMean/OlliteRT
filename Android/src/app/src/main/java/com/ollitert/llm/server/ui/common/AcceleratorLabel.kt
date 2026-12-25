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

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.isPixelDevice
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.model.Accelerator

/** Google calls the NPU of its Pixel phones TPU. */
@get:StringRes
internal val npuLabelResId: Int
  get() = if (isPixelDevice()) R.string.capability_tpu else R.string.capability_npu

/** Name of the NPU that this file was made for. Only Google chips have a TPU. */
@get:StringRes
internal val ModelFileTarget.Compiled.npuNameResId: Int
  get() = if (manufacturer.equals("Google", ignoreCase = true)) npuLabelResId else R.string.capability_npu

/**
 * Accelerator name to show on this phone. Imported models store "NPU" on every phone, so only the
 * visible text changes and saved settings and exported model lists keep the same value.
 */
@Composable
internal fun acceleratorDisplayLabel(label: String): String =
  if (label == Accelerator.NPU.label) stringResource(npuLabelResId) else label
