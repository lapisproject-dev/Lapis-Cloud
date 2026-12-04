package network.lapis.cloud.server.auction.federation.pull

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.auction.federation.AuctionFederationStore
import network.lapis.cloud.server.auction.federation.AuctionReceivedStore
import network.lapis.cloud.server.auction.federation.feed.AuctionTeaserFeedItem
import network.lapis.cloud.server.carpool.feed.FeedPartner
import network.lapis.cloud.server.carpool.feed.provisionOwnSigningKey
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
import network.lapis.cloud.server.translation.ContentTranslationRow
import network.lapis.cloud.server.translation.ContentTranslationStore
import network.lapis.cloud.server.translation.PartnerAuctionTranslationCleanup
import network.lapis.cloud.server.translation.PartnerAuctionTranslationSource
import network.lapis.cloud.server.translation.PartnerTranslationKey
import network.lapis.cloud.server.translation.TranslatableContentType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

/**
 * V1.9.351 (T5c) -- the effective translation consent of a received hint and the life of its cached translations, on H2 AND PostgreSQL: only a hint
 * of a direct origin with its consent is translatable; every way a hint changes or goes away takes the translations along.
 */
abstract class PartnerAuctionTranslationStoreScenarios(
    private val db: TestDatabase,
) : FunSpec({
        beforeSpec {
            db.activate()
            if (!db.isPostgres) DevSeedData.seedIfEmpty(force = true)
            provisionOwnSigningKey()
        }
        installLaneGuards(db = db, checkDeadlocks = false)

        fun settings(on: Boolean) =
            transaction {
                AuctionFederationStore.setSettings(enabled = on, hopLimit = if (on) 2 else 1)
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[auctionEnabled] = on }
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
            settings(on = true)
        }
        afterSpec {
            try {
                clean()
                settings(on = false)
            } finally {
                db.deactivate()
            }
        }

        val o = AuctionOriginServer(host = "a.beispiel.de")

        fun item(
            seed: String = "1",
            consent: Boolean? = true,
            lang: String? = "de",
            revision: Long = 5,
            title: String = "Fahrrad",
        ): AuctionTeaserFeedItem =
            o
                .item(seed = seed, teaser = o.teaser(seed = seed, revision = revision, title = title))
                .copy(translationConsent = consent, sourceLang = lang)

        fun pull(
            p: FeedPartner,
            vararg items: AuctionTeaserFeedItem,
            withdrawn: List<String> = emptyList(),
            complete: Boolean = true,
        ) = applyAuctionFeed(
            sourceId = p.id,
            bytes = auctionFeedBytes(items = items.toList(), withdrawn = withdrawn, complete = complete),
        )

        class Flags(
            val consent: Boolean,
            val lang: String?,
            val key: Uuid?,
        )

        fun key(seed: String = "1") = PartnerTranslationKey.ofAuction(originHost = o.host, teaserId = hexId(seed))

        fun flags(seed: String = "1"): Flags =
            transaction {
                AuctionReceivedHintTable.selectAll().where { AuctionReceivedHintTable.teaserId eq hexId(seed) }.single().let {
                    Flags(
                        consent = it[AuctionReceivedHintTable.translationConsent],
                        lang = it[AuctionReceivedHintTable.sourceLang],
                        key = it[AuctionReceivedHintTable.translationKey],
                    )
                }
            }

        fun cache(
            seed: String = "1",
            title: String = "Fahrrad",
        ) = transaction {
            val hashes = PartnerAuctionTranslationSource.hashes(PartnerAuctionTranslationSource.fields(title))
            ContentTranslationStore.insertIgnoringDuplicates(
                hashes.map { (field, hash) ->
                    ContentTranslationRow(
                        contentType = TranslatableContentType.PARTNER_AUCTION,
                        contentId = key(seed),
                        field = field,
                        sourceSha256 = hash,
                        sourceLang = "de",
                        targetLang = "en",
                        translatedText = "EN: $title",
                        modelProfile = "test",
                    )
                },
            )
        }

        fun cached(seed: String = "1"): Int =
            transaction {
                ContentTranslationTable
                    .selectAll()
                    .where { ContentTranslationTable.contentId eq key(seed) }
                    .count()
                    .toInt()
            }

        test(
            "a direct origin with consent: consent, language and key stored; the withdrawal at the SAME revision removes consent and cache",
        ) {
            val p = newAuctionPartner(o = o)
            pull(p, item())
            flags().let {
                it.consent shouldBe true
                it.lang shouldBe "de"
                it.key shouldBe key()
            }
            cache()
            val result = pull(p, item(consent = null, lang = null))
            result.droppedTranslationKeys shouldBe listOf(key())
            flags().consent shouldBe false
            cached() shouldBe 0
            // and back again
            pull(p, item())
            flags().consent shouldBe true
        }

        test("no consent, an unsupported language and a hostile title are never translatable") {
            val p = newAuctionPartner(o = o)
            pull(
                p,
                item(seed = "1", consent = null),
                item(seed = "2", lang = "xx"),
                item(seed = "3", title = "Rad \u27E6L1\u27E7"),
            )
            listOf("1", "2", "3").forEach { flags(it).consent shouldBe false }
            flags("2").lang shouldBe null
        }

        test("a relayed hint is never translatable; the direct origin makes it so, and a relay afterwards does not take it away") {
            val relay = AuctionOriginServer(host = "r.beispiel.de")
            val r = newAuctionPartner(o = relay)
            val p = newAuctionPartner(o = o)
            val relayed = o.item(seed = "1", hops = 1, via = listOf(relay.host), teaser = o.teaser(seed = "1", title = "Fahrrad"))
            // the origin key must be pinned (it is, as our partner)
            pull(r, relayed)
            flags().consent shouldBe false
            pull(p, item())
            flags().consent shouldBe true
            cache()
            pull(r, relayed)
            flags().consent shouldBe true
            cached() shouldBe 1
        }

        test("an origin that falls back to version 1 ends the consent and the cache") {
            val p = newAuctionPartner(o = o)
            pull(p, item())
            cache()
            pull(p, o.item(seed = "1", teaser = o.teaser(seed = "1", title = "Fahrrad")))
            flags().consent shouldBe false
            cached() shouldBe 0
        }

        test("a new title drops the stale translation, an unchanged one keeps it") {
            val p = newAuctionPartner(o = o)
            pull(p, item())
            cache()
            pull(p, item(revision = 6))
            cached() shouldBe 1
            pull(p, item(revision = 7, title = "Rennrad"))
            cached() shouldBe 0
            flags().consent shouldBe true
        }

        test("withdrawal and a complete list without the hint take the translations along") {
            val p = newAuctionPartner(o = o)
            pull(p, item(seed = "1"), item(seed = "2"))
            cache("1")
            cache("2")
            pull(p, item(seed = "2"), withdrawn = listOf(hexId("1")), complete = false)
            cached("1") shouldBe 0
            cached("2") shouldBe 1
            pull(p)
            cached("2") shouldBe 0
        }

        val removals: List<Pair<String, (FeedPartner) -> Unit>> =
            listOf(
                "hide" to { _ -> AuctionReceivedStore.hide(originHost = o.host, teaserId = hexId("1"), now = AUCTION_PULL_NOW) },
                "dropFromSource" to { p -> AuctionReceivedStore.dropFromSource(sourceId = p.id, now = AUCTION_PULL_NOW) },
                "withdrawAllForSwitchOff" to { _ -> AuctionReceivedStore.withdrawAllForSwitchOff(AUCTION_PULL_NOW) },
                "dropMatchingBlock" to { _ ->
                    AuctionReceivedStore.dropMatchingBlock(patterns = listOf(o.host), now = AUCTION_PULL_NOW)
                },
                "dropStale" to { _ -> AuctionReceivedStore.dropStale(plusDays(2)) },
                "deleteExpired" to { _ -> AuctionReceivedStore.deleteExpired(now = plusDays(30)) },
                "partner removed" to { p -> PartnerServerStore.remove(p.id) },
                "translation of the partner switched off" to { p -> PartnerServerStore.setTranslationAllowed(id = p.id, allowed = false) },
            )
        removals.forEach { (name, action) ->
            test("$name removes the cached translations") {
                val p = newAuctionPartner(o = o)
                pull(p, item())
                cache()
                transaction { action(p) }
                cached() shouldBe 0
            }
        }

        test("the sweep removes rows nothing refers to any more and keeps the live ones") {
            val p = newAuctionPartner(o = o)
            pull(p, item(seed = "1"), item(seed = "2", consent = null))
            cache("1")
            cache("2")
            cache("3")
            transaction { PartnerAuctionTranslationCleanup.sweepOrphans() }
            cached("1") shouldBe 1
            cached("2") shouldBe 0
            cached("3") shouldBe 0
        }
    })

private fun plusDays(days: Int) = (AUCTION_PULL_NOW_INSTANT + days.days).toLocalDateTime(TimeZone.UTC)

class PartnerAuctionTranslationStoreTest : PartnerAuctionTranslationStoreScenarios(TestDatabase.H2)

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerAuctionTranslationStorePostgresTest : PartnerAuctionTranslationStoreScenarios(TestDatabase.Postgres())
