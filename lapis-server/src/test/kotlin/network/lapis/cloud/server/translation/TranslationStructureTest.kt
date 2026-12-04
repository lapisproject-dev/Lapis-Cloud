package network.lapis.cloud.server.translation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import network.lapis.cloud.server.ai.llm.LlmFailureKind
import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.server.translation.config.TranslateStartupCheck
import org.slf4j.LoggerFactory
import java.io.File

private val mainRoot: File =
    File("src/main/kotlin").let { if (it.exists()) it else File("lapis-server/src/main/kotlin") }.resolve("network/lapis/cloud/server")
private val translationDir: File = mainRoot.resolve("translation")
private val repoRoot: File = File("..").canonicalFile

private fun translationSources(): List<Pair<String, String>> {
    check(translationDir.isDirectory) { "translation source dir not found: ${translationDir.absolutePath}" }
    return translationDir
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .map {
            it.relativeTo(translationDir).path to
                it.readText()
        }.toList()
}

private fun allMainSources(): List<Pair<String, String>> =
    mainRoot
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .map {
            it.relativeTo(mainRoot).path.replace('\\', '/') to
                it.readText()
        }.toList()

/** Source scan guards of the translation layer (the layer is a package, not a module, so the compiler cannot enforce these rules). */
class TranslationStructureTest :
    FunSpec({
        test("the scan sees the sources (guard against a silently empty scan)") {
            (translationSources().size >= 12) shouldBe true
            (allMainSources().size > 500) shouldBe true
        }

        test("no Koog and no Ktor Logging plugin in the translation package") {
            translationSources()
                .flatMap { (_, t) ->
                    t.lines().filter { it.startsWith("import ") }
                }.filter { it.contains("ai.koog") }
                .shouldBeEmpty()
            translationSources()
                .filter { (_, t) -> t.contains("io.ktor.client.plugins.logging") || Regex("""install\(\s*Logging""").containsMatchIn(t) }
                .shouldBeEmpty()
        }

        test("only ContentTranslationStore knows ContentTranslationTable") {
            val offenders =
                allMainSources()
                    .filter { (path, t) -> t.contains("ContentTranslationTable") }
                    .map { it.first }
                    .filterNot { it == "translation/ContentTranslationStore.kt" || it == "db/generated/ContentTranslationTable.kt" }
            offenders shouldBe emptyList()
        }

        test("only EventTranslationConsent writes event.translation_consent*") {
            val write = Regex("""\[(EventTable\.)?translationConsent(By|At)?\]\s*=[^=]""")
            val offenders =
                allMainSources()
                    .filter { (_, t) -> t.contains("EventTable") && t.lines().any { write.containsMatchIn(it) } }
                    .map { it.first }
                    .filterNot { it == "translation/EventTranslationConsent.kt" }
            offenders.shouldBeEmpty()
            translationSources().single { it.first == "EventTranslationConsent.kt" }.second.lines().any {
                write.containsMatchIn(
                    it,
                )
            } shouldBe
                true
        }

        test("only EventStore writes the four translatable event columns, and its hooks are in place") {
            val write = Regex("""\[EventTable\.(title|summary|description|coverImageAlt)\]\s*=[^=]""")
            val offenders =
                allMainSources()
                    .filter { (_, t) -> t.contains("EventTable") && t.lines().any { write.containsMatchIn(it) } }
                    .map { it.first }
                    .filterNot { it == "events/EventStore.kt" }
            offenders.shouldBeEmpty()
            val store = allMainSources().single { it.first == "events/EventStore.kt" }.second
            store shouldContain "ContentTranslationStore.deleteStale("
            val hardDelete = store.substringAfter("fun deleteEventHard(")
            hardDelete shouldContain "ContentTranslationStore.deleteForContent("
            hardDelete.indexOf("ContentTranslationStore.deleteForContent(") shouldBe
                hardDelete.indexOf("ContentTranslationStore.deleteForContent(")
            (hardDelete.indexOf("ContentTranslationStore.deleteForContent(") < hardDelete.indexOf("EventTable.deleteWhere")) shouldBe true
            store.substringAfter("fun setStatus(").substringBefore("fun setCoverImageId") shouldContain
                "ContentTranslationStore.deleteForContent("
        }

        test("no ARTICLE content type and no import from the articles package") {
            TranslatableContentType.entries.map { it.name } shouldBe
                listOf("EVENT", "PARTNER_EVENT", "AUCTION", "PARTNER_AUCTION", "CARPOOL")
            translationSources()
                .filter { (_, t) ->
                    t.lines().any { it.startsWith("import ") && it.contains(".articles.") }
                }.shouldBeEmpty()
        }

        test("the prompt is never assembled by string templates around field values") {
            val prompt = translationSources().single { it.first == "TranslationPrompt.kt" }.second
            prompt shouldContain "buildJsonObject"
            Regex(
                """\$\{?(text|value|field|description|title|summary)""",
            ).containsMatchIn(prompt.substringAfter("fun userContent")) shouldBe
                false
        }

        test("the model is called in exactly one place, under the semaphore and outside every transaction block") {
            val service = translationSources().single { it.first == "TranslationService.kt" }.second
            service.lines().count { it.contains("client.complete(") } shouldBe 1
            service shouldContain "callPermits.withPermit {"
            // the consent/visibility/hash re-check runs inside the permit, directly before the call (outside the transaction block it opens)
            val serviceLines = service.lines()
            val permitAt = serviceLines.indexOfFirst { it.contains("callPermits.withPermit {") }
            val callAt = serviceLines.indexOfFirst { it.contains("client.complete(") }
            val recheckAt =
                serviceLines.indexOfFirst {
                    it.contains(
                        "stillAllowed(key = key, snapshot = snapshot, current = currentSnapshot(",
                    )
                }
            (recheckAt in (permitAt + 1) until callAt) shouldBe true
            // no other file calls the client at all
            translationSources()
                .filter { it.first != "TranslationService.kt" }
                .filter { (_, t) ->
                    t.contains(".complete(")
                }.shouldBeEmpty()
            // the line is not nested in an open transaction: the nearest preceding block opener at lower indentation is not `transaction`
            val lines = service.lines()
            val index = lines.indexOfFirst { it.contains("client.complete(") }
            val indent = lines[index].takeWhile { it == ' ' }.length
            var open = index - 1
            while (open >= 0 && (lines[open].isBlank() || lines[open].takeWhile { it == ' ' }.length >= indent)) open--
            lines[open] shouldNotContain "transaction"
        }

        test(
            "T2/T3: only the embed events feed and the public page helper call translateEvents, outside any transaction block, and the feed owns its own Cache-Control",
        ) {
            val callers =
                allMainSources()
                    .filter { (_, t) -> t.contains(".translateEvents(") }
                    .map { it.first }
                    .sorted()
            callers shouldBe listOf("routes/EmbedEventsFeedRoutes.kt", "routes/PublicEventTranslation.kt")
            allMainSources().single { it.first == "routes/PublicEventTranslation.kt" }.second shouldNotContain "transaction {"
            val feed = allMainSources().single { it.first == "routes/EmbedEventsFeedRoutes.kt" }.second
            // the call sits in a suspend helper that is invoked after the transaction that builds the DTOs
            val helper = feed.substringAfter("private suspend fun applyLanguageChoice(")
            helper.substringBefore("\n}\n") shouldNotContain "transaction {"
            feed.indexOf("val translated = applyLanguageChoice(") shouldBeGreaterThan feed.indexOf("val itemsWithIds =")
            // the cache policy is handed to the caller in exactly one file
            allMainSources()
                .filter { (_, t) -> t.contains("cacheControl = null") }
                .map { it.first } shouldBe listOf("routes/EmbedEventsFeedRoutes.kt")
            // every OTHER caller of applyEmbedCors keeps the default policy
            allMainSources()
                .filter { (path, t) ->
                    path != "routes/EmbedEventsFeedRoutes.kt" && Regex("""applyEmbedCors\([^)]*cacheControl""").containsMatchIn(t)
                }.map { it.first }
                .shouldBeEmpty()
        }

        test(
            "T4: translatePartnerEvents has ONE caller, outside any transaction block, and the partner cleanup is the partner stores' only way in",
        ) {
            allMainSources()
                .filter { (_, t) -> t.contains(".translatePartnerEvents(") }
                .map { it.first } shouldBe listOf("routes/PartnerEventTranslation.kt")
            allMainSources().single { it.first == "routes/PartnerEventTranslation.kt" }.second shouldNotContain "transaction {"
            // the partner stores reach content_translation ONLY through PartnerTranslationCleanup, never through ContentTranslationStore itself
            allMainSources()
                .filter { (path, _) -> path.startsWith("partner/") || path == "rpc/PartnerServerService.kt" }
                .filter { (_, t) -> t.contains("ContentTranslationStore") }
                .map { it.first }
                .shouldBeEmpty()
            // the ICS feed and the navigation never ask for a translation (a calendar client sends no language wish)
            listOf("routes/EventPublicRoutes.kt", "routes/PublicNavAvailability.kt").forEach { path ->
                val text = allMainSources().single { it.first == path }.second
                text shouldNotContain "translatePartnerEvents"
                text shouldNotContain "forPartnerEvents"
            }
        }

        test("T4: the partner-event gates are written once, in decidePartner, in the agreed order") {
            val service = translationSources().single { it.first == "TranslationService.kt" }.second
            val body = service.substringAfter("private fun decidePartner(").substringBefore("private fun recordCooldown(")
            val order =
                listOf(
                    "TranslationState.DISABLED",
                    "TranslationState.NOT_FOUND",
                    "TranslationState.NOT_PUBLIC",
                    "TranslationState.PARTNER_NOT_ALLOWED",
                    "TranslationState.NO_CONSENT",
                    "TranslationState.UNKNOWN_LANGUAGE",
                    "TranslationState.SAME_LANGUAGE",
                    "TranslationState.NOT_TRANSLATABLE",
                ).map { body.indexOf(it) }
            order.forEach { (it >= 0) shouldBe true }
            order shouldBe order.sorted()
        }

        test("T6: translateCarpoolPostings has ONE caller, which is not inside any transaction block") {
            allMainSources()
                .filter { (_, t) -> t.contains(".translateCarpoolPostings(") }
                .map { it.first } shouldBe listOf("rpc/CarpoolService.kt")
            val lines = allMainSources().single { it.first == "rpc/CarpoolService.kt" }.second.lines()
            val callAt = lines.indexOfFirst { it.contains(".translateCarpoolPostings(") }
            var indent = lines[callAt].takeWhile { it == ' ' }.length
            var index = callAt - 1
            while (index >= 0) {
                val line = lines[index]
                val lineIndent = line.takeWhile { it == ' ' }.length
                if (line.isNotBlank() && lineIndent < indent) {
                    line shouldNotContain "transaction"
                    indent = lineIndent
                    if (indent == 0) break
                }
                index--
            }
        }

        test("T6: CarpoolTranslationConsent is the only writer of carpool_posting.translation_consent*") {
            val write = Regex("""\[(CarpoolPostingTable\.)?translationConsent(By|At)?\]\s*=[^=]""")
            val offenders =
                allMainSources()
                    .filter { (_, t) -> t.contains("CarpoolPostingTable") && t.lines().any { write.containsMatchIn(it) } }
                    .map { it.first }
            offenders shouldBe listOf("translation/CarpoolTranslationConsent.kt")
        }

        test("T6: OrganizationTranslationSwitch is the only writer of carpool_translation_enabled; only it and the DTO mapping name it") {
            val write = Regex("""\[(OrganizationSettingsTable\.)?carpoolTranslationEnabled\]\s*=[^=]""")
            allMainSources()
                .filter { (_, t) -> t.lines().any { write.containsMatchIn(it) } }
                .map { it.first } shouldBe listOf("translation/OrganizationTranslationSwitch.kt")
            allMainSources()
                .filter { (_, t) -> t.contains("OrganizationSettingsTable") && t.contains("carpoolTranslationEnabled") }
                .map { it.first }
                .filterNot { it == "db/generated/OrganizationSettingsTable.kt" }
                .sorted() shouldBe listOf("rpc/OrganizationSettingsService.kt", "translation/OrganizationTranslationSwitch.kt")
            val settings = allMainSources().single { it.first == "rpc/OrganizationSettingsService.kt" }.second
            settings
                .substringAfter("override suspend fun updateOrganizationSettings(")
                .substringBefore("\n    }\n") shouldNotContain "carpoolTranslationEnabled"
        }

        test("T6: the carpool files reach content_translation only through CarpoolTranslationCleanup") {
            val carpoolFiles =
                allMainSources().filter { (path, _) ->
                    path.startsWith("carpool/") || path == "rpc/CarpoolService.kt" || path == "dsgvo/CarpoolPersonalData.kt"
                }
            (carpoolFiles.size > 20) shouldBe true
            carpoolFiles.filter { (_, t) -> t.contains("ContentTranslationStore") || t.contains("ContentTranslationTable") }.shouldBeEmpty()
            // every file that deletes trips also drops their translations
            allMainSources()
                .filter { (_, t) -> t.contains("CarpoolPostingTable.deleteWhere") }
                .filterNot { (_, t) -> t.contains("CarpoolTranslationCleanup.onDeleted(") }
                .map { it.first }
                .shouldBeEmpty()
            // an edit of the notes drops the stale rows under the trip lock
            allMainSources().single { it.first == "rpc/CarpoolService.kt" }.second shouldContain "CarpoolTranslationCleanup.onNotesChanged("
        }

        test("T6: no partner carpool content type, and the carpool teaser and the received hint carry no free text") {
            translationSources().filter { (_, t) -> t.contains("PARTNER_CARPOOL") }.shouldBeEmpty()
            network.lapis.cloud.shared.domain.CarpoolTeaser::class.java.declaredFields
                .filter {
                    !it.isSynthetic &&
                        !java.lang.reflect.Modifier
                            .isStatic(it.modifiers)
                }.map { it.name }
                .toSet() shouldBe setOf("teaserId", "departureDate", "fromPostcodeArea", "toPostcodeArea")
            network.lapis.cloud.shared.domain.PartnerCarpoolHintDto::class.java.declaredFields
                .filter {
                    !it.isSynthetic &&
                        !java.lang.reflect.Modifier
                            .isStatic(it.modifiers)
                }.map { it.name }
                .toSet() shouldBe setOf("departureDate", "fromPostcodeArea", "toPostcodeArea", "originHost")
        }

        test("T6: only the notes of a trip are read for a prompt (no place, no meeting point, no name)") {
            val source = translationSources().single { it.first == "CarpoolTranslationSource.kt" }.second
            listOf("fromPlace", "toPlace", "meetingNote", "displayName", "authorDisplayName").forEach {
                source.substringAfter("internal object CarpoolTranslationSource") shouldNotContain it
            }
            val service = translationSources().single { it.first == "TranslationService.kt" }.second
            val load = service.substringAfter("private fun loadCarpoolSnapshots(").substringBefore("private fun stillAllowedCarpool(")
            load shouldContain "CarpoolPostingTable.notes"
            listOf("fromPlace", "toPlace", "meetingNote", "MemberTable").forEach { load shouldNotContain it }
            CarpoolTranslationSource.MAX_NOTES shouldBe network.lapis.cloud.server.rpc.CarpoolValidation.MAX_NOTES_LENGTH
        }

        test("T6: the carpool gates are written once, in decideCarpool, in the agreed order") {
            val service = translationSources().single { it.first == "TranslationService.kt" }.second
            val body = service.substringAfter("private fun decideCarpool(").substringBefore("/** The outcome of a carpool entry")
            val order =
                listOf(
                    "TranslationState.DISABLED",
                    "TranslationState.NOT_FOUND",
                    "TranslationState.OWN_CONTENT",
                    "TranslationState.NOT_OPEN",
                    "TranslationState.SAME_LANGUAGE",
                    "TranslationState.NO_CONSENT",
                    "TranslationState.NOT_TRANSLATABLE",
                ).map { body.indexOf(it) }
            order.forEach { (it >= 0) shouldBe true }
            order shouldBe order.sorted()
            (body.lastIndexOf("TranslationState.SAME_LANGUAGE") > order.last()) shouldBe true
        }

        test("T5b: translateAuctions is called only from the two language methods of AuctionService, outside any transaction block") {
            allMainSources()
                .filter { (_, t) -> t.contains(".translateAuctions(") }
                .map { it.first } shouldBe listOf("rpc/AuctionService.kt")
            val lines = allMainSources().single { it.first == "rpc/AuctionService.kt" }.second.lines()
            lines.count { it.contains(".translateAuctions(") } shouldBe 1
            val callAt = lines.indexOfFirst { it.contains(".translateAuctions(") }
            // the single call sits in the shared helper that only listAuctionsInLanguage / getAuctionInLanguage use
            val helperAt = lines.subList(0, callAt).indexOfLast { it.contains("private suspend fun withTranslations(") }
            (helperAt >= 0) shouldBe true
            lines.count { it.contains("withTranslations(dtos") } shouldBe 2
            var indent = lines[callAt].takeWhile { it == ' ' }.length
            var index = callAt - 1
            while (index >= 0) {
                val line = lines[index]
                val lineIndent = line.takeWhile { it == ' ' }.length
                if (line.isNotBlank() && lineIndent < indent) {
                    line shouldNotContain "transaction"
                    indent = lineIndent
                    if (indent == 0) break
                }
                index--
            }
        }

        test("T5b: AuctionTranslationConsent is the only writer of auction.translation_consent*") {
            val write = Regex("""\[(AuctionTable\.)?translationConsent(By|At)?\]\s*=[^=]""")
            val offenders =
                allMainSources()
                    .filter { (_, t) -> t.contains("AuctionTable") && t.lines().any { write.containsMatchIn(it) } }
                    .map { it.first }
            offenders shouldBe listOf("translation/AuctionTranslationConsent.kt")
        }

        test(
            "T5b: OrganizationTranslationSwitch is the only writer of auction_translation_enabled; only it, restore and the DTO mapping name it",
        ) {
            val write = Regex("""\[(OrganizationSettingsTable\.)?auctionTranslationEnabled\]\s*=[^=]""")
            allMainSources()
                .filter { (_, t) -> t.lines().any { write.containsMatchIn(it) } }
                .map { it.first } shouldBe listOf("translation/OrganizationTranslationSwitch.kt")
            allMainSources()
                .filter { (_, t) -> t.contains("OrganizationSettingsTable") && t.contains("auctionTranslationEnabled") }
                .map { it.first }
                .filterNot { it == "db/generated/OrganizationSettingsTable.kt" }
                .sorted() shouldBe listOf("rpc/OrganizationSettingsService.kt", "translation/OrganizationTranslationSwitch.kt")
            val settings = allMainSources().single { it.first == "rpc/OrganizationSettingsService.kt" }.second
            settings
                .substringAfter("override suspend fun updateOrganizationSettings(")
                .substringBefore("\n    }\n") shouldNotContain "auctionTranslationEnabled"
        }

        test(
            "T5b: the auction files reach content_translation only through AuctionTranslationCleanup; every status change away from OPEN is paired with a cleanup",
        ) {
            val files = allMainSources().filter { (path, _) -> path == "rpc/AuctionService.kt" || path == "dsgvo/AuctionPersonalData.kt" }
            files.filter { (_, t) -> t.contains("ContentTranslationStore") || t.contains("ContentTranslationTable") }.shouldBeEmpty()
            val service = allMainSources().single { it.first == "rpc/AuctionService.kt" }.second
            val leaving = Regex("""\[(AuctionTable\.)?status\]\s*=\s*AuctionStatus\.(SETTLED|CLOSED_NO_SALE|AWAITING_PAYMENT)""")
            val assignments = service.lines().count { leaving.containsMatchIn(it) }
            val hooks = service.lines().count { it.trim().startsWith("translationLeftOpen(") }
            (assignments > 0) shouldBe true
            hooks shouldBe assignments
            allMainSources().single { it.first == "dsgvo/AuctionPersonalData.kt" }.second shouldContain
                "AuctionTranslationConsent.endForErasure("
            allMainSources().single { it.first == "auction/AuctionPaymentDetailsRetention.kt" }.second shouldContain
                "AuctionTranslationCleanup.deleteExpired("
        }

        test(
            "T5b: only title and description are read for a prompt, the commerce policy is set, and partner auctions have their own path",
        ) {
            val service = translationSources().single { it.first == "TranslationService.kt" }.second
            service shouldContain
                "TranslatableContentType.AUCTION, TranslatableContentType.PARTNER_AUCTION -> StructurePolicy.COMMERCE"
            val load = service.substringAfter("private fun loadAuctionSnapshots(").substringBefore("private fun stillAllowedAuction(")
            load shouldContain "AuctionTable.title"
            load shouldContain "AuctionTable.description"
            listOf("startingBid", "buyNow", "finalPrice", "MemberTable", "displayName", "paymentDetails", "iban").forEach {
                load shouldNotContain it
            }
            val body = service.substringAfter("private fun decideAuction(").substringBefore("/** The outcome of an auction entry")
            val order =
                listOf(
                    "TranslationState.DISABLED",
                    "TranslationState.NOT_FOUND",
                    "TranslationState.OWN_CONTENT",
                    "TranslationState.NOT_OPEN",
                    "TranslationState.SAME_LANGUAGE",
                    "TranslationState.NO_CONSENT",
                    "TranslationState.NOT_TRANSLATABLE",
                ).map { body.indexOf(it) }
            order.forEach { (it >= 0) shouldBe true }
            order shouldBe order.sorted()
            allMainSources()
                .filter { (path, _) -> path != "translation/TranslationModel.kt" && path != "translation/ContentTranslationStore.kt" }
                .filter { (_, t) -> t.contains("TranslatableContentType.PARTNER_AUCTION") }
                .map { it.first }
                .sorted() shouldBe listOf("translation/PartnerAuctionTranslationCleanup.kt", "translation/TranslationService.kt")
        }

        test("T2: the article feed and the archive do not know the translation layer") {
            val articles = allMainSources().single { it.first == "routes/EmbedArticlesFeedRoutes.kt" }.second
            articles shouldNotContain "translation."
            allMainSources()
                .single { it.first == "routes/EmbedEventsFeedRoutes.kt" }
                .second
                .substringAfter(
                    "get(\"/api/embed/v1/events/past\")",
                ).substringBefore("options(\"/api/embed/v1/events/past\")") shouldNotContain "translation"
        }

        test("T2: no log line of the feed names a language value or header") {
            val feed = allMainSources().single { it.first == "routes/EmbedEventsFeedRoutes.kt" }.second
            feed.lines().filter { it.contains("logger.") }.forEach {
                it shouldNotContain "lang"
                it shouldNotContain "Lang"
                it shouldNotContain "Accept"
            }
            translationSources().single { it.first == "LanguageNegotiation.kt" }.second shouldNotContain "logger"
        }

        test("neither compose file forwards LAPIS_TRANSLATE_") {
            listOf("deploy/example/docker-compose.yml", "deploy/local/docker-compose.yml").forEach { relative ->
                val file = File(repoRoot, relative)
                check(file.exists()) { "expected compose file at ${file.absolutePath}" }
                file.readText() shouldNotContain "LAPIS_TRANSLATE_"
            }
        }

        test("the API key is a secret name (so _FILE works)") {
            SecretEnv.SECRET_NAMES shouldContain TranslateConfig.ENV_API_KEY
        }

        test("the INFO floor for io.ktor.client in logback.xml is unchanged") {
            val logback =
                File("src/main/resources/logback.xml")
                    .let {
                        if (it.exists()) it else File("lapis-server/src/main/resources/logback.xml")
                    }.readText()
            logback shouldContain """<logger name="io.ktor.client" level="INFO" />"""
        }

        test("the API key header is still set in exactly the two provider clients") {
            val writers =
                allMainSources()
                    .filter { (_, t) -> t.contains("\"x-api-key\"") || t.contains("\"Authorization\"") }
                    .map { it.first }
                    .filter { it.startsWith("ai/") || it.startsWith("translation/") }
                    .toSet()
            writers shouldBe setOf("ai/llm/AnthropicMessagesLlmClient.kt", "ai/llm/OpenAiCompatibleLlmClient.kt")
        }
    })

class TranslationSecretsNotLoggedTest :
    FunSpec({
        val secret = "sk-translate-super-secret-key"

        fun <T> capture(block: () -> T): Pair<T, List<String>> {
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val previous = root.level
            root.level = Level.ALL
            root.addAppender(appender)
            try {
                val result = block()
                return result to appender.list.map { it.formattedMessage + (it.throwableProxy?.message ?: "") }
            } finally {
                root.detachAppender(appender)
                root.level = previous
            }
        }

        test("the startup log names provider, model and host, never the key and never the path") {
            val env =
                mapOf(
                    TranslateConfig.ENV_ENABLED to "true",
                    TranslateConfig.ENV_PROVIDER to "openai_compatible",
                    TranslateConfig.ENV_MODEL to "model-x",
                    TranslateConfig.ENV_API_KEY to secret,
                    TranslateConfig.ENV_BASE_URL to "https://gateway.example.eu/private/path/v1",
                )
            val (_, messages) = capture { TranslateStartupCheck.log(TranslateConfig.load { env[it] }) }
            val translation = messages.filter { it.startsWith("Uebersetzung") }
            (translation.isNotEmpty()) shouldBe true
            translation.forEach {
                it shouldNotContain secret
                it shouldNotContain "/private/path"
            }
            translation.joinToString(" ") shouldContain "gateway.example.eu"
            translation.joinToString(" ") shouldContain "/v1"
        }

        test("no log statement or exception in the translation package mentions the key, the prompt, the answer or the URL") {
            val emitting = Regex("""(logger\.\w+|println|throw\s+\w+)""")
            val forbidden =
                Regex("""apiKey|api_key|API_KEY|baseUrl|systemPrompt|userContent|\braw\b|translatedText""", RegexOption.IGNORE_CASE)
            val offenders =
                translationSources().flatMap { (path, text) ->
                    text
                        .lines()
                        .withIndex()
                        .filter { (_, line) ->
                            emitting.containsMatchIn(line) &&
                                forbidden.containsMatchIn(line) &&
                                !line.trimStart().startsWith("*")
                        }.map { "$path:${it.index + 1}: ${it.value.trim()}" }
                }
            offenders.shouldBeEmpty()
        }

        test("a failing call whose exception carries the key, a timeout and a bad answer never put the key or the text into a log") {
            val fixtures = TranslationFixtures()
            network.lapis.cloud.server.db.DatabaseConfig
                .connect()
            try {
                val id = fixtures.event(description = "Geheimer Beschreibungstext 123")
                val llm = ScriptedLlm { error("provider says key=$secret") }
                val service =
                    TranslationService(config = TranslateConfig.operationalForTest(apiKey = secret, waitTimeoutMs = 20_000), llm = llm)
                val (_, messages) =
                    capture {
                        kotlinx.coroutines.runBlocking {
                            service.translateEvent(eventId = id, preferences = listOf("en"))
                            // a validation failure: the model answers with prose
                            val id2 = fixtures.event(description = "Zweiter geheimer Text 456")
                            val llm2 =
                                ScriptedLlm {
                                    network.lapis.cloud.server.ai.llm.LlmResult
                                        .Success(text = "Hallo $secret", tokensIn = 1, tokensOut = 1)
                                }
                            TranslationService(
                                config = TranslateConfig.operationalForTest(apiKey = secret, waitTimeoutMs = 20_000),
                                llm = llm2,
                            ).use {
                                it.translateEvent(eventId = id2, preferences = listOf("en"))
                            }
                            // an upstream failure kind
                            val id3 = fixtures.event()
                            TranslationService(
                                config = TranslateConfig.operationalForTest(apiKey = secret, waitTimeoutMs = 20_000),
                                llm =
                                    ScriptedLlm {
                                        failure(LlmFailureKind.TIMEOUT)
                                    },
                            ).use { it.translateEvent(eventId = id3, preferences = listOf("en")) }
                        }
                    }
                service.close()
                messages.forEach {
                    it shouldNotContain secret
                    it shouldNotContain "Geheimer Beschreibungstext"
                    it shouldNotContain "geheimer Text"
                }
            } finally {
                fixtures.cleanup()
            }
        }

        test("T3: OrganizationTranslationSwitch is the only writer of translation_enabled, and only it and the DTO mapping read it") {
            val write = Regex("""\[(OrganizationSettingsTable\.)?translationEnabled\]\s*=[^=]""")
            allMainSources()
                .filter { (_, t) -> t.lines().any { write.containsMatchIn(it) } }
                .map { it.first } shouldBe listOf("translation/OrganizationTranslationSwitch.kt")
            val readers =
                allMainSources()
                    .filter { (_, t) -> t.contains("OrganizationSettingsTable") && t.contains("translationEnabled") }
                    .map { it.first }
                    .filterNot { it == "db/generated/OrganizationSettingsTable.kt" }
                    .sorted()
            readers shouldBe listOf("rpc/OrganizationSettingsService.kt", "translation/OrganizationTranslationSwitch.kt")
            // the generic settings update never names the column
            val settings = allMainSources().single { it.first == "rpc/OrganizationSettingsService.kt" }.second
            val generic =
                settings
                    .substringAfter(
                        "override suspend fun updateOrganizationSettings(",
                    ).substringBefore("\n    }\n")
            generic shouldNotContain "translationEnabled"
        }

        test("T3: the public pages never read Accept-Language and never log a language value") {
            val files = listOf("routes/EventPublicRoutes.kt", "routes/PublicEventsOverviewRoutes.kt", "routes/PublicEventTranslation.kt")
            files.forEach { path ->
                val text = allMainSources().single { it.first == path }.second
                text shouldNotContain "AcceptLanguage"
                text.lines().filter { it.contains("logger.") }.forEach {
                    it shouldNotContain "lang"
                    it shouldNotContain "Lang"
                }
            }
            translationSources().single { it.first == "LanguageNegotiation.kt" }.second shouldNotContain "logger"
        }

        test("T3: unsafe HTML only in the JSON-LD block of the event page; no innerHTML in the widgets") {
            val html = allMainSources().single { it.first == "routes/EventPublicHtml.kt" }.second
            html.lines().filter { it.contains("unsafe { +") }.size shouldBe 1
            val widgets =
                File("src/main/resources/embed/lapis-widgets.js")
                    .let { if (it.exists()) it else File("lapis-server/src/main/resources/embed/lapis-widgets.js") }
                    .readText()
            widgets shouldNotContain "innerHTML"
        }
    })
