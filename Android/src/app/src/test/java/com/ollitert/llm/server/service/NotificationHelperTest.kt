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

package com.ollitert.llm.server.service

import android.content.Context
import android.content.res.Resources
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.isNotifShowRequestCount
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class NotificationHelperTest {

  private val context: Context = mockk(relaxed = true)
  private val resources: Resources = mockk(relaxed = true)

  @Before
  fun setUp() {
    ServerMetrics.resetForTesting()
    mockkObject(ServerPrefs)
    mockkStatic("com.ollitert.llm.server.data.prefs.ServerPrefsUiKt")
    every { context.resources } returns resources
    every { context.getString(R.string.notif_server_body_model, any<String>()) } answers {
      "Model: ${secondArg<Array<out Any>>().single()}"
    }
    every { context.getString(R.string.notif_server_body_embedding, any<String>()) } answers {
      "Embedding: ${secondArg<Array<out Any>>().single()}"
    }
    every { context.getString(R.string.notif_server_body_two_models, any<String>(), any<String>()) } answers {
      "Models: ${secondArg<Array<out Any>>().joinToString(" + ")}"
    }
    every { context.getString(R.string.notif_server_body_embedding_failed) } returns "Embedding failed"
    every { context.getString(R.string.notif_server_body_embedding_low_ram) } returns "Low RAM"
    every { context.getString(R.string.notif_server_body_url, any<String>()) } answers {
      "URL: ${secondArg<Array<out Any>>().single()}"
    }
    every { context.getString(R.string.notif_server_body_update, any<String>()) } answers {
      "Update: ${secondArg<Array<out Any>>().single()}"
    }
    every { resources.getQuantityString(R.plurals.notif_server_body_requests, any(), any<Long>()) } answers {
      val qty = secondArg<Int>()
      "$qty requests"
    }
  }

  @After
  fun tearDown() {
    ServerMetrics.resetForTesting()
    unmockkStatic("com.ollitert.llm.server.data.prefs.ServerPrefsUiKt")
    unmockkObject(ServerPrefs)
  }

  @Test
  fun omitsRequestCountLineWhenShowRequestCountDisabled() {
    repeat(3) { ServerMetrics.incrementRequestCount() }
    every { ServerPrefs.isNotifShowRequestCount(context) } returns false

    val text = NotificationHelper.buildRunningNotificationText(
      context = context,
      modelName = "Gemma-3",
      endpointUrl = "http://127.0.0.1:8000/v1",
      cachedUpdateVersion = null,
    )

    assertEquals("Model: Gemma-3\nURL: http://127.0.0.1:8000/v1", text)
  }

  @Test
  fun includesRequestCountAndUpdateLineWhenShowRequestCountEnabled() {
    repeat(4) { ServerMetrics.incrementRequestCount() }
    every { ServerPrefs.isNotifShowRequestCount(context) } returns true

    val text = NotificationHelper.buildRunningNotificationText(
      context = context,
      modelName = "Gemma-3",
      endpointUrl = "http://127.0.0.1:8000/v1",
      cachedUpdateVersion = "v1.2.0",
    )

    assertEquals("4 requests\nModel: Gemma-3\nURL: http://127.0.0.1:8000/v1\nUpdate: 1.2.0", text)
  }

  @Test
  fun secondaryModelHasItsOwnLineOnlyWhenExpanded() {
    var showCount = false
    every { ServerPrefs.isNotifShowRequestCount(context) } answers { showCount }
    fun text(second: SecondaryModelState, collapsed: Boolean) = NotificationHelper.buildRunningNotificationText(
      context = context,
      modelName = "Gemma-3",
      endpointUrl = "http://127.0.0.1:8000/v1",
      cachedUpdateVersion = null,
      secondaryModel = second,
      collapsed = collapsed,
    )

    val running = SecondaryModelState.Running("Embedder")
    assertEquals("Model: Gemma-3\nEmbedding: Embedder\nURL: http://127.0.0.1:8000/v1", text(running, collapsed = false))
    assertEquals("Models: Gemma-3 + Embedder", text(running, collapsed = true))
    assertEquals("Model: Gemma-3\nURL: http://127.0.0.1:8000/v1", text(SecondaryModelState.None, collapsed = true))
    showCount = true
    assertEquals("0 requests · Models: Gemma-3 + Embedder", text(running, collapsed = true))
    assertEquals("Embedding failed", text(SecondaryModelState.Failed("Embedder", "Unsupported"), collapsed = true))
    assertEquals("Low RAM", text(SecondaryModelState.Failed("Embedder", "Low RAM", isLowRam = true), collapsed = true))
  }
}
