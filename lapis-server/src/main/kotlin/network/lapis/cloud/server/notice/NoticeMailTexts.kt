package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.governance.deadline.DecisionKind

/**
 * V1.9.396 -- wording of the notice mails (German and English; every other mail language reads English, like the invitation mail). Free
 * text (titles, shift descriptions, places, agenda titles) goes through [clean]: no control characters and no line breaks, so nothing can
 * reach a header line. NEVER part of a mail: options, candidates, interim results or who has taken part.
 */
internal object NoticeMailTexts {
    private const val MAX_FRAGMENT = 120
    private const val MAX_SUBJECT = 160
    private const val MAX_AGENDA = 40

    data class Rendered(
        val subject: String,
        val body: String,
    )

    fun clean(
        value: String,
        max: Int = MAX_FRAGMENT,
    ): String =
        value
            .map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(max)

    private fun german(language: String) = language.trim().lowercase() == "de"

    private fun time(
        at: LocalDateTime,
        zone: String,
        german: Boolean,
    ): String =
        if (german) {
            "%02d.%02d.%04d, %02d:%02d Uhr (%s)".format(at.day, at.month.ordinal + 1, at.year, at.hour, at.minute, zone)
        } else {
            "%04d-%02d-%02d %02d:%02d (%s)".format(at.year, at.month.ordinal + 1, at.day, at.hour, at.minute, zone)
        }

    private fun footer(german: Boolean) =
        if (german) {
            "Benachrichtigungen ändern Sie unter Einstellungen > Benachrichtigungen."
        } else {
            "You can change your notifications under Settings > Notifications."
        }

    private fun subjectOf(value: String) = clean(value = value, max = MAX_SUBJECT)

    fun decision(
        language: String,
        reminder: Boolean,
        kind: DecisionKind,
        organization: String,
        committee: String,
        title: String,
        closesAt: LocalDateTime?,
        zone: String,
        link: String,
    ): Rendered {
        val de = german(language)
        val what =
            when (kind) {
                DecisionKind.VOTE -> if (de) "Abstimmung" else "vote"
                DecisionKind.ELECTION -> if (de) "Wahl" else "election"
                DecisionKind.CONSENSUS -> if (de) "Konsensierung" else "consensus round"
            }
        val cleanTitle = clean(value = title)
        val deadline = closesAt?.let { time(at = it, zone = zone, german = de) }
        val subject =
            when {
                reminder && de -> "Erinnerung: $cleanTitle endet am $deadline"
                reminder -> "Reminder: $cleanTitle ends on $deadline"
                de -> "Neue $what: $cleanTitle"
                else -> "New $what: $cleanTitle"
            }
        val body =
            listOf(
                clean(value = organization),
                (if (de) "Art: " else "Type: ") + what,
                (if (de) "Gremium: " else "Committee: ") + clean(value = committee),
                (if (de) "Titel: " else "Title: ") + cleanTitle,
                (if (de) "Frist: " else "Deadline: ") + (deadline ?: if (de) "ohne Frist" else "no deadline"),
                (if (de) "Zur Abstimmung (Anmeldung erforderlich): " else "Open (sign-in required): ") + link,
                footer(de),
            ).joinToString("\n\n")
        return Rendered(subject = subjectOf(subject), body = body)
    }

    fun meeting(
        language: String,
        organization: String,
        title: String,
        startsAt: LocalDateTime,
        zone: String,
        place: String?,
        agenda: List<String>,
        link: String,
    ): Rendered {
        val de = german(language)
        val cleanTitle = clean(value = title)
        val parts =
            mutableListOf(
                clean(value = organization),
                (if (de) "Sitzung: " else "Meeting: ") + cleanTitle,
                (if (de) "Zeit: " else "Time: ") + time(at = startsAt, zone = zone, german = de),
            )
        place?.takeIf { it.isNotBlank() }?.let { parts += (if (de) "Ort: " else "Place: ") + clean(value = it) }
        if (agenda.isNotEmpty()) {
            parts += (if (de) "Tagesordnung:\n" else "Agenda:\n") + agenda.take(MAX_AGENDA).joinToString("\n") { "- " + clean(value = it) }
        }
        parts += (if (de) "Zur Sitzung (Anmeldung erforderlich): " else "Open (sign-in required): ") + link
        parts += footer(de)
        return Rendered(
            subject = subjectOf((if (de) "Erinnerung: Sitzung " else "Reminder: meeting ") + cleanTitle),
            body = parts.joinToString("\n\n"),
        )
    }

    fun event(
        language: String,
        organization: String,
        title: String,
        startsAt: LocalDateTime,
        zone: String,
        place: String?,
        link: String?,
        guest: Boolean,
        shiftDescription: String? = null,
    ): Rendered {
        val de = german(language)
        val cleanTitle = clean(value = title)
        val parts =
            mutableListOf(
                clean(value = organization),
                (if (de) "Veranstaltung: " else "Event: ") + cleanTitle,
            )
        shiftDescription?.let { parts += (if (de) "Schicht: " else "Shift: ") + clean(value = it) }
        parts += (if (de) "Zeit: " else "Time: ") + time(at = startsAt, zone = zone, german = de)
        place?.takeIf { it.isNotBlank() }?.let { parts += (if (de) "Ort: " else "Place: ") + clean(value = it) }
        link?.let { parts += (if (de) "Link: " else "Link: ") + it }
        // A guest has no settings page.
        if (!guest) parts += footer(de)
        val prefix =
            if (shiftDescription != null) {
                if (de) "Erinnerung: Ihre Schicht bei " else "Reminder: your shift at "
            } else {
                if (de) "Erinnerung: " else "Reminder: "
            }
        return Rendered(subject = subjectOf(prefix + cleanTitle), body = parts.joinToString("\n\n"))
    }
}
