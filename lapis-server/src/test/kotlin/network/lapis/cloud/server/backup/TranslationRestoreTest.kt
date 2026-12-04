package network.lapis.cloud.server.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** V1.9.342 -- `event.translation_consent` and `organization_settings.content_language` of a restored row. */
class TranslationRestoreTest :
    FunSpec({
        fun row(vararg extra: Pair<String, JsonElement>) = JsonObject(mapOf("name" to JsonPrimitive("x")) + extra)

        test("an event row without the consent column gets false, a NULL too") {
            withDefaultTranslationConsent(row())["translation_consent"] shouldBe JsonPrimitive(false)
            withDefaultTranslationConsent(row("translation_consent" to JsonNull))["translation_consent"] shouldBe JsonPrimitive(false)
        }

        test("a given consent is KEPT, true and false") {
            val yes = row("translation_consent" to JsonPrimitive(true))
            withDefaultTranslationConsent(yes) shouldBe yes
            val no = row("translation_consent" to JsonPrimitive(false))
            withDefaultTranslationConsent(no) shouldBe no
        }

        test("a consent that is not a boolean is refused with a message that names the column") {
            listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonPrimitive("yes"), JsonObject(emptyMap())).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withDefaultTranslationConsent(row("translation_consent" to bad)) }
                    .message!! shouldContain "translation_consent"
            }
        }

        test("content_language: a supported code passes, an absent one gets de, a foreign one is refused") {
            val ok = row("content_language" to JsonPrimitive("fr"))
            withValidContentLanguage(ok) shouldBe ok
            withValidContentLanguage(row())["content_language"] shouldBe JsonPrimitive("de")
            withValidContentLanguage(row("content_language" to JsonNull))["content_language"] shouldBe JsonPrimitive("de")
            listOf(JsonPrimitive("xx"), JsonPrimitive("FR"), JsonPrimitive(""), JsonPrimitive(5)).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withValidContentLanguage(row("content_language" to bad)) }
                    .message!! shouldContain "content_language"
            }
        }

        test("V1.9.344 translation_enabled: always written off, an absent value too, a non-boolean is refused") {
            withTranslationSwitchOff(row("translation_enabled" to JsonPrimitive(true)))["translation_enabled"] shouldBe JsonPrimitive(false)
            withTranslationSwitchOff(row("translation_enabled" to JsonPrimitive(false)))["translation_enabled"] shouldBe
                JsonPrimitive(false)
            withTranslationSwitchOff(row())["translation_enabled"] shouldBe JsonPrimitive(false)
            withTranslationSwitchOff(row("translation_enabled" to JsonNull))["translation_enabled"] shouldBe JsonPrimitive(false)
            listOf(JsonPrimitive("yes"), JsonPrimitive("true"), JsonPrimitive(1)).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withTranslationSwitchOff(row("translation_enabled" to bad)) }
                    .message!! shouldContain "translation_enabled"
            }
        }

        test("V1.9.346 auction_translation_enabled: always written off, an absent value too, a non-boolean is refused") {
            val off = JsonPrimitive(false)
            val key = "auction_translation_enabled"
            withAuctionTranslationSwitchOff(row(key to JsonPrimitive(true)))[key] shouldBe off
            withAuctionTranslationSwitchOff(row())[key] shouldBe off
            withAuctionTranslationSwitchOff(row(key to JsonNull))[key] shouldBe off
            listOf(JsonPrimitive("yes"), JsonPrimitive("true"), JsonPrimitive(1)).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withAuctionTranslationSwitchOff(row(key to bad)) }
                    .message!! shouldContain key
            }
        }

        test("V1.9.346 auction.translation_consent: absent or NULL gives false, a boolean is kept, a non-boolean is refused") {
            val off = JsonPrimitive(false)
            val key = "translation_consent"
            withDefaultAuctionTranslationConsent(row())[key] shouldBe off
            withDefaultAuctionTranslationConsent(row(key to JsonNull))[key] shouldBe off
            val yes = row(key to JsonPrimitive(true))
            withDefaultAuctionTranslationConsent(yes) shouldBe yes
            listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonObject(emptyMap())).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withDefaultAuctionTranslationConsent(row(key to bad)) }
                    .message!! shouldContain key
            }
        }

        test(
            "V1.9.351 auction.translation_consent_text_version: absent gives 1, no consent forces 1, anything but a whole number >= 1 is refused",
        ) {
            val key = "translation_consent_text_version"
            val yes = "translation_consent" to JsonPrimitive(true)
            withAuctionTranslationConsentTextVersion(row(yes))[key] shouldBe JsonPrimitive(1)
            withAuctionTranslationConsentTextVersion(row(yes, key to JsonNull))[key] shouldBe JsonPrimitive(1)
            withAuctionTranslationConsentTextVersion(row(yes, key to JsonPrimitive(2)))[key] shouldBe JsonPrimitive(2)
            withAuctionTranslationConsentTextVersion(
                row("translation_consent" to JsonPrimitive(false), key to JsonPrimitive(2)),
            )[key] shouldBe
                JsonPrimitive(1)
            listOf(JsonPrimitive("2"), JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(1.5), JsonPrimitive(true), JsonObject(emptyMap()))
                .forEach { bad ->
                    shouldThrow<RestoreIncompleteException> { withAuctionTranslationConsentTextVersion(row(yes, key to bad)) }
                        .message!! shouldContain key
                }
        }

        test("V1.9.347 carpool_translation_enabled: always written off, an absent value too, a non-boolean is refused") {
            val off = JsonPrimitive(false)
            val key = "carpool_translation_enabled"
            withCarpoolTranslationSwitchOff(row(key to JsonPrimitive(true)))[key] shouldBe off
            withCarpoolTranslationSwitchOff(row())[key] shouldBe off
            withCarpoolTranslationSwitchOff(row(key to JsonNull))[key] shouldBe off
            listOf(JsonPrimitive("yes"), JsonPrimitive("true"), JsonPrimitive(1)).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withCarpoolTranslationSwitchOff(row(key to bad)) }
                    .message!! shouldContain key
            }
        }

        test(
            "V1.9.347 carpool_posting.translation_consent: absent or NULL gives false without decider and time, a boolean is kept, a non-boolean is refused",
        ) {
            val key = "translation_consent"
            listOf(row(), row(key to JsonNull)).forEach {
                val result = withDefaultCarpoolTranslationConsent(it)
                result[key] shouldBe JsonPrimitive(false)
                result["translation_consent_by"] shouldBe JsonNull
                result["translation_consent_at"] shouldBe JsonNull
            }
            val yes =
                row(
                    key to JsonPrimitive(true),
                    "translation_consent_by" to JsonPrimitive("m"),
                    "translation_consent_at" to JsonPrimitive("t"),
                )
            withDefaultCarpoolTranslationConsent(yes) shouldBe yes
            val no = row(key to JsonPrimitive(false))
            withDefaultCarpoolTranslationConsent(no) shouldBe no
            listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonObject(emptyMap())).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withDefaultCarpoolTranslationConsent(row(key to bad)) }
                    .message!! shouldContain key
            }
        }

        test(
            "V1.9.345 partner_server.translation_allowed: an absent value (a bundle from before V179) restores as false, a present boolean is kept",
        ) {
            withPartnerTranslationAllowedRestored(row())["translation_allowed"] shouldBe JsonPrimitive(false)
            withPartnerTranslationAllowedRestored(row("translation_allowed" to JsonNull))["translation_allowed"] shouldBe
                JsonPrimitive(false)
            val yes = row("translation_allowed" to JsonPrimitive(true))
            withPartnerTranslationAllowedRestored(yes) shouldBe yes
            val no = row("translation_allowed" to JsonPrimitive(false))
            withPartnerTranslationAllowedRestored(no) shouldBe no
        }

        test("V1.9.345 partner_server.translation_allowed: a value that is not a JSON boolean makes the bundle invalid") {
            listOf(JsonPrimitive("yes"), JsonPrimitive("true"), JsonPrimitive(1), JsonObject(emptyMap())).forEach { bad ->
                shouldThrow<RestoreIncompleteException> { withPartnerTranslationAllowedRestored(row("translation_allowed" to bad)) }
                    .message!! shouldContain "translation_allowed"
            }
        }
    })
