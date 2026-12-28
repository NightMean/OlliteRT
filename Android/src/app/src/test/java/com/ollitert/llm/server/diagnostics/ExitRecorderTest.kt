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

package com.ollitert.llm.server.diagnostics

import android.app.ApplicationExitInfo
import com.ollitert.llm.server.data.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitRecorderTest {
  @Test
  fun reportsAnEndOfTheServerButNotTheNormalEndOfAnAppInTheBackground() {
    listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED).forEach {
      assertEquals(LogLevel.ERROR, exitLevel(it, isServerActive = true))
      assertNull(exitLevel(it, isServerActive = false))
    }
    assertEquals(LogLevel.ERROR, exitLevel(ApplicationExitInfo.REASON_CRASH_NATIVE, isServerActive = false))
    assertEquals(LogLevel.WARNING, exitLevel(ApplicationExitInfo.REASON_USER_REQUESTED, isServerActive = true))
  }

  @Test
  fun signal9IsReportedAsPossibleLowMemory() {
    assertTrue("low memory" in exitCause(ApplicationExitInfo.REASON_SIGNALED, status = 9))
    assertTrue("signal 6" in exitCause(ApplicationExitInfo.REASON_SIGNALED, status = 6))
  }

  @Test
  fun findsTheMainThreadInTheReportOfAnAppThatDidNotRespond() {
    val report = "DALVIK THREADS (2):\n\"worker\" tid=3\n  at a.B.run\n\n\"main\" prio=5 tid=1 Blocked\n  at a.B.lock\n  at a.B.main\n\n\"other\" tid=4\n  at c.D"
    assertEquals("\"main\" prio=5 tid=1 Blocked\n  at a.B.lock\n  at a.B.main", mainThreadOf(report))
  }
}
