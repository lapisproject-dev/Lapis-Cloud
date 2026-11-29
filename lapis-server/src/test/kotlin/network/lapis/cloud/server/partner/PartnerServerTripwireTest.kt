package network.lapis.cloud.server.partner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import network.lapis.cloud.server.db.SourceScan
import network.lapis.cloud.shared.rpc.IPartnerServerService

/**
 * V1.9.244 -- structural guarantees of the partner feature that a later edit must not lose without a failing build:
 *  - every RPC method starts with the ADMIN gate (the list steers outgoing requests),
 *  - [PartnerFeedFetcher] is the only place that opens a connection and it is only ever constructed with its production defaults,
 *  - the stored partner list of a partner is read back ONLY by the two stores and the parser (V1.9.245: the recursion is the one consumer),
 *  - only [PartnerServerStore] and [PartnerDiscoveryStore] write the partner tables,
 *  - the recursion runner is referenced only by the poller, and the feed builder / embed feed never touch the cache.
 */
class PartnerServerTripwireTest :
    FunSpec({
        val methods =
            setOf(
                "list",
                "probeAndSave",
                "setActive",
                "remove",
                "listBlocklist",
                "addBlock",
                "removeBlock",
                "setPartnerListHidden",
                "getPartnerRecursionSettings",
                "setPartnerRecursionSettings",
                "listDiscoveredPartnerServers",
                "getCarpoolFederationSettings",
                "setCarpoolFederationSettings",
                "setPartnerCarpoolSharing",
                "acceptPartnerSigningKey",
                "releaseDiscoveredSigningKeyHold",
                // V1.9.322 (auction hints, step c2)
                "getAuctionFederationSettings",
                "setAuctionFederationSettings",
                "setPartnerAuctionSharing",
                // V1.9.345 (translation T4)
                "setPartnerTranslationAllowed",
            )
        val partnerFiles = SourceScan.mainFiles().filter { "/server/partner/" in it.path }

        test("the RPC surface is exactly the known methods") {
            IPartnerServerService::class.java.declaredMethods
                .filter { !it.isSynthetic && '$' !in it.name }
                .map { it.name }
                .toSet() shouldBe methods
        }

        test("every RPC method of the service starts with resolveCurrentMember(call) and the ADMIN gate") {
            val code = SourceScan.blank(SourceScan.mainFiles().single { it.name == "PartnerServerService.kt" }.readText())
            val headers = Regex("""override suspend fun (\w+)\([^)]*\)\s*(?::\s*[\w<>?, ]+)?\s*\{""").findAll(code).toList()
            headers.map { it.groupValues[1] }.toSet() shouldBe methods
            val offenders =
                headers.filterNot { m ->
                    val lines =
                        code
                            .substring(m.range.last + 1)
                            .trimStart()
                            .lineSequence()
                            .map { it.trim() }
                            .toList()
                    (lines[0] == "resolveCurrentMember(call).requireRole(AccountRole.ADMIN)") ||
                        (lines[0] == "val current = resolveCurrentMember(call)" && lines[1] == "current.requireRole(AccountRole.ADMIN)")
                }
            offenders.map { it.groupValues[1] }.shouldBeEmpty()
        }

        test("V1.9.345: only PartnerServerStore.setTranslationAllowed writes partner_server.translation_allowed") {
            val write = Regex("""\[(PartnerServerTable\.)?translationAllowed\]\s*=[^=]""")
            val writers =
                SourceScan.mainFiles().filter { file ->
                    val code = SourceScan.blank(file.readText())
                    code.lines().any { write.containsMatchIn(it) } && "PartnerServerTable" in code
                }
            writers.map { it.name } shouldBe listOf("PartnerServerStore.kt")
            val store = SourceScan.blank(partnerFiles.single { it.name == "PartnerServerStore.kt" }.readText())
            store.lines().count { write.containsMatchIn(it) } shouldBe 1
            store.substringAfter("fun setTranslationAllowed(").substringBefore("\n    }\n") shouldContain
                "PartnerTranslationCleanup.deleteForPartner("
        }

        test("V1.9.345: every file that writes or deletes partner_event rows also calls PartnerTranslationCleanup") {
            val rowWrite = Regex("""\bPartnerEventTable\s*\.\s*(batchInsert|deleteWhere|deleteAll)\b""")
            val writers = SourceScan.mainFiles().filter { rowWrite.containsMatchIn(SourceScan.blank(it.readText())) }
            writers.map { it.name }.toSet() shouldBe setOf("PartnerServerStore.kt", "PartnerDiscoveryStore.kt")
            writers.forEach { file ->
                val code = SourceScan.blank(file.readText())
                withClue(file.name) {
                    // every function that deletes or replaces events names the cleanup; a plain count guard keeps a new delete from slipping in
                    val functions = code.split(Regex("""\n    (?:private |internal )?fun """)).drop(1)
                    functions.filter { rowWrite.containsMatchIn(it) }.forEach { fn ->
                        withClue(fn.lineSequence().first()) { fn shouldContain "PartnerTranslationCleanup." }
                    }
                }
            }
        }

        test("PartnerFeedFetcher is constructed with its production defaults only, everywhere in src/main") {
            val offenders =
                SourceScan.mainFiles().flatMap { file ->
                    val code = SourceScan.blank(file.readText())
                    Regex("""(?<!class )PartnerFeedFetcher\(\s*[^)\s]""").findAll(code).map { "${file.name}: ${it.value}" }.toList()
                }
            offenders.shouldBeEmpty()
        }

        test(
            "no file of the partner package except the fetcher builds an HTTP client, and nothing there opens a transaction around a fetch",
        ) {
            val clientBuilders = Regex("""\bHttpClient\s*\(|federationHttpClient\s*\(|\bHttpClient\s*\{""")
            partnerFiles
                .filter { it.name != "PartnerFeedFetcher.kt" }
                .filter { clientBuilders.containsMatchIn(SourceScan.blank(it.readText())) }
                .map { it.name }
                .shouldBeEmpty()
            val fetcher = SourceScan.blank(partnerFiles.single { it.name == "PartnerFeedFetcher.kt" }.readText())
            Regex("""\btransaction\s*\{""").containsMatchIn(fetcher) shouldBe false
            Regex("""PartnerServerStore""").containsMatchIn(fetcher) shouldBe false
        }

        test("the stored partner list of a partner is read back only by the two stores and the parser") {
            partnerFiles
                .filter { it.name !in setOf("PartnerServerStore.kt", "PartnerDiscoveryStore.kt", "PartnerFeedParser.kt") }
                .filter { SourceScan.blank(it.readText()).contains("remotePartnersJson") }
                .map { it.name }
                .shouldBeEmpty()
        }

        test("only the store writes the partner tables and the two partner columns of the settings") {
            val writers =
                SourceScan.mainFiles().filter { file ->
                    val code = SourceScan.blank(file.readText())
                    Regex(
                        """\b(PartnerServerTable|PartnerEventTable|PartnerBlocklistTable|PartnerDiscoveredServerTable)\s*\.\s*(insert|update|upsert|batchInsert|deleteWhere|deleteAll)\b""",
                    ).containsMatchIn(code) ||
                        Regex("""\bpartnerListHidden\b|\bpartnerServerId\b|\bpartnerRecursion\w*""").containsMatchIn(code) &&
                        "OrganizationSettingsTable" in code
                }
            writers
                .map { it.name }
                .filter { it !in setOf("PartnerServerStore.kt", "PartnerDiscoveryStore.kt", "OrganizationSettingsTable.kt") }
                .shouldBeEmpty()
        }

        test(
            "V1.9.258: the guest sign-in page reads the partner list only through PartnerLoginChoices, whose visibility rule is PartnerEventDisplay.isVisible",
        ) {
            val oidc = SourceScan.blank(SourceScan.mainFiles().single { it.name == "OidcRoutes.kt" }.readText())
            Regex("""PartnerServerTable|PartnerDiscoveredServerTable|PartnerServerStore|PartnerDiscoveryStore|PartnerEventDisplay""")
                .containsMatchIn(oidc) shouldBe false
            oidc.contains("PartnerLoginChoices") shouldBe true
            val choices = SourceScan.blank(partnerFiles.single { it.name == "PartnerLoginChoices.kt" }.readText())
            choices.contains("PartnerEventDisplay.isVisible(") shouldBe true
            choices.contains("remotePartnersJson") shouldBe false
        }

        test("PartnerRecursionRunner is referenced from src/main only by the poller, never from a request path") {
            SourceScan
                .mainFiles()
                .filter { SourceScan.blank(it.readText()).contains("PartnerRecursionRunner") }
                .map { it.name }
                .toSet() shouldBe setOf("PartnerFeedPoller.kt", "PartnerRecursionRunner.kt")
        }

        test("the feed builder never touches the partner cache; the embed feed reads it only through PartnerEventDisplay (V1.9.248)") {
            val builder = SourceScan.blank(SourceScan.mainFiles().single { it.name == "PartnerFeedBuilder.kt" }.readText())
            withClue("PartnerFeedBuilder.kt") {
                Regex("""PartnerEventTable|PartnerDiscoveredServerTable|PartnerEventDisplay|PartnerDiscoveryStore""")
                    .containsMatchIn(builder) shouldBe false
            }
            // The embed feed gets foreign events ONLY on an explicit ?quelle=alle and ONLY through the read-time filter of PartnerEventDisplay.
            listOf("EmbedEventsFeedRoutes.kt", "EmbedPartnerEventsFeed.kt").forEach { name ->
                val code = SourceScan.blank(SourceScan.mainFiles().single { it.name == name }.readText())
                withClue(name) {
                    Regex("""PartnerEventTable|PartnerDiscoveredServerTable|PartnerServerTable|PartnerServerStore|PartnerDiscoveryStore""")
                        .containsMatchIn(code) shouldBe false
                }
            }
        }

        test("only PublicPartnerEventHtml carries the external-link rel, and the two pages that list partner events never set target=") {
            val routes = SourceScan.mainFiles().filter { "/server/routes/" in it.path }
            routes
                .filter {
                    SourceScan.blank(it.readText()).contains("noopener noreferrer external") ||
                        it.readText().contains("noopener noreferrer external")
                }.map { it.name } shouldBe listOf("PublicPartnerEventHtml.kt")
            routes
                .filter {
                    it.name in setOf("PublicOverviewHtml.kt", "PublicPartnerEventHtml.kt") &&
                        Regex("""\["target"\]|\btarget\s*=\s*"_""").containsMatchIn(it.readText())
                }.map { it.name }
                .shouldBeEmpty()
        }

        test("the feed never carries what the public pages do not show") {
            val builder = SourceScan.blank(partnerFiles.single { it.name == "PartnerFeedBuilder.kt" }.readText())
            listOf(
                "EventTable.description",
                "EventTable.capacity",
                "EventTable.fee",
                "EventTable.createdBy",
                "EventRegistrationTable",
            ).forEach {
                (it in builder) shouldBe false
            }
        }

        test(
            "V1.9.312: the pinned signing key is written only by PartnerServerStore and read only by the store, the parser and the carpool feed",
        ) {
            val reader = Regex("""\bsigningPublicKeyPem\b|\bsigningKeyId\b""")
            val allowed =
                setOf(
                    "PartnerServerStore.kt",
                    "PartnerServerTable.kt",
                    "PartnerFeedParser.kt",
                    "PartnerFeedDtos.kt",
                    // V1.9.314: the recursion pins the key of a discovered server (own table, same rule).
                    "PartnerDiscoveryStore.kt",
                    "PartnerDiscoveredServerTable.kt",
                )
            // V1.9.317: CarpoolFeedRecipients.kt holds the ONE predicate "may fetch our feed" (key pinned + active + sharing + not blocked).
            // V1.9.322: the auction counterparts (the one predicate and its gate) read the same pinned key.
            val feed =
                setOf(
                    "CarpoolTeaserFeedGate.kt",
                    "CarpoolReceivedStore.kt",
                    "CarpoolFeedRecipients.kt",
                    "AuctionTeaserFeedGate.kt",
                    "AuctionFeedRecipients.kt",
                    // V1.9.322 c3: the auction store verifies the stored hints against the pinned key of the source (the same rule as the carpool store).
                    "AuctionReceivedStore.kt",
                )
            SourceScan
                .mainFiles()
                .filter { reader.containsMatchIn(SourceScan.blank(it.readText())) }
                .map { it.name }
                .filter { it !in allowed && it !in feed && it != "PartnerServerService.kt" }
                .shouldBeEmpty()
            val writer = Regex("""\b(signingPublicKeyPem|signingKeyId|signingKeyPinnedAt)\s*\]\s*=[^=]""")
            SourceScan
                .mainFiles()
                .filter { writer.containsMatchIn(SourceScan.blank(it.readText())) }
                .map { it.name }
                .filter { it !in setOf("PartnerServerStore.kt", "PartnerDiscoveryStore.kt") }
                .shouldBeEmpty()
        }
    })
