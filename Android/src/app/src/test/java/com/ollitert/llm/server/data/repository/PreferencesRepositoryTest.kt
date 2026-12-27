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

package com.ollitert.llm.server.data.repository

import com.ollitert.llm.server.data.prefs.CLEANUP_AWAIT_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.prefs.ServerBindConfig
import com.ollitert.llm.server.data.prefs.ServerBindMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferencesRepositoryTest {

  private val repository: PreferencesRepository = FakePreferencesRepository()

  @Test
  fun portGetAndSet() {
    assertEquals(8000, repository.getPort())
    repository.savePort(9000)
    assertEquals(9000, repository.getPort())
  }

  @Test
  fun serverBindConfigGetAndSet() {
    assertEquals(ServerBindMode.ALL_INTERFACES, repository.getServerBindConfig().mode)
    repository.setServerBindConfig(ServerBindConfig(ServerBindMode.LOOPBACK, ""))
    assertEquals(ServerBindMode.LOOPBACK, repository.getServerBindConfig().mode)
  }

  @Test
  fun defaultModelNameGetAndSet() {
    assertEquals(null, repository.getDefaultModelName())
    repository.setDefaultModelName("gemma-2b")
    assertEquals("gemma-2b", repository.getDefaultModelName())
  }

  @Test
  fun logPersistenceSettings() {
    assertFalse(repository.isLogPersistenceEnabled())
    repository.setLogPersistenceEnabled(true)
    assertTrue(repository.isLogPersistenceEnabled())
    assertEquals(500, repository.getLogMaxEntries())
    repository.setLogMaxEntries(200)
    assertEquals(200, repository.getLogMaxEntries())
    assertEquals(10080L, repository.getLogAutoDeleteMinutes())
    repository.setLogAutoDeleteMinutes(1440L)
    assertEquals(1440L, repository.getLogAutoDeleteMinutes())
  }

  @Test
  fun systemPromptGetAndSet() {
    assertEquals("", repository.getSystemPrompt("gemma-2b"))
    repository.setSystemPrompt("gemma-2b", "You are a helpful assistant.")
    assertEquals("You are a helpful assistant.", repository.getSystemPrompt("gemma-2b"))
  }

  @Test
  fun inferenceConfigLifecycle() {
    assertEquals(null, repository.getInferenceConfig("gemma-2b"))
    val config = mapOf<String, Any>("temperature" to 0.7, "max_tokens" to 1024)
    repository.setInferenceConfig("gemma-2b", config)
    assertEquals(config, repository.getInferenceConfig("gemma-2b"))

    repository.renameModelPrefsKey("gemma-2b", "gemma-2b-it")
    assertEquals(null, repository.getInferenceConfig("gemma-2b"))
    assertEquals(config, repository.getInferenceConfig("gemma-2b-it"))

    repository.clearInferenceConfig("gemma-2b-it")
    assertEquals(null, repository.getInferenceConfig("gemma-2b-it"))
  }

  @Test
  fun migratePerModelKeys() {
    val config = mapOf<String, Any>("top_p" to 0.95)
    repository.setInferenceConfig("old_name", config)
    repository.migratePerModelKeys(mapOf("old_name" to "new_name"))
    assertEquals(null, repository.getInferenceConfig("old_name"))
    assertEquals(config, repository.getInferenceConfig("new_name"))
  }

  @Test
  fun timeoutPreferencesGetAndSet() {
    assertEquals(120L, repository.getTimeoutChatCompletions())
    repository.setTimeoutChatCompletions(180L)
    assertEquals(180L, repository.getTimeoutChatCompletions())

    assertEquals(90L, repository.getTimeoutResponses())
    repository.setTimeoutResponses(150L)
    assertEquals(150L, repository.getTimeoutResponses())

    assertEquals(30L, repository.getTimeoutBlocking())
    repository.setTimeoutBlocking(45L)
    assertEquals(45L, repository.getTimeoutBlocking())

    assertEquals(10L, repository.getTimeoutWarmup())
    repository.setTimeoutWarmup(20L)
    assertEquals(20L, repository.getTimeoutWarmup())

    assertEquals(30L, repository.getTimeoutKeepAliveRecheckSeconds())
    repository.setTimeoutKeepAliveRecheckSeconds(60L)
    assertEquals(60L, repository.getTimeoutKeepAliveRecheckSeconds())

    assertEquals(CLEANUP_AWAIT_TIMEOUT_SECONDS, repository.getTimeoutCleanupAwait())
    repository.setTimeoutCleanupAwait(25L)
    assertEquals(25L, repository.getTimeoutCleanupAwait())
  }

  @Test
  fun setCachedUpdateInfoAcceptsVersionHtmlUrlAndEtag() {
    repository.setCachedUpdateInfo(version = "1.0.0", htmlUrl = "https://example.com/release", etag = "\"abc\"")
  }
}
