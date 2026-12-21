/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.editor

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe

class EditorTextBeforeSelectionCapTest : FunSpec({
    test("short text is preserved verbatim") {
        val text = "hello world "
        AbstractEditorInstance.capTextBeforeSelection(text, "test") shouldBe "hello world test"
        AbstractEditorInstance.capTextBeforeSelection("hello world test") shouldBe "hello world test"
    }

    test("long continuous typing is capped to MaxCachedCharsBeforeCursor with consistent suffix") {
        val max = AbstractEditorInstance.MaxCachedCharsBeforeCursor
        var cached = ""
        var total = 0
        for (i in 0 until 1200) {
            val ch = ('a' + (i % 26)).toString()
            cached = AbstractEditorInstance.capTextBeforeSelection(cached, ch)
            total++
            cached.length shouldBeLessThanOrEqual max
            val offset = total - cached.length
            (offset >= 0) shouldBe true
        }
        cached.length shouldBe max
        cached.last() shouldBe ('a' + (1199 % 26))
    }

    test("capping never splits a UTF-16 surrogate pair at the window boundary") {
        // Emoji is 2 UTF-16 code units (high + low surrogate)
        val emoji = "\uD83D\uDE00"
        // Place emoji straddling the exact cap boundary: 1 char before boundary, 1 char after
        val existing = "a".repeat(10) + emoji + "b".repeat(8)
        // Total length = 20; cap to 9 would land on the low surrogate of emoji -> must advance by 1 to "b".repeat(8)
        val capped = AbstractEditorInstance.capTextBeforeSelection(existing, "", maxLength = 9)
        capped shouldBe "b".repeat(8)
        Character.isLowSurrogate(capped.first()) shouldBe false

        val cappedSingle = AbstractEditorInstance.capTextBeforeSelection(existing, maxLength = 9)
        cappedSingle shouldBe "b".repeat(8)
    }
})
