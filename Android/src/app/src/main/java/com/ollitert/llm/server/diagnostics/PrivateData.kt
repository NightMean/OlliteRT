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

package com.ollitert.llm.server.diagnostics

import java.io.IOException
import java.net.MalformedURLException
import java.security.GeneralSecurityException

private const val MAX_CAUSES = 5
private const val MAX_FRAMES = 40
private const val MAX_ERROR_TEXT_CHARS = 500

/** Enough characters to find the text of an error in the text of the error that it caused. */
private const val MIN_SHARED_CHARS = 20

/** Texts can have many MB. This is more than the log keeps, because the removal of private data makes them shorter. */
internal const val MAX_UNFILTERED_CHARS = 8_000

private val URL_LOGIN = Regex("""(?i)(https?://)[^/?#\s"]+@""")

/**
 * What follows the host. Signed download links carry their secret in the query, and other private
 * links in the path. A link can contain ' and ), so one that follows a link in a text is removed too.
 */
private val URL_PATH = Regex("""(?i)(https?://[^\s/?#"<>]+)[/?#][^\s"<>]+""")
private val BEARER_TOKEN = Regex("""(?i)\b(bearer)\s+[^\s"',]+""")

/** Names of ModelScope files also start with "ms-", but only its tokens continue with a UUID. */
private val PROVIDER_TOKEN = Regex("""\b(hf_)(?:oauth_)?[A-Za-z0-9]{8,}|\b(ms-)[0-9a-f]{8}-[0-9a-f-]{27}""")

/** For a text that cannot contain a prompt or an answer. For all other texts, use [knownPartsOf]. */
internal fun removeSecrets(text: String): String = text
  .replace(URL_LOGIN, "$1")
  .replace(URL_PATH, "$1/…")
  .replace(BEARER_TOKEN, "$1 …")
  .replace(PROVIDER_TOKEN, "$1$2…")

/**
 * What stands before the text of a runtime error: this app, the failed call, the status, and on an NPU
 * the places in the source code. An error can quote any text of a request, also one that looks like
 * another error. So only the text directly after these parts is certainly from the runtime.
 */
internal val ERROR_ORIGIN = Regex(
  "^(?:model_init_failed: )?(?:Error: )?(?:Status Code: (\\d+)\\. Message: |Failed to (?:start nativeSendMessageAsync|create conversation): |ComputeEmbedding failed: )?" +
    "(?:(DEADLINE_EXCEEDED|[A-Z_]{5,}): (?!\\[))?(?:ERROR: \\[[^\\]\n]*\\]\n└ )*",
)

/**
 * Parts of errors that never contain a value of a request, except numbers, which [reduce] removes where
 * they can be from a request. The model runtime, the JSON parser, and other libraries quote prompts,
 * tools, and answers in their errors in many ways, which change with each version. So only these parts
 * go to the log, and not the rest of an unknown text.
 *
 * Add a part when it helps to find a cause. A prompt can hold any text, also one that looks like an
 * error. So a part must have no place for other words, not even for a name.
 */
internal val KNOWN_PARTS = Regex(
  listOf(
    // The start of an error of the model runtime.
    """\bStatus Code: \d{1,3}\b""",
    """\b(?:CANCELLED|UNKNOWN|INVALID_ARGUMENT|DEADLINE_EXCEEDED|NOT_FOUND|ALREADY_EXISTS|PERMISSION_DENIED|RESOURCE_EXHAUSTED|FAILED_PRECONDITION|ABORTED|OUT_OF_RANGE|UNIMPLEMENTED|INTERNAL|UNAVAILABLE|DATA_LOSS|UNAUTHENTICATED)(?=: )""",
    """\bFailed to (?:create (?:conversation(?: config)?|engine(?: settings)?|session|constraint (?:from|with) tools|LLGuidance constraint)|start nativeSendMessageAsync|apply template|commit token|run (?:prefill|decode)|allocate tensors?|invoke the (?:compiled )?model|parse (?:(?:FC |JSON |Python )?tool calls|JSON arguments)|match tool_call_regex|decode base64 blob|load image data)\b""",
    // A chat template.
    """\bTemplate creation failed\b""",
    """(?<=apply template: |Template creation failed: )(?:syntax error|unknown (?:filter|function|test|method|block)|undefined value|invalid operation|template not found|too many arguments|missing argument|bad string escape|not a (?:primitive|key type)|cannot (?:unpack|deserialize)|could not (?:serialize to value|render (?:include|block)))\b""",
    """\bThe new rendered (?:template )?string (?:does not start with|is shorter than) the previous rendered (?:template )?string""",
    // The size of the request.
    """\bInput token ids are too long\. Exceeding the maximum number of tokens allowed: \d+ >= \d+""",
    """\bMax number of tokens reached\b|\bReached maximum number of tokens\b""",
    """\bPrefill input length exceeds available state entries\b(?: \(remaining capacity: \d+\))?""",
    """\bNot enough space left in the context window for the input\b(?:: \d+ tokens in the context \+ \d+ input tokens >= \d+)?""",
    """\b(?:Required tokens|(?:Padded p|P)refill length) \(\d+\)(?: plus current step \(\d+\))? exceeds (?:max_num_tokens|max sequence length|(?:maximum supported )?NPU context size) \(\d+\)""",
    """\bInput sequence length \(\d+\) exceeds maximum supported signature length \(\d+\)""",
    // Images, audio, and the abilities of a model.
    """\b(?:Audio|Vision) executor is not available for (?:audio|image) input\b""",
    """\b(?:Audio|Image) preprocessor is not available\b""",
    """\bProvided (?:less|more) (?:images|audio) than expected in the prompt\b""",
    """\bConstrained decoding is only supported for SentencePiece tokenizer\b""",
    """(?:\bInvalid (?:image|audio) data: |^)(?:bad base-64|no data)$""",
    """\bFailed to (?:initialize miniaudio decoder|get frame count|read pcm frames), error code: -?\d+""",
    """\bNot enough samples to form any frame\b|\bOnly mono audio is supported\b""",
    """\bAudio data is (?:too small to be a valid WAV file|not a valid RIFF/WAVE file)\b""",
    """\b(?:Corrupted WAV chunk size|Invalid WAV (?:fmt chunk|frame) size|Missing fmt or data chunk in WAV file)\b""",
    """\bUnsupported WAV (?:audio format|sample rate|channel count|bit depth for (?:integer PCM|IEEE float)): \d+""",
    """\bFailed to (?:decode image|read image header|resize image)\b""",
    // The state of the runtime.
    """\bThe sampled token is negative\b""",
    """\b(?:Conversation|Session|(?:Embedding)?Engine) is not (?:alive|initialized)\b""",
    """\bLlmModelInstance is not initialized\b""",
    """\b(?i:out of memory|Can(?:not|'t) allocate memory|Failed to allocate)\b""",
    """\bProcess cancelled\b|\bTask cancelled\b""",
    """^(?:timeout|cancelled|client_disconnected|executor_rejected|runtime_quarantined|stream_write_failed|unknown_error|llm error|model not found)$""",
    """^model_init_failed\b""",
    // The JSON parser.
    """\bUnexpected JSON token at offset \d+""",
    """\bis required for type with serial name\b""",
    """^A content part of type 'image_url' needs an image_url with a url$""",
    // The database.
    """\bMigration didn't properly handle\b|\bRoom cannot verify the data integrity\b|\bA migration from \d+ to \d+ was required but not found\b""",
    // The network.
    """^(?:no|unknown) protocol(?=: )""",
    """\bLimit of \d+ bytes exceeded\b""",
    """\b(?:Broken pipe|Connection reset(?: by peer)?|Software caused connection abort|Socket closed|Connection refused)\b""",
    // The end of the app in native code.
    """\bJNI DETECTED ERROR IN APPLICATION\b""",
    """\bFatal signal \d{1,2} \((?:SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS)\), code -?\d{1,3}\b""",
  ).joinToString("|"),
)

/**
 * The start of an abort message, which the native code decides, without the values that some checks
 * add. Only for the complete message, because its next lines can quote a request.
 */
private val ABORT_REASON = Regex(
  listOf(
    """^(?:Scudo ERROR|FORTIFY): [^\n'"]{1,200}""",
    """^Check failed: [^\n'"]{1,200}?(?= \(|\n|$)""",
    """^JNI DETECTED ERROR IN APPLICATION: [^\n'":]{1,200}""",
    """^terminating (?:due to|with) uncaught (?:exception of type [\w:]{1,100}|foreign exception)""",
    KNOWN_PARTS.pattern,
  ).joinToString("|"),
)

/**
 * For a text of which a client or a library decides the content: what is known to be safe, and the
 * length of the rest. For a line from the middle of an error, [startsWithError] must be false.
 */
internal fun knownPartsOf(text: String, startsWithError: Boolean = true): String = reduce(text, KNOWN_PARTS, startsWithError)

/** [knownPartsOf] for the complete reason that native code gave when it ended the app. */
internal fun knownPartsOfAbort(message: String): String = reduce(message, ABORT_REASON, startsWithError = true)

/** Without the "64" of "base-64" and "base64". */
private val NUMBER = Regex("""(?<!\bbase-)\b\d+""")

private fun reduce(text: String, parts: Regex, startsWithError: Boolean): String {
  // A request can quote a known part with any number, for example with the number of a phone or a card.
  val startOfError = if (startsWithError) ERROR_ORIGIN.find(text)?.run { range.last + 1 } ?: 0 else -1
  val known = parts.findAll(text.take(MAX_UNFILTERED_CHARS))
    .map { if (it.range.first <= startOfError) it.value else NUMBER.replace(it.value, "N") }
    .distinct().joinToString(" … ")
  return if (known == text) known else "$known (text removed, ${text.length} characters)".trimStart()
}

/**
 * The model file, the GPU, or the memory made the creation of an engine fail. No conversation exists
 * at this time, so the texts of this error cannot contain a prompt, and the log keeps them.
 */
internal class EngineCreationException(cause: Exception) : Exception(cause.message, cause)

/** An error of this app whose text quotes the client. The diagnostic log gets [loggableMessage] instead. */
internal interface QuotesClient {
  val loggableMessage: String
}

/** The code of Java and Android, which a release build never moves. */
private val PLATFORM_CODE = listOf("java.", "javax.", "android.", "com.android.", "libcore.", "sun.")

/** The class and the text of an error and of its causes, in one line, without texts that can be private. */
internal fun describeError(error: Throwable): String {
  val causes = causesOf(error)
  val isBeforeAnyPrompt = causes.any { it is EngineCreationException }
  return causes.filter { it !is EngineCreationException }.joinToString(" ← ") { cause ->
    val text = ((cause as? QuotesClient)?.loggableMessage ?: cause.message)?.take(MAX_UNFILTERED_CHARS)
    val safeText = when {
      text == null -> null
      isBeforeAnyPrompt || !canBePrivate(cause) -> removeSecrets(text)
      else -> knownPartsOf(text)
    }
    listOfNotNull(cause.javaClass.simpleName, safeText?.take(MAX_ERROR_TEXT_CHARS)).joinToString(": ")
  }
}

/** Also true for an error that repeats the text of such a cause, as many constructors do. */
private fun canBePrivate(error: Throwable): Boolean = !hasOwnText(error) || causesOf(error).drop(1).any { cause ->
  val text = cause.message.orEmpty().trimStart().take(MIN_SHARED_CHARS)
  val isPrivate = !hasOwnText(cause) || (cause is QuotesClient && cause.loggableMessage != cause.message)
  text.isNotBlank() && isPrivate && text in error.message.orEmpty()
}

/**
 * True for the errors of this app, and for those whose text comes from Java or Android, for example
 * about a file, the network, or the memory.
 *
 * Libraries also use the classes of Java. Their code can be at the start of the stack trace with the
 * name of another library or of this app, because a release build moves code between classes. Only
 * the classes of Android and the names of the errors never change.
 */
private fun hasOwnText(error: Throwable): Boolean {
  val name = error.javaClass.name
  val frames = error.stackTrace.map { it.className }
  return when {
    name.startsWith("com.ollitert.") || name.startsWith("android.") -> true
    !name.startsWith("java.") && !name.startsWith("javax.") -> false
    // It quotes the link, and removeSecrets cannot find a link without https://.
    error is MalformedURLException -> false
    error is IllegalArgumentException || error is IllegalStateException -> frames.firstOrNull()?.startsWith("android.") == true
    // Ktor uses this class too, for example with a header of the client. Its name can be anywhere in the stack trace.
    error is IOException -> PLATFORM_CODE.any { frames.firstOrNull()?.startsWith(it) == true } ||
      frames.none { it.startsWith("io.ktor.") || it.startsWith("kotlinx.io.") }
    else -> error is SecurityException || error is GeneralSecurityException || error is VirtualMachineError ||
      error is LinkageError || error is NullPointerException || error is IndexOutOfBoundsException || error is ClassCastException
  }
}

/** Where an error happened, without its text. Equal for each repetition of the same problem. */
internal fun stackTraceOf(error: Throwable): String = causesOf(error).joinToString("\n") { cause ->
  val frames = cause.stackTrace
  buildString {
    append(cause.javaClass.name)
    frames.take(MAX_FRAMES).forEach { append("\n  at ").append(it) }
    if (frames.size > MAX_FRAMES) append("\n  … ${frames.size - MAX_FRAMES} more")
  }
}

private fun causesOf(error: Throwable): List<Throwable> = generateSequence(error) { it.cause }.take(MAX_CAUSES).toList()
