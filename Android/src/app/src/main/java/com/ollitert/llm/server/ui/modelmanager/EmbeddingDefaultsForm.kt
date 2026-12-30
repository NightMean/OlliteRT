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

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.allowlist.ModelDefaults
import com.ollitert.llm.server.data.allowlist.embeddingConfigOf
import com.ollitert.llm.server.data.allowlist.sizes
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.proto.EmbeddingConfig
import com.ollitert.llm.server.ui.common.MenuOption
import com.ollitert.llm.server.ui.common.OptionsMenu

/** No embedding model has smaller vectors. This also finds a number with a separator, such as "1,024". */
private const val MIN_VECTOR_SIZE = 16

/** What the user chose for an embedding model. Null means the default of the model. */
internal data class EmbeddingForm(
  val maxTokens: Int? = null,
  val vectorSize: Int? = null,
  /** Vector sizes from the page of the model, because most files show only their full size. */
  val moreVectorSizes: String = "",
) {
  /** All sizes that the user can choose from, or null if [moreVectorSizes] is not valid. */
  fun sizes(fileSizes: EmbeddingSizes): EmbeddingSizes? {
    if (!fileSizes.showsOnlyFullVector) return fileSizes
    val full = fileSizes.vectorSizes.single()
    val more = moreVectorSizes.split(',', ';', ' ').filter { it.isNotBlank() }.map { text ->
      text.trim().toIntOrNull()?.takeIf { it in MIN_VECTOR_SIZE..full } ?: return null
    }
    return fileSizes.copy(vectorSizes = more + full).normalized()
  }

  fun toConfig(fileSizes: EmbeddingSizes, accelerators: List<String>): EmbeddingConfig? {
    val sizes = sizes(fileSizes) ?: return null
    return embeddingConfigOf(sizes, accelerators, selectedMaxTokens(sizes), selectedVectorSize(sizes))
  }

  fun selectedMaxTokens(sizes: EmbeddingSizes): Int? = maxTokens?.takeIf { it in sizes.maxTokens } ?: sizes.defaultMaxTokens

  fun selectedVectorSize(sizes: EmbeddingSizes): Int? =
    vectorSize?.takeIf { it in sizes.vectorSizes } ?: sizes.defaultVectorSize

  companion object {
    /** Opens the saved defaults again. [fileSizes] shows which of the sizes the user added. */
    fun of(config: EmbeddingConfig, fileSizes: EmbeddingSizes) = EmbeddingForm(
      maxTokens = config.defaultMaxTokens.takeIf { it > 0 },
      vectorSize = config.defaultVectorSize.takeIf { it > 0 },
      moreVectorSizes = if (fileSizes.showsOnlyFullVector) {
        (config.vectorSizesList - fileSizes.vectorSizes.toSet()).joinToString(", ")
      } else "",
    )

    val Saver = listSaver<EmbeddingForm, Any>(
      save = { listOf(it.maxTokens ?: 0, it.vectorSize ?: 0, it.moreVectorSizes) },
      restore = { (tokens, vector, more) ->
        EmbeddingForm((tokens as Int).takeIf { it > 0 }, (vector as Int).takeIf { it > 0 }, more as String)
      },
    )
  }
}

private val EmbeddingSizes.showsOnlyFullVector: Boolean get() = vectorSizes.size == 1

/** The sizes of the file, or the saved ones if the file cannot be checked now. */
internal fun ModelDefaults.Embedding.fileSizes(checked: EmbeddingSizes?): EmbeddingSizes =
  checked?.takeIf { it != EmbeddingSizes() } ?: config.sizes

/** The default sizes of an embedding model, with a choice of only the sizes that work. */
@Composable
internal fun EmbeddingDefaultsFields(
  form: EmbeddingForm,
  fileSizes: EmbeddingSizes,
  onChange: (EmbeddingForm) -> Unit,
  enabled: Boolean = true,
) {
  val sizes = form.sizes(fileSizes)
  val shownSizes = sizes ?: fileSizes
  if (fileSizes != EmbeddingSizes()) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
      SizeDropdown(
        label = stringResource(ConfigKeys.DEFAULT_MAX_TOKENS.labelResId),
        options = shownSizes.maxTokens,
        selected = form.selectedMaxTokens(shownSizes),
        onSelected = { onChange(form.copy(maxTokens = it)) },
        enabled = enabled,
        modifier = Modifier.weight(1f),
      )
      SizeDropdown(
        label = stringResource(R.string.config_label_default_vector_size),
        options = shownSizes.vectorSizes,
        selected = form.selectedVectorSize(shownSizes),
        onSelected = { onChange(form.copy(vectorSize = it)) },
        enabled = enabled,
        modifier = Modifier.weight(1f),
      )
    }
  }
  if (fileSizes.showsOnlyFullVector) {
    OutlinedTextField(
      value = form.moreVectorSizes,
      onValueChange = { onChange(form.copy(moreVectorSizes = it)) },
      label = { Text(stringResource(R.string.embedding_more_vector_sizes)) },
      supportingText = {
        Text(
          if (sizes == null) stringResource(R.string.embedding_more_vector_sizes_error, MIN_VECTOR_SIZE, fileSizes.vectorSizes.single())
          else stringResource(R.string.embedding_more_vector_sizes_help),
        )
      },
      isError = sizes == null,
      singleLine = true,
      enabled = enabled,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

/** A dropdown that looks like the other fields of the form. A single size is locked. */
@Composable
private fun SizeDropdown(
  label: String,
  options: List<Int>,
  selected: Int?,
  onSelected: (Int) -> Unit,
  enabled: Boolean,
  modifier: Modifier = Modifier,
) {
  val canChoose = options.size > 1
  var expanded by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(4.dp)
  Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(label, style = MaterialTheme.typography.titleSmall)
    BoxWithConstraints {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .alpha(if (canChoose) 1f else DISABLED_ALPHA)
          .border(
            width = if (expanded) 2.dp else 1.dp,
            color = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            shape = shape,
          )
          .clip(shape)
          .clickable(enabled = enabled && canChoose, role = Role.DropdownList) { expanded = true }
          .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          selected?.toString() ?: stringResource(R.string.inference_settings_hint_set_by_model),
          style = MaterialTheme.typography.bodyLarge,
          maxLines = 1,
          modifier = Modifier.weight(1f),
        )
        Icon(
          if (canChoose) Icons.Outlined.ExpandMore else Icons.Outlined.Lock,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(if (canChoose) 20.dp else 16.dp),
        )
      }
      OptionsMenu(
        expanded = expanded,
        options = options.map { MenuOption(it, it.toString()) },
        selectedValue = selected ?: 0,
        onSelected = onSelected,
        onDismiss = { expanded = false },
        modifier = Modifier.width(maxWidth),
      )
    }
    if (!canChoose && selected != null) {
      Text(
        stringResource(R.string.inference_settings_hint_set_by_model),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
