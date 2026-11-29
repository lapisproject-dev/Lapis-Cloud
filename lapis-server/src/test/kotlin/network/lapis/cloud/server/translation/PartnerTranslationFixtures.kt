package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.partner.ParsedPartnerEvent
import network.lapis.cloud.server.partner.PartnerDiscoveryStore
import network.lapis.cloud.server.partner.PartnerInsertResult
import network.lapis.cloud.server.partner.PartnerParseResult
import network.lapis.cloud.server.partner.PartnerServerStore
import network.lapis.cloud.server.partner.RecursionCandidate
import network.lapis.cloud.server.partner.RecursionRoot
import network.lapis.cloud.server.partner.wipePartnerTables
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** One cached partner event as the feed parser would have produced it (the flag is the EFFECTIVE consent). */
internal data class PartnerEventSpec(
    val id: String = "e1",
    val title: String = "Sommerfest",
    val summary: String? = "Ein Fest fuer alle",
    val lang: String? = "de",
    val consent: Boolean = true,
)

/** A direct partner with its server id; [rootId] is the row id. */
internal class FixturePartner(
    val rootId: Uuid,
    val host: String,
    val serverId: Uuid,
)

/** Creates partners (direct and discovered) with cached events for the translation tests; [cleanup] wipes every partner table and the cache rows. */
internal class PartnerTranslationFixtures {
    private val start = LocalDateTime(2031, 6, 21, 18, 0)
    private val end = LocalDateTime(2031, 6, 21, 20, 0)

    private fun parsed(
        host: String,
        serverId: Uuid,
        events: List<PartnerEventSpec>,
    ) = PartnerParseResult.Ok(
        remoteServerId = serverId,
        remoteName = "Server $host",
        events =
            events.map {
                ParsedPartnerEvent(
                    id = it.id,
                    title = it.title,
                    startsAt = start,
                    endsAt = end,
                    timeZone = "Europe/Berlin",
                    online = false,
                    place = "Ort",
                    summary = it.summary,
                    recurrenceSentence = null,
                    url = "https://$host/veranstaltung/${it.id}",
                    translationConsent = it.consent,
                    sourceLang = it.lang,
                )
            },
        partnersJson = null,
        droppedEvents = 0,
    )

    fun enableSwitch() {
        transaction { OrganizationTranslationSwitch.set(true) }
    }

    fun addPartner(
        host: String = "a.beispiel.de",
        events: List<PartnerEventSpec> = listOf(PartnerEventSpec()),
        serverId: Uuid = Uuid.random(),
    ): FixturePartner {
        enableSwitch()
        val result =
            transaction {
                PartnerServerStore.insertProbedPartner(
                    host = host,
                    displayName = null,
                    parsed = parsed(host = host, serverId = serverId, events = events),
                    etag = null,
                    now = DbClock.nowLocalDateTime(),
                )
            }
        return FixturePartner(rootId = (result as PartnerInsertResult.Inserted).id, host = host, serverId = serverId)
    }

    /** A server reached THROUGH [root] (hops = 2, via = the root host). */
    fun addDiscovered(
        root: FixturePartner,
        host: String = "b.beispiel.de",
        events: List<PartnerEventSpec> = listOf(PartnerEventSpec(id = "d1")),
        serverId: Uuid = Uuid.random(),
    ): FixturePartner {
        val candidate = candidateOf(root = root, host = host)
        transaction {
            PartnerDiscoveryStore.applyDiscoveredSuccess(
                c = candidate,
                parsed = parsed(host = host, serverId = serverId, events = events),
                etag = null,
                now = DbClock.nowLocalDateTime(),
            )
        }
        return FixturePartner(rootId = root.rootId, host = host, serverId = serverId)
    }

    /** The result of a LATER fetch of [partner] with these events (same server id): what a refetch brings. */
    fun reparsed(
        partner: FixturePartner,
        events: List<PartnerEventSpec>,
    ) = parsed(host = partner.host, serverId = partner.serverId, events = events)

    /** The recursion candidate of the server [host] reached through [root] (hops = 2). */
    fun candidateOf(
        root: FixturePartner,
        host: String,
    ) = RecursionCandidate(
        host = host,
        hops = 2,
        root =
            RecursionRoot(
                partnerId = root.rootId,
                host = root.host,
                name = root.host,
                remoteServerId = root.serverId,
                partners = listOf(host),
            ),
        via = listOf(root.host),
        lastFetchAt = null,
    )

    fun key(
        partner: FixturePartner,
        eventId: String = "e1",
    ): Uuid = PartnerTranslationKey.of(remoteServerId = partner.serverId, remoteEventId = eventId)

    fun setAllowed(
        partner: FixturePartner,
        allowed: Boolean,
    ) {
        transaction { PartnerServerStore.setTranslationAllowed(id = partner.rootId, allowed = allowed) }
    }

    /** Stores a translation row for each field of the event as it is cached now (what a finished job would have written). Returns the key. */
    fun seed(
        partner: FixturePartner,
        eventId: String = "e1",
        spec: PartnerEventSpec = PartnerEventSpec(id = eventId),
        type: TranslatableContentType = TranslatableContentType.PARTNER_EVENT,
        contentId: Uuid = key(partner = partner, eventId = eventId),
    ): Uuid {
        val hashes = PartnerEventTranslationSource.hashes(title = spec.title, summary = spec.summary)
        transaction {
            ContentTranslationStore.insertIgnoringDuplicates(
                hashes.map { (field, hash) ->
                    ContentTranslationRow(
                        contentType = type,
                        contentId = contentId,
                        field = field,
                        sourceSha256 = hash,
                        sourceLang = spec.lang ?: "de",
                        targetLang = "en",
                        translatedText = "EN: seed",
                        modelProfile = "test",
                    )
                },
            )
        }
        return contentId
    }

    fun cachedRows(): Long =
        transaction {
            ContentTranslationTable
                .selectAll()
                .where {
                    ContentTranslationTable.contentType eq
                        "PARTNER_EVENT"
                }.count()
        }

    fun cachedRowsOf(key: Uuid): Long =
        transaction { ContentTranslationTable.selectAll().where { ContentTranslationTable.contentId eq key }.count() }

    fun cleanup() {
        transaction { ContentTranslationTable.deleteWhere { contentType eq "PARTNER_EVENT" } }
        wipePartnerTables()
        transaction { OrganizationTranslationSwitch.set(false) }
    }
}
