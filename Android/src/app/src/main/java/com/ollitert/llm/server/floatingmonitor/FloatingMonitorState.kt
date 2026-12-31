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

package com.ollitert.llm.server.floatingmonitor

import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import kotlin.math.roundToLong

internal fun shouldShowFloatingMonitor(
  enabled: Boolean,
  hasOverlayPermission: Boolean,
  isAppInForeground: Boolean,
  status: ServerStatus,
): Boolean = enabled && hasOverlayPermission && !isAppInForeground &&
  (status == ServerStatus.LOADING || status == ServerStatus.RUNNING)

internal fun formatCompactUptime(startedAtMs: Long, nowMs: Long): String {
  if (startedAtMs <= 0L || nowMs < startedAtMs) return "—"
  val totalSeconds = ((nowMs - startedAtMs) / 1_000L).coerceAtLeast(0L)
  return when {
    totalSeconds < 60L -> "${totalSeconds}s"
    totalSeconds < 3_600L -> "${totalSeconds / 60L}m"
    totalSeconds < 86_400L -> "${totalSeconds / 3_600L}h"
    else -> "${totalSeconds / 86_400L}d"
  }
}

internal fun formatMonitorSpeed(tokensPerSecond: Double): String =
  if (tokensPerSecond <= 0.0) "—" else "${(tokensPerSecond * 10.0).roundToLong() / 10.0} t/s"

internal fun formatMonitorDuration(ms: Long): String = if (ms > 0) "${ms}ms" else "—"

/** Only a chat model writes text, so decode speed and time to the first token have no value for the other types. */
internal fun monitorSpeed(snapshot: FloatingMonitorSnapshot): Pair<MonitorDetail, MonitorDetail> {
  fun requests(lastMs: Long, avgMs: Long) =
    MonitorDetail("LAST REQUEST", formatMonitorDuration(lastMs)) to MonitorDetail("AVG REQUEST", formatMonitorDuration(avgMs))
  return when (snapshot.mainType) {
    ModelType.EMBEDDING -> snapshot.embeddingMetrics.let { requests(it.lastMs, it.avgMs) }
    ModelType.SPEECH_TO_TEXT -> snapshot.speechToTextMetrics.let { requests(it.lastMs, it.avgMs) }
    ModelType.TEXT_TO_SPEECH -> snapshot.textToSpeechMetrics.let { requests(it.lastMs, it.avgMs) }
    ModelType.CHAT -> Pair(
      MonitorDetail("DECODE SPEED", formatMonitorSpeed(snapshot.decodeSpeed)),
      MonitorDetail("LAST TTFB", formatMonitorDuration(snapshot.ttfbMs)),
    )
  }
}

internal data class MonitorMetricText(
  val value: String,
  val sizeDp: Int,
)

/**
 * Keeps a value or a model name inside its space without making a normal one smaller.
 * A text that does not fit in the smallest size ends with an ellipsis.
 */
internal fun fitMonitorMetricText(
  value: String,
  availableWidthPx: Float,
  measureWidth: (String, Int) -> Float,
  maxSizeDp: Int = 16,
  minSizeDp: Int = 8,
): MonitorMetricText {
  for (sizeDp in maxSizeDp downTo minSizeDp) {
    if (measureWidth(value, sizeDp) <= availableWidthPx) return MonitorMetricText(value, sizeDp)
  }

  val ellipsis = "…"
  var visibleCharacters = value.length
  while (visibleCharacters > 0) {
    val truncated = value.take(visibleCharacters) + ellipsis
    if (measureWidth(truncated, minSizeDp) <= availableWidthPx) {
      return MonitorMetricText(truncated, minSizeDp)
    }
    visibleCharacters--
  }
  return MonitorMetricText(ellipsis, minSizeDp)
}
