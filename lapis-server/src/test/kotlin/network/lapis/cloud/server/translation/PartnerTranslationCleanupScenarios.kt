package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.partner.PartnerDiscoveryStore
import network.lapis.cloud.server.partner.PartnerServerStore
import network.lapis.cloud.server.partner.RecursionSettings
import network.lapis.cloud.server.testdb.TestDatabase
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.345 (T4) -- every path that removes or replaces cached partner events also removes the cached translations, in the SAME transaction; rows
 * of other partners and the translations of own events are never touched.
 */
abstract class PartnerTranslationCleanupScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fixtures = PartnerTranslationFixtures()
        val ownEvent = Uuid.random()

        fun now(): LocalDateTime = DbClock.nowLocalDateTime()

        beforeSpec { db.activate() }
        beforeTest {
            db.assertActive()
            fixtures.cleanup()
        }
        afterTest {
            transaction { ContentTranslationTable.deleteWhere { contentId eq ownEvent } }
            fixtures.cleanup()
        }
        afterSpec { db.deactivate() }

        fun seedOwn() {
            transaction {
                ContentTranslationStore.insertIgnoringDuplicates(
                    listOf(
                        ContentTranslationRow(
                            contentType = TranslatableContentType.EVENT,
                            contentId = ownEvent,
                            field = TranslatableField.TITLE,
                            sourceSha256 = "a".repeat(64),
                            sourceLang = "de",
                            targetLang = "en",
                            translatedText = "EN: own",
                            modelProfile = "test",
                        ),
                    ),
                )
            }
        }

        fun ownRows() = transaction { ContentTranslationTable.selectAll().where { ContentTranslationTable.contentId eq ownEvent }.count() }

        test("removing a partner deletes its translations, the sub-tree's too, and nobody else's") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val other = fixtures.addPartner(host = "o.beispiel.de")
            val behind = fixtures.addDiscovered(root = a, host = "b.beispiel.de")
            val keys = listOf(fixtures.seed(partner = a), fixtures.seed(partner = behind, eventId = "d1"))
            val keepKey = fixtures.seed(partner = other)
            seedOwn()
            keys.forEach { fixtures.cachedRowsOf(it) shouldBe 2L }
            transaction { PartnerServerStore.remove(a.rootId) }
            keys.forEach { fixtures.cachedRowsOf(it) shouldBe 0L }
            fixtures.cachedRowsOf(keepKey) shouldBe 2L
            ownRows() shouldBe 1L
        }

        test("a block on the host deletes the translations of that partner only") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val other = fixtures.addPartner(host = "o.beispiel.de")
            val key = fixtures.seed(partner = a)
            val keep = fixtures.seed(partner = other)
            transaction { PartnerServerStore.addBlock(pattern = "a.beispiel.de", now = now()) }
            fixtures.cachedRowsOf(key) shouldBe 0L
            fixtures.cachedRowsOf(keep) shouldBe 2L
        }

        test("a block on the host of a server behind a partner deletes the translations of that server's events") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val behind = fixtures.addDiscovered(root = a, host = "b.beispiel.de")
            val own = fixtures.seed(partner = a)
            val key = fixtures.seed(partner = behind, eventId = "d1")
            transaction { PartnerServerStore.addBlock(pattern = "b.beispiel.de", now = now()) }
            fixtures.cachedRowsOf(key) shouldBe 0L
            fixtures.cachedRowsOf(own) shouldBe 2L
        }

        test("deactivating a partner deletes its translations; activating again brings nothing back") {
            val a = fixtures.addPartner()
            val key = fixtures.seed(partner = a)
            transaction { PartnerServerStore.setActive(id = a.rootId, active = false, now = now()) }
            fixtures.cachedRowsOf(key) shouldBe 0L
            transaction { PartnerServerStore.setActive(id = a.rootId, active = true, now = now()) }
            fixtures.cachedRowsOf(key) shouldBe 0L
        }

        test(
            "switching the translation off for a partner deletes its translations including the sub-tree; switching on again deletes nothing and starts nothing",
        ) {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val behind = fixtures.addDiscovered(root = a, host = "b.beispiel.de")
            val k1 = fixtures.seed(partner = a)
            val k2 = fixtures.seed(partner = behind, eventId = "d1")
            fixtures.setAllowed(partner = a, allowed = false)
            fixtures.cachedRowsOf(k1) shouldBe 0L
            fixtures.cachedRowsOf(k2) shouldBe 0L
            fixtures.seed(partner = a)
            fixtures.setAllowed(partner = a, allowed = true)
            fixtures.cachedRowsOf(k1) shouldBe 2L
        }

        test("an expired event loses its translations (purgeExpired), also those of the sub-tree (housekeeping)") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val behind = fixtures.addDiscovered(root = a, host = "b.beispiel.de")
            val k1 = fixtures.seed(partner = a)
            val k2 = fixtures.seed(partner = behind, eventId = "d1")
            val farFuture = LocalDateTime(2040, 1, 1, 0, 0)
            transaction { PartnerServerStore.purgeExpired(farFuture) }
            fixtures.cachedRowsOf(k1) shouldBe 0L
            fixtures.cachedRowsOf(k2) shouldBe 2L
            transaction { PartnerDiscoveryStore.housekeeping(now = farFuture, settings = PartnerDiscoveryStore.recursionSettings()) }
            fixtures.cachedRowsOf(k2) shouldBe 0L
        }

        test("switching the recursion off deletes the translations of everything behind a partner") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val behind = fixtures.addDiscovered(root = a, host = "b.beispiel.de")
            val own = fixtures.seed(partner = a)
            val key = fixtures.seed(partner = behind, eventId = "d1")
            transaction {
                PartnerDiscoveryStore.housekeeping(
                    now = now(),
                    settings = RecursionSettings(enabled = false, depth = 2, lastRunAt = null, summaryJson = null),
                )
            }
            fixtures.cachedRowsOf(key) shouldBe 0L
            fixtures.cachedRowsOf(own) shouldBe 2L
        }

        test("a refetch: an event that left the feed, a changed title and a withdrawn consent each delete exactly their rows") {
            val a =
                fixtures.addPartner(
                    events =
                        listOf(
                            PartnerEventSpec(id = "keep"),
                            PartnerEventSpec(id = "gone"),
                            PartnerEventSpec(id = "edit"),
                            PartnerEventSpec(id = "revoke"),
                        ),
                )
            val keys = listOf("keep", "gone", "edit", "revoke").associateWith { fixtures.seed(partner = a, eventId = it) }
            val next =
                listOf(
                    PartnerEventSpec(id = "keep"),
                    PartnerEventSpec(id = "edit", title = "Anderer Titel"),
                    PartnerEventSpec(id = "revoke", consent = false),
                )
            transaction {
                PartnerServerStore.applyFetchSuccess(
                    id = a.rootId,
                    parsed = fixtures.reparsed(partner = a, events = next),
                    etag = null,
                    now = now(),
                )
            }
            fixtures.cachedRowsOf(keys.getValue("keep")) shouldBe 2L
            fixtures.cachedRowsOf(keys.getValue("gone")) shouldBe 0L
            // only the TITLE changed: its row is stale and goes, the row of the unchanged summary stays valid
            fixtures.cachedRowsOf(keys.getValue("edit")) shouldBe 1L
            fixtures.cachedRowsOf(keys.getValue("revoke")) shouldBe 0L
        }

        test("a refetch that changes only the summary keeps the title row and drops the summary row") {
            val a = fixtures.addPartner()
            val key = fixtures.seed(partner = a)
            val next = listOf(PartnerEventSpec(id = "e1", summary = "Neue Kurzfassung"))
            transaction {
                PartnerServerStore.applyFetchSuccess(
                    id = a.rootId,
                    parsed = fixtures.reparsed(partner = a, events = next),
                    etag = null,
                    now = now(),
                )
            }
            fixtures.cachedRowsOf(key) shouldBe 1L
        }

        test("an empty feed deletes the translations of everything the partner had") {
            val a = fixtures.addPartner()
            val key = fixtures.seed(partner = a)
            transaction {
                PartnerServerStore.applyFetchSuccess(
                    id = a.rootId,
                    parsed = fixtures.reparsed(partner = a, events = emptyList()),
                    etag = null,
                    now = now(),
                )
            }
            fixtures.cachedRowsOf(key) shouldBe 0L
        }

        test("the refetch of ONE partner never touches the translations of another partner or of the servers behind it") {
            val a = fixtures.addPartner(host = "a.beispiel.de")
            val b = fixtures.addPartner(host = "b.beispiel.de")
            val behind = fixtures.addDiscovered(root = b, host = "c.beispiel.de")
            val ka = fixtures.seed(partner = a)
            val kb = fixtures.seed(partner = b)
            val kc = fixtures.seed(partner = behind, eventId = "d1")
            transaction {
                PartnerServerStore.applyFetchSuccess(
                    id = a.rootId,
                    parsed = fixtures.reparsed(partner = a, events = listOf(PartnerEventSpec(id = "e1", title = "Anderer Titel"))),
                    etag = null,
                    now = now(),
                )
            }
            fixtures.cachedRowsOf(ka) shouldBe 1L
            fixtures.cachedRowsOf(kb) shouldBe 2L
            fixtures.cachedRowsOf(kc) shouldBe 2L
            // and the same for a refetch of the discovered server: its own rows follow its text, the others stay
            transaction {
                PartnerDiscoveryStore.applyDiscoveredSuccess(
                    c = fixtures.candidateOf(root = b, host = "c.beispiel.de"),
                    parsed = fixtures.reparsed(partner = behind, events = listOf(PartnerEventSpec(id = "d1", title = "Neuer Titel"))),
                    etag = null,
                    now = now(),
                )
            }
            fixtures.cachedRowsOf(kc) shouldBe 1L
            fixtures.cachedRowsOf(kb) shouldBe 2L
            fixtures.cachedRowsOf(ka) shouldBe 1L
        }
    })
