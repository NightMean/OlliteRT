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

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal const val THERMAL_REFUSED_ERROR = "thermal_protection"

data class ThermalSnapshot(
  val reading: ThermalReading?,
  val mode: SensorMode,
  val refusal: String?,
  val limitedAllowed: Boolean,
)

/**
 * Process-wide thermal gate for native inference. Refuses new work and cancels running work while the
 * device is hot, while temperatures cannot be read, or while the monitor itself has stopped sampling.
 * Inactive until [install] is called and while the protection setting is off.
 */
object ThermalGuard {
  /** A registered inference. [close] must be called once native work has settled. */
  class Ticket internal constructor(private val cancel: () -> Unit) {
    @Volatile internal var runningSince: Long? = null
    private var cancelled = false

    fun running() {
      runningSince = ThermalGuard.clock()
    }

    fun close() = ThermalGuard.release(this)

    internal fun cancelOnce() {
      if (cancelled) return
      cancelled = true
      cancel()
    }
  }

  private const val SAMPLE_MS = 1_000L
  private const val STALE_MS = 5_000L

  private val lock = Any()
  private val tickets = mutableSetOf<Ticket>()
  private var read: (() -> ThermalReading?)? = null
  private var enabled: () -> Boolean = { false }
  private var limitedAllowed: () -> Boolean = { false }
  private var clock: () -> Long = { System.nanoTime() / 1_000_000 }
  private var limits = ThermalLimits()
  private var policy = ThermalPolicy(limits)
  private var reading: ThermalReading? = null
  private var verdict = ThermalVerdict(SensorMode.NONE, true, "no sample yet")
  private var sampledAt: Long? = null
  private var restUntil = 0L
  private var sampler: ScheduledExecutorService? = null

  fun install(
    read: () -> ThermalReading?,
    enabled: () -> Boolean,
    limitedAllowed: () -> Boolean,
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
    limits: ThermalLimits = ThermalLimits(),
    startSampler: Boolean = true,
  ) {
    synchronized(lock) {
      sampler?.shutdownNow()
      sampler = null
      this.read = read
      this.enabled = enabled
      this.limitedAllowed = limitedAllowed
      this.clock = clock
      this.limits = limits
      policy = ThermalPolicy(limits)
      reading = null
      sampledAt = null
      restUntil = 0
      tickets.clear()
    }
    if (startSampler) {
      val executor = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "OlliteRT-Thermal").apply { isDaemon = true } }
      executor.scheduleWithFixedDelay({
        // A scheduled task that throws is never run again, so nothing may escape.
        try { sample() } catch (_: Throwable) { }
      }, 0, SAMPLE_MS, TimeUnit.MILLISECONDS)
      synchronized(lock) { sampler = executor }
    }
  }

  internal fun uninstall() = synchronized(lock) {
    sampler?.shutdownNow()
    sampler = null
    read = null
    enabled = { false }
    tickets.clear()
  }

  /** Takes one sample and cancels anything that must stop. Never throws, so the sampler cannot die. */
  internal fun sample() {
    val source = synchronized(lock) { read } ?: return
    val value = try { source() } catch (_: Throwable) { null }
    val toCancel = synchronized(lock) {
      reading = value
      verdict = policy.evaluate(value)
      sampledAt = clock()
      if (!isEnabled()) return@synchronized emptyList<Ticket>()
      if (refusalLocked(ignoreRest = true) != null) {
        tickets.toList()
      } else if (verdict.mode == SensorMode.LIMITED) {
        val now = clock()
        tickets.filter { ticket -> ticket.runningSince?.let { now - it >= limits.limitedMaxRunMs } == true }
      } else {
        emptyList()
      }
    }
    toCancel.forEach { ticket -> try { ticket.cancelOnce() } catch (_: Throwable) { } }
  }

  /** Why new inference would be refused right now, or null when it is allowed. */
  fun refusal(): String? = synchronized(lock) { refusalLocked(ignoreRest = false) }

  /** Admits one inference, or returns null when it must be refused. */
  fun admit(cancel: () -> Unit): Ticket? = synchronized(lock) {
    if (refusalLocked(ignoreRest = false) != null) return@synchronized null
    Ticket(cancel).also { tickets.add(it) }
  }

  fun snapshot(): ThermalSnapshot? = synchronized(lock) {
    if (read == null || !isEnabled()) return@synchronized null
    ThermalSnapshot(reading, verdict.mode, refusalLocked(ignoreRest = false), isLimitedAllowed())
  }

  private fun release(ticket: Ticket) = synchronized(lock) {
    if (!tickets.remove(ticket)) return@synchronized
    val since = ticket.runningSince ?: return@synchronized
    if (verdict.mode == SensorMode.LIMITED) {
      // Without chip sensors, rest at least as long as the chip just worked.
      restUntil = clock() + maxOf(limits.limitedMinRestMs, clock() - since)
    }
  }

  private fun isEnabled(): Boolean = try { enabled() } catch (_: Throwable) { true }

  private fun isLimitedAllowed(): Boolean = try { limitedAllowed() } catch (_: Throwable) { false }

  private fun refusalLocked(ignoreRest: Boolean): String? {
    if (read == null || !isEnabled()) return null
    val at = sampledAt
    if (at == null || clock() - at > STALE_MS) return "thermal monitor is not sampling"
    if (verdict.hot) return verdict.reason ?: "cooling down"
    if (verdict.mode == SensorMode.LIMITED) {
      if (!isLimitedAllowed()) return "chip temperature is not readable and limited-sensor mode is not allowed"
      if (!ignoreRest && clock() < restUntil) return "resting between requests"
    }
    return null
  }
}
