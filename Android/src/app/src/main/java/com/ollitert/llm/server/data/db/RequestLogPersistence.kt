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

package com.ollitert.llm.server.data.db

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.forgetEarlierExits
import com.ollitert.llm.server.data.prefs.DEFAULT_IN_MEMORY_LOG_CAP
import com.ollitert.llm.server.data.prefs.HARD_MAX_PERSISTED_LOG_ENTRIES
import com.ollitert.llm.server.data.prefs.HARD_MAX_RETAINED_LOG_BODY_CHARS
import com.ollitert.llm.server.data.prefs.MAX_PRUNE_INTERVAL_MS
import com.ollitert.llm.server.data.prefs.MIN_PRUNE_INTERVAL_MS
import com.ollitert.llm.server.data.prefs.STARTUP_LOAD_MAX_ENTRIES
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogRepository
import com.ollitert.llm.server.data.repository.RequestLogStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import com.ollitert.llm.server.data.prefs.getLogAutoDeleteMinutes

import com.ollitert.llm.server.data.prefs.getLogMaxEntries

import com.ollitert.llm.server.data.prefs.isLogPersistenceEnabled
/**
 * Write-behind persistence bridge between [RequestLogStore] (in-memory) and Room.
 *
 * Registers as a [RequestLogStore.PersistenceCallback] and asynchronously writes
 * entries to the database on [Dispatchers.IO]. Only terminal state changes are persisted
 * (create + complete/cancel) — streaming partialText updates are skipped, resulting in
 * exactly 2 DB writes per request.
 *
 * When persistence is disabled (default), nothing is written. Clearing still deletes the rows
 * that were saved earlier. The callback is still
 * registered so that enabling persistence mid-session works immediately.
 */
@Singleton
class RequestLogPersistence @Inject constructor(
  private val dao: RequestLogDao,
  @param:ApplicationContext private val context: Context,
) : RequestLogRepository, RequestLogStore.PersistenceCallback {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val databaseWriter = RequestLogDatabaseWriter(dao, scope) { operation, error ->
    Log.e(TAG, "Request-log database operation failed: $operation", error)
  }
  private var pruningJob: Job? = null
  private val isEnabled: Boolean get() = ServerPrefs.isLogPersistenceEnabled(context)

  /**
   * Initialize the persistence layer. Called once from [Application.onCreate].
   * Registers the callback, syncs max entries, loads from DB, and schedules pruning.
   */
  override fun initialize() {
    RequestLogStore.setPersistenceCallback(this)
    updateMaxEntries()

    if (isEnabled) {
      // Submission order guarantees pruning finishes before the persisted snapshot is loaded.
      prune()
      loadFromDb()
      schedulePruning()
    }
  }

  /**
   * Sync the in-memory entry cap with the persistence setting.
   * When persistence is OFF → 100 (original default). When ON → configured max.
   */
  override fun updateMaxEntries() {
    val max = if (isEnabled) ServerPrefs.getLogMaxEntries(context) else DEFAULT_IN_MEMORY_CAP
    RequestLogStore.setMaxEntries(max)
  }

  // --- PersistenceCallback implementation ---

  override fun onEntryAdded(entry: RequestLogEntry) {
    if (!isEnabled) return
    val entity = RequestLogEntity.fromEntry(entry)
    databaseWriter.enqueue("persist new entry ${entry.id}") {
      upsert(entity)
    }
  }

  override fun onEntryUpdated(entry: RequestLogEntry, isTerminal: Boolean) {
    // Only persist terminal state changes (pending→complete or cancelled).
    // Streaming partialText updates fire every ~300ms and are intentionally skipped.
    if (!isEnabled || !isTerminal) return
    val entity = RequestLogEntity.fromEntry(entry)
    databaseWriter.enqueue("persist terminal entry ${entry.id}") {
      upsert(entity)
    }
  }

  override fun onEntriesCleared() {
    // Also while saving is off: rows from before would come back when it is turned on again.
    databaseWriter.enqueue("clear persisted entries") {
      deleteAll()
    }
    scope.launch { forgetEarlierExits(context) }
  }

  // --- Public operations for Settings UI ---

  /**
   * Persist all current in-memory entries to the DB.
   * Called when the user enables persistence for the first time —
   * syncs the existing session's logs so they survive the next restart.
   *
   * Entity conversion (extras JSON serialization for potentially thousands of
   * full-body entries) happens on the writer's background thread, not the
   * caller's (UI) thread.
   */
  override fun persistCurrentEntries() {
    databaseWriter.enqueue("persist current entries") {
      val entities = RequestLogStore.entries.value.map { RequestLogEntity.fromEntry(it) }
      upsertAll(entities)
    }
  }

  /** Explicitly wipe the database (from "Clear Persisted Logs" button in Settings). */
  override fun clearPersistedLogs() {
    databaseWriter.enqueue("clear persisted entries from settings") {
      deleteAll()
    }
  }

  // --- Internal ---

  override fun loadFromDb() {
    val maxEntries = ServerPrefs.getLogMaxEntries(context)
    val dbLimit = startupLoadLimit(maxEntries)
    databaseWriter.enqueue("load persisted entries") {
      // One row that is too large makes the whole query fail, and the history stays empty.
      clearOversizedExtras(RequestLogEntity.MAX_READABLE_EXTRAS_BYTES)
      val ids = newestWithinBudget(getRecentSizes(dbLimit), HARD_MAX_RETAINED_LOG_BODY_CHARS)
      val entries = ids.chunked(LOAD_CHUNK_ENTRIES).flatMap { chunk -> getByIds(chunk).map { it.toEntry() } }
      if (entries.isNotEmpty()) RequestLogStore.loadEntries(entries)
    }
  }

  /** Run age-based and count-based pruning on both the database and in-memory entries. */
  override fun prune() {
    val retentionMinutes = ServerPrefs.getLogAutoDeleteMinutes(context)
    val maxCount = ServerPrefs.getLogMaxEntries(context)
    databaseWriter.enqueue("prune persisted entries") {
      // Age-based pruning — 0 means disabled (keep indefinitely).
      if (retentionMinutes > 0) {
        val cutoffMs = System.currentTimeMillis() - (retentionMinutes * 60_000L)
        deleteOlderThan(cutoffMs)
        RequestLogStore.removeOlderThan(cutoffMs)
      }

      // Count-based pruning — user limit, or the absolute DB cap when the user
      // disabled limits entirely ("0 = keep all" must not mean "grow forever").
      pruneToCount(effectivePruneCount(maxCount))
    }
  }

  /**
   * Schedule periodic pruning based on the user's auto-delete setting.
   * Interval = configured retention period, clamped between 1 minute and 6 hours.
   * If auto-delete is disabled (0), falls back to 6 hours for count-based pruning only.
   *
   * The job lives as long as the process, also while the server is stopped: [initialize]
   * runs once per process, so nothing would start it again with the next server start.
   */
  override fun schedulePruning() {
    pruningJob?.cancel()
    if (!isEnabled) return
    pruningJob = scope.launch {
      while (isActive) {
        val retentionMinutes = ServerPrefs.getLogAutoDeleteMinutes(context)
        val intervalMs = if (retentionMinutes > 0) {
          (retentionMinutes * 60_000L).coerceIn(
            MIN_PRUNE_INTERVAL_MS,
            MAX_PRUNE_INTERVAL_MS
          )
        } else {
          MAX_PRUNE_INTERVAL_MS
        }
        delay(intervalMs)
        prune()
      }
    }
  }

  companion object {
    private const val TAG = "OlliteRT.LogPersist"
    private const val DEFAULT_IN_MEMORY_CAP = DEFAULT_IN_MEMORY_LOG_CAP

    /** Each entry is in memory twice while it is read, so only a few are read together. */
    private const val LOAD_CHUNK_ENTRIES = 8

    /**
     * The newest entries that fit into [budgetChars] together. Loading all rows first would
     * stop the app with an out-of-memory error at every start, because it runs in onCreate.
     */
    internal fun newestWithinBudget(newestFirst: List<RequestLogSize>, budgetChars: Long): List<String> {
      var chars = 0L
      return newestFirst.takeWhile { chars += it.extrasChars; chars <= budgetChars }.map { it.id }
    }

    /**
     * Entries loaded into RAM at startup. The "no limit" setting (0) previously
     * loaded up to [HARD_MAX_IN_MEMORY_ENTRIES] full-body rows at launch — a heap
     * spike racing model load on low-RAM devices.
     */
    internal fun startupLoadLimit(maxEntries: Int): Int =
      if (maxEntries == 0) STARTUP_LOAD_MAX_ENTRIES else maxEntries

    /** User count limit, or the absolute DB cap when the user disabled limits (0). */
    internal fun effectivePruneCount(maxCount: Int): Int =
      if (maxCount > 0) maxCount else HARD_MAX_PERSISTED_LOG_ENTRIES
  }
}
