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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*

import android.util.Log
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

private const val TAG = "OlliteRT.ToolCallParser"
private const val GEMMA_QUOTE = "<|\"|>"
private const val CODE_FENCE = "```"

/**
 * Parses tool/function call patterns from raw model text output.
 *
 * When tools are injected into the prompt, the model may respond with a JSON
 * tool call instead of plain text. This parser attempts to detect and extract
 * such calls. If no tool call pattern is found, returns null (treat output as
 * regular text).
 *
 * Recognized patterns (in priority order):
 * 1. `{"tool_call": {"name": "...", "arguments": {...}}}`
 * 2. `<tool_call>{"name": "...", "arguments": {...}}</tool_call>`
 * 3. `<|tool_call>call:FunctionName{...}<tool_call|>` — native Gemma/LiteRT format
 * 4. `{"name": "...", "arguments": {...}}` — bare function call (validated against tool list)
 * 5. `{"function": {"name": "...", "arguments": {...}}}` — alternative wrapper
 *
 * JSON patterns also accept `parameters` in place of missing `arguments`.
 */
object ToolCallParser {

  private val json = Json { ignoreUnknownKeys = true }

  /** Regex to extract JSON between `<tool_call>` XML tags.
   *  Note: `\}` must be escaped — Android's ICU regex engine (unlike standard Java) treats
   *  unescaped `}` as a syntax error (PatternSyntaxException). */
  private val xmlToolCallRegex = Regex("""<tool_call>\s*(\{.*?\})\s*</tool_call>""", RegexOption.DOT_MATCHES_ALL)

  /** Regex for native Gemma/LiteRT tool call format: `<|tool_call>call:FunctionName{args}<tool_call|>`
   *  Gemma models trained with native tool calling emit this format instead of JSON wrappers.
   *  Group 1 = function name, Group 2 = JSON arguments (may be empty `{}`).
   *  Note: `\|` escapes the pipe, `\}` escapes the brace for ICU regex. */
  private val nativeToolCallRegex = Regex("""<\|tool_call>call:([\w.-]+)\s*(\{[\s\S]*?\})?\s*<tool_call\|>""", RegexOption.DOT_MATCHES_ALL)

  /** Matches a complete string literal first, so that `{text: "a, b: c"}` keeps its string.
   *  Only a match with group 2 is an unquoted key. */
  private val stringOrUnquotedKeyRegex =
    Regex(""""[^"\\]*+(?:\\.[^"\\]*+)*+"|([\{,]\s*)([a-zA-Z_][\w-]*)\s*:""")

  private val jsonNumberRegex = Regex("""-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")

  /** The keys of a call whose `arguments` are missing or empty. Some models write `parameters` instead. */
  private val callKeys = setOf("name", "id", "type", "arguments", "parameters")

  private val schemaTypes = setOf("string", "number", "integer", "boolean", "array", "object")

  private val gemmaQuoteRegex = Regex("""<\|"\|>([\s\S]*?)<\|"\|>""")

  /**
   * Normalizes Gemma 4 pseudo-JSON argument strings, resolving `<|"|>` quote tokens
   * and unquoted dictionary keys (Issue #2418).
   *
   * When Gemma 4 generates tool call arguments with nested string/JSON content (e.g.
   * `{data:<|"|>{"conversion": "ll_to_mgrs", "lat": 34.05}<|"|>}`), it emits `<|"|>`
   * as inner quote delimiters. This helper converts them into compliant JSON string literals
   * with properly escaped inner quotes and ensures object keys are quoted.
   */
  internal fun normalizeGemmaArgs(rawArgs: String): String {
    var normalized = rawArgs.trim()
    if (normalized.isEmpty() || normalized == "{}") return "{}"

    // 1. Convert <|"|>(content)<|"|> to JSON-escaped string literals
    if (normalized.contains(GEMMA_QUOTE)) {
      normalized = gemmaQuoteRegex.replace(normalized) { match ->
        val inner = match.groupValues[1]
        val escaped = inner
          .replace("\\", "\\\\")
          .replace("\"", "\\\"")
          .replace("\n", "\\n")
          .replace("\r", "\\r")
          .replace("\t", "\\t")
        "\"$escaped\""
      }
    }

    // 2. Normalize unquoted keys: e.g. {data: "..."} -> {"data": "..."}
    return stringOrUnquotedKeyRegex.replace(normalized) { match ->
      if (match.groupValues[2].isEmpty()) match.value
      else "${match.groupValues[1]}\"${match.groupValues[2]}\":"
    }
  }

  /**
   * Attempts to parse a tool call from the model's raw text output.
   * Returns null if no tool call pattern is detected or the function name
   * doesn't match any of the available tools.
   */
  fun parse(output: String, availableTools: List<ToolSpec>): ToolCall? =
    parseAll(output, availableTools).firstOrNull()

  /**
   * Parses ALL tool calls from the model's raw text output.
   * Models may output multiple tool calls for parallel execution — e.g. when
   * Home Assistant asks to turn on two lights at once, the model may output
   * two separate JSON tool calls. Returns an empty list if no calls detected.
   *
   * Supported multi-call formats:
   * - Multiple `<tool_call>...</tool_call>` XML blocks
   * - Multiple `<|tool_call>call:Fn{...}<tool_call|>` native Gemma blocks
   * - JSON array of calls: `[{"name":"fn1","arguments":{...}},{"name":"fn2","arguments":{...}}]`
   * - Multiple bare JSON objects on separate lines
   *
   * Falls back to single-call detection if no multi-call pattern matches.
   */
  fun parseAll(output: String, availableTools: List<ToolSpec>): List<ToolCall> {
    val trimmed = output.trim()
    val toolNames = availableTools.map { it.function.name }.toSet()

    // Try multi-call patterns first (order matters — more structured patterns first)
    tryAllXmlWrapped(trimmed, toolNames).let { if (it.isNotEmpty()) return it }
    tryAllNativeGemmaCalls(trimmed, toolNames).let { if (it.isNotEmpty()) return it }
    tryJsonArray(trimmed, toolNames).let { if (it.isNotEmpty()) return it }

    // Fall back to single-call patterns (return as single-element list)
    val single = tryXmlWrapped(trimmed, toolNames) ?: tryNativeGemmaCall(trimmed, toolNames)
    return if (single != null) listOf(single) else parseJsonCalls(trimmed, toolNames)
  }

  /**
   * Patterns 1, 4 and 5: every JSON object in the text, bare or in a `tool_call` or `function`
   * wrapper. Preserves identical parallel calls (each receives its own call ID).
   */
  private fun parseJsonCalls(text: String, toolNames: Set<String>): List<ToolCall> {
    val calls = jsonObjectsIn(text).mapNotNull { (jsonStr, isInCodeBlock) ->
      val obj = parseJsonObjectNormalized(jsonStr) ?: return@mapNotNull null
      val call = obj["tool_call"] as? JsonObject ?: obj["function"] as? JsonObject ?: obj
      extractCall(call, toolNames)?.let { it to isInCodeBlock }
    }.toList()
    return withoutRepeats(calls)
  }

  /**
   * Small models often write a call as plain text and again in a code block. The client would
   * execute it twice, so a call in a code block is dropped when the plain text also has it.
   * The Boolean tells if the call is in a code block.
   */
  private fun withoutRepeats(calls: List<Pair<ToolCall, Boolean>>): List<ToolCall> {
    // The code block can have other spaces or another key order, so compare the parsed arguments.
    fun ToolCall.content() = function.name to (parseJsonObjectSafe(function.arguments) ?: function.arguments)
    val plainCalls = calls.filter { (_, isInCodeBlock) -> !isInCodeBlock }.map { (call, _) -> call.content() }.toSet()
    return calls.filterNot { (call, isInCodeBlock) -> isInCodeBlock && call.content() in plainCalls }.map { it.first }
  }

  /** Parses each of the [matches] in [text]. A code fence inside a match is a part of its arguments. */
  private fun parseMatches(text: String, matches: List<MatchResult>, parse: (MatchResult) -> ToolCall?): List<ToolCall> {
    var isInCodeBlock = false
    var end = 0
    val calls = matches.mapNotNull { match ->
      val fences = text.substring(end, match.range.first).split(CODE_FENCE).size - 1
      if (fences % 2 == 1) isInCodeBlock = !isInCodeBlock
      end = match.range.last + 1
      parse(match)?.let { it to isInCodeBlock }
    }
    return withoutRepeats(calls)
  }

  /** Pattern 2: `<tool_call>{"name": "fn", "arguments": {...}}</tool_call>` */
  private fun tryXmlWrapped(text: String, toolNames: Set<String>): ToolCall? {
    val match = xmlToolCallRegex.find(text) ?: return null
    val innerJson = match.groupValues[1]
    val obj = parseJsonObjectNormalized(innerJson) ?: return null
    return extractCall(obj, toolNames)
  }

  /** Pattern 3: `<|tool_call>call:FunctionName{args}<tool_call|>` — native Gemma/LiteRT format */
  private fun tryNativeGemmaCall(text: String, toolNames: Set<String>): ToolCall? {
    val match = nativeToolCallRegex.find(text) ?: return null
    val name = match.groupValues[1]
    if (name !in toolNames) return null
    val rawArgs = match.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "{}"
    val arguments = parseJsonObjectSafe(normalizeGemmaArgs(rawArgs)) ?: return null
    return ToolCall(
      id = BridgeUtils.generateToolCallId(),
      function = ToolCallFunction(name = name, arguments = arguments.toString()),
    )
  }

  // ── Multi-call parsers ───────────────────────────────────────────────────

  /** Finds ALL `<tool_call>...</tool_call>` XML blocks in the output.
   *  Returns empty list if fewer than 2 matches (single match handled by tryXmlWrapped). */
  private fun tryAllXmlWrapped(text: String, toolNames: Set<String>): List<ToolCall> {
    val matches = xmlToolCallRegex.findAll(text).toList()
    if (matches.size < 2) return emptyList()
    return parseMatches(text, matches) { match ->
      parseJsonObjectNormalized(match.groupValues[1])?.let { extractCall(it, toolNames) }
    }
  }

  /** Finds ALL `<|tool_call>call:Fn{...}<tool_call|>` native Gemma blocks.
   *  Returns empty list if fewer than 2 matches. */
  private fun tryAllNativeGemmaCalls(text: String, toolNames: Set<String>): List<ToolCall> {
    val matches = nativeToolCallRegex.findAll(text).toList()
    if (matches.size < 2) return emptyList()
    return parseMatches(text, matches) { match ->
      val name = match.groupValues[1]
      if (name !in toolNames) return@parseMatches null
      val rawArgs = match.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "{}"
      val arguments = parseJsonObjectSafe(normalizeGemmaArgs(rawArgs)) ?: return@parseMatches null
      ToolCall(
        id = BridgeUtils.generateToolCallId(),
        function = ToolCallFunction(name = name, arguments = arguments.toString()),
      )
    }
  }

  /** Parses a JSON array of tool call objects: `[{"name":"fn","arguments":{...}}, ...]`.
   *  Models may output an array when prompted for parallel tool calls. */
  private fun tryJsonArray(text: String, toolNames: Set<String>): List<ToolCall> {
    // Find first [ ... ] balanced bracket pair (respecting both JSON strings and Gemma <|"|> strings)
    val start = text.indexOf('[')
    if (start == -1) return emptyList()
    var depth = 0
    var inString = false
    var inGemmaString = false
    var escape = false
    var end = -1
    var i = start
    while (i < text.length) {
      if (!inString && text.startsWith(GEMMA_QUOTE, i)) {
        inGemmaString = !inGemmaString
        i += GEMMA_QUOTE.length
        continue
      }
      if (inGemmaString) { i++; continue }
      val c = text[i]
      if (escape) { escape = false; i++; continue }
      if (c == '\\' && inString) { escape = true; i++; continue }
      if (c == '"') { inString = !inString; i++; continue }
      if (inString) { i++; continue }
      when (c) {
        '[' -> depth++
        ']' -> { depth--; if (depth == 0) { end = i; break } }
      }
      i++
    }
    if (end == -1) return emptyList()
    val arrayStr = text.substring(start, end + 1)
    val array = try {
      val candidate = if (arrayStr.contains(GEMMA_QUOTE)) normalizeGemmaArgs(arrayStr) else arrayStr
      json.parseToJsonElement(candidate)
    } catch (e: SerializationException) {
      val normalized = normalizeGemmaArgs(arrayStr)
      if (normalized != arrayStr) {
        try {
          json.parseToJsonElement(normalized)
        } catch (retryEx: SerializationException) {
          Log.w(TAG, "tool-call array JSON malformed: ${arrayStr.take(LOG_ERROR_PREVIEW_SHORT_CHARS)}", retryEx)
          return emptyList()
        }
      } else {
        Log.w(TAG, "tool-call array JSON malformed: ${arrayStr.take(LOG_ERROR_PREVIEW_SHORT_CHARS)}", e)
        return emptyList()
      }
    }
    if (array !is JsonArray) return emptyList()
    val calls = array.mapNotNull { element ->
      (element.withValidValues() as? JsonObject)?.let { extractCall(it, toolNames) }
    }
    // Only return if we got 2+ valid calls (single element arrays fall through to single-call parsing)
    return if (calls.size >= 2) calls else emptyList()
  }

  /**
   * Extracts name + arguments from a JSON object and validates the function
   * name against the available tool list. Omitted or null arguments normalize to `{}`.
   * Returns null for an object that only describes a tool, because the client would execute it.
   */
  private fun extractCall(obj: JsonObject, toolNames: Set<String>): ToolCall? {
    val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return null
    if (name !in toolNames) return null
    // Other keys, such as "description", show that the object without arguments is not a call.
    val explicitArguments = obj["arguments"]?.takeUnless { it is JsonPrimitive && it.contentOrNull.isNullOrBlank() }
    if (explicitArguments == null && !callKeys.containsAll(obj.keys)) return null
    val arguments = explicitArguments ?: obj["parameters"]
    // Omitted/null arguments are valid for zero-arg tools; some models also encode arguments
    // as a JSON string mirroring the OpenAI wire format.
    val argsStr = when {
      arguments == null || arguments is JsonNull -> "{}"
      arguments is JsonPrimitive && arguments.isString -> {
        val trimmedArgs = arguments.content.trim()
        if (trimmedArgs.isEmpty()) "{}" else (parseJsonObjectNormalized(trimmedArgs) ?: arguments).toString()
      }
      else -> arguments.toString()
    }
    if (explicitArguments == null && !isArgumentValues(argsStr)) return null
    return ToolCall(
      id = BridgeUtils.generateToolCallId(),
      function = ToolCallFunction(name = name, arguments = argsStr),
    )
  }

  /** False for the JSON schema of a tool, which has the same `parameters` key as some calls. */
  private fun isArgumentValues(parameters: String): Boolean {
    val values = parseJsonObjectNormalized(parameters) ?: return false
    val isSchema = values.schemaType() == "object" ||
      (values["properties"] as? JsonObject)?.isPropertyDefinitions() == true ||
      values.isPropertyDefinitions()
    return !isSchema
  }

  /** True for `{"city": {"type": "string"}}` and `{"city": {"enum": ["Rome"]}}`. A tool can also have an argument with the name "properties". */
  private fun JsonObject.isPropertyDefinitions(): Boolean =
    isNotEmpty() && values.all { it is JsonObject && (it.schemaType() in schemaTypes || it["enum"] is JsonArray) }

  /** Gemma writes the types in upper case. */
  private fun JsonObject.schemaType(): String? = (this["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()

  /**
   * Finds the balanced top-level JSON objects `{...}` in the text.
   * Manual bracket balancing because models embed tool call JSON in prose text —
   * a standard JSON parser would choke on the surrounding non-JSON content.
   * Tracks Gemma `<|"|>` string delimiters so unescaped quotes or braces inside them
   * do not prematurely terminate the enclosing object.
   * The Boolean tells if the object is in a Markdown code block.
   */
  private fun jsonObjectsIn(text: String): Sequence<Pair<String, Boolean>> = sequence {
    var isInCodeBlock = false
    var start = -1
    var depth = 0
    var inString = false
    var inGemmaString = false
    var escape = false
    var i = 0
    while (i < text.length) {
      if (depth == 0) {
        if (text.startsWith(CODE_FENCE, i)) {
          isInCodeBlock = !isInCodeBlock
          i += CODE_FENCE.length
          continue
        }
        // Quotes and closing braces in the prose between objects have no meaning.
        if (text[i] == '{') {
          start = i
          depth = 1
          inString = false
          inGemmaString = false
          escape = false
        }
        i++
        continue
      }
      if (!inString && text.startsWith(GEMMA_QUOTE, i)) {
        inGemmaString = !inGemmaString
        i += GEMMA_QUOTE.length
        continue
      }
      if (inGemmaString) { i++; continue }
      val c = text[i]
      if (escape) { escape = false; i++; continue }
      if (c == '\\' && inString) { escape = true; i++; continue }
      if (c == '"') { inString = !inString; i++; continue }
      if (inString) { i++; continue }
      when (c) {
        '{' -> depth++
        '}' -> if (--depth == 0) yield(text.substring(start, i + 1) to isInCodeBlock)
      }
      i++
    }
  }

  /** Parses [str] as a [JsonObject], applying [normalizeGemmaArgs] when needed. */
  private fun parseJsonObjectNormalized(str: String): JsonObject? {
    if (str.contains(GEMMA_QUOTE)) {
      return parseJsonObjectSafe(normalizeGemmaArgs(str))
    }
    parseJsonObjectSafe(str)?.let { return it }
    val normalized = normalizeGemmaArgs(str)
    return if (normalized != str) parseJsonObjectSafe(normalized) else null
  }

  /**
   * Puts quotes around text values without quotes. The JSON library reads `{"city": Boston}`
   * and writes it in the same way, but the client can only read valid JSON.
   */
  private fun JsonElement.withValidValues(): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { (_, value) -> value.withValidValues() })
    is JsonArray -> JsonArray(map { it.withValidValues() })
    is JsonPrimitive ->
      if (isString || this is JsonNull || jsonNumberRegex.matches(content)) this
      // Some models write True and False.
      else booleanOrNull?.let { JsonPrimitive(it) } ?: JsonPrimitive(content)
  }

  private fun parseJsonObjectSafe(str: String): JsonObject? =
    try {
      json.parseToJsonElement(str).withValidValues().jsonObject
    } catch (e: Exception) {
      // Expected for code and other text in braces, so there is no stack trace.
      Log.w(TAG, "tool-call JSON object parse failed: ${str.take(LOG_ERROR_PREVIEW_SHORT_CHARS)} (${e.javaClass.simpleName})")
      null
    }
}
