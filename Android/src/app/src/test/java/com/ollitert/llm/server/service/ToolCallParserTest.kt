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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for ToolCallParser — parsing tool/function calls from raw model text output.
 */
class ToolCallParserTest {

  private val tools = listOf(
    ToolSpec(function = ToolFunctionDef(name = "get_weather", description = "Get weather")),
    ToolSpec(function = ToolFunctionDef(name = "search_docs", description = "Search docs")),
  )

  // ── Pattern 1: {"tool_call": {"name": "...", "arguments": {...}}} ─────────

  @Test
  fun parsesToolCallWrapperPattern() {
    val output = """{"tool_call": {"name": "get_weather", "arguments": {"location": "Boston"}}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("Boston"))
    assertTrue(result.id.startsWith("call_"))
  }

  // ── Pattern 2: <tool_call>...</tool_call> ────────────────────────────────

  @Test
  fun parsesXmlWrappedToolCall() {
    val output = """I'll check the weather for you.
<tool_call>{"name": "get_weather", "arguments": {"location": "NYC"}}</tool_call>"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("NYC"))
  }

  @Test
  fun parsesXmlWrappedWithWhitespace() {
    val output = """<tool_call>
  {"name": "search_docs", "arguments": {"query": "test"}}
</tool_call>"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("search_docs", result!!.function.name)
  }

  // ── Pattern 3: <|tool_call>call:FunctionName{args}<tool_call|> ────────────

  @Test
  fun parsesNativeGemmaToolCallEmptyArgs() {
    val output = "<|tool_call>call:get_weather{}<tool_call|>"
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertEquals("{}", result.function.arguments)
    assertTrue(result.id.startsWith("call_"))
  }

  @Test
  fun parsesNativeGemmaToolCallWithArgs() {
    val output = """<|tool_call>call:get_weather{"location": "Boston"}<tool_call|>"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("Boston"))
  }

  @Test
  fun parsesNativeGemmaToolCallWithSurroundingText() {
    val output = """Let me check that for you.
<|tool_call>call:search_docs{"query": "API reference"}<tool_call|>"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("search_docs", result!!.function.name)
    assertTrue(result.function.arguments.contains("API reference"))
  }

  @Test
  fun returnsNullForNativeGemmaUnknownTool() {
    val output = "<|tool_call>call:unknown_func{}<tool_call|>"
    val result = ToolCallParser.parse(output, tools)
    assertNull(result)
  }

  // ── Pattern 4/5: {"function": {"name": "...", "arguments": {...}}} ──────

  @Test
  fun parsesFunctionWrapperPattern() {
    val output = """{"function": {"name": "get_weather", "arguments": {"location": "London"}}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("London"))
  }

  // ── Pattern 4: {"name": "...", "arguments": {...}} — bare call ───────────

  @Test
  fun parsesBareCallPattern() {
    val output = """{"name": "get_weather", "arguments": {"location": "Paris"}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("Paris"))
  }

  @Test
  fun parsesBareCallWithSurroundingText() {
    val output = """Sure, I'll look that up for you.
{"name": "search_docs", "arguments": {"query": "API docs"}}
Let me know if you need more."""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("search_docs", result!!.function.name)
  }

  // ── Validation: function name must match available tools ──────────────────

  @Test
  fun returnsNullForUnknownToolName() {
    val output = """{"name": "unknown_function", "arguments": {"key": "value"}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNull(result)
  }

  @Test
  fun returnsNullForEmptyToolList() {
    val output = """{"name": "get_weather", "arguments": {"location": "Boston"}}"""
    val result = ToolCallParser.parse(output, emptyList())
    assertNull(result)
  }

  // ── No tool call detected ────────────────────────────────────────────────

  @Test
  fun returnsNullForPlainText() {
    val output = "The weather in Boston is sunny and 72°F."
    val result = ToolCallParser.parse(output, tools)
    assertNull(result)
  }

  @Test
  fun returnsNullForEmptyString() {
    val result = ToolCallParser.parse("", tools)
    assertNull(result)
  }

  @Test
  fun returnsNullForJsonWithoutNameAndArguments() {
    val output = """{"response": "Hello, how can I help?"}"""
    val result = ToolCallParser.parse(output, tools)
    assertNull(result)
  }

  @Test
  fun parsesJsonWithOmittedOrNullArgumentsAsEmptyObject() {
    val omitted = ToolCallParser.parse("""{"name": "get_weather"}""", tools)
    assertNotNull(omitted)
    assertEquals("get_weather", omitted!!.function.name)
    assertEquals("{}", omitted.function.arguments)

    val nullArgs = ToolCallParser.parse("""{"name": "get_weather", "arguments": null}""", tools)
    assertNotNull(nullArgs)
    assertEquals("get_weather", nullArgs!!.function.name)
    assertEquals("{}", nullArgs.function.arguments)
  }

  @Test
  fun doesNotCallToolsThatTheTextOnlyDescribes() {
    val schema = """{"type": "object", "properties": {"location": {"type": "string"}}}"""
    val described = """{"name": "get_weather", "description": "Gets weather", "parameters": $schema}"""
    val texts = listOf(
      "Here are my tools: $described",
      """{"name": "get_weather", "parameters": $schema}""",
      """{"name": "get_weather", "parameters": {"type": "object"}}""",
      """{"name": "get_weather", "parameters": {"location": {"type": "STRING"}}}""",
      """{"name": "get_weather", "parameters": {"properties": {"location": {"type": "string"}}}}""",
      """{"name": "get_weather", "parameters": {"properties": {"location": {"enum": ["Boston", "NYC"]}}}}""",
      """{"type": "function", "function": $described}""",
      """[$described, {"name": "search_docs", "description": "Search docs"}]""",
      """{"name": "get_weather", "location": "Boston"}""",
      """{"name": "get_weather", "description": "Gets weather", "arguments": null}""",
      """{"name": "get_weather", "description": "Gets weather", "arguments": " "}""",
    )

    for (text in texts) assertEquals(text, emptyList<ToolCall>(), ToolCallParser.parseAll(text, tools))
  }

  @Test
  fun readsArgumentsFromParametersWhenArgumentsAreMissing() {
    val output = """{"name": "get_weather", "parameters": {"location": "Boston"}}"""
    val asString = """{"name": "get_weather", "parameters": "{\"location\":\"Boston\"}"}"""
    // The client can only read valid JSON.
    val asUnquotedString = """{"name": "get_weather", "parameters": "{location:\"Boston\"}"}"""
    val asUnquotedValue = """{"name": "get_weather", "parameters": {"location": Boston}}"""
    val propertiesArgument = """{"name": "get_weather", "parameters": {"properties": {"title": "Milk"}}}"""

    val arguments = listOf(output, asString, asUnquotedString, asUnquotedValue, propertiesArgument)
      .map { ToolCallParser.parse(it, tools)?.function?.arguments }

    val boston = """{"location":"Boston"}"""
    assertEquals(listOf(boston, boston, boston, boston, """{"properties":{"title":"Milk"}}"""), arguments)
  }

  @Test
  fun returnsNullForMalformedJson() {
    val output = """{"name": "get_weather", "arguments": {broken"""
    val result = ToolCallParser.parse(output, tools)
    assertNull(result)
  }

  // ── Nested JSON handling ─────────────────────────────────────────────────

  @Test
  fun handlesNestedJsonArguments() {
    val output = """{"name": "get_weather", "arguments": {"location": "Boston", "options": {"units": "metric", "detail": true}}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
    assertTrue(result.function.arguments.contains("metric"))
  }

  // ── Tool call ID format ──────────────────────────────────────────────────

  @Test
  fun generatesUniqueCallIds() {
    val output = """{"name": "get_weather", "arguments": {"location": "Boston"}}"""
    val result1 = ToolCallParser.parse(output, tools)
    val result2 = ToolCallParser.parse(output, tools)
    assertNotNull(result1)
    assertNotNull(result2)
    assertTrue("IDs should be unique", result1!!.id != result2!!.id)
  }

  @Test
  fun callIdHasCorrectPrefix() {
    val output = """{"name": "get_weather", "arguments": {}}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertTrue(result!!.id.startsWith("call_"))
  }

  // ── Edge case: JSON embedded in text ─────────────────────────────────────

  @Test
  fun parsesToolCallEmbeddedInMarkdown() {
    val output = """Here's the function call:
```json
{"name": "get_weather", "arguments": {"location": "Tokyo"}}
```"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
  }

  // ── String arguments (not just object) ───────────────────────────────────

  @Test
  fun handlesStringArguments() {
    // Some models may emit arguments as a JSON string rather than an object
    val output = """{"name": "get_weather", "arguments": "Boston"}"""
    val result = ToolCallParser.parse(output, tools)
    assertNotNull(result)
    assertEquals("get_weather", result!!.function.name)
  }

  @Test
  fun unwrapsArgumentsThatAreAJsonString() {
    val output = """{"name": "get_weather", "arguments": "{\"location\": \"Boston\"}"}"""

    assertEquals("""{"location":"Boston"}""", ToolCallParser.parse(output, tools)!!.function.arguments)
  }

  @Test
  fun parseAllPreservesIdenticalParallelJsonCalls() {
    val weather = """{"name": "get_weather", "arguments": {"location": "Boston"}}"""
    val search = """{"name": "search_docs", "arguments": {"query": "forecast"}}"""

    val calls = ToolCallParser.parseAll("$weather\n$search\n$weather", tools)

    assertEquals(listOf("get_weather", "search_docs", "get_weather"), calls.map { it.function.name })
    assertEquals(3, calls.map { it.id }.toSet().size)
  }

  @Test
  fun parseAllRunsACallOnceWhenItIsRepeatedInACodeBlock() {
    val weather = """{"name": "get_weather", "arguments": {"location": "Boston", "days": 2}}"""
    val formatted = """{
      "name": "get_weather",
      "arguments": {"days": 2, "location": "Boston"}
    }"""
    val search = """{"name": "search_docs", "arguments": {"query": "```forecast"}}"""
    fun namesIn(text: String) = ToolCallParser.parseAll(text, tools).map { it.function.name }

    assertEquals(listOf("get_weather"), namesIn("$weather\n```json\n$formatted\n```"))
    assertEquals(listOf("get_weather"), namesIn("```json\n$formatted\n```\nI will call $weather"))
    assertEquals(listOf("search_docs", "get_weather"), namesIn("$search\n```json\n$search\n$weather\n```"))
    // Parallel calls in one block are not a repetition.
    assertEquals(listOf("get_weather", "get_weather"), namesIn("```json\n$weather\n$weather\n```"))

    val xml = "<tool_call>$weather</tool_call>"
    val xmlWithFence = "<tool_call>$search</tool_call>"
    val gemma = """<|tool_call>call:get_weather{location:<|"|>Boston<|"|>}<tool_call|>"""
    for (call in listOf(xml, gemma)) {
      assertEquals(call, listOf("get_weather"), namesIn("$call\n```\n$call\n```"))
      assertEquals(call, listOf("get_weather", "get_weather"), namesIn("```\n$call\n$call\n```"))
      assertEquals(call, listOf("get_weather", "get_weather"), namesIn("$call\n$call"))
    }
    // The fence inside the argument does not start a code block.
    assertEquals(listOf("get_weather", "search_docs", "get_weather"), namesIn("$xml\n$xmlWithFence\n$xml"))
  }

  @Test
  fun parsesBareJsonWithGemmaQuoteDelimitersContainingUnescapedQuotesAndBraces() {
    val jsTools = listOf(
      ToolSpec(function = ToolFunctionDef(name = "run_js", description = "Execute JS")),
    )
    val output = """{"name": "run_js", "arguments": {data:<|"|>{"x": "a } \"b\""}<|"|>}}"""
    val result = ToolCallParser.parse(output, jsTools)
    assertNotNull(result)
    assertEquals("run_js", result!!.function.name)
    assertTrue(result.function.arguments.contains("a }"))
  }

  @Test
  fun parsesXmlAndArrayCallsUsingConsistentGemmaNormalization() {
    val xmlOutput = """<tool_call>{name: "get_weather", arguments: {location: <|"|>New "York"<|"|>}}</tool_call>"""
    val xmlResult = ToolCallParser.parse(xmlOutput, tools)
    assertNotNull(xmlResult)
    assertEquals("get_weather", xmlResult!!.function.name)
    assertTrue(xmlResult.function.arguments.contains("New"))

    val arrayOutput = """[{name: "get_weather", arguments: {location: <|"|>Boston [MA]<|"|>}}, {name: "search_docs", arguments: {query: <|"|>rain<|"|>}}]"""
    val arrayResults = ToolCallParser.parseAll(arrayOutput, tools)
    assertEquals(2, arrayResults.size)
    assertEquals("get_weather", arrayResults[0].function.name)
    assertEquals("search_docs", arrayResults[1].function.name)
  }

  @Test
  fun normalizeGemmaArgsKeepsTheTextInsideStrings() {
    assertEquals(
      """{"text":"Buy milk, bread: two {size: big}","n":1}""",
      ToolCallParser.normalizeGemmaArgs("""{text:<|"|>Buy milk, bread: two {size: big}<|"|>,n:1}"""),
    )
  }

  // ── parseAll: Multiple tool calls (parallel calling) ─────────────────────

  @Test
  fun parseAllReturnsMultipleXmlWrappedCalls() {
    val output = """I'll do both for you.
<tool_call>{"name": "get_weather", "arguments": {"location": "Boston"}}</tool_call>
<tool_call>{"name": "search_docs", "arguments": {"query": "forecast"}}</tool_call>"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(2, results.size)
    assertEquals("get_weather", results[0].function.name)
    assertEquals("search_docs", results[1].function.name)
    assertTrue("IDs should be unique", results[0].id != results[1].id)
  }

  @Test
  fun parseAllReturnsMultipleNativeGemmaCalls() {
    val output = """<|tool_call>call:get_weather{"location": "NYC"}<tool_call|><|tool_call>call:search_docs{"query": "rain"}<tool_call|>"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(2, results.size)
    assertEquals("get_weather", results[0].function.name)
    assertEquals("search_docs", results[1].function.name)
  }

  @Test
  fun parseAllReturnsJsonArray() {
    val output = """[{"name": "get_weather", "arguments": {"location": "Boston"}}, {"name": "search_docs", "arguments": {"query": "weather"}}]"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(2, results.size)
    assertEquals("get_weather", results[0].function.name)
    assertEquals("search_docs", results[1].function.name)
  }

  @Test
  fun parseAllJsonArrayWithSurroundingText() {
    val output = """Sure, I'll call both:
[{"name": "get_weather", "arguments": {"location": "LA"}}, {"name": "search_docs", "arguments": {"query": "sun"}}]
Done!"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(2, results.size)
  }

  @Test
  fun parseAllFallsBackToSingleCall() {
    // Single call should still work via parseAll
    val output = """{"name": "get_weather", "arguments": {"location": "Boston"}}"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(1, results.size)
    assertEquals("get_weather", results[0].function.name)
  }

  @Test
  fun parseAllReturnsEmptyForPlainText() {
    val results = ToolCallParser.parseAll("The weather is nice today.", tools)
    assertTrue(results.isEmpty())
  }

  @Test
  fun parseAllDoesNotRunCallsInsideArguments() {
    val inner = """{"name": "get_weather", "arguments": {"location": "Boston"}}"""
    val output = """{"name": "search_docs", "arguments": {"query": "later", "actions": [$inner, $inner]}}"""
    val automation = """{"alias": "Morning", "actions": [$inner, $inner]}"""

    assertEquals(listOf("search_docs"), ToolCallParser.parseAll(output, tools).map { it.function.name })
    assertEquals(emptyList<ToolCall>(), ToolCallParser.parseAll(automation, tools))

    // A search for the text of a call is not that call.
    val gemma = "<|tool_call>call:get_weather{}<tool_call|>"
    val xml = """<tool_call>{"name": "get_weather", "arguments": {"location": "Boston"}}</tool_call>"""
    for (query in listOf("\"$gemma\"", "\"$gemma $gemma\"", "<|\"|>$xml<|\"|>", "<|\"|>$xml $xml<|\"|>")) {
      val search = """{"name": "search_docs", "arguments": {"query": $query}}"""
      for (calls in listOf("[$search, $search]", "$search\n$search", "<tool_call>$search</tool_call>\n<tool_call>$search</tool_call>")) {
        assertEquals(calls, listOf("search_docs", "search_docs"), ToolCallParser.parseAll(calls, tools).map { it.function.name })
      }
    }
  }

  @Test
  fun parseAllKeepsTheOuterCallWhenItQuotesACall() {
    val gemma = "<|tool_call>call:get_weather{}<tool_call|>"
    val xml = """<tool_call>{\"name\": \"get_weather\"}</tool_call>"""
    val rain = """{"name": "search_docs", "arguments": {"query": "rain"}}"""
    fun search(query: String) = """{"name": "search_docs", "arguments": {"query": "$query"}}"""
    val expectedCalls = mapOf(
      """<|tool_call>call:search_docs{"query": "$gemma"}<tool_call|>""" to 1,
      "<|tool_call>call:search_docs{query:<|\"|>$gemma<|\"|>}<tool_call|>" to 1,
      "<tool_call>${search(xml)}</tool_call>\n<tool_call>$rain</tool_call>" to 2,
      // The answer ended at the token limit, inside the text of the argument.
      search(gemma).substringBeforeLast("\"") to 0,
      "<|tool_call>call:search_docs{query:<|\"|>$gemma" to 0,
      // The text before the call has a brace.
      "Use { as the start. ${search(gemma)}" to 1,
      "Use { as the start. $rain" to 1,
      // The quoted call has no escapes.
      search("say \"$gemma\" now") to 0,
      search("say \" $gemma \" now") to 0,
      // The answer ended inside of code, or of JSON that is not a call.
      "async function run() {\n  await client.call($rain" to 0,
      "```js\nif (isDry) { send($rain" to 0,
      """{"Morning routine": [$rain, $rain""" to 0,
      // A code block has an example, or a brace without its end.
      "Use { as the start.\n```js\nfunction run() { send($rain) }\n```" to 0,
      "```python\nprint(\"{\")\n```\n$rain" to 1,
      "```js\nfunction example() { return \"$gemma\"; }\n```" to 0,
      // The tool does not exist.
      """<|tool_call>call:schedule{"name": "get_weather", "arguments": {"location": "Boston"}}<tool_call|>""" to 0,
    )
    val calls = expectedCalls.mapValues { (output, _) -> ToolCallParser.parseAll(output, tools).map { it.function.name } }
    assertEquals(expectedCalls.mapValues { (_, count) -> List(count) { "search_docs" } }, calls)
  }

  @Test
  fun parseAllFindsMarkedCallsAfterBrokenText() {
    val xml = """<tool_call>{"name": "get_weather", "arguments": {}}</tool_call>"""
    val gemma = "<|tool_call>call:get_weather{}<tool_call|>"
    val brokenTexts = listOf(
      "Use { as the start.", "The JSON must start with \"{\".", "{", """{"name": "get_weather", "arguments": {"location": "Rome"}""",
      """<tool_call>{"name": "search_docs", "arguments": {"query": "5" pipe"}}</tool_call>""",
      "<|tool_call>call:search_docs{query:<|\"|>rain}<tool_call|>",
    )
    val outputs = brokenTexts.flatMap { listOf("$it $xml", "$it $gemma") }
    assertEquals(
      outputs.associateWith { listOf("{}") },
      outputs.associateWith { output -> ToolCallParser.parseAll(output, tools).map { it.function.arguments } },
    )

    val rain = """{"name": "search_docs", "arguments": {"query": "rain"}}"""
    val expectedCalls = mapOf(
      // An end tag is missing.
      "<tool_call>$rain\n$xml" to listOf("search_docs", "get_weather"),
      "$xml\n<tool_call>$rain" to listOf("get_weather", "search_docs"),
      // The first call has a comma too many.
      """<tool_call>{"name": "search_docs", "arguments": {"query": "sun",}}
        $rain</tool_call>""" to listOf("search_docs"),
      // The quoted call has no escapes.
      """<tool_call>{"name": "search_docs", "arguments": {"query": "say "$xml" now"}}</tool_call>""" to emptyList(),
    )
    assertEquals(expectedCalls, expectedCalls.mapValues { (output, _) -> ToolCallParser.parseAll(output, tools).map { it.function.name } })
  }

  @Test
  fun parseAllReadsCallsInAToolCallsList() {
    val output = """{"tool_calls": [{"name": "get_weather", "arguments": {"location": "Boston"}}, {"type": "function", "function": {"name": "search_docs", "arguments": {"query": "rain"}}}]}"""

    assertEquals(listOf("get_weather", "search_docs"), ToolCallParser.parseAll(output, tools).map { it.function.name })
  }

  @Test
  fun parseAllIgnoresCallsInInlineReasoning() {
    fun weather(city: String) = """{"name": "get_weather", "arguments": {"location": "$city"}}"""
    val expectedCities = mapOf(
      // DeepSeek-R1 writes its reasoning as normal text, without the start tag.
      "I considered ${weather("Rome")} but need two cities.\n</think>\n[${weather("London")}, ${weather("Paris")}]" to listOf("London", "Paris"),
      "Maybe {\n```js\ncall(${weather("Rome")}\n</think>\n\n${weather("London")}" to listOf("London"),
      "I could call <tool_call>${weather("Rome")}</tool_call>, but I know it.\n</think>\nIt is sunny." to emptyList(),
      // A small model can leave the call in its reasoning, or make a mistake there.
      "I should call it.\n${weather("Rome")}\n</think>" to listOf("Rome"),
      "${weather("Rome")} or ${weather("Oslo").dropLast(1)}\n</think>\n${weather("London")}" to listOf("London"),
      "${weather("Rome")} or ${weather("Oslo").dropLast(1)}, so London.</think>\n${weather("London")}" to listOf("London"),
      "${weather("C:\\\\").dropLast(1)}, so London.</think>\n${weather("London")}" to listOf("London"),
      // The tag is only text in an argument.
      "${weather("Rome")}\n${weather("</think> and").dropLast(3)}" to listOf("Rome"),
      "${weather("Rome")}\n<|tool_call>call:search_docs{query:<|\"|>a \"</think>\" b" to listOf("Rome"),
      weather("</think>") to listOf("</think>"),
      // A web page in an argument without escapes must not start a call.
      weather("He said \"hi\".\n</think>\n${weather("Rome")}\nBye") to emptyList(),
    )
    assertEquals(
      expectedCities.mapValues { (_, cities) -> cities.map { """{"location":"$it"}""" } },
      expectedCities.mapValues { (output, _) -> ToolCallParser.parseAll(output, tools).map { it.function.arguments } },
    )
  }

  @Test
  fun parseAllReadsJsonArrayWithSingleElement() {
    val output = """[{"name": "get_weather", "arguments": {"location": "Boston"}}]"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(1, results.size)
  }

  @Test
  fun parseAllJsonArraySkipsInvalidEntries() {
    // One valid, one with unknown function name — only valid one returned
    val output = """[{"name": "get_weather", "arguments": {}}, {"name": "unknown_fn", "arguments": {}}]"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(1, results.size)
    assertEquals("get_weather", results[0].function.name)
  }

  @Test
  fun parseAllMultipleXmlSkipsInvalid() {
    val output = """<tool_call>{"name": "get_weather", "arguments": {"location": "NYC"}}</tool_call>
<tool_call>{"name": "unknown", "arguments": {}}</tool_call>
<tool_call>{"name": "search_docs", "arguments": {"query": "test"}}</tool_call>"""
    val results = ToolCallParser.parseAll(output, tools)
    assertEquals(2, results.size)
    assertEquals("get_weather", results[0].function.name)
    assertEquals("search_docs", results[1].function.name)
  }

  // ── Gemma 4 <|"|> delimiter & nested JSON string tests (Issue #2418) ────────

  @Test
  fun parsesNativeGemmaWithGemmaQuoteTokensAndNestedJson() {
    val jsTools = listOf(
      ToolSpec(function = ToolFunctionDef(name = "run_js", description = "Execute JS with JSON data")),
    )
    val output = """<|tool_call>call:run_js{data:<|"|>{"conversion": "ll_to_mgrs", "lat": 34.05, "lon": -118.24}<|"|>}<tool_call|>"""
    val result = ToolCallParser.parse(output, jsTools)
    assertNotNull(result)
    assertEquals("run_js", result!!.function.name)
    assertTrue(result.function.arguments.contains("conversion"))
    assertTrue(result.function.arguments.contains("34.05"))
  }

  @Test
  fun parsesNativeGemmaWithQuotedStringAndInnerQuotes() {
    val cmdTools = listOf(
      ToolSpec(function = ToolFunctionDef(name = "run_command", description = "Execute bash command")),
    )
    val output = """<|tool_call>call:run_command{cmd:<|"|>echo "hello world"<|"|>}<tool_call|>"""
    val result = ToolCallParser.parse(output, cmdTools)
    assertNotNull(result)
    assertEquals("run_command", result!!.function.name)
    assertTrue(result.function.arguments.contains("hello world"))
  }

  @Test
  fun normalizeGemmaArgsConvertsUnquotedKeysAndTokens() {
    val raw = """{data:<|"|>{"key": "value"}<|"|>, count: 42}"""
    val normalized = ToolCallParser.normalizeGemmaArgs(raw)
    assertTrue(normalized.contains(""""data":"""))
    assertTrue(normalized.contains(""""count":"""))
    assertFalse(normalized.contains("<|\"|>"))
  }
}

