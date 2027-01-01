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

package com.ollitert.llm.server.service.speech

private val FENCE = Regex("""^\s*(```+|~~~+)[^`]*$""")
private val TABLE_RULE = Regex("""^\s*\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)*\|?\s*$""")
private val QUOTE_MARK = Regex("""^\s*>[>\s]*""")
private val HEADING = Regex("""^\s*#{1,6}\s+(.*?)(?:\s+#+)?\s*$""")
/** The numbers of a list stay, because they are useful to hear. */
private val BULLET = Regex("""^\s*[-*+•◦▪‣●]\s+(?:\[[ xX]]\s+)?""")

private val CODE = Regex("""(?<!`)(`+)(?!`)(.+?)(?<!`)\1(?!`)""")
/** A link or an image. The text can contain brackets, and the address can contain parentheses. */
private val LINK = Regex("""!?\[((?:[^\[\]]++|\[[^\[\]]*+])*+)]\((?:[^()\s]++|\([^()\s]*+\))*+(?:\s+"[^"]*")?\)""")
/** Only ASCII after the host, because Chinese and Japanese can continue directly after an address. */
private val URL = Regex(
  """<?https?://(?:[^\s/@]*@)?(?:www\.)?([a-zA-Z0-9À-ɏ.:\-]+)((?:[!#-&*-;=?-Z\\^_a-z\{\}~]++|\([!-'*-~]*+\))*+)>?""", RegexOption.IGNORE_CASE,
)
private val LINE_BREAK_TAG = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val FORMAT_TAG = Regex("""</?(?:b|i|u|em|strong|p|sub|sup|span|div)(?:\s[^<>]*)?>""", RegexOption.IGNORE_CASE)
private val ESCAPE_OR_EMPHASIS = Regex("""\\([!-/:-@\[-`\{-~])|\*+|_+|~~+""")

/** Pictures with the marks that change or join them. A digit with a keycap keeps the digit. */
private val EMOJI = Regex(
  """[ \t]*[\x{1F000}-\x{1FAFF}\x{2600}-\x{27BF}\x{231A}\x{231B}\x{23E9}-\x{23FA}\x{25FB}-\x{25FE}\x{2B05}-\x{2B55}""" +
    """\x{3030}\x{303D}\x{3297}\x{3299}\x{FE0E}\x{FE0F}\x{200D}\x{20E3}\x{E0020}-\x{E007F}]+""",
)
/** All that \s matches, except the end of a line. */
private val SPACES = Regex("""[^\S\n]{2,}""")

/**
 * Returns [text] without the marks that are only for the eye: Markdown, addresses of links, and
 * emojis. Chat models write them, and many clients send the answer unchanged, but the voices say
 * "hashtag", "underscore", or sounds without a meaning for them. No words are added, because the
 * text can be in any language. Empty if nothing is left to say.
 *
 * Clients often send one sentence at a time, so a mark counts also without its partner.
 */
internal fun spokenText(text: String): String {
  // Long runs of spaces would make some of the patterns slow.
  val lines = text.replace(SPACES, " ").lines()
  val spoken = mutableListOf<String>()
  var fence: String? = null
  var isTable = false
  for ((index, line) in lines.withIndex()) {
    val mark = FENCE.find(line)?.groupValues?.get(1)
    val openFence = fence
    if (openFence != null) {
      if (mark != null && mark.startsWith(openFence)) fence = null else spoken += line
      continue
    }
    if (mark != null) {
      // The other end can be in the next request.
      if (lines.drop(index + 1).any { FENCE.find(it)?.groupValues?.get(1)?.startsWith(mark) == true }) fence = mark
      continue
    }
    val content = line.replace(QUOTE_MARK, "")
    isTable = '|' in content && (isTable || lines.getOrNull(index + 1).orEmpty().isTableRule())
    when {
      content.isRule() || isTable && content.isTableRule() -> spoken += ""
      isTable -> spoken += content.trim().trim('|').split('|').map { spokenInline(it).trim() }.filter { it.isNotEmpty() }.joinToString(", ")
      else -> spoken += spokenInline(HEADING.matchEntire(content)?.groupValues?.get(1) ?: content.replace(BULLET, ""))
    }
  }
  return spoken.joinToString("\n").withoutAddresses().replace(SPACES, " ").withoutEmojis().lines().joinToString("\n") { it.trim() }.trim()
}

/** Three or more equal marks: a separator, or the underline of a heading. */
private fun String.isRule(): Boolean {
  val marks = filterNot { it.isWhitespace() }
  return marks.length >= 3 && marks[0] in "-*_=" && marks.all { it == marks[0] }
}

private fun String.isTableRule() = '|' in this && TABLE_RULE.matches(this)

private fun spokenInline(line: String): String {
  val parts = StringBuilder()
  var end = 0
  for (code in CODE.findAll(line)) {
    parts.append(withoutMarks(line.substring(end, code.range.first))).append(code.groupValues[2])
    end = code.range.last + 1
  }
  return parts.append(withoutMarks(line.substring(end))).toString()
}

private fun withoutMarks(text: String): String =
  text.replace(LINK) { it.groupValues[1] }
    .replace(LINE_BREAK_TAG, ", ")
    .replace(FORMAT_TAG, "")
    .let { line ->
      line.replace(ESCAPE_OR_EMPHASIS) { mark ->
        val escaped = mark.groupValues[1]
        when {
          escaped.isNotEmpty() -> escaped
          isOperator(mark.value, line.getOrNull(mark.range.first - 1), line.getOrNull(mark.range.last + 1)) ->
            if (mark.value == "*" && line.isCalculation(mark.range.first)) "×" else mark.value
          else -> ""
        }
      }
    }
    .replace("`", "")

/** If the mark is a part of a name or of a calculation, such as my_file, 2*3, or 2 * 3. */
private fun isOperator(mark: String, before: Char?, after: Char?): Boolean {
  if (before == null || after == null) return false
  return when {
    mark.startsWith("~") -> false
    mark.startsWith("_") -> before.isLetterOrDigit() && after.isLetterOrDigit()
    before == ' ' && after == ' ' -> true
    mark.length > 1 -> before.isDigit() && after.isDigit()
    // Chinese and Japanese have no spaces around a marked word.
    else -> (before.isAsciiLetterOrDigit() || before in ")]") && (after.isAsciiLetterOrDigit() || after in "([")
  }
}

/** PocketTTS skips "*" and says "two three", but it reads "×". */
private fun String.isCalculation(index: Int): Boolean {
  val before = substring(0, index).trimEnd().lastOrNull() ?: return false
  val after = substring(index + 1).trimStart().firstOrNull() ?: return false
  return (before.isDigit() || before == ')') && (after.isDigit() || after == '(')
}

private fun Char.isAsciiLetterOrDigit() = code < 128 && isLetterOrDigit()

/** Keeps the name of the site. The path and the parameters are not for the ear. */
private fun String.withoutAddresses(): String = replace(URL) { url ->
  val (host, path) = url.destructured
  // The sentence can end directly after the address.
  host.trimEnd('.', ':') + (host + path).takeLastWhile { it in ".,;:!?" }
}

private fun String.withoutEmojis(): String = replace(EMOJI) { emoji ->
  val before = getOrNull(emoji.range.first - 1)
  val after = getOrNull(emoji.range.last + 1)
  if (before != null && before != '\n' && after?.isLetterOrDigit() == true) " " else ""
}
