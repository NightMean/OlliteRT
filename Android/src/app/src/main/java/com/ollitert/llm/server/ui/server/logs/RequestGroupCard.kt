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
package com.ollitert.llm.server.ui.server.logs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.theme.OlliteRTGreen400
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.SpaceGroteskFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val FIRST_ROWS = 5
private const val MORE_ROWS = 50

/** One card for the requests of a [LogListItem.Group]. */
@Composable
internal fun RequestGroupCard(
  entries: List<RequestLogEntry>,
  autoExpand: Boolean = false,
  wrapText: Boolean = true,
) {
  if (entries.first().isShownAsSummary) {
    SummaryGroupCard(entries = entries, autoExpand = autoExpand, wrapText = wrapText)
  } else {
    NewestRequestGroupCard(entries = entries, autoExpand = autoExpand, wrapText = wrapText)
  }
}

/** Shows the newest request like a card of its own, and the earlier ones in a list below it. */
@Composable
private fun NewestRequestGroupCard(entries: List<RequestLogEntry>, autoExpand: Boolean, wrapText: Boolean) {
  val newest = entries.first()
  val earlier = remember(entries) { entries.drop(1) }
  var expanded by rememberSaveable { mutableStateOf(false) }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(24.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    // With the key, the texts of a new request do not start open because the last one was open.
    key(newest.id) {
      LogEntryContent(
        entry = newest,
        autoExpand = autoExpand,
        wrapText = wrapText,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 12.dp),
      )
    }
    RowDivider()
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(
          onClickLabel = stringResource(if (expanded) R.string.logs_body_collapse_cd else R.string.logs_body_expand_cd),
        ) { expanded = !expanded }
        .heightIn(min = 48.dp)
        .padding(horizontal = 16.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = pluralStringResource(R.plurals.logs_group_earlier_requests, earlier.size, earlier.size),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      // The newest request can wait in the queue while an earlier one still runs.
      if (earlier.any { it.isPending }) {
        RowValue(stringResource(R.string.logs_group_running), color = OlliteRTPrimary, fontWeight = FontWeight.SemiBold)
      }
      Spacer(modifier = Modifier.width(8.dp))
      Icon(
        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
      )
    }
    if (expanded) GroupRows(entries = earlier, autoExpand = autoExpand, wrapText = wrapText, keepPosition = false)
  }
}

/** Shows only numbers. A tap shows the requests, and a tap on one shows its details. */
@Composable
private fun SummaryGroupCard(entries: List<RequestLogEntry>, autoExpand: Boolean, wrapText: Boolean) {
  val summary = remember(entries) { summarizeRequestGroup(entries) }
  val newest = entries.first()
  var expanded by rememberSaveable { mutableStateOf(autoExpand) }

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(24.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    val toggleLabel = stringResource(if (expanded) R.string.logs_body_collapse_cd else R.string.logs_body_expand_cd)
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(onClickLabel = toggleLabel) { expanded = !expanded }
        .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 10.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        MethodBadge(method = newest.method)
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = newest.path,
          style = MaterialTheme.typography.bodySmall.copy(fontFamily = SpaceGroteskFontFamily, fontSize = LOG_BODY_FONT_SIZE),
          color = MaterialTheme.colorScheme.onSurface,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(4.dp))
        EntryIpPill(entry = newest, searchQuery = "")
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
          imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(20.dp),
        )
      }
      Spacer(modifier = Modifier.height(10.dp))
      Text(
        text = stringResource(
          R.string.logs_group_summary,
          pluralStringResource(R.plurals.logs_group_requests, summary.requests, summary.requests),
          durationText(summary.seconds),
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface,
      )
    }

    if (expanded) GroupRows(entries = entries, autoExpand = autoExpand, wrapText = wrapText, keepPosition = true)

    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
      ResponsiveLogFooter(modelTimeText = modelTimeText(entries.firstOrNull { !it.isPending } ?: newest)) {
        Text(
          text = stringResource(if (summary.isRunning) R.string.logs_group_running else R.string.logs_group_all_ok),
          style = MaterialTheme.typography.labelSmall,
          color = if (summary.isRunning) OlliteRTPrimary else OlliteRTGreen400,
          fontWeight = FontWeight.SemiBold,
          fontFamily = SpaceGroteskFontFamily,
        )
        summary.averageMs?.let {
          FooterDot()
          Text(
            text = stringResource(R.string.logs_group_average, it),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        if (summary.tokens > 0) {
          FooterDot()
          EmbeddingTokensText(summary.tokens, summary.isExactTokenCount)
        }
      }
    }
  }
}

/**
 * With [keepPosition], the rows start at the request that was the newest when the user opened the
 * card. During indexing, new requests would otherwise push the row away that the user reads.
 */
@Composable
private fun GroupRows(entries: List<RequestLogEntry>, autoExpand: Boolean, wrapText: Boolean, keepPosition: Boolean) {
  var firstRowId by rememberSaveable { mutableStateOf(entries.first().id) }
  var rowLimit by rememberSaveable { mutableIntStateOf(FIRST_ROWS) }
  val start = if (keepPosition) entries.indexOfFirst { it.id == firstRowId }.coerceAtLeast(0) else 0
  val rows = entries.subList(start, (start + rowLimit).coerceAtMost(entries.size))

  Column(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
    rows.forEach { entry ->
      key(entry.id) {
        RowDivider()
        GroupRow(entry = entry, autoExpand = autoExpand, wrapText = wrapText)
      }
    }
    if (rows.size < entries.size) {
      RowDivider()
      val nextLimit = rowLimit + MORE_ROWS
      Text(
        text = if (nextLimit >= entries.size) {
          stringResource(R.string.logs_group_show_all, entries.size)
        } else {
          stringResource(R.string.logs_group_show_more, MORE_ROWS)
        },
        style = MaterialTheme.typography.bodySmall,
        color = OlliteRTPrimary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
          .fillMaxWidth()
          .clickable {
            firstRowId = entries.first().id
            rowLimit = nextLimit
          }
          .padding(horizontal = 16.dp, vertical = 12.dp),
      )
    }
  }
}

@Composable
private fun GroupRow(entry: RequestLogEntry, autoExpand: Boolean, wrapText: Boolean) {
  var expanded by rememberSaveable { mutableStateOf(false) }
  // A request can hold a whole document or a long chat, so it is not parsed on the main thread.
  val preview by produceState<RequestPreview?>(initialValue = null, entry.requestBody) {
    value = withContext(Dispatchers.Default) { previewRequest(entry.requestBody) }
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(
        onClickLabel = stringResource(if (expanded) R.string.logs_body_collapse_cd else R.string.logs_body_expand_cd),
      ) { expanded = !expanded }
      .heightIn(min = 44.dp)
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = preview?.text.orEmpty().ifEmpty { if (preview == null) "" else formatTimestamp(entry.timestamp) },
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
    preview?.moreInputs?.takeIf { it > 0 }?.let { RowValue(stringResource(R.string.logs_group_more_inputs, it)) }
    if (entry.isPending) {
      RowValue(stringResource(R.string.logs_group_running), color = OlliteRTPrimary, fontWeight = FontWeight.SemiBold)
    } else {
      // A request with an error is never in a group, so the code always means success.
      RowValue(entry.statusCode.toString(), color = OlliteRTGreen400, fontWeight = FontWeight.SemiBold)
      RowValue(stringResource(R.string.logs_metrics_value_ms, entry.latencyMs))
    }
    Spacer(modifier = Modifier.width(8.dp))
    Icon(
      imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(20.dp),
    )
  }

  if (expanded) {
    var showMetricsDialog by remember { mutableStateOf(false) }
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
      LogEntryDetails(entry = entry, autoExpand = autoExpand, searchQuery = "", wrapText = wrapText)
      Spacer(modifier = Modifier.height(4.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        LogEntryFooter(entry = entry, modelTimeText = formatTimestamp(entry.timestamp), modifier = Modifier.weight(1f))
        EntryActionButtons(entry = entry, onInfoClick = { showMetricsDialog = true })
      }
    }
    if (showMetricsDialog) {
      KeepInList()
      RequestMetricsDialog(entry = entry, onDismiss = { showMetricsDialog = false })
    }
  }
}

@Composable
private fun RowDivider() {
  HorizontalDivider(
    modifier = Modifier.padding(horizontal = 16.dp),
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
  )
}

@Composable
private fun RowValue(
  text: String,
  color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
  fontWeight: FontWeight? = null,
) {
  Text(
    text = text,
    style = MaterialTheme.typography.labelSmall,
    color = color,
    fontWeight = fontWeight,
    maxLines = 1,
    modifier = Modifier.padding(start = 10.dp),
  )
}

@Composable
private fun durationText(seconds: Long): String {
  val (plural, amount) = when {
    seconds < 60 -> R.plurals.logs_group_seconds to seconds
    seconds < 60 * 60 -> R.plurals.logs_group_minutes to seconds / 60
    seconds < 48 * 60 * 60 -> R.plurals.logs_group_hours to seconds / (60 * 60)
    else -> R.plurals.logs_group_days to seconds / (24 * 60 * 60)
  }
  return pluralStringResource(plural, amount.toInt(), amount.toInt())
}
