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
import com.ollitert.llm.server.data.allowlist.RepositoryManager
import com.ollitert.llm.server.data.model.Repository

import com.ollitert.llm.server.proto.BenchmarkResult
import com.ollitert.llm.server.proto.ImportedModel

class FakeProtoDataStoreRepository : ProtoDataStoreRepository {

  private val repos = mutableListOf<Repository>()

  // Benchmark tracking fields — used by BenchmarkViewModelTest to verify operations.
  val storedResults = mutableListOf<BenchmarkResult>()
  val addedResults = mutableListOf<BenchmarkResult>()
  val deletedIds = mutableListOf<String>()

  override suspend fun readRepositories(): List<Repository> = repos.toList()

  override suspend fun addRepository(repo: Repository) { repos.add(repo) }

  override suspend fun seedRepositoryIfAbsent(repo: Repository) {
    if (repos.none { it.id == repo.id }) repos.add(repo)
  }

  override suspend fun updateRepository(repo: Repository) {
    val index = repos.indexOfFirst { it.id == repo.id }
    if (index >= 0) repos[index] = repo
  }

  override suspend fun changeRepository(id: String, change: (Repository) -> Repository) {
    val index = repos.indexOfFirst { it.id == id }
    if (index >= 0) repos[index] = change(repos[index])
  }

  override suspend fun toggleRepositoryEnabled(id: String, enabled: Boolean) {
    val index = repos.indexOfFirst { it.id == id }
    if (index >= 0) repos[index] = repos[index].copy(enabled = enabled)
  }

  override suspend fun removeRepository(id: String) { repos.removeAll { it.id == id } }

  override suspend fun resetRepositories() {
    val builtIn = repos.find { it.isBuiltIn }
    repos.clear()
    if (builtIn != null) repos.add(builtIn.copy(enabled = true, lastError = ""))
  }

  // Unused in RepositoryManager tests — stub implementations.
  override suspend fun saveImportedModels(importedModels: List<ImportedModel>) = Unit
  override suspend fun readImportedModels(): List<ImportedModel> = emptyList()
  override suspend fun reserveImportedModel(fileName: String): Boolean = true
  override suspend fun releaseImportedModel(fileName: String) = Unit
  override suspend fun finalizeImportedModel(info: ImportedModel, expected: ImportedModel?, stagedFile: java.io.File) = Unit
  override suspend fun readExistingImportedModels(): List<ImportedModel> = readImportedModels()
  override suspend fun renameImportedDisplayName(fileName: String, displayName: String): ImportedModel? = null
  override suspend fun removeImportedModel(fileName: String) = Unit
  override suspend fun renameImportedModel(oldFileName: String, newFileName: String, displayName: String): ImportedModel? = null
  override suspend fun replaceImportedModel(expected: ImportedModel, updated: ImportedModel, afterSave: () -> Unit) = afterSave()
  override suspend fun updateImportedModel(fileName: String, updatedModel: ImportedModel) = Unit
  override suspend fun setHasSeenBenchmarkComparisonHelp(seen: Boolean) = Unit
  override suspend fun getHasSeenBenchmarkComparisonHelp(): Boolean = false
  override suspend fun addBenchmarkResult(result: BenchmarkResult) { addedResults.add(result) }
  override suspend fun getAllBenchmarkResults() = storedResults.toList()
  override suspend fun deleteBenchmarkResult(id: String) { deletedIds.add(id) }
  override suspend fun setBenchmarkResults(results: List<BenchmarkResult>) { storedResults.clear(); storedResults.addAll(results) }
  override suspend fun isOnboardingCompleted(): Boolean = true
  override suspend fun setOnboardingCompleted() = Unit
}
