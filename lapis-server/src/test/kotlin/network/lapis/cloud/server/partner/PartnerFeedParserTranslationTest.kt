package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.uuid.Uuid

/** V1.9.345 (T4): the two feed fields and the guard on the RAW text, before `ForeignText.clean` cuts and cleans it. */
class PartnerFeedParserTranslationTest :
    FunSpec({
        fun event(
            title: String = "Treffen",
            summary: String? = "Kurz",
            consent: String? = "true",
            lang: String? = "\"de\"",
        ): String =
            buildString {
                append("""{"kind":"event","id":"e1","title":${jsonString(title)},"startsAt":"2026-11-12T19:00:00+01:00",""")
                append(""""endsAt":"2026-11-12T21:00:00+01:00","timeZone":"Europe/Berlin","online":false,""")
                if (summary != null) append(""""summary":${jsonString(summary)},""")
                if (consent != null) append(""""translationConsent":$consent,""")
                if (lang != null) append(""""sourceLang":$lang,""")
                append(""""url":"https://$PARSER_HOST/veranstaltung/treffen"}""")
            }

        fun parsed(json: String): ParsedPartnerEvent {
            val result =
                PartnerFeedParser.parse(
                    bytes = feedJson(events = listOf(json)),
                    partnerHost = PARSER_HOST,
                    ownServerId = Uuid.parse("22222222-2222-2222-2222-222222222222"),
                    knownRemoteId = null,
                    now = PARSER_NOW,
                )
            return result.shouldBeInstanceOf<PartnerParseResult.Ok>().events.single()
        }

        test("consent and a supported language make the effective flag") {
            val e = parsed(event())
            e.translationConsent shouldBe true
            e.sourceLang shouldBe "de"
        }

        test("a feed without both fields (an older partner) is never translated") {
            val e = parsed(event(consent = null, lang = null))
            e.translationConsent shouldBe false
            e.sourceLang shouldBe null
            // the plain fixture of the other tests carries neither field
            val plain = parsed(feedEventJson())
            plain.translationConsent shouldBe false
        }

        test("consent without a language, or without consent, is not effective") {
            parsed(event(lang = null)).translationConsent shouldBe false
            parsed(event(consent = "false")).translationConsent shouldBe false
            parsed(event(consent = "false")).sourceLang shouldBe "de"
        }

        test("an unsupported or differently spelled language counts as absent: pt, DE, de-DE, empty") {
            listOf("\"pt\"", "\"DE\"", "\"de-DE\"", "\"\"", "\" de\"").forEach {
                val e = parsed(event(lang = it))
                e.sourceLang shouldBe null
                e.translationConsent shouldBe false
            }
        }

        test("the guard looks at the RAW text: a too long title is stored cut, but never translated") {
            val e = parsed(event(title = "a".repeat(201)))
            e.title.codePointCount(0, e.title.length) shouldBe 200
            e.translationConsent shouldBe false
            parsed(event(title = "a".repeat(200))).translationConsent shouldBe true
        }

        test("a too long summary is stored cut, but never translated") {
            parsed(event(summary = "b".repeat(301))).translationConsent shouldBe false
            parsed(event(summary = "b".repeat(300))).translationConsent shouldBe true
        }

        test(
            "a bidi, zero-width or tag character in the raw title or summary makes the event untranslatable although the cleaned copy looks clean",
        ) {
            val title = parsed(event(title = "Fest‮abc"))
            title.title shouldBe "Festabc"
            title.translationConsent shouldBe false
            parsed(event(summary = "Kurz​x")).translationConsent shouldBe false
            parsed(event(title = "Fest󠁁x")).translationConsent shouldBe false
        }

        test("consent that is a quoted string is never read as consent by a looser path: the effective flag needs a real boolean") {
            val result =
                PartnerFeedParser.parse(
                    bytes = feedJson(events = listOf(event(consent = "\"yes\""))),
                    partnerHost = PARSER_HOST,
                    ownServerId = Uuid.parse("22222222-2222-2222-2222-222222222222"),
                    knownRemoteId = null,
                    now = PARSER_NOW,
                )
            // `isLenient = false`: a string for a boolean is a decoding error, so the feed is refused as a whole -- nothing is translated
            result.shouldBeInstanceOf<PartnerParseResult.Invalid>()
        }
    })
