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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Size of one entry, to decide how many entries fit into memory. */
data class RequestLogSize(val id: String, val extrasChars: Long)

/** Room DAO for persisted request log entries. */
@Dao
interface RequestLogDao {

  /** Insert or update a single log entry (upsert by primary key). */
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: RequestLogEntity)

  /** Bulk insert/update — used when persistence is first enabled to sync current in-memory entries. */
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertAll(entities: List<RequestLogEntity>)

  /** The most recent [limit] entries without their content, newest first. */
  @Query(
    "SELECT id, length(extras) AS extrasChars FROM request_logs ORDER BY timestamp DESC, id DESC LIMIT :limit"
  )
  suspend fun getRecentSizes(limit: Int): List<RequestLogSize>

  /** Load entries by id, newest first. */
  @Query("SELECT * FROM request_logs WHERE id IN (:ids) ORDER BY timestamp DESC, id DESC")
  suspend fun getByIds(ids: List<String>): List<RequestLogEntity>

  /** Removes the details of rows that are too large to read. The rest of the entry stays. */
  @Query("UPDATE request_logs SET extras = '{}' WHERE length(CAST(extras AS BLOB)) > :maxBytes")
  suspend fun clearOversizedExtras(maxBytes: Int)

  /** Delete all persisted log entries. */
  @Query("DELETE FROM request_logs")
  suspend fun deleteAll()

  /** Delete entries older than the given timestamp (age-based pruning). */
  @Query("DELETE FROM request_logs WHERE timestamp < :olderThanMs")
  suspend fun deleteOlderThan(olderThanMs: Long)

  /**
   * Keep only the newest [maxCount] entries, delete the rest (count-based pruning).
   * Uses the primary key as a deterministic tie-breaker when timestamps match.
   */
  @Query(
    """
    DELETE FROM request_logs WHERE id NOT IN (
      SELECT id FROM request_logs ORDER BY timestamp DESC, id DESC LIMIT :maxCount
    )
    """
  )
  suspend fun pruneToCount(maxCount: Int)

  /** Total number of persisted entries. */
  @Query("SELECT COUNT(*) FROM request_logs")
  suspend fun count(): Int
}
