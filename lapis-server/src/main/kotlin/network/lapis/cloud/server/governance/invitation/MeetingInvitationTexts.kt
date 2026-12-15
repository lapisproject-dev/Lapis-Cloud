package network.lapis.cloud.server.governance.invitation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind

/**
 * V1.9.374 -- the wording of the invitation mail, frozen into the dispatch at the moment of dispatch (every recipient gets exactly the preview
 * the sender saw). German is the source; English is the fallback of every other language: the translations into the remaining six mail languages
 * are NOT written yet. Free text of the Sitzung (title, place, committee name, agenda) goes through [clean]: no control characters, bounded.
 */
internal object MeetingInvitationTexts {
    const val MAX_SUBJECT = 160
    private const val MAX_FRAGMENT = 80
    private const val MAX_AGENDA_ITEMS = 40

    data class Content(
        val committeeName: String,
        val title: String,
        val scheduledAt: LocalDateTime,
        val location: String?,
        val format: MeetingFormat,
        val agenda: List<String>,
        val link: String,
        /** V1.9.375 -- repeat Sitzung after a failed quorum: the invitation states the lowered quorum the statute allows. */
        val quorumRelief: Boolean = false,
    )

    fun clean(
        value: String,
        max: Int = MAX_FRAGMENT,
    ): String =
        value
            .map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(max)

    private fun isGerman(language: String) = language.trim().lowercase() == "de"

    private fun renderWhen(
        at: LocalDateTime,
        german: Boolean,
    ): String =
        if (german) {
            "%02d.%02d.%04d, %02d:%02d Uhr".format(at.day, at.month.ordinal + 1, at.year, at.hour, at.minute)
        } else {
            "%04d-%02d-%02d %02d:%02d".format(at.year, at.month.ordinal + 1, at.day, at.hour, at.minute)
        }

    private fun formatLabel(
        format: MeetingFormat,
        german: Boolean,
    ): String =
        when (format) {
            MeetingFormat.IN_PERSON -> if (german) "Präsenz" else "in person"
            MeetingFormat.ONLINE -> if (german) "online" else "online"
            MeetingFormat.HYBRID -> if (german) "hybrid" else "hybrid"
        }

    fun subject(
        kind: MeetingInvitationDispatchKind,
        content: Content,
        language: String,
    ): String {
        val german = isGerman(language)
        val title = clean(value = content.title)
        val whenText = renderWhen(at = content.scheduledAt, german = german)
        val raw =
            when (kind) {
                MeetingInvitationDispatchKind.INITIAL -> if (german) "Einladung: $title, $whenText" else "Invitation: $title, $whenText"
                MeetingInvitationDispatchKind.UPDATE -> if (german) "Änderung: $title, $whenText" else "Update: $title, $whenText"
            }
        return raw.take(MAX_SUBJECT)
    }

    fun body(
        kind: MeetingInvitationDispatchKind,
        content: Content,
        language: String,
    ): String {
        val german = isGerman(language)
        val committee = clean(value = content.committeeName)
        val place = content.location?.let { clean(value = it, max = 300) }?.takeIf { it.isNotEmpty() }
        return buildString {
            append(
                when (kind) {
                    MeetingInvitationDispatchKind.INITIAL ->
                        if (german) {
                            "Sie sind zur Sitzung des Gremiums „$committee“ eingeladen."
                        } else {
                            "You are invited to the meeting of \"$committee\"."
                        }
                    MeetingInvitationDispatchKind.UPDATE ->
                        if (german) {
                            "Die Sitzung des Gremiums „$committee“ wurde geändert. Es gelten die folgenden Angaben."
                        } else {
                            "The meeting of \"$committee\" has changed. The following details apply."
                        }
                },
            ).append("\n\n")
            append(if (german) "Thema: " else "Subject: ").append(clean(value = content.title, max = 300)).append('\n')
            append(if (german) "Termin: " else "Date: ").append(renderWhen(at = content.scheduledAt, german = german)).append('\n')
            append(if (german) "Form: " else "Format: ").append(formatLabel(format = content.format, german = german)).append('\n')
            if (place != null) append(if (german) "Ort: " else "Place: ").append(place).append('\n')
            if (content.agenda.isNotEmpty()) {
                append('\n').append(if (german) "Tagesordnung:" else "Agenda:").append('\n')
                content.agenda.take(MAX_AGENDA_ITEMS).forEachIndexed { index, item ->
                    append(index + 1).append(". ").append(clean(value = item, max = 200)).append('\n')
                }
            }
            if (content.quorumRelief) {
                append('\n')
                append(
                    if (german) {
                        "Hinweis: Dies ist die Wiederholung einer nicht beschlussfähigen Sitzung. " +
                            "Die Sitzung ist nach Maßgabe der Satzung ohne Rücksicht auf die Zahl der Erschienenen beschlussfähig."
                    } else {
                        "Note: This is the repeat of a meeting that lacked a quorum. " +
                            "As provided by the statutes, this meeting has a quorum regardless of the number of attendees."
                    },
                ).append('\n')
            }
            append('\n').append(if (german) "Zur Sitzung: " else "To the meeting: ").append(content.link).append('\n')
        }
    }
}
