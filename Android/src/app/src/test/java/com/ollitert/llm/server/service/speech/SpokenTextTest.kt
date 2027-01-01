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

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenTextTest {
  @Test
  fun removesMarksThatNobodyCanHear() = check(
    "The **kitchen light** is on, the **bed**room is __very__ _cold_, and ~~wet~~ dry." to
      "The kitchen light is on, the bedroom is very cold, and wet dry.",
    "# Weather today\n\nIt is sunny.\n\nTomorrow\n---\nRain ##" to "Weather today\n\nIt is sunny.\n\nTomorrow\n\nRain ##",
    "You need:\n* milk\n- [ ] bread\n  • butter\n\n1. Open the door." to "You need:\nmilk\nbread\nbutter\n\n1. Open the door.",
    "> > A *quoted* text.\n\n***\n\nEnd" to "A quoted text.\n\n\n\nEnd",
    "| Room | **Value** |\n|---|:-:|\n| Kitchen | 21 |\n\na | b" to "Room, Value\n\nKitchen, 21\n\na | b",
    "Run `my_app **x**` now.\n```bash\necho *.txt\n```\nDone." to "Run my_app **x** now.\necho *.txt\nDone.",
    "H<sub>2</sub>O<br>is <b>water</b>" to "H2O, is water",
    "这是**重要**的*词*。" to "这是重要的词。",
  )

  @Test
  fun keepsTheTextOfLinksAndTheNameOfTheSite() = check(
    "Read the [user [new] guide](https://www.example.com/a_(b)?id=5 \"Title\") first." to "Read the user [new] guide first.",
    "![A cat](cat.png) See <https://www.example.com/docs>, or https://example.com:8123." to "A cat See example.com, or example.com:8123.",
    "Is it on https://user:secret@example.com/a/b_c?d=1? Yes." to "Is it on example.com? Yes.",
    "[https://example.com/x](https://example.com/x)" to "example.com",
    "打开https://example.com/a然后" to "打开example.com然后",
  )

  @Test
  fun removesEmojis() = check(
    "Good morning! 😊 The sun ☀️ is up 👨‍👩‍👧‍👦 🇸🇰." to "Good morning! The sun is up.",
    "Hi👋🏽there\n🍕 Dinner\nStep 1️⃣" to "Hi there\nDinner\nStep 1",
    "👍" to "",
  )

  @Test
  fun keepsSignsThatAreAPartOfTheText() {
    val texts = listOf(
      "a * b, 2**3 is 8, and (a+b)*c.", "The file is my_file_name.", "It costs ~5 € at -3 °C, #1 of 10 & 50 %.",
      "Nutzer*innen", "x < 5 and y > 3", "[1] array[0] (see below)", "First line\nSecond line...", "C# and F# | a - b", "...",
    )
    check(*texts.map { it to it }.toTypedArray())
  }

  /** Clients send an answer sentence by sentence, so the partner of a mark can be in another request. */
  @Test
  fun removesMarksWithoutTheirPartner() = check(
    "**Note: It is hot." to "Note: It is hot.",
    "Be careful.**" to "Be careful.",
    "```\nThat **is** all." to "That is all.",
    """Only \$5 for 5 \* 3 \_x\_""" to "Only \$5 for 5 * 3 _x_",
  )

  @Test
  fun writesAMultiplicationWithTheSignThatVoicesKnow() = check(
    "**2 * 3** is 6, and 2*3*(4+5)*6." to "2 × 3 is 6, and 2×3×(4+5)×6.",
  )

  /** The patterns must not overflow the stack or become slow with a long text. */
  @Test
  fun acceptsLongRunsOfMarks() {
    for (mark in listOf("`", "[", "[a](", "# ", "> ", "|-", "*", "_ ", "=", "https://a.b/(", " ", "\u000c", "\u00a0")) {
      spokenText("# a" + mark.repeat(MAX_SPEECH_INPUT_CHARS / mark.length - 1) + "x")
    }
  }

  private fun check(vararg cases: Pair<String, String>) = cases.forEach { (text, spoken) -> assertEquals(spoken, spokenText(text)) }
}
