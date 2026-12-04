package network.lapis.cloud.server.translation

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import network.lapis.cloud.server.ai.llm.LlmResult
import network.lapis.cloud.server.auction.federation.AuctionFederationStore
import network.lapis.cloud.server.auction.federation.pull.AuctionOriginServer
import network.lapis.cloud.server.auction.federation.pull.applyAuctionFeed
import network.lapis.cloud.server.auction.federation.pull.auctionFeedBytes
import network.lapis.cloud.server.auction.federation.pull.hexId
import network.lapis.cloud.server.auction.federation.pull.newAuctionPartner
import network.lapis.cloud.server.carpool.feed.FeedPartner
import network.lapis.cloud.server.carpool.feed.provisionOwnSigningKey
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuctionReceivedHintTable
import network.lapis.cloud.server.db.generated.AuctionReceivedTombstoneTable
import network.lapis.cloud.server.db.generated.AuctionTeaserTombstoneTable
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PartnerBlocklistTable
import network.lapis.cloud.server.db.generated.PartnerServerTable
import network.lapis.cloud.server.partner.PartnerServerStore
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.translation.config.TranslateConfig
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant

/**
 * V1.9.351 (T5c) -- the translation of partner auction hint titles in [TranslationService], on H2 AND PostgreSQL: the gates one by one, single
 * flight, the cost bounds, hostile titles and answers, the races with a withdrawal and with the operator's switch. Never a real provider.
 */
abstract class PartnerAuctionTranslationCoreScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val services = mutableListOf<TranslationService>()
        val o = AuctionOriginServer(host = "a.beispiel.de")
        val relay = AuctionOriginServer(host = "r.beispiel.de")

        beforeSpec {
            db.activate()
            if (!db.isPostgres) DevSeedData.seedIfEmpty(force = true)
            provisionOwnSigningKey()
        }
        installLaneGuards(db = db, checkDeadlocks = false)

        fun switches(
            federation: Boolean = true,
            main: Boolean = true,
            auction: Boolean = true,
        ) {
            transaction {
                AuctionFederationStore.setSettings(enabled = federation, hopLimit = if (federation) 2 else 1)
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[auctionEnabled] = federation
                }
                OrganizationTranslationSwitch.set(main)
                OrganizationTranslationSwitch.setAuction(auction)
            }
        }

        fun clean() {
            transaction {
                ContentTranslationTable.deleteWhere {
                    ContentTranslationTable.contentType eq TranslatableContentType.PARTNER_AUCTION.name
                }
                AuctionReceivedHintTable.deleteAll()
                AuctionReceivedTombstoneTable.deleteAll()
                AuctionTeaserTombstoneTable.deleteAll()
                PartnerServerTable.deleteAll()
                PartnerBlocklistTable.deleteAll()
            }
        }
        beforeTest {
            clean()
            switches()
        }
        afterTest {
            services.forEach { it.close() }
            services.clear()
        }
        afterSpec {
            try {
                clean()
                switches(federation = false, main = false, auction = false)
            } finally {
                db.deactivate()
            }
        }

        fun newService(
            llm: ScriptedLlm?,
            config: TranslateConfig = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000),
            partnerBudget: TranslationPartnerBudget = TranslationPartnerBudget(dailyChars = config.dailyCharBudget),
            globalBudget: TranslationDailyBudget = TranslationDailyBudget(dailyChars = config.dailyCharBudget),
        ): TranslationService =
            TranslationService(
                config = config,
                llm = llm,
                budget = globalBudget,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                partnerBudget = partnerBudget,
            ).also { services += it }

        fun base(): Instant = Instant.fromEpochSeconds(DbClock.nowLocalDateTime().toInstant(TimeZone.UTC).epochSeconds / 60 * 60)

        fun item(
            seed: String = "1",
            title: String = "Lastenrad 2 kg",
            consent: Boolean? = true,
            lang: String? = "de",
            revision: Long = 5,
        ) = o
            .item(seed = seed, teaser = o.teaser(seed = seed, revision = revision, title = title, base = base()))
            .copy(translationConsent = consent, sourceLang = lang)

        fun apply(
            p: FeedPartner,
            vararg items: network.lapis.cloud.server.auction.federation.feed.AuctionTeaserFeedItem,
        ) = applyAuctionFeed(sourceId = p.id, bytes = auctionFeedBytes(items = items.toList()), now = DbClock.nowLocalDateTime())

        fun partner(): FeedPartner = newAuctionPartner(o = o)

        fun key(seed: String = "1") = PartnerTranslationKey.ofAuction(originHost = o.host, teaserId = hexId(seed))

        fun cached(seed: String = "1"): Long =
            transaction { ContentTranslationTable.selectAll().where { ContentTranslationTable.contentId eq key(seed) }.count() }

        suspend fun TranslationService.one(
            seed: String = "1",
            target: String = "en",
        ): TranslationOutcome =
            translatePartnerAuctions(keys = listOf(key(seed)), target = target, maySpend = { true }).outcomes.getValue(key(seed))

        test("the title is translated once, only the title is sent, the next request is a cache hit") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            apply(partner(), item())
            val first = service.one()
            first.state shouldBe TranslationState.TRANSLATED
            first.fields shouldBe mapOf(TranslatableField.TITLE to "EN: Lastenrad 2 kg")
            first.sourceLang shouldBe "de"
            service.one().state shouldBe TranslationState.TRANSLATED
            llm.callCount shouldBe 1
            cached() shouldBe 1L
            llm.requests.single().userContent shouldNotContain "beispiel.de"
            llm.requests.single().userContent shouldNotContain "2500"
        }

        test("the gates, one by one, each ends the check without a model call") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val p = partner()
            apply(
                p,
                item(seed = "ok"),
                item(seed = "noconsent", consent = null),
                item(seed = "nolang", lang = "xx"),
                item(seed = "same", lang = "en"),
            )
            service.one("unknown").state shouldBe TranslationState.NOT_FOUND
            service.one("noconsent").state shouldBe TranslationState.NO_CONSENT
            // an unsupported language is already refused by the store: no effective consent
            service.one("nolang").state shouldBe TranslationState.NO_CONSENT
            service.one("same").state shouldBe TranslationState.SAME_LANGUAGE
            transaction { PartnerServerStore.setTranslationAllowed(id = p.id, allowed = false) }
            service.one("ok").state shouldBe TranslationState.PARTNER_NOT_ALLOWED
            transaction { PartnerServerStore.setTranslationAllowed(id = p.id, allowed = true) }
            transaction { PartnerServerStore.setAuctionSharing(id = p.id, enabled = false) }
            service.one("ok").state shouldBe TranslationState.NOT_PUBLIC
            transaction { PartnerServerStore.setAuctionSharing(id = p.id, enabled = true) }
            switches(auction = false)
            service.one("ok").state shouldBe TranslationState.DISABLED
            switches(main = false)
            service.one("ok").state shouldBe TranslationState.DISABLED
            llm.callCount shouldBe 0
            switches()
            newService(llm = null, config = TranslateConfig.disabled()).one("ok").state shouldBe TranslationState.DISABLED
        }

        test("a relayed hint is HOP_NOT_DIRECT") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val r = newAuctionPartner(o = relay)
            partner()
            val relayed =
                o.item(seed = "1", hops = 1, via = listOf(relay.host), teaser = o.teaser(seed = "1", title = "Rad", base = base()))
            apply(r, relayed)
            service.one().state shouldBe TranslationState.HOP_NOT_DIRECT
            llm.callCount shouldBe 0
        }

        test("parallel requests share one call; a slow model means the original and pending, then the stored result") {
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm()
            llm.responder = {
                release.await()
                echoTranslation(request = it)
            }
            val service = newService(llm, config = TranslateConfig.operationalForTest(waitTimeoutMs = 200))
            apply(partner(), item())
            val scope = CoroutineScope(Dispatchers.IO)
            val answers = (1..5).map { scope.async { service.one() } }.awaitAll()
            answers.map { it.state }.toSet() shouldBe setOf(TranslationState.PENDING)
            answers.first().fields.getValue(TranslatableField.TITLE) shouldBe "Lastenrad 2 kg"
            llm.callCount shouldBe 1
            release.complete(Unit)
            kotlinx.coroutines.withTimeout(10_000) { while (cached() == 0L) kotlinx.coroutines.delay(20) }
            service.one().state shouldBe TranslationState.TRANSLATED
            llm.callCount shouldBe 1
        }

        test("an exhausted partner budget means no call; a refusing global budget releases the partner reservation") {
            val llm = ScriptedLlm()
            apply(partner(), item())
            newService(llm, partnerBudget = TranslationPartnerBudget(dailyChars = 0)).one().state shouldBe TranslationState.PENDING
            val shared = TranslationPartnerBudget(dailyChars = TranslateConfig.operationalForTest().dailyCharBudget)
            newService(llm, partnerBudget = shared, globalBudget = TranslationDailyBudget(dailyChars = 0)).one().state shouldBe
                TranslationState.PENDING
            llm.callCount shouldBe 0
            newService(llm, partnerBudget = shared).one().state shouldBe TranslationState.TRANSLATED
        }

        test("an answer that changes a number or a currency, or adds an invisible character, is not stored and not retried") {
            listOf("EN: Cargo bike 3 kg", "EN: Cargo bike 2 EUR", "EN: Cargo​ bike 2 kg", "EN: Cargo bike ２ kg").forEach { bad ->
                clean()
                val llm = ScriptedLlm()
                llm.responder = { LlmResult.Success(text = """{"title":"$bad"}""", tokensIn = 1, tokensOut = 1) }
                val service = newService(llm)
                apply(partner(), item())
                val outcome = service.one()
                outcome.state shouldBe TranslationState.PENDING
                outcome.fields.getValue(TranslatableField.TITLE) shouldBe "Lastenrad 2 kg"
                cached() shouldBe 0L
                service.one()
                llm.callCount shouldBe 1
            }
        }

        test("a stored hostile title is NOT_TRANSLATABLE") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            apply(partner(), item())
            transaction { AuctionReceivedHintTable.update { it[title] = "Rad ⟦L1⟧" } }
            service.one().state shouldBe TranslationState.NOT_TRANSLATABLE
            llm.callCount shouldBe 0
        }

        test("a withdrawal of the consent while the model answers stores nothing") {
            val p = partner()
            apply(p, item())
            val llm = ScriptedLlm()
            llm.responder = {
                apply(p, item(consent = null, lang = null, revision = 6))
                echoTranslation(request = it)
            }
            newService(llm).one().state shouldBe TranslationState.PENDING
            llm.callCount shouldBe 1
            cached() shouldBe 0L
        }

        test("the operator's switch-off while the model answers stores nothing") {
            val p = partner()
            apply(p, item())
            val llm = ScriptedLlm()
            llm.responder = {
                transaction { PartnerServerStore.setTranslationAllowed(id = p.id, allowed = false) }
                echoTranslation(request = it)
            }
            newService(llm).one().state shouldBe TranslationState.PENDING
            cached() shouldBe 0L
        }
    })

class PartnerAuctionTranslationCoreTest : PartnerAuctionTranslationCoreScenarios(TestDatabase.H2)

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerAuctionTranslationCorePostgresTest : PartnerAuctionTranslationCoreScenarios(TestDatabase.Postgres())
