package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/** V1.9.387 -- the longest preparation note (UTF-16 units, like the Protokoll text of an agenda item). */
const val PREPARATION_NOTE_MAX_LENGTH = 8000

/**
 * V1.9.387 "Vorbereitungsnotizen" -- the private note of the chair or the minute taker on ONE agenda item. No author name: the only people
 * who can read it are the two roles themselves, and the note carries no personal data of anybody else.
 */
@Serializable
data class MeetingPreparationNoteDto(
    val agendaItemId: String,
    val body: String,
    /** Optimistic-concurrency token: a save names the version it saw (0 = "I saw no note"). */
    val version: Long,
    val updatedAt: LocalDateTime,
)

/** V1.9.387 -- all notes of one Sitzung; items without a note are simply absent. [writable] is false once the Sitzung is held or cancelled. */
@Serializable
data class MeetingPreparationNotesDto(
    val meetingId: String,
    val writable: Boolean,
    val notes: List<MeetingPreparationNoteDto>,
)

/**
 * V1.9.387 -- the answer of a save. A lost race is an ordinary answer (not an exception): [saved] is false and [currentBody] / [currentUpdatedAt]
 * carry the newer text. [version] is the stored version after the call (0 = no note exists).
 */
@Serializable
data class PreparationNoteSaveResultDto(
    val saved: Boolean,
    val version: Long,
    val currentBody: String? = null,
    val currentUpdatedAt: LocalDateTime? = null,
)
