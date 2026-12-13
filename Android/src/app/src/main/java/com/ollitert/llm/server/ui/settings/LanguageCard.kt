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

package com.ollitert.llm.server.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.ollitert.llm.server.R
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

private const val ANDROID_RESOURCE_NAMESPACE = "http://schemas.android.com/apk/res/android"

@Composable
internal fun LanguageCard(searchQuery: String) {
  val context = LocalContext.current
  val defaultLabel = stringResource(R.string.settings_language_system_default)
  var currentLocales by remember { mutableStateOf(AppCompatDelegate.getApplicationLocales()) }
  var showPicker by rememberSaveable { mutableStateOf(false) }

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    currentLocales = AppCompatDelegate.getApplicationLocales()
  }

  SettingsNavigationCard(
    icon = Icons.Outlined.Language,
    title = stringResource(R.string.settings_card_language),
    description = currentLocales[0]?.let { it.getDisplayName(it) } ?: defaultLabel,
    searchQuery = searchQuery,
    onClick = {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !openSystemLanguageSettings(context)) {
        showPicker = true
      }
    },
  )

  if (showPicker) {
    val locales = remember(context) { supportedAppLocales(context) }
    val selectedTag = currentLocales[0]?.toLanguageTag().orEmpty()
    AlertDialog(
      onDismissRequest = { showPicker = false },
      title = { Text(stringResource(R.string.settings_card_language)) },
      text = {
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
          val options = listOf("" to defaultLabel) + locales.map { it.toLanguageTag() to it.getDisplayName(it) }
          for ((tag, label) in options) {
            val selected = tag == selectedTag
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(
                  selected = selected,
                  role = Role.RadioButton,
                  onClick = {
                    showPicker = false
                    if (!selected) {
                      val localesToApply = LocaleListCompat.forLanguageTags(tag)
                      AppCompatDelegate.setApplicationLocales(localesToApply)
                      currentLocales = localesToApply
                    }
                  },
                ),
              horizontalArrangement = Arrangement.spacedBy(12.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              RadioButton(selected = selected, onClick = null)
              Text(label)
            }
          }
        }
      },
      confirmButton = {
        TextButton(onClick = { showPicker = false }) {
          Text(stringResource(R.string.cancel))
        }
      },
    )
  }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun openSystemLanguageSettings(context: Context): Boolean = try {
  context.startActivity(
    Intent(Settings.ACTION_APP_LOCALE_SETTINGS, "package:${context.packageName}".toUri()),
  )
  true
} catch (_: ActivityNotFoundException) {
  false
} catch (_: SecurityException) {
  false
}

/** Read the same app-owned list Android Settings uses on API 33 and later. */
private fun supportedAppLocales(context: Context): List<Locale> =
  context.resources.getXml(R.xml.app_locales).use { xml ->
    buildList {
      while (xml.next() != XmlPullParser.END_DOCUMENT) {
        if (xml.eventType == XmlPullParser.START_TAG && xml.name == "locale") {
          xml.getAttributeValue(ANDROID_RESOURCE_NAMESPACE, "name")?.let { tag ->
            add(Locale.forLanguageTag(tag))
          }
        }
      }
    }
  }
