package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PartnerTranslationGuardTest :
    FunSpec({
        fun raw(
            text: String?,
            max: Int = 200,
        ) = PartnerTranslationGuard.rawTextAcceptable(raw = text, maxCodePoints = max)

        fun stored(
            text: String?,
            max: Int = 200,
        ) = PartnerTranslationGuard.storedTextAcceptable(text = text, maxCodePoints = max)

        test("normal text, empty and null are acceptable") {
            raw("Sommerfest am 21. Juni") shouldBe true
            raw("Fête d'été – Ünïcödé") shouldBe true
            raw("") shouldBe true
            raw(null) shouldBe true
            stored("Sommerfest") shouldBe true
            stored(null) shouldBe true
        }

        test("the length limit is counted in code points: 200 and 300 pass, 201 and 301 do not (a surrogate pair counts once)") {
            raw("a".repeat(200), 200) shouldBe true
            raw("a".repeat(201), 200) shouldBe false
            raw("a".repeat(300), 300) shouldBe true
            raw("a".repeat(301), 300) shouldBe false
            raw("😀".repeat(200), 200) shouldBe true
            raw("😀".repeat(201), 200) shouldBe false
        }

        test("invisible and direction characters make the raw text unacceptable") {
            listOf(
                "‮",
                "‪",
                "⁦",
                "‎",
                "‏",
                "؜",
                "​",
                "‌",
                "‍",
                "⁠",
                "﻿",
                "󠁁", // tag character U+E0041
                "️",
                "󠄀", // variation selector supplement U+E0100
                "\u0000",
                "\u0007",
                "\u0085",
                "\n",
                "\r",
                "\t",
                " ",
            ).forEach { raw("Fest${it}x") shouldBe false }
        }

        test("a stored text with markup, a markdown link or a placeholder bracket is refused") {
            stored("Fest <b>x</b>") shouldBe false
            stored("<img src=x onerror=alert(1)>") shouldBe false
            stored("[hier](https://evil.example)") shouldBe false
            stored("Fest ⟦L1⟧") shouldBe false
            stored("5 < 6 und 7 > 3") shouldBe true
            // anything that looks like the start of a tag is refused, also with a blank before the name
            stored("a < b") shouldBe false
        }

        test("the stored text gets the character rules of the raw text as well") {
            stored("Fest‮x") shouldBe false
            stored("a".repeat(201), 200) shouldBe false
        }
    })
