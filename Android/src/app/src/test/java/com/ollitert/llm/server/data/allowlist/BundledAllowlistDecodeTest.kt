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

package com.ollitert.llm.server.data.allowlist

import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.common.hasMediaTekNpu
import com.ollitert.llm.server.common.hexagonNpuOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Decodes the canonical repo allowlist JSON directly on the JVM so schema or
 * field regressions fail fast in unit tests before packaging an APK.
 */
class BundledAllowlistDecodeTest {

  private fun findAllowlistFile(): File {
    val candidates = listOf(
      File("../../../model_allowlists/v1/model_allowlist.json"),
      File("../../model_allowlists/v1/model_allowlist.json"),
      File("model_allowlists/v1/model_allowlist.json"),
    )
    return candidates.firstOrNull { it.exists() }
      ?: error("Bundled model_allowlist.json not found from cwd=${File(".").absolutePath}")
  }

  @Test
  fun releasedAppsCanReadTheList() {
    // All released apps download this list. Up to 0.9.7, one missing field here makes the whole list unreadable.
    val models = Json.parseToJsonElement(findAllowlistFile().readText()).jsonObject.getValue("models").jsonArray
    for (model in models) {
      model.jsonObject["socToModelFiles"]?.jsonObject?.forEach { (soc, file) ->
        val missing = setOf("modelFile", "url", "commitHash", "sizeInBytes") - file.jsonObject.keys
        assertTrue("${model.jsonObject["name"]}/$soc needs $missing, with null if there is no value", missing.isEmpty())
      }
    }
  }

  @Test
  fun bundledAllowlistDecodesCleanlyWithValidEntries() {
    val allowlistFile = findAllowlistFile()
    val allowlist = ModelAllowlistJson.decode(allowlistFile.readText())

    assertEquals(ModelAllowlist.SUPPORTED_SCHEMA_VERSION, allowlist.schemaVersion)
    assertTrue("contentVersion should be positive", allowlist.contentVersion > 0)
    assertTrue("Bundled allowlist must contain at least one model", allowlist.models.isNotEmpty())

    val limits = allowlist.models.flatMap { listOfNotNull(it.minAppVersion, it.maxAppVersion) }.mapNotNull(SemVer::parse)
    for (version in limits.distinct()) {
      val names = allowlist.filterCompatible(version).models.map { it.name }
      assertEquals("Model names must be unique in version $version", names.distinct(), names)
    }
    // Versions up to 0.9.7 keep the first entry of a modelId before they look at the app version.
    val released = SemVer(0, 9, 7)
    for ((modelId, entries) in allowlist.models.groupBy { it.modelId }) {
      assertTrue(
        "The entry for version $released must be the first one of $modelId",
        entries.none { it.isCompatibleWith(released) } || entries.first().isCompatibleWith(released),
      )
    }

    for (model in allowlist.models) {
      assertTrue("Model name must not be blank", model.name.isNotBlank())
      assertFalse("Model name must not contain '/': ${model.name}", model.name.contains('/'))
      assertTrue("modelId must not be blank for ${model.name}", model.modelId.isNotBlank())
      assertTrue("description must not be blank for ${model.name}", model.description.isNotBlank())
      assertTrue("sizeInBytes must be > 0 for ${model.name}", model.sizeInBytes > 0L)

      assertTrue(
        "modelFile '${model.modelFile}' for ${model.name} must end with .litertlm",
        model.modelFile.endsWith(".litertlm"),
      )
      assertFalse(
        "modelFile '${model.modelFile}' for ${model.name} must be a plain filename",
        model.modelFile.contains('/') || model.modelFile.contains('\\') || model.modelFile.contains(".."),
      )

      val minVer = model.minAppVersion?.let { version ->
        assertNotNull("Invalid minAppVersion '$version' for ${model.name}", SemVer.parse(version))
        SemVer.parse(version)!!
      }
      val maxVer = model.maxAppVersion?.let { version ->
        assertNotNull("Invalid maxAppVersion '$version' for ${model.name}", SemVer.parse(version))
        SemVer.parse(version)!!
      }
      if (minVer != null && maxVer != null) {
        assertTrue(
          "maxAppVersion ($maxVer) must be >= minAppVersion ($minVer) for ${model.name}",
          maxVer >= minVer,
        )
      }

      val config = model.defaultConfig
      config.topK?.let { assertTrue("topK must be > 0 for ${model.name}", it > 0) }
      config.topP?.let { assertTrue("topP must be in 0..1 for ${model.name}", it in 0f..1f) }
      config.temperature?.let { assertTrue("temperature must be >= 0 for ${model.name}", it >= 0f) }
      config.maxTokens?.let { assertTrue("maxTokens must be > 0 for ${model.name}", it > 0) }
      config.maxContextLength?.let { assertTrue("maxContextLength must be > 0 for ${model.name}", it > 0) }

      val accelerators = config.accelerators
      assertTrue("accelerators must not be blank for ${model.name}", !accelerators.isNullOrBlank())
      assertTrue(
        "accelerators '$accelerators' must resolve to at least one supported accelerator for ${model.name}",
        parseAccelerators(accelerators!!).isNotEmpty(),
      )
      config.visionAccelerator?.let { visionAccel ->
        assertTrue(
          "visionAccelerator '$visionAccel' must be a valid accelerator for ${model.name}",
          parseAccelerators(visionAccel).isNotEmpty(),
        )
      }

      model.textToSpeech?.let { speech ->
        // The app would use another voice without a message.
        val voices = speech.voices.values.flatten()
        assertTrue("voice '${config.voice}' of ${model.name} must be in its list of voices", config.voice in voices)
        assertEquals("Voices of ${model.name} must be unique", voices.distinct(), voices)
      }

      model.socToModelFiles?.forEach { (socKey, socFile) ->
        // Phones look up their own chip name, so a key such as "tensor_g5" would hide the file.
        assertTrue(
          "SoC key '$socKey' of ${model.name} must be the name of a supported chip in lowercase",
          socKey == socKey.lowercase() &&
            (Regex("tensor g\\d").matches(socKey) || hexagonNpuOf(socKey) != null || hasMediaTekNpu(socKey)),
        )
        socFile.modelFile?.let { fileName ->
          assertTrue(
            "SoC modelFile '$fileName' for ${model.name}/$socKey must end with .litertlm",
            fileName.endsWith(".litertlm"),
          )
        }
        socFile.sizeInBytes?.let { size ->
          assertTrue("SoC sizeInBytes must be > 0 for ${model.name}/$socKey", size > 0L)
        }
      }
    }
  }
}
