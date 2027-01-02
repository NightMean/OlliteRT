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

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Model
import com.google.ai.edge.litertlm.Message
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.runtime.AnswerEnd
import com.ollitert.llm.server.runtime.ConversationCacheTracker
import com.ollitert.llm.server.service.inference.ConversationPreparation
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.LlmRunResult
import com.ollitert.llm.server.service.inference.ModelLifecycle
import com.ollitert.llm.server.service.inference.PreparedMultimodalMessages
import com.ollitert.llm.server.service.inference.PromptCompactor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EndpointHandlerContractsTest {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val context: Context = mockk(relaxed = true)
  private val inferenceRunner: InferenceRunner = mockk(relaxed = true)
  private val modelLifecycle: ModelLifecycle = mockk(relaxed = true)

  private fun textOnlyModel() = Model(name = "text-only", capabilities = emptySet())

  private fun stubModelLifecycle(model: Model) {
    every { modelLifecycle.selectModel(any()) } returns ModelLifecycle.ModelSelection.Ok(model)
    every { modelLifecycle.prepareUnusableOldMedia(any(), any(), any()) } answers {
      PreparedMultimodalMessages(firstArg())
    }
    every { modelLifecycle.decodeMediaPayloads(any(), any(), any(), any()) } returns
      (emptyList<ByteArray>() to emptyList())
  }

  @Before
  fun setUp() {
    mockkStatic(Log::class)
    every { Log.d(any(), any()) } returns 0
    every { Log.i(any(), any()) } returns 0
    every { Log.w(any<String>(), any<String>()) } returns 0
    every { Log.e(any(), any()) } returns 0
    ServerMetrics.resetForTesting()
    ConversationCacheTracker.invalidateCachedTurns("text-only")
  }

  @After
  fun tearDown() {
    ConversationCacheTracker.invalidateCachedTurns("text-only")
    ServerMetrics.resetForTesting()
    unmockkAll()
  }

  // ── ChatCompletionsHandler ───────────────────────────────────────────────

  @Test
  fun chatRejectsImageAndAudioWhenModelLacksCapability() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }

    val imageResp = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}]}]}""",
    )
    assertEquals(400, imageResp.statusCode)
    assertTrue((imageResp as HttpResponse.Json).body.contains("does not support image input"))

    val audioResp = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}]}]}""",
    )
    assertEquals(400, audioResp.statusCode)
    assertTrue((audioResp as HttpResponse.Json).body.contains("does not support audio input"))
  }

  @Test
  fun oldMediaDoesNotEndTheConversationOnATextOnlyModel() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val chat = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val responses = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val image = """{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}"""
    val audio = """{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}"""
    val inputImage = """{"type":"input_image","image_url":"data:image/png;base64,AAAA"}"""
    val inputAudio = """{"type":"input_audio","input_audio":{"data":"AAAA","format":"wav"}}"""
    val answer = """{"role":"assistant","content":"A cat."}"""
    fun user(part: String) = """{"role":"user","content":[$part]}"""
    suspend fun chatStatus(messages: String) = chat.handleChatCompletion("""{"messages":[$messages]}""").statusCode
    suspend fun responsesStatus(input: String) = responses.handleResponses("""{"input":[$input]}""").statusCode

    val question = """{"role":"user","content":"hello"}"""
    assertEquals(200, chatStatus("${user(image)},$answer,$question"))
    assertEquals(200, chatStatus("${user(audio)},$answer,$question"))
    assertEquals(200, responsesStatus("${user(inputImage)},$answer,$question"))
    assertEquals(200, responsesStatus("${user(inputAudio)},$answer,$question"))
    // New media is still an error, also when the client starts the answer itself.
    assertEquals(400, chatStatus("$question,$answer,${user(image)}"))
    assertEquals(400, chatStatus("${user(image)},$answer"))
    assertEquals(400, responsesStatus("$question,$answer,${user(inputImage)}"))
    // This endpoint does not send audio to the model, also when the model can hear.
    stubModelLifecycle(textOnlyModel().copy(capabilities = setOf(ModelCapability.AUDIO)))
    assertEquals(400, responsesStatus("$question,$answer,${user(inputAudio)}"))
    assertEquals(200, responsesStatus("${user(inputAudio)},$answer,$question"))
  }

  @Test
  fun trimPromptReportsOnlyWhatItCutsWhenTheRuntimeGetsTheTools() = runBlocking {
    stubModelLifecycle(textOnlyModel().copy(configValues = mapOf(ConfigKeys.MAX_TOKENS.id to 4096)))
    val prefs = RequestPrefsSnapshot(autoTrimPrompts = true, schemaInjectionToolCalling = true)
    suspend fun request(systemChars: Int, userText: String): List<String> {
      val events = mutableListOf<String>()
      val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, { events += it }) { "r1" }
      handler.handleChatCompletion(
        """{"messages":[{"role":"system","content":"${"s".repeat(systemChars)}"},{"role":"user","content":"$userText"}],
          "tools":[{"type":"function","function":{"name":"get_weather"}}]}""",
        prefs = prefs,
      )
      return events
    }

    // The tools and the system prompt leave no room, so the short message goes out complete.
    val complete = request(systemChars = 12300, userText = "Turn on the kitchen light")
    assertTrue("$complete", complete.any { it.startsWith("request_start") && "promptChars=25 " in it })
    assertFalse("$complete", complete.any { it.startsWith("prompt_compacted") })

    val trimmed = request(systemChars = 11000, userText = "x".repeat(3000))
    assertTrue("$trimmed", trimmed.any { it.startsWith("prompt_compacted") && "trimmed" in it })
  }

  /** A tool conversation must continue only when the runtime would build the same one again. */
  @Test
  fun toolConversationIsBuiltAgainWhenTheRequestChangesItsMeaning() = runBlocking {
    stubModelLifecycle(Model(name = "text-only", capabilities = setOf(ModelCapability.THINKING)))
    val continued = mutableListOf<Boolean>()
    var answer = "Done"
    coEvery {
      inferenceRunner.runLlm(
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
      )
    } answers {
      @Suppress("UNCHECKED_CAST")
      val prepare = args.first { it is Function0<*> } as () -> ConversationPreparation
      continued += prepare().incrementalUserText != null
      LlmRunResult(text = answer, error = null, ttfbMs = 1L, totalMs = 2L, generatedChunks = 5)
    }
    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val rules = """{"role":"system","content":"A"},{"role":"developer","content":"B"}"""
    val swappedRules = """{"role":"developer","content":"B"},{"role":"system","content":"A"}"""
    suspend fun isContinued(
      firstOptions: String = "", nextRules: String = rules, nextOptions: String = firstOptions, nextThinking: Boolean = false,
      firstAnswer: String = "Done",
    ): Boolean {
      answer = firstAnswer
      ConversationCacheTracker.invalidateCachedTurns("text-only")
      suspend fun send(messages: String, options: String, thinking: Boolean) = handler.runChatCompletion(
        req = json.decodeFromString("""{"messages":[$messages],"tools":[{"type":"function","function":{"name":"turn_on"}}]$options}"""),
        enableThinkingOverride = thinking,
      )
      val question = """{"role":"user","content":"Hi"}"""
      val answerMessage = """{"role":"assistant","content":"$firstAnswer"}"""
      send("$rules,$question", firstOptions, thinking = false)
      send("$nextRules,$question,$answerMessage,$question", nextOptions, nextThinking)
      return continued.last()
    }

    val results = mapOf(
      "same request" to isContinued(),
      "thinking changed" to isContinued(nextThinking = true),
      "instructions in another order" to isContinued(nextRules = swappedRules),
      "fixed seed" to isContinued(firstOptions = ""","seed":42"""),
      "answer cut at the limit" to isContinued(firstOptions = ""","max_tokens":5"""),
      // The runtime gives the text of a cut call as one piece, so the number of pieces does not show the limit.
      "call cut at the limit" to isContinued(firstAnswer = "<|tool_call>call:turn_on{na"),
    )
    assertEquals(setOf("same request"), results.filterValues { it }.keys)
  }

  /** A translation model needs its languages, and it translates everything that the text contains. */
  @Test
  fun templateValuesReachTheRuntimeTogetherWithTheRealMessages() = runBlocking {
    class Sent(val prompt: String, val history: List<*>, val preparation: ConversationPreparation)
    stubModelLifecycle(Model(name = "text-only", capabilities = setOf(ModelCapability.THINKING)))
    val sent = mutableListOf<Sent>()
    coEvery {
      inferenceRunner.runLlm(
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
      )
    } answers {
      @Suppress("UNCHECKED_CAST")
      val prepare = args.first { it is Function0<*> } as () -> ConversationPreparation
      val history = args.filterIsInstance<List<*>>().firstOrNull { it.firstOrNull() is Message }
      sent += Sent(args[1] as String, history.orEmpty(), prepare())
      LlmRunResult(text = "Hallo", error = null, ttfbMs = 1L, totalMs = 2L, generatedChunks = 5)
    }
    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    suspend fun send(kwargs: String, messages: String): Int =
      handler.handleChatCompletion("""{"messages":[$messages],"chat_template_kwargs":$kwargs}""").statusCode
    val first = """{"role":"user","content":"Hello"}"""
    val next = """$first,{"role":"assistant","content":"Hallo"},{"role":"user","content":"Bye"}"""
    val german = """{"target_lang":"de","source_lang":null,"glossary":[{"source":"a","target":"b"}],"level":1e1}"""
    val germanValues = mapOf("target_lang" to "de", "glossary" to listOf(mapOf("source" to "a", "target" to "b")), "level" to 10.0)

    assertEquals(200, send(german, next))
    assertEquals("Bye", sent.last().prompt)
    assertEquals(2, sent.last().history.size)
    assertEquals(germanValues, sent.last().preparation.templateValues)

    // The runtime already has the earlier messages in German, so another language needs a new conversation.
    send(german, first)
    send(german, next)
    assertEquals("Bye", sent.last().preparation.incrementalUserText)
    send(german, first)
    send("""{"target_lang":"fr"}""", next)
    assertNull(sent.last().preparation.incrementalUserText)

    // Without values for the template, a chat stays as it was.
    send("""{"enable_thinking":"false"}""", next)
    assertEquals(false, sent.last().preparation.samplerConfig?.get("enable_thinking"))
    assertTrue(sent.last().history.isEmpty() && sent.last().preparation.templateValues.isEmpty())

    val responses = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    assertEquals(200, responses.handleResponses("""{"input":[$next],"instructions":"Be formal","chat_template_kwargs":$german}""").statusCode)
    assertEquals("Bye", sent.last().prompt)
    assertEquals(2, sent.last().history.size)
    assertEquals(germanValues, sent.last().preparation.templateValues)
    assertEquals("Be formal", sent.last().preparation.systemInstruction.toString())
    assertEquals(400, responses.handleResponses("""{"input":"Hello","chat_template_kwargs":{"tools":[]}}""").statusCode)

    val anthropicBody = """{"max_tokens":9,"messages":[$next],"chat_template_kwargs":$german}"""
    handler.runChatCompletion(AnthropicConverter.toInternalChatRequest(AnthropicConverter.parseRequest(json, anthropicBody)), logId = null, prefs = RequestPrefsSnapshot())
    assertEquals("Bye", sent.last().prompt)
    assertEquals(germanValues, sent.last().preparation.templateValues)

    for (invalid in listOf("""{"messages":[]}""", """{"tools":[]}""", """{"add_generation_prompt":false}""", """{"enable_thinking":"maybe"}""", "[]")) {
      assertEquals(invalid, 400, send(invalid, first))
    }
  }

  @Test
  fun chatRejectsNonPositiveMaxTokensAndUnknownToolChoice() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }

    val badMax = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":"hi"}],"max_tokens":0}""",
    )
    assertEquals(400, badMax.statusCode)

    val badMaxCompletion = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":"hi"}],"max_completion_tokens":-3}""",
    )
    assertEquals(400, badMaxCompletion.statusCode)

    val badToolChoice = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":"hi"}],"tools":[{"type":"function","function":{"name":"get_weather"}}],"tool_choice":{"type":"function","function":{"name":"missing_fn"}}}""",
    )
    assertEquals(400, badToolChoice.statusCode)
    assertTrue((badToolChoice as HttpResponse.Json).body.contains("missing_fn"))
  }

  @Test
  fun chatJsonResponseFormatOmitsThinkTagsAndUsesPerResultTimings() = runBlocking {
    val model = Model(name = "text-only", capabilities = setOf(ModelCapability.THINKING))
    stubModelLifecycle(model)
    // Seed different values in global ServerMetrics to prove the response uses LlmRunResult's own timings.
    ServerMetrics.recordTtfb(9999L)
    ServerMetrics.recordLatency(19999L)

    coEvery {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = any(),
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = any(),
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    } returns LlmRunResult(
      text = """{"answer":42}""",
      error = null,
      thinking = "step1 step2 step3 step4",
      generatedChunks = 10,
      ttfbMs = 50L,
      totalMs = 250L,
    )

    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val resp = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":"json please"}],"response_format":{"type":"json_object"}}""",
    ) as HttpResponse.Json

    assertEquals(200, resp.statusCode)
    val root = json.parseToJsonElement(resp.body).jsonObject
    val content = root["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
    assertEquals("""{"answer":42}""", content)
    assertFalse(content.contains("<think>"))

    val timings = root["timings"]!!.jsonObject
    assertEquals(50.0, timings["prompt_ms"]!!.jsonPrimitive.double, 0.01)
    assertEquals(200.0, timings["predicted_ms"]!!.jsonPrimitive.double, 0.01)
    val usageCompletion = root["usage"]!!.jsonObject["completion_tokens"]!!.jsonPrimitive.int
    val predictedN = timings["predicted_n"]!!.jsonPrimitive.int
    assertEquals(predictedN, usageCompletion)
    assertTrue("completion_tokens must include hidden thinking tokens", usageCompletion > 3)
  }

  @Test
  fun chatTextParsedToolCallPreservesNativeThinkingBlock() = runBlocking {
    val model = Model(name = "text-only", capabilities = setOf(ModelCapability.THINKING))
    stubModelLifecycle(model)
    coEvery {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = any(),
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = any(),
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    } returns LlmRunResult(
      text = """{"name":"get_weather","arguments":{"city":"Paris"}}""",
      error = null,
      thinking = "Need to check weather",
      ttfbMs = 20L,
      totalMs = 80L,
    )

    val handler = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val resp = handler.handleChatCompletion(
      """{"messages":[{"role":"user","content":"weather?"}],"tools":[{"type":"function","function":{"name":"get_weather"}}]}""",
      prefs = RequestPrefsSnapshot(schemaInjectionToolCalling = false),
    ) as HttpResponse.Json

    assertEquals(200, resp.statusCode)
    val message = json.parseToJsonElement(resp.body).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
    assertEquals("<think>Need to check weather</think>", message["content"]!!.jsonPrimitive.content)
    assertEquals("get_weather", message["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
  }

  // ── ResponsesHandler ─────────────────────────────────────────────────────

  @Test
  fun responsesRejectsUnsupportedImageAndNonPositiveMaxOutputTokens() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val handler = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }

    val badMax = handler.handleResponses("""{"input":"hello","max_output_tokens":0}""")
    assertEquals(400, badMax.statusCode)

    val badImg = handler.handleResponses(
      """{"input":[{"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AAAA"}]}]}""",
    )
    assertEquals(400, badImg.statusCode)
    assertTrue((badImg as HttpResponse.Json).body.contains("does not support image input"))
  }

  @Test
  fun responsesSuppressesPerModelSystemWhenInstructionsPresent() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    coEvery {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = any(),
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = any(),
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    } returns LlmRunResult(text = "ok", error = null, ttfbMs = 10L, totalMs = 30L)

    val handler = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val resp = handler.handleResponses("""{"instructions":"Be concise","input":"hi"}""")
    assertEquals(200, resp.statusCode)

    coVerify(exactly = 1) {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = "/v1/responses",
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = true,
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    }
  }

  // ── GenerateHandler & CompletionsHandler ─────────────────────────────────

  @Test
  fun generateHandlerAppliesDefaultSeedAndSystemPromptAndUsesResultTimings() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val configSlot = slot<Map<String, Any>>()
    coEvery {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = any(),
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = capture(configSlot),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = any(),
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    } returns LlmRunResult(text = "generated", error = null, ttfbMs = 30L, totalMs = 130L)

    val handler = GenerateHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val resp = handler.handleGenerate(
      body = """{"prompt":"hello"}""",
      prefs = RequestPrefsSnapshot(defaultSeed = 777),
    ) as HttpResponse.Json

    assertEquals(200, resp.statusCode)
    assertEquals(777, configSlot.captured[SAMPLER_SEED_CONFIG_KEY])
    val root = json.parseToJsonElement(resp.body).jsonObject
    val timings = root["timings"]!!.jsonObject
    assertNotNull(timings)
    assertEquals(30.0, timings["prompt_ms"]!!.jsonPrimitive.double, 0.01)
    assertEquals(100.0, timings["predicted_ms"]!!.jsonPrimitive.double, 0.01)
    coVerify(exactly = 1) {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = "/generate",
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = false,
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    }
  }

  @Test
  fun completionsHandlerRejectsInvalidParamsAndAppliesPerModelSystem() = runBlocking {
    stubModelLifecycle(textOnlyModel())
    val handler = CompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }

    assertEquals(400, handler.handleCompletions("""{"prompt":"hi","best_of":0}""").statusCode)
    assertEquals(400, handler.handleCompletions("""{"prompt":"hi","max_tokens":0}""").statusCode)

    coEvery {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = any(),
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = any(),
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    } returns LlmRunResult(text = " world", error = null, ttfbMs = 15L, totalMs = 65L)

    val ok = handler.handleCompletions("""{"prompt":"hello"}""") as HttpResponse.Json
    assertEquals(200, ok.statusCode)
    coVerify(exactly = 1) {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = "/v1/completions",
        timeoutSeconds = any(),
        countedPrompt = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        schemaInjectionProviders = any(),
        schemaInjectionMessages = any(),
        onNativeToolCalls = any(),
        suppressPerModelSystem = false,
        enableThinkingOverride = any(),
        incrementalUserText = any(),
        conversationCacheGeneration = any(),
        prepareConversation = any(),
        responseFormatSchema = any(),
        thinkingBudgetTokens = any(),
        frequencyPenalty = any(),
        presencePenalty = any(),
        maxOutputToken = any(),
      )
    }
  }

  @Test
  fun rawPromptIsTrimmedToTheRoomThatTheSystemPromptLeaves() = runBlocking {
    stubModelLifecycle(textOnlyModel().copy(configValues = mapOf(ConfigKeys.MAX_TOKENS.id to 4096)))
    mockkObject(ServerPrefs)
    every { ServerPrefs.isCustomPromptsEnabled(any()) } returns true
    every { ServerPrefs.getSystemPrompt(any(), any()) } returns "s".repeat(2000)
    val events = mutableListOf<String>()
    val prefs = RequestPrefsSnapshot(autoTrimPrompts = true)
    val body = """{"prompt":"${"x".repeat(12000)}"}"""

    GenerateHandler(context, json, inferenceRunner, modelLifecycle, { events += it }) { "r1" }.handleGenerate(body, prefs = prefs)
    CompletionsHandler(context, json, inferenceRunner, modelLifecycle, { events += it }) { "r1" }.handleCompletions(body, prefs = prefs)

    val room = PromptCompactor.promptLimit(4096) * 4 - 2000
    assertEquals("$events", 2, events.count { it.startsWith("request_start") && "promptChars=$room " in it })
  }

  @Test
  fun chatIsShortenedToTheRoomThatTheSystemPromptLeaves() = runBlocking {
    stubModelLifecycle(textOnlyModel().copy(configValues = mapOf(ConfigKeys.MAX_TOKENS.id to 4096)))
    mockkObject(ServerPrefs)
    every { ServerPrefs.isCustomPromptsEnabled(any()) } returns true
    every { ServerPrefs.getSystemPrompt(any(), any()) } returns "s".repeat(6000)
    val events = mutableListOf<String>()
    val old = List(4) { """{"role":"user","content":"${"x".repeat(2000)}"},{"role":"assistant","content":"ok"}""" }.joinToString(",")
    // The history and one long message. Without the system prompt, both fit.
    for ((prefs, messages) in listOf(
      RequestPrefsSnapshot(autoTruncateHistory = true) to """[$old,{"role":"user","content":"hello"}]""",
      RequestPrefsSnapshot(autoTrimPrompts = true) to """[{"role":"user","content":"${"x".repeat(9000)}"}]""",
    )) {
      events.clear()
      ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, { events += it }) { "r1" }
        .handleChatCompletion("""{"messages":$messages}""", prefs = prefs)
      val responses = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, { events += it }) { "r1" }
      responses.handleResponses("""{"input":$messages}""", prefs = prefs)
      responses.handleResponses("""{"instructions":"Be brief","input":$messages}""", prefs = prefs)

      val sent = events.filter { it.startsWith("request_start") }.map { Regex("promptChars=(\\d+)").find(it)!!.groupValues[1].toInt() }
      val room = PromptCompactor.promptLimit(4096) * 4 - 6000
      assertEquals("$sent", listOf(true, true, false), sent.map { it <= room })
    }
  }

  @Test
  fun tokenCountsIncludeTheCustomSystemPrompt() = runBlocking {
    stubModelLifecycle(textOnlyModel().copy(configValues = mapOf(ConfigKeys.MAX_TOKENS.id to 1100)))
    mockkObject(ServerPrefs)
    every { ServerPrefs.isCustomPromptsEnabled(any()) } returns true
    every { ServerPrefs.getSystemPrompt(any(), any()) } returns "s".repeat(4000)
    coEvery {
      inferenceRunner.runLlm(
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
      )
    } returns LlmRunResult(
      text = "ok", error = null, ttfbMs = 1L, totalMs = 2L, generatedChunks = 100,
      answerEnd = AnswerEnd(isContextFull = true, generatedTokens = null),
    )

    suspend fun HttpResponse.usage(tokensKey: String) =
      json.parseToJsonElement((this as HttpResponse.Json).body).jsonObject["usage"]!!.jsonObject[tokensKey]!!.jsonPrimitive.int

    val generate = GenerateHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
      .handleGenerate("""{"prompt":"hello"}""")
    val completions = CompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
      .handleCompletions("""{"prompt":"hello"}""")
    val chat = ChatCompletionsHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
      .handleChatCompletion("""{"messages":[{"role":"user","content":"hello"}]}""")
    val responsesHandler = ResponsesHandler(context, json, inferenceRunner, modelLifecycle, {}) { "r1" }
    val responses = responsesHandler.handleResponses("""{"input":"hello"}""")
    val responsesWithInstructions = responsesHandler.handleResponses("""{"instructions":"Be brief","input":"hello"}""")

    val counts = listOf(
      generate.usage("prompt_tokens"), completions.usage("prompt_tokens"), chat.usage("prompt_tokens"), responses.usage("input_tokens"),
    )
    assertTrue("$counts", counts.all { it in 1000..1010 })
    // The answer filled the rest of the context, so it is cut off.
    assertTrue((completions as HttpResponse.Json).body.contains("\"finish_reason\":\"length\""))
    // The instructions of the request replace the Custom System Prompt.
    assertTrue(responsesWithInstructions.usage("input_tokens") < 100)
  }
}
