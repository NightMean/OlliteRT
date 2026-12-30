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
package com.ollitert.llm.server.service.http

import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.repository.RequestLogStore
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EmbeddingLogBodyTest {

  @After
  fun clearLog() = RequestLogStore.clear()

  @Test
  fun `each vector keeps its first numbers and the result stays valid JSON`() {
    val vector = (1..768).joinToString(",") { "-0.0$it" }
    val response = """{"object":"list","data":[{"object":"embedding","embedding":[$vector],"index":0},""" +
      """{"embedding" : [ 1.5e-3, 2, 3, 4, 5 ],"object":"embedding","index":1}],"usage":{"prompt_tokens":38}}"""

    val short = shortenEmbeddingVectors(response)

    assertEquals(
      """{"object":"list","data":[{"object":"embedding","embedding":[-0.01,-0.02,-0.03,"… 765 more"],"index":0},""" +
        """{"embedding" : [ 1.5e-3, 2, 3,"… 2 more"],"object":"embedding","index":1}],"usage":{"prompt_tokens":38}}""",
      short,
    )
    Json.parseToJsonElement(short)
  }

  @Test
  fun `a base64 vector is replaced by its size`() {
    val vector = "A".repeat(4096)

    assertEquals(
      """{"data":[{"embedding":"… 768 numbers as base64"}]}""",
      shortenEmbeddingVectors("""{"data":[{"embedding":"$vector"}]}"""),
    )
  }

  @Test
  fun `other bodies stay as they are`() {
    val bodies = listOf(
      """{"error":{"message":"No \"embedding\": model"}}""",
      """{"embedding":[0.1,0.2,0.3]}""",
      """{"embedding":[]}""",
      """{"embedding":[0.1,0.2,0.3,0.4""",
      """{"embedding":""",
      "",
    )

    for (body in bodies) assertSame(body, shortenEmbeddingVectors(body))
  }

  @Test
  fun `the log stores the short vector and the size of the full response`() {
    RequestLogStore.add(RequestLogEntry(id = "e", method = "POST", path = EMBEDDINGS_PATH, isPending = true))
    val body = """{"data":[{"embedding":[1,2,3,${"4,".repeat(700)}5]}]}"""

    finalizeLogEntry("e", 0L, HttpResponse.Json(200, body), """{"input":"a"}""", body, "Embedder")

    val entry = RequestLogStore.entries.value.single()
    assertEquals("""{"data":[{"embedding":[1,2,3,"… 701 more"]}]}""", entry.responseBody)
    assertEquals(body.length, entry.originalResponseBodySize)
  }
}
