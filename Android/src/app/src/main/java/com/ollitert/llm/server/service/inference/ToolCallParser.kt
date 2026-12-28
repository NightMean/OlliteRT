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

// Not the Log of this app: the messages quote the answer of the model, which must not go to the disk.
import android.util.Log
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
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
private const val GEMMA_CALL_START = "<|tool_call>"
private const val GEMMA_CALL_END = "<tool_call|>"
private const val XML_CALL_START = "<tool_call>"
private const val XML_CALL_END = "</tool_call>"
private const val CODE_FENCE = "```"
private const val REASONING_END = "</think>"

/**
 * Parses tool/function call patterns from raw model text output.
 *
 * When tools are injected into the prompt, the model may respond with a JSON
 * tool call instead of plain text. This parser attempts to detect and extract
 * such calls. If no tool call pattern is found, returns null (treat output as
 * regular text).
 *
 * Recognized patterns (2 has priority over 3, and both over the JSON patterns):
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

  /** The start of an XML call, or of a native Gemma call with its name in group 1. */
  private val callStartRegex = Regex("""<tool_call>\s*(?=\{)|<\|tool_call>call:([\w.-]+)\s*""")
  private val gemmaEndRegex = Regex("""\s*<tool_call\|>""")

  /** `{"key":` or `{key:`. Other text in braces is prose or code. */
  private val jsonStartRegex = Regex("""\{\s*(?:"[^"\n]*"|[\w-]+)\s*:""")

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
   * - Object with a list of calls: `{"tool_calls": [...]}`
   * - Multiple bare JSON objects on separate lines
   */
  fun parseAll(output: String, availableTools: List<ToolSpec>): List<ToolCall> {
    val trimmed = output.trim()
    val toolNames = availableTools.map { it.function.name }.toSet()

    val calls = callsInText(trimmed, toolNames)
    // Small models can write the same call in two formats, so only one format counts.
    return CallFormat.entries.firstNotNullOfOrNull { format ->
      withoutRepeats(calls.filter { it.format == format }).ifEmpty { null }
    }.orEmpty()
  }

  /** The formats of a call, in the order of their priority. */
  private enum class CallFormat { XML, GEMMA, JSON }

  private class FoundCall(val call: ToolCall, val format: CallFormat, val isInCodeBlock: Boolean)

  /**
   * Reads [text] once from start to end. A call inside the arguments of another call, or inside
   * other JSON, is only text. It can be a search for the words of a call, or belong to a tool that
   * does not exist. The client would execute it, so this never looks there.
   */
  private fun callsInText(text: String, toolNames: Set<String>): List<FoundCall> {
    val found = mutableListOf<FoundCall>()
    val hasXmlEnd = XML_CALL_END in text
    var isInXml = false
    var isInCodeBlock = false
    // Up to here, the text is in braces but is not JSON, such as code. JSON in it is not a call, and in a code block
    // a marked call is not a call either.
    var proseEnd = 0
    var hasOpenBrace = false
    var i = 0
    while (i < text.length) {
      if (text.startsWith(CODE_FENCE, i)) {
        isInCodeBlock = !isInCodeBlock
        i += CODE_FENCE.length
        continue
      }
      if (text.startsWith(REASONING_END, i)) {
        // DeepSeek-R1 writes its reasoning as normal text. A call in it is only a thought, except when no answer follows.
        if (i + REASONING_END.length < text.length) found.clear()
        isInXml = false
        isInCodeBlock = false
        proseEnd = 0
        hasOpenBrace = false
        i += REASONING_END.length
        continue
      }
      if (text.startsWith(XML_CALL_END, i)) isInXml = false
      val callStart = if (isInCodeBlock && i < proseEnd) null else callStartAt(text, i)
      val isCode = isInCodeBlock || text.startsWith("{\n", i)
      val isProse = callStart == null &&
        (text[i] != '{' || (i < proseEnd || hasOpenBrace && !isCode) && !isJsonStart(text, i))
      if (isProse) {
        i++
        continue
      }
      val start = callStart?.let { it.range.last + 1 } ?: i
      val gemmaName = callStart?.groups?.get(1)?.value
      if (callStart != null) isInXml = gemmaName == null
      val hasObject = text.getOrNull(start) == '{'
      val (end, isComplete) = if (hasObject) objectEnd(text, start) else start to true
      val obj = when {
        !isComplete -> null
        !hasObject -> JsonObject(emptyMap())
        gemmaName != null -> parseJsonObjectSafe(normalizeGemmaArgs(text.substring(start, end)))
        else -> parseJsonObjectNormalized(text.substring(start, end))
      }
      val reasoningEnd = if (!isComplete && (callStart != null || isJsonStart(text, start))) reasoningEndIn(text, start, end) else null
      when {
        obj != null -> {
          if (gemmaName == null) {
            // Models sometimes forget the end tag of one call.
            val format = if (isInXml && hasXmlEnd) CallFormat.XML else CallFormat.JSON
            if (callStart != null || i >= proseEnd) callsIn(obj, toolNames).mapTo(found) { FoundCall(it, format, isInCodeBlock) }
          } else if (gemmaName in toolNames && gemmaEndRegex.matchesAt(text, end)) {
            found += FoundCall(toolCall(gemmaName, obj.toString()), CallFormat.GEMMA, isInCodeBlock)
          }
          i = end
        }
        reasoningEnd != null -> i = reasoningEnd
        callStart != null -> i = brokenCallEnd(text, start, end, if (gemmaName == null) XML_CALL_END else GEMMA_CALL_END)
        // Incomplete JSON, for example at the token limit. A call in its last text is not a call.
        isJsonStart(text, start) -> {
          // A call after a quote on the same line is text in an argument that has no escapes.
          val isQuoted = !isComplete && end < text.length && text.substring(start, end).trimEnd(' ').endsWith('"')
          i = if (isQuoted) brokenCallEnd(text, start, end, if (text.startsWith(XML_CALL_START, end)) XML_CALL_END else GEMMA_CALL_END) else end
        }
        else -> {
          // One brace without its end can be a part of a sentence. In code, the rest of the code is in it.
          val codeEnd = if (isInCodeBlock) text.indexOf(CODE_FENCE, start).takeIf { it >= 0 } else null
          if (isComplete || isCode) proseEnd = minOf(end, codeEnd ?: end) else hasOpenBrace = true
          i = start + 1
        }
      }
    }
    return found
  }

  /**
   * The end of the reasoning in incomplete JSON between [start] and [end], which must not hide it.
   * In quotes, the tag is text of an argument. A quote can be missing, so a tag on its own line also counts.
   * Reads the strings in the same way as [objectEnd].
   */
  private fun reasoningEndIn(text: String, start: Int, end: Int): Int? {
    var inString = false
    var inGemmaString = false
    var i = start
    while (i < end) {
      when {
        !inString && text.startsWith(GEMMA_QUOTE, i) -> {
          inGemmaString = !inGemmaString
          i += GEMMA_QUOTE.length - 1
        }
        inGemmaString -> Unit
        text.startsWith(REASONING_END, i) && (!inString || text[i - 1] == '\n') -> return i
        inString && text[i] == '\\' -> i++
        text[i] == '"' -> inString = !inString
      }
      i++
    }
    return null
  }

  /**
   * Where to continue after a call with broken JSON, so that the calls after it still count.
   * [objectEnd] can be too far, because one wrong quote turns the text after it into a string.
   */
  private fun brokenCallEnd(text: String, start: Int, objectEnd: Int, endTag: String): Int {
    val tag = text.indexOf(endTag, start)
    if (tag < 0) return objectEnd
    val nextCall = text.indexOfAny(listOf(XML_CALL_START, GEMMA_CALL_START), start)
    // The broken call can quote the next one, and then the tag belongs to the quoted call.
    val isQuoted = nextCall in start..minOf(objectEnd, tag)
    return if (isQuoted) maxOf(objectEnd, tag) else minOf(objectEnd, tag)
  }

  // Android copies the complete text for each use of a regex, so these two first look at the next characters.
  private fun isJsonStart(text: String, index: Int): Boolean {
    var next = index + 1
    while (next < text.length && text[next].isWhitespace()) next++
    val isKey = next < text.length && (text[next] == '"' || text[next] == '-' || text[next] == '_' || text[next].isLetterOrDigit())
    return isKey && jsonStartRegex.matchesAt(text, index)
  }

  private fun callStartAt(text: String, index: Int): MatchResult? =
    if (text.startsWith(XML_CALL_START, index) || text.startsWith(GEMMA_CALL_START, index)) callStartRegex.matchAt(text, index) else null

  private fun toolCall(name: String, arguments: String) =
    ToolCall(id = BridgeUtils.generateToolCallId(), function = ToolCallFunction(name = name, arguments = arguments))

  /**
   * The call in [obj], in its `tool_call` or `function` wrapper, or the calls in `{"tool_calls": [...]}`.
   * Objects in other places, such as the actions of an automation, are data and must not run.
   */
  private fun callsIn(obj: JsonObject, toolNames: Set<String>): List<ToolCall> {
    val call = obj["tool_call"] as? JsonObject ?: obj["function"] as? JsonObject ?: obj
    val list = call["tool_calls"] as? JsonArray ?: return listOfNotNull(extractCall(call, toolNames))
    return list.filterIsInstance<JsonObject>().flatMap { callsIn(it, toolNames) }
  }

  /**
   * Small models often write a call as plain text and again in a code block. The client would
   * execute it twice, so a call in a code block is dropped when the plain text also has it.
   * Identical parallel calls stay (each has its own call ID).
   */
  private fun withoutRepeats(calls: List<FoundCall>): List<ToolCall> {
    // The code block can have other spaces or another key order, so compare the parsed arguments.
    fun FoundCall.content() = call.function.name to (parseJsonObjectSafe(call.function.arguments) ?: call.function.arguments)
    val plainCalls = calls.filterNot { it.isInCodeBlock }.map { it.content() }.toSet()
    return calls.filterNot { it.isInCodeBlock && it.content() in plainCalls }.map { it.call }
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
    return toolCall(name, argsStr)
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
   * The position after the JSON object that starts at [start], and true if its last brace is there.
   * Manual bracket balancing because models embed tool call JSON in prose text —
   * a standard JSON parser would choke on the surrounding non-JSON content.
   * Tracks Gemma `<|"|>` string delimiters so unescaped quotes or braces inside them
   * do not prematurely terminate the object.
   */
  private fun objectEnd(text: String, start: Int): Pair<Int, Boolean> {
    var depth = 0
    var inString = false
    var inGemmaString = false
    var i = start
    while (i < text.length) {
      val c = text[i]
      when {
        !inString && text.startsWith(GEMMA_QUOTE, i) -> {
          inGemmaString = !inGemmaString
          i += GEMMA_QUOTE.length - 1
        }
        inGemmaString -> Unit
        inString && c == '\\' -> i++
        c == '"' -> inString = !inString
        inString -> Unit
        c == '{' -> depth++
        c == '}' -> if (--depth == 0) return i + 1 to true
        // JSON has a call only inside its strings, so this object is broken and a new call starts.
        callStartAt(text, i) != null -> return i to false
      }
      i++
    }
    return text.length to false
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
