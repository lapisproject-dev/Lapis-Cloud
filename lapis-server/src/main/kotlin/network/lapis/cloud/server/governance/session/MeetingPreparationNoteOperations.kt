package network.lapis.cloud.server.governance.session

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.MeetingPreparationNoteDto
import network.lapis.cloud.shared.domain.MeetingPreparationNotesDto
import network.lapis.cloud.shared.domain.PREPARATION_NOTE_MAX_LENGTH
import network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.387 -- process-wide limiters (top level: the RPC service is constructed anew for every call). Keyed by actor, checked AFTER authentication. */
internal val PREPARATION_NOTE_READ_RATE_LIMITER = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
internal val PREPARATION_NOTE_WRITE_RATE_LIMITER = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

/** The most a client may send before sanitising (a generous multiple of the limit; protects the sanitiser from a huge string). */
private const val RAW_INPUT_FACTOR = 4

/**
 * V1.9.387 "Vorbereitungsnotizen" -- the two operations behind the preparation-note methods of `IProtocolDraftService`. The RPC service only
 * delegates here.
 *
 * **Access.** ONLY the chair and the minute taker of the Sitzung ([MeetingPreparationNoteAccess]); everybody else gets the same
 * [NotFoundException] as for an unknown id, raised before the note table or an agenda item is read.
 *
 * **Concurrency.** A save locks the Sitzung row `FOR UPDATE` first (so all writes of one Sitzung are serialised), then reads the agenda item
 * (read only), then the note row. A stale save is an ordinary answer, not an exception. Deleting and re-creating a note returns to version 0/1,
 * so a very old client could overwrite after such a cycle; that ABA case is harmless (the author would overwrite his or her own note).
 *
 * **Privacy.** There is NO audit entry (even an administrator must not learn that a note exists, how long it is or when it changed) and no
 * log line, exception message or metric carries a text, a length or an agenda item title. Rejections are plain, text-free messages.
 */
internal class MeetingPreparationNoteOperations(
    private val readLimiter: FederationInboxRateLimiter = PREPARATION_NOTE_READ_RATE_LIMITER,
    private val writeLimiter: FederationInboxRateLimiter = PREPARATION_NOTE_WRITE_RATE_LIMITER,
) {
    fun list(
        current: CurrentMember,
        meetingId: String,
    ): MeetingPreparationNotesDto {
        val id = parseId(meetingId)
        requireWithinRate(limiter = readLimiter, current = current)
        return transaction {
            val meeting = MeetingPreparationNoteAccess.requireNoteMeeting(current = current, meetingId = id, lock = false)
            MeetingPreparationNotesDto(
                meetingId = id.toString(),
                writable = MeetingPreparationNoteAccess.isWritable(meeting),
                notes = MeetingPreparationNoteStore.listForMeetingInTx(id).map { it.toDto() },
            )
        }
    }

    fun save(
        current: CurrentMember,
        meetingId: String,
        agendaItemId: String,
        expectedVersion: Long,
        body: String,
    ): PreparationNoteSaveResultDto {
        val id = parseId(meetingId)
        val itemId = parseId(agendaItemId)
        requireWithinRate(limiter = writeLimiter, current = current)
        if (expectedVersion < 0) throw BadRequestException("invalid version")
        if (body.length > PREPARATION_NOTE_MAX_LENGTH * RAW_INPUT_FACTOR) throw BadRequestException("text too long")
        return transaction {
            // 1. the Sitzung row (locked) and the right -- before anything else is read
            val meeting = MeetingPreparationNoteAccess.requireNoteMeeting(current = current, meetingId = id, lock = true)
            // 2. the agenda item, only now: an unauthorised caller can never probe agenda item ids
            requireItemOfMeeting(itemId = itemId, meetingId = id)
            if (!MeetingPreparationNoteAccess.isWritable(meeting)) {
                throw ConflictException("Die Sitzung ist beendet. Die Notiz ist nur noch lesbar.")
            }
            val text = sanitizeProtocolText(body)
            // 3. the length is checked BEFORE any row is written: no constraint error carrying the text can arise
            if (protocolCharCount(text) > PREPARATION_NOTE_MAX_LENGTH) throw BadRequestException("text too long")
            write(
                current = current,
                meetingId = id,
                itemId = itemId,
                expectedVersion = expectedVersion,
                text = text,
                existing = MeetingPreparationNoteStore.rowForItemInTx(itemId),
            )
        }
    }

    private fun write(
        current: CurrentMember,
        meetingId: Uuid,
        itemId: Uuid,
        expectedVersion: Long,
        text: String,
        existing: ResultRow?,
    ): PreparationNoteSaveResultDto {
        if (existing == null) {
            // No note yet: only "I saw none" (version 0) is current.
            if (expectedVersion !=
                0L
            ) {
                return PreparationNoteSaveResultDto(saved = false, version = 0, currentBody = "", currentUpdatedAt = null)
            }
            if (text.isEmpty()) return PreparationNoteSaveResultDto(saved = true, version = 0)
            val inserted =
                MeetingPreparationNoteStore.insertFirstInTx(
                    meetingId = meetingId,
                    itemId = itemId,
                    body = text,
                    authorId = current.memberId,
                    now = DbClock.nowLocalDateTime(),
                )
            return if (inserted) {
                PreparationNoteSaveResultDto(
                    saved = true,
                    version = 1,
                )
            } else {
                conflictOf(MeetingPreparationNoteStore.rowForItemInTx(itemId))
            }
        }
        val version = existing[MeetingPreparationNoteTable.version]
        if (version != expectedVersion) return conflictOf(existing)
        val noteId = existing[MeetingPreparationNoteTable.id]
        if (text.isEmpty()) {
            val deleted = MeetingPreparationNoteStore.deleteInTx(id = noteId, expectedVersion = expectedVersion)
            return if (deleted ==
                1
            ) {
                PreparationNoteSaveResultDto(saved = true, version = 0)
            } else {
                conflictOf(MeetingPreparationNoteStore.rowForItemInTx(itemId))
            }
        }
        // Unchanged text: no update and no new version.
        if (existing[MeetingPreparationNoteTable.body] == text) return PreparationNoteSaveResultDto(saved = true, version = version)
        val changed =
            MeetingPreparationNoteStore.updateInTx(
                id = noteId,
                expectedVersion = expectedVersion,
                body = text,
                authorId = current.memberId,
                now = DbClock.nowLocalDateTime(),
            )
        return if (changed == 1) {
            PreparationNoteSaveResultDto(saved = true, version = expectedVersion + 1)
        } else {
            conflictOf(MeetingPreparationNoteStore.rowForItemInTx(itemId))
        }
    }

    private fun conflictOf(row: ResultRow?): PreparationNoteSaveResultDto =
        PreparationNoteSaveResultDto(
            saved = false,
            version = row?.get(MeetingPreparationNoteTable.version) ?: 0L,
            currentBody = row?.get(MeetingPreparationNoteTable.body).orEmpty(),
            currentUpdatedAt = row?.get(MeetingPreparationNoteTable.updatedAt),
        )

    private fun ResultRow.toDto() =
        MeetingPreparationNoteDto(
            agendaItemId = this[MeetingPreparationNoteTable.agendaItemId].toString(),
            body = this[MeetingPreparationNoteTable.body],
            version = this[MeetingPreparationNoteTable.version],
            updatedAt = this[MeetingPreparationNoteTable.updatedAt],
        )

    /** An agenda item of another Sitzung is as unknown as a random id. Read only (no lock on the item). */
    private fun requireItemOfMeeting(
        itemId: Uuid,
        meetingId: Uuid,
    ) {
        val found =
            AgendaItemTable
                .select(AgendaItemTable.id)
                .where { (AgendaItemTable.id eq itemId) and (AgendaItemTable.meetingId eq meetingId) }
                .count() > 0
        if (!found) throw NotFoundException(MeetingSessionAccess.NOT_FOUND_MESSAGE)
    }

    private fun parseId(raw: String): Uuid =
        runCatching { Uuid.parse(raw) }.getOrElse { throw NotFoundException(MeetingSessionAccess.NOT_FOUND_MESSAGE) }

    private fun requireWithinRate(
        limiter: FederationInboxRateLimiter,
        current: CurrentMember,
    ) {
        // Keyed by actor only: a per-meeting key would give every random meetingId a fresh bucket (DoS, map eviction).
        if (!limiter.checkAndRecord("member:${current.memberId}")) {
            throw ConflictException("Zu viele Anfragen -- bitte später erneut versuchen.")
        }
    }
}
