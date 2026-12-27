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

package com.ollitert.llm.server.data.storage

import android.content.Context
import com.ollitert.llm.server.data.model.IMPORTS_DIR
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModelFileManagerTest {

  private lateinit var parentDir: File
  private lateinit var externalFilesDir: File
  private lateinit var context: Context
  private lateinit var manager: ModelFileManager

  @Before
  fun setUp() {
    parentDir = createTempDirectory("model_file_mgr_test").toFile()
    externalFilesDir = File(parentDir, "files").also { it.mkdirs() }
    context = mockk(relaxed = true) {
      every { getExternalFilesDir(null) } returns externalFilesDir
    }
    manager = ModelFileManager(context, externalFilesDir)
  }

  @After
  fun tearDown() {
    parentDir.deleteRecursively()
  }

  @Test
  fun deleteFileFromExternalFilesDirRejectsParentTraversal() {
    val outsideFile = File(parentDir, "sensitive.txt").also { it.writeText("keep me") }

    assertFalse(manager.isFileInExternalFilesDir("../sensitive.txt"))
    manager.deleteFileFromExternalFilesDir("../sensitive.txt")

    assertTrue("Traversal must not delete files outside externalFilesDir", outsideFile.exists())
  }

  @Test
  fun deleteFileFromExternalFilesDirDeletesContainedFile() {
    val importsDir = File(externalFilesDir, IMPORTS_DIR).also { it.mkdirs() }
    val contained = File(importsDir, "model.litertlm").also { it.writeText("model") }

    assertTrue(manager.isFileInExternalFilesDir("$IMPORTS_DIR/model.litertlm"))
    manager.deleteFileFromExternalFilesDir("$IMPORTS_DIR/model.litertlm")

    assertFalse(contained.exists())
  }

  @Test
  fun deleteFilesFromImportDirRejectsTraversalOutsideImportsDir() {
    File(externalFilesDir, IMPORTS_DIR).mkdirs()
    val siblingFile = File(externalFilesDir, "keep.json").also { it.writeText("{}") }

    manager.deleteFilesFromImportDir("$IMPORTS_DIR/../keep")

    assertTrue(siblingFile.exists())
  }
}
