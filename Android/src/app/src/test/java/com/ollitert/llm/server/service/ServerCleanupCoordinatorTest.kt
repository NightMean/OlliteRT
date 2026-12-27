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

import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerCleanupCoordinatorTest {

  @After
  fun tearDown() {
    ServerCleanupCoordinator.resetAwaitTimeoutMsProvider()
  }

  @Test
  fun awaitCleanupReturnsTrueImmediatelyForNullOrCompletedLatch() {
    assertTrue(ServerCleanupCoordinator.awaitCleanup(null))
    assertTrue(ServerCleanupCoordinator.awaitCleanup(CountDownLatch(0)))
  }

  @Test
  fun awaitCleanupReturnsTrueWhenLatchFinishesWithinConfiguredTimeout() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 5_000L }
    val latch = CountDownLatch(1)
    val worker = Thread { latch.countDown() }
    worker.start()
    try {
      assertTrue(ServerCleanupCoordinator.awaitCleanup(latch))
    } finally {
      worker.join(1_000L)
    }
  }

  @Test
  fun awaitCleanupReturnsFalseWhenConfiguredTimeoutExpires() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 50L }
    val pendingCleanup = CountDownLatch(1)

    val completed = ServerCleanupCoordinator.awaitCleanup(pendingCleanup)

    assertFalse(completed)
  }

  @Test
  fun awaitCleanupHonorsExplicitTimeoutOverride() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 60_000L }
    val pendingCleanup = CountDownLatch(1)

    val completed = ServerCleanupCoordinator.awaitCleanup(pendingCleanup, timeoutMs = 40L)

    assertFalse(completed)
  }
}
