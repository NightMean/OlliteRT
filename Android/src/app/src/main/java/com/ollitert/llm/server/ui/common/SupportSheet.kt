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

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.GitHubConfig
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import kotlinx.coroutines.launch

private val LINK_SHAPE = RoundedCornerShape(14.dp)
private val LINK_BACKGROUND = OlliteRTPrimary.copy(alpha = 0.15f)
private val TILE_TEXT_SIZE = 13.sp
private const val TILE_LINE_HEIGHT = 1.2f

/**
 * Bottom sheet with the ways to support the project.
 *
 * @param onDismiss Called when the sheet is closed in any way.
 * @param onStopAsking Called when the user opens a support link or taps "Don't show again".
 *   Null when the user opened the sheet, because then there is no reminder to stop or delay.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SupportSheet(
  onDismiss: () -> Unit,
  onStopAsking: (() -> Unit)? = null,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

  fun close() {
    scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
  }

  // The sheet stays open when no app can open the link, so the user can try another one.
  fun openSupportLink(url: String) {
    if (!context.openLink(url)) return
    onStopAsking?.invoke()
    onDismiss()
  }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    sheetMaxWidth = SHEET_MAX_WIDTH,
    dragHandle = null,
  ) {
    Column(
      modifier = Modifier
        .verticalScroll(rememberScrollState())
        .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 12.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.FavoriteBorder,
          contentDescription = null,
          tint = OlliteRTPrimary,
          modifier = Modifier.size(24.dp),
        )
        Text(
          text = stringResource(R.string.support_title),
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.semantics { heading() },
        )
      }
      Text(
        text = stringResource(R.string.support_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SupportTile(
          iconRes = R.drawable.ic_support_sponsors,
          labelRes = R.string.donate_github_sponsors,
          onClick = { openSupportLink(GitHubConfig.DONATE_GITHUB_SPONSORS) },
          modifier = Modifier.weight(1f),
        )
        SupportTile(
          iconRes = R.drawable.ic_support_coffee,
          labelRes = R.string.donate_buy_me_a_coffee,
          onClick = { openSupportLink(GitHubConfig.DONATE_BUY_ME_A_COFFEE) },
          modifier = Modifier.weight(1f),
        )
        SupportTile(
          iconRes = R.drawable.ic_support_kofi,
          labelRes = R.string.donate_kofi,
          onClick = { openSupportLink(GitHubConfig.DONATE_KOFI) },
          modifier = Modifier.weight(1f),
        )
      }
      Button(
        onClick = { openSupportLink(GitHubConfig.REPO_URL) },
        shape = LINK_SHAPE,
        colors = ButtonDefaults.buttonColors(
          containerColor = LINK_BACKGROUND,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 8.dp)
          .heightIn(min = 52.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.StarOutline,
          contentDescription = null,
          tint = OlliteRTPrimary,
          modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
          text = stringResource(R.string.label_star_on_github),
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.SemiBold,
        )
      }
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 4.dp),
        horizontalArrangement = if (onStopAsking == null) Arrangement.Center else Arrangement.SpaceBetween,
      ) {
        if (onStopAsking == null) {
          TextButton(onClick = ::close) { Text(stringResource(R.string.close)) }
        } else {
          TextButton(
            onClick = {
              onStopAsking()
              close()
            },
          ) {
            Text(
              text = stringResource(R.string.label_dont_show_again),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          TextButton(onClick = ::close) { Text(stringResource(R.string.button_not_now)) }
        }
      }
    }
  }
}

@Composable
private fun SupportTile(
  @DrawableRes iconRes: Int,
  @StringRes labelRes: Int,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  // Room for the icon, the padding, and two lines of text at the font size of the user. Android
  // enlarges big sp values less than small ones, so only the text size itself gives the right height.
  val textSize = with(LocalDensity.current) { TILE_TEXT_SIZE.toDp() }
  val height = 58.dp + textSize * (2 * TILE_LINE_HEIGHT)
  Column(
    modifier = modifier
      .height(height)
      .clip(LINK_SHAPE)
      .background(LINK_BACKGROUND)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 6.dp, vertical = 8.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
  ) {
    Icon(
      painter = painterResource(iconRes),
      contentDescription = null,
      tint = Color.Unspecified, // The logos keep their brand colors.
      modifier = Modifier.size(24.dp),
    )
    Text(
      text = stringResource(labelRes),
      style = MaterialTheme.typography.labelMedium.copy(lineHeight = TILE_LINE_HEIGHT.em),
      fontWeight = FontWeight.SemiBold,
      color = MaterialTheme.colorScheme.onSurface,
      textAlign = TextAlign.Center,
      maxLines = 2,
      // A narrow tile makes the text smaller instead of splitting a word.
      autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = TILE_TEXT_SIZE, stepSize = 0.5.sp),
    )
  }
}
