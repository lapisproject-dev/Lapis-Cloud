package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.generated.PartnerDiscoveredServerTable
import network.lapis.cloud.server.db.generated.PartnerEventTable
import network.lapis.cloud.server.db.generated.PartnerServerTable
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.PartnerServerKind
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** V1.9.357 -- the cached country of a partner (store) and the one Partnerserver/Fremdserver rule (directory), on H2 and on PostgreSQL. */
abstract class PartnerCountryScenarios(
    private val db: TestDatabase,
) : FunSpec({
        fun wipe() =
            transaction {
                PartnerEventTable.deleteAll()
                PartnerDiscoveredServerTable.deleteAll()
                PartnerServerTable.deleteAll()
            }

        beforeSpec { db.activate() }
        installLaneGuards(db = db)
        beforeTest { wipe() }
        afterSpec {
            try {
                wipe()
            } finally {
                db.deactivate()
            }
        }

        fun feed(
            serverId: Uuid,
            country: String?,
        ) = PartnerParseResult.Ok(
            remoteServerId = serverId,
            remoteName = "Partner",
            events = emptyList(),
            partnersJson = null,
            droppedEvents = 0,
            remoteCountryCode = country,
        )

        fun insert(
            host: String,
            country: String?,
            serverId: Uuid = Uuid.random(),
        ): Uuid =
            transaction {
                (
                    PartnerServerStore.insertProbedPartner(
                        host = host,
                        displayName = null,
                        parsed = feed(serverId = serverId, country = country),
                        etag = "\"v1\"",
                        now = RECURSION_NOW,
                    ) as PartnerInsertResult.Inserted
                ).id
            }

        fun stored(host: String): String? = transaction { PartnerServerStore.listPartners().single { it.host == host }.countryCode }

        test("the country is stored, kept on a 304 and cleared by a later feed without the field") {
            val serverId = Uuid.random()
            val id = insert(host = "a.beispiel.de", country = "DE", serverId = serverId)
            stored("a.beispiel.de") shouldBe "DE"
            transaction { PartnerServerStore.applyNotModified(id = id, now = RECURSION_NOW) }
            stored("a.beispiel.de") shouldBe "DE"
            transaction {
                PartnerServerStore.applyFetchSuccess(
                    id = id,
                    parsed = feed(serverId = serverId, country = null),
                    etag = "\"v2\"",
                    now = RECURSION_NOW,
                )
            }
            stored("a.beispiel.de") shouldBe null
        }

        test("an invalid cached value is ignored on read") {
            insert(host = "a.beispiel.de", country = null)
            listOf("de", "ZZ", "XS", "1!").forEach { bad ->
                transaction { PartnerServerTable.update { it[remoteCountryCode] = bad } }
                stored("a.beispiel.de") shouldBe null
                transaction { PartnerOriginDirectory.infosFor(listOf("a.beispiel.de")) }.single().countryCode shouldBe null
            }
        }

        test("directory: a direct partner wins (also inactive and also discovered); an unknown host is foreign without a country") {
            val root = insert(host = "a.beispiel.de", country = "AT")
            val direct = insert(host = "b.beispiel.de", country = "CH")
            transaction {
                PartnerServerTable.update { it[active] = false }
                listOf("b.beispiel.de" to "FR", "c.beispiel.de" to "IT").forEach { (discoveredHost, country) ->
                    PartnerDiscoveredServerTable.insert {
                        it[id] = Uuid.random()
                        it[host] = discoveredHost
                        it[remoteCountryCode] = country
                        it[rootPartnerServerId] = root
                        it[hops] = 2.toShort()
                        it[createdAt] = RECURSION_NOW
                        it[nextFetchAt] = RECURSION_NOW
                    }
                }
            }
            direct shouldBe direct
            val infos =
                transaction {
                    PartnerOriginDirectory.infosFor(listOf("B.Beispiel.DE", "c.beispiel.de", "x.beispiel.de", "c.beispiel.de"))
                }
            infos.map { Triple(it.host, it.kind, it.countryCode) } shouldBe
                listOf(
                    Triple("B.Beispiel.DE", PartnerServerKind.PARTNER, "CH"),
                    Triple("c.beispiel.de", PartnerServerKind.FOREIGN, "IT"),
                    Triple("x.beispiel.de", PartnerServerKind.FOREIGN, null),
                )
        }
    })
