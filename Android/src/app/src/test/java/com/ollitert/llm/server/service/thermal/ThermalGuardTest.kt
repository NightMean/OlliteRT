/*
 * Copyright 2026 OlliteRT contributors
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

package com.ollitert.llm.server.service.thermal

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ThermalGuardTest {
  private var now = 0L
  private var reading: ThermalReading? = ThermalReading(30f, 45f, 33f, 0, 0.5f)
  private var limited = false
  private var cancels = 0

  private fun install(enabled: Boolean = true) {
    ThermalGuard.install(
      read = { reading },
      enabled = { enabled },
      limitedAllowed = { limited },
      clock = { now },
      startSampler = false,
    )
    ThermalGuard.sample()
  }

  @After
  fun tearDown() = ThermalGuard.uninstall()

  @Test
  fun `cool device admits work`() {
    install()
    assertNotNull(ThermalGuard.admit { cancels++ })
  }

  @Test
  fun `hot chip cancels running work once and refuses until below resume point`() {
    install()
    ThermalGuard.admit { cancels++ }!!.running()
    reading = reading!!.copy(computeC = 70f)
    ThermalGuard.sample()
    ThermalGuard.sample()
    assertEquals(1, cancels)
    assertNull(ThermalGuard.admit { })
    reading = reading!!.copy(computeC = 65f)
    ThermalGuard.sample()
    assertNull(ThermalGuard.admit { })
    reading = reading!!.copy(computeC = 59f)
    ThermalGuard.sample()
    assertNotNull(ThermalGuard.admit { })
  }

  @Test
  fun `battery, skin and android status each pause`() {
    for (hot in listOf(
      ThermalReading(40f, 45f, 33f, 0, null),
      ThermalReading(30f, 45f, 43f, 0, null),
      ThermalReading(30f, 45f, 33f, 1, null),
    )) {
      reading = hot
      install()
      assertNotNull(ThermalGuard.refusal())
    }
  }

  @Test
  fun `missing data and a failing sensor fail closed`() {
    reading = null
    install()
    assertNotNull(ThermalGuard.refusal())
    ThermalGuard.install(read = { error("boom") }, enabled = { true }, limitedAllowed = { true }, clock = { now }, startSampler = false)
    ThermalGuard.sample()
    assertNotNull(ThermalGuard.refusal())
  }

  @Test
  fun `a monitor that stops sampling fails closed`() {
    install()
    now += 6_000
    assertNotNull(ThermalGuard.refusal())
  }

  @Test
  fun `limited sensors are refused unless allowed`() {
    reading = ThermalReading(30f, null, null, 0, 0.5f)
    install()
    assertNotNull(ThermalGuard.refusal())
    limited = true
    assertNull(ThermalGuard.refusal())
  }

  @Test
  fun `limited mode bounds run time and enforces rest`() {
    reading = ThermalReading(30f, null, null, 0, 0.5f)
    limited = true
    install()
    val ticket = ThermalGuard.admit { cancels++ }!!
    ticket.running()
    now += 30_000
    ThermalGuard.sample()
    assertEquals(1, cancels)
    ticket.close()
    assertNotNull(ThermalGuard.refusal())
    now += 30_001
    ThermalGuard.sample()
    assertNull(ThermalGuard.refusal())
  }

  @Test
  fun `a failing limited-sensor setting fails closed instead of throwing`() {
    reading = ThermalReading(30f, null, null, 0, 0.5f)
    ThermalGuard.install(read = { reading }, enabled = { true }, limitedAllowed = { error("boom") }, clock = { now }, startSampler = false)
    ThermalGuard.sample()
    assertNotNull(ThermalGuard.refusal())
  }

  @Test
  fun `work admitted while protection was off is cancelled once it is on`() {
    var enabled = false
    ThermalGuard.install(read = { reading }, enabled = { enabled }, limitedAllowed = { false }, clock = { now }, startSampler = false)
    ThermalGuard.sample()
    ThermalGuard.admit { cancels++ }!!.running()
    enabled = true
    reading = reading!!.copy(batteryC = 41f)
    ThermalGuard.sample()
    assertEquals(1, cancels)
  }

  @Test
  fun `disabled protection changes nothing`() {
    reading = null
    install(enabled = false)
    assertNotNull(ThermalGuard.admit { cancels++ })
    assertNull(ThermalGuard.snapshot())
  }
}
