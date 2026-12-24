package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.carpool.CarpoolFederationStore
import network.lapis.cloud.server.carpool.CarpoolMessages
import network.lapis.cloud.server.carpool.CarpoolWithdrawalKey
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CarpoolMessageTable
import network.lapis.cloud.server.db.generated.CarpoolMessageThreadTable
import network.lapis.cloud.server.db.generated.CarpoolParticipationTable
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import network.lapis.cloud.server.translation.CarpoolTranslationCleanup
import network.lapis.cloud.shared.domain.CarpoolMessageSide
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * Welle V1.9.12 "Mitfahrzentrale" -- `carpool_posting` trägt personenbezogene Daten (Ort-/
 * Zeit-Muster eines Mitglieds).
 *
 * **Erasure**: anders als [CommunicationPersonalData]'s `direct_message` (die eine Gegenpartei-
 * Kopie hat, an der ein Dritter Interesse haben könnte) hat ein `carpool_posting` keine
 * Gegenpartei-Kopie -- `eraseMember` löscht deshalb unabhängig vom [ErasureMode] immer hart, nichts
 * wird zurückbehalten.
 *
 * V1.9.139: `carpool_message` und `carpool_message_thread` hängen über die Mitfahrt an beiden Beteiligten. Der Export nennt NUR die selbst
 * gesendeten Texte (Seite = Rolle der Person in der jeweiligen Mitfahrt), nie Texte oder Namen der Gegenseite; die Löschung entfernt jeden
 * Verlauf, an dem die Person beteiligt ist.
 */
object CarpoolPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "carpool"
    override val displayName = "Mitfahrzentrale"
    override val coveredTables = setOf(CarpoolPostingTable, CarpoolParticipationTable, CarpoolMessageTable, CarpoolMessageThreadTable)

    override fun exportMember(memberId: Uuid) = build(memberId = memberId, thirdParty = false)

    /** V1.9.388 -- for an administrator: the private ride messages are a count only; offers (their notes are visible to every member) stay. */
    override fun exportMemberForThirdParty(memberId: Uuid) = build(memberId = memberId, thirdParty = true)

    private fun build(
        memberId: Uuid,
        thirdParty: Boolean,
    ) = buildJsonObject {
        putJsonArray("carpoolPostings") {
            CarpoolPostingTable
                .selectAll()
                .where { CarpoolPostingTable.authorMemberId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[CarpoolPostingTable.id].toString())
                            put("type", row[CarpoolPostingTable.type].name)
                            put("fromPlace", row[CarpoolPostingTable.fromPlace])
                            put("toPlace", row[CarpoolPostingTable.toPlace])
                            put("departureDate", row[CarpoolPostingTable.departureDate].toString())
                            put("departureTime", row[CarpoolPostingTable.departureTime]?.toString())
                            put("seatsOffered", row[CarpoolPostingTable.seatsOffered])
                            put("notes", row[CarpoolPostingTable.notes])
                            put("meetingNote", row[CarpoolPostingTable.meetingNote])
                            put("federationOptIn", row[CarpoolPostingTable.federationOptIn])
                            put("federationOptInAt", row[CarpoolPostingTable.federationOptInAt]?.toString())
                            // V1.9.347: the author's decision about the machine translation of the note, and when.
                            put("translationConsent", row[CarpoolPostingTable.translationConsent])
                            put("translationConsentAt", row[CarpoolPostingTable.translationConsentAt]?.toString())
                            put(
                                "participantCount",
                                CarpoolParticipationTable
                                    .selectAll()
                                    .where { CarpoolParticipationTable.postingId eq row[CarpoolPostingTable.id] }
                                    .count(),
                            )
                            put("createdAt", row[CarpoolPostingTable.createdAt].toString())
                            put("updatedAt", row[CarpoolPostingTable.updatedAt].toString())
                        },
                    )
                }
        }
        // V1.9.347: the stored machine translations of the member's own notes (a derived copy of their text).
        putJsonArray("carpoolNoteTranslations") {
            val ownIds =
                CarpoolPostingTable
                    .select(CarpoolPostingTable.id)
                    .where { CarpoolPostingTable.authorMemberId eq memberId }
                    .map { it[CarpoolPostingTable.id] }
            CarpoolTranslationCleanup.exportFor(ownIds).forEach { translation ->
                add(
                    buildJsonObject {
                        put("postingId", translation.contentId.toString())
                        put("field", translation.field.name)
                        put("sourceLang", translation.sourceLang)
                        put("targetLang", translation.targetLang)
                        put("translatedText", translation.translatedText)
                        put("createdAt", translation.createdAt?.toString())
                    },
                )
            }
        }
        putJsonArray("carpoolParticipations") {
            CarpoolParticipationTable
                .join(CarpoolPostingTable, JoinType.INNER, CarpoolParticipationTable.postingId, CarpoolPostingTable.id)
                .selectAll()
                .where { CarpoolParticipationTable.personId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[CarpoolParticipationTable.id].toString())
                            put("postingId", row[CarpoolParticipationTable.postingId].toString())
                            put("fromPlace", row[CarpoolPostingTable.fromPlace])
                            put("toPlace", row[CarpoolPostingTable.toPlace])
                            put("departureDate", row[CarpoolPostingTable.departureDate].toString())
                            put("role", "PASSENGER")
                            put("initiator", row[CarpoolParticipationTable.initiator].name)
                            put("status", row[CarpoolParticipationTable.status].name)
                            put("createdAt", row[CarpoolParticipationTable.createdAt].toString())
                            put("decidedAt", row[CarpoolParticipationTable.decidedAt]?.toString())
                        },
                    )
                }
        }
        if (thirdParty) {
            put(
                "carpoolMessagesSent",
                buildJsonObject {
                    put("contentWithheld", true)
                    put("messageCount", sentMessageRows(memberId).count())
                },
            )
        } else {
            putJsonArray("carpoolMessagesSent") {
                sentMessageRows(memberId).forEach { row ->
                    add(
                        buildJsonObject {
                            put("participationId", row[CarpoolMessageTable.participationId].toString())
                            put("sentAt", row[CarpoolMessageTable.sentAt].toString())
                            put("body", row[CarpoolMessageTable.body])
                        },
                    )
                }
            }
        }
    }

    private fun sentMessageRows(memberId: Uuid) =
        CarpoolMessageTable
            .join(CarpoolParticipationTable, JoinType.INNER, CarpoolMessageTable.participationId, CarpoolParticipationTable.id)
            .join(CarpoolPostingTable, JoinType.INNER, CarpoolParticipationTable.postingId, CarpoolPostingTable.id)
            .selectAll()
            .where {
                (
                    (CarpoolMessageTable.senderSide eq CarpoolMessageSide.PASSENGER) and
                        (CarpoolParticipationTable.personId eq memberId)
                ) or
                    (
                        (CarpoolMessageTable.senderSide eq CarpoolMessageSide.DRIVER) and
                            (CarpoolPostingTable.authorMemberId eq memberId)
                    )
            }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        // V1.9.313: BEFORE anything is deleted, the hints this member shared are reported as withdrawn (a tombstone holds only the pseudonymous id,
        // no member and no trip, so nothing of it needs erasing). The trips are locked first (ascending id), the tombstones are written after.
        CarpoolFederationStore.withdraw(
            targets = CarpoolFederationStore.lockOptedInTargetsOfAuthor(memberId),
            partnerId = null,
            ids = CarpoolWithdrawalKey.current(),
            now = DbClock.nowLocalDateTime(),
            clearOptIn = false,
            requireServed = true,
        )
        // The person's own rides as a passenger first (this releases their seats), then their offers together with everybody else's
        // participations on them -- explicit deletes, independent of the foreign key's ON DELETE rule.
        // V1.9.139: the ride messages first (they hang off the participations that are deleted below).
        val ownParticipationIds =
            CarpoolParticipationTable
                .select(CarpoolParticipationTable.id)
                .where { CarpoolParticipationTable.personId eq memberId }
                .map { it[CarpoolParticipationTable.id] }
        val ownPostingIdsForMessages =
            CarpoolPostingTable
                .select(CarpoolPostingTable.id)
                .where { CarpoolPostingTable.authorMemberId eq memberId }
                .map { it[CarpoolPostingTable.id] }
        val participationsOnOwnPostings =
            if (ownPostingIdsForMessages.isEmpty()) {
                emptyList()
            } else {
                CarpoolParticipationTable
                    .select(CarpoolParticipationTable.id)
                    .where { CarpoolParticipationTable.postingId inList ownPostingIdsForMessages }
                    .map { it[CarpoolParticipationTable.id] }
            }
        val messageParticipationIds = (ownParticipationIds + participationsOnOwnPostings).toSet()
        val messagesDeleted =
            messageParticipationIds
                .chunked(500)
                .sumOf { chunk ->
                    CarpoolMessageTable
                        .selectAll()
                        .where { CarpoolMessageTable.participationId inList chunk }
                        .count()
                        .toInt()
                }
        val threadsDeleted =
            messageParticipationIds
                .chunked(500)
                .sumOf { chunk ->
                    CarpoolMessageThreadTable
                        .selectAll()
                        .where { CarpoolMessageThreadTable.participationId inList chunk }
                        .count()
                        .toInt()
                }
        CarpoolMessages.deleteForParticipations(messageParticipationIds)
        val ownRides = CarpoolParticipationTable.deleteWhere { CarpoolParticipationTable.personId eq memberId }
        val ownPostingIds =
            CarpoolPostingTable
                .select(CarpoolPostingTable.id)
                .where { CarpoolPostingTable.authorMemberId eq memberId }
                // Lock ALL own trips (ascending id, like the opted-in lock above) so a concurrent TranslationService.store() cannot slip a row in.
                .orderBy(CarpoolPostingTable.id to SortOrder.ASC)
                .forUpdate()
                .map { it[CarpoolPostingTable.id] }
        val onOwnPostings =
            if (ownPostingIds.isEmpty()) {
                0
            } else {
                CarpoolParticipationTable.deleteWhere {
                    CarpoolParticipationTable.postingId inList
                        ownPostingIds
                }
            }
        // V1.9.347: the stored translations of the notes first (content_translation LAST in the lock order, but BEFORE the trips disappear).
        val translationsDeleted = CarpoolTranslationCleanup.onDeleted(ownPostingIds)
        val deleted = CarpoolPostingTable.deleteWhere { CarpoolPostingTable.authorMemberId eq memberId }
        return listOf(
            TableErasureOutcome(table = "carpool_participation", rowsDeleted = ownRides + onOwnPostings),
            TableErasureOutcome(table = "carpool_posting", rowsDeleted = deleted),
            TableErasureOutcome(table = "carpool_message", rowsDeleted = messagesDeleted),
            TableErasureOutcome(table = "carpool_message_thread", rowsDeleted = threadsDeleted),
            TableErasureOutcome(table = "content_translation", rowsDeleted = translationsDeleted),
        )
    }
}
