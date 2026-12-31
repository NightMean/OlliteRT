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

import android.icu.text.DisplayContext
import android.icu.text.LocaleDisplayNames
import android.icu.util.ULocale
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import java.text.Collator

/** The names of language tags in the language of the app, such as "English (UK)" for "en-GB". The key is the tag. */
@Composable
internal fun languageNames(tags: List<String>): Map<String, String> {
  val locale = LocalConfiguration.current.locales[0]
  return remember(tags, locale) {
    // Locale.getDisplayName has only the long form "English (United Kingdom)".
    val names = LocaleDisplayNames.getInstance(
      ULocale.forLocale(locale), DisplayContext.LENGTH_SHORT, DisplayContext.CAPITALIZATION_FOR_UI_LIST_OR_MENU,
    )
    // ICU ignores a short name that is the same as the code of the country, so it never gives "US".
    fun nameOf(tag: String) = names.localeDisplayName(ULocale.forLanguageTag(tag)).replace("(United States)", "(US)")
    tags.associateWith(::nameOf)
      .toList().sortedWith(compareBy(Collator.getInstance(locale)) { it.second }).toMap()
  }
}
