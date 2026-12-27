package network.lapis.cloud.server.pdf

/**
 * V1.9.240 -- the fixed texts of the Protokoll PDF, behind STABLE KEYS. Server PDFs are German only (like every other server PDF, see
 * [EinladungPdfGenerator]); there is no server-side gettext. The keys and the `lang` parameter are the hook for the "language of the template per
 * organisation" of the concept: a second language is a second table, no generator code changes. Unknown language falls back to German.
 */
internal object ProtocolPdfTexts {
    const val TITLE = "protocol.title"
    const val VERSION = "protocol.version"
    const val CORRECTION_HEADING = "protocol.correction"
    const val DATE = "protocol.date"
    const val LOCATION = "protocol.location"
    const val CHAIR = "protocol.chair"
    const val MINUTE_TAKER = "protocol.minuteTaker"
    const val ATTENDANCE = "protocol.attendance"
    const val PRESENT = "protocol.present"
    const val EXCUSED = "protocol.excused"
    const val ABSENT = "protocol.absent"
    const val REPRESENTED = "protocol.represented"
    const val GUESTS = "protocol.guests"
    const val NONE = "protocol.none"
    const val QUORUM = "protocol.quorum"
    const val QUORUM_OVERRIDDEN = "protocol.quorumOverridden"
    const val ITEM = "protocol.item"
    const val NO_COURSE = "protocol.noCourse"
    const val RESOLUTION = "protocol.resolution"
    const val FIGURES = "protocol.figures"
    const val FIGURES_WITHHELD = "protocol.figuresWithheld"
    const val SECRET_BALLOT = "protocol.secretBallot"
    const val STATUS_ADOPTED = "protocol.statusAdopted"
    const val STATUS_REJECTED = "protocol.statusRejected"
    const val STATUS_POSTPONED = "protocol.statusPostponed"
    const val TASKS = "protocol.tasks"
    const val TASK_DUE = "protocol.taskDue"
    const val APPROVAL = "protocol.approval"
    const val APPROVAL_APPROVED = "protocol.approvalApproved"
    const val APPROVAL_CORRECTIONS = "protocol.approvalCorrections"
    const val APPROVAL_REJECTED = "protocol.approvalRejected"
    const val UNASSIGNED = "protocol.unassigned"
    const val CONFIRMED_BY = "protocol.confirmedBy"
    const val ROLE_LEAD = "protocol.roleLead"
    const val ROLE_MINUTES = "protocol.roleMinutes"
    const val ROLE_BOTH = "protocol.roleBoth"
    const val MINUTES_VACANT = "protocol.minutesVacant"
    const val CHECKSUM = "protocol.checksum"
    const val DISCLAIMER = "protocol.disclaimer"

    const val WR_TITLE = "written.title"
    const val WR_RULE_UNANIMOUS = "written.ruleUnanimous"
    const val WR_RULE_ALL_VOTE = "written.ruleAllVote"
    const val WR_MAJORITY_SIMPLE = "written.majoritySimple"
    const val WR_MAJORITY_TWO_THIRDS = "written.majorityTwoThirds"
    const val WR_MAJORITY_THREE_QUARTERS = "written.majorityThreeQuarters"
    const val WR_STARTED = "written.started"
    const val WR_DEADLINE = "written.deadline"
    const val WR_CIRCLE = "written.circle"
    const val WR_RESULT = "written.result"
    const val WR_NOT_REACHED = "written.notReached"
    const val WR_REASON_REFUSED = "written.reasonRefused"
    const val WR_REASON_DEADLINE = "written.reasonDeadline"
    const val WR_REASON_CHANGED = "written.reasonChanged"
    const val WR_FIGURES = "written.figures"
    const val WR_DISCLAIMER = "written.disclaimer"
    const val PROXIES = "protocol.proxies"
    const val PROXY_LINE = "protocol.proxyLine"
    const val PROXY_PORTAL = "protocol.proxyPortal"
    const val PROXY_PAPER = "protocol.proxyPaper"
    const val PROXY_WAITING = "protocol.proxyWaiting"
    const val PROXY_ACTIVE = "protocol.proxyActive"
    const val PROXY_NOT_ADMITTED = "protocol.proxyNotAdmitted"
    const val PROXY_REVOKED = "protocol.proxyRevoked"
    const val PROXY_ENDED = "protocol.proxyEnded"
    const val PROXY_VOTES = "protocol.proxyVotes"

    private val de =
        mapOf(
            TITLE to "Protokoll",
            VERSION to "Fassung",
            CORRECTION_HEADING to "Korrekturvermerk",
            DATE to "Termin",
            LOCATION to "Ort",
            CHAIR to "Sitzungsleitung",
            MINUTE_TAKER to "Protokollführung",
            ATTENDANCE to "Anwesenheit",
            PRESENT to "Anwesend",
            EXCUSED to "Entschuldigt",
            ABSENT to "Unentschuldigt abwesend",
            REPRESENTED to "Vertreten",
            GUESTS to "Gäste",
            NONE to "keine",
            QUORUM to "Beschlussfähigkeit",
            QUORUM_OVERRIDDEN to "ausdrücklich festgestellt",
            ITEM to "TOP",
            NO_COURSE to "(kein Verlauf festgehalten)",
            RESOLUTION to "Beschluss",
            FIGURES to "Ja %1, Nein %2, Enthaltungen %3",
            FIGURES_WITHHELD to "Ergebnis zurückgehalten (zu wenige Stimmen)",
            SECRET_BALLOT to "geheime Abstimmung",
            STATUS_ADOPTED to "angenommen",
            STATUS_REJECTED to "abgelehnt",
            STATUS_POSTPONED to "vertagt",
            TASKS to "Aufgaben",
            TASK_DUE to "bis %1",
            APPROVAL to "Genehmigung des Protokolls der Sitzung vom %1",
            APPROVAL_APPROVED to "genehmigt",
            APPROVAL_CORRECTIONS to "mit Korrekturen genehmigt",
            APPROVAL_REJECTED to "nicht genehmigt",
            UNASSIGNED to "Beschlüsse ohne Tagesordnungspunkt",
            CONFIRMED_BY to "Digital bestätigt von",
            ROLE_LEAD to "Sitzungsleitung",
            ROLE_MINUTES to "Protokollführung",
            ROLE_BOTH to "als Sitzungsleitung und Protokollführung",
            MINUTES_VACANT to "Protokollführung: nicht besetzt",
            CHECKSUM to "Prüfsumme (SHA-256):",
            DISCLAIMER to "Einfache elektronische Bestätigung in Lapis Cloud, keine qualifizierte Signatur.",
            WR_TITLE to "Umlaufbeschluss",
            WR_RULE_UNANIMOUS to "Regel: Zustimmung aller Mitglieder des festgeschriebenen Kreises",
            WR_RULE_ALL_VOTE to "Regel: alle stimmen ab, dann entscheidet die %1 der Ja- und Nein-Stimmen",
            WR_MAJORITY_SIMPLE to "einfache Mehrheit",
            WR_MAJORITY_TWO_THIRDS to "Zweidrittelmehrheit",
            WR_MAJORITY_THREE_QUARTERS to "Dreiviertelmehrheit",
            WR_STARTED to "Gestartet",
            WR_DEADLINE to "Frist",
            WR_CIRCLE to "Kreis: %1 Mitglieder, festgeschrieben am %2",
            WR_RESULT to "Ergebnis",
            WR_NOT_REACHED to "nicht zustande gekommen",
            WR_REASON_REFUSED to "Grund: Nein oder Enthaltung, obwohl die Zustimmung aller nötig ist.",
            WR_REASON_DEADLINE to "Grund: Bei Ablauf der Frist fehlten Stimmen.",
            WR_REASON_CHANGED to "Grund: Der festgeschriebene Kreis hat sich geändert.",
            WR_FIGURES to "Ja %1, Nein %2, Enthaltung %3, keine Stimme %4",
            WR_DISCLAIMER to
                "Ob dieses Verfahren zulässig ist, richtet sich nach der Satzung und dem Gesetz. Dieses Dokument ist keine rechtliche Bewertung.",
            PROXIES to "Stimmrechtsübertragungen",
            PROXY_LINE to "%1 an %2 (%3, %4)",
            PROXY_PORTAL to "im Portal",
            PROXY_PAPER to "schriftlich, vorgelegt am %1",
            PROXY_WAITING to "noch nicht zugelassen",
            PROXY_ACTIVE to "gilt in dieser Sitzung",
            PROXY_NOT_ADMITTED to "nicht zugelassen",
            PROXY_REVOKED to "widerrufen",
            PROXY_ENDED to "mit der Sitzung beendet",
            PROXY_VOTES to "davon %1 übertragene Stimmen",
        )

    private val tables = mapOf("de" to de)

    /** The text for [key] in [lang] (German when unknown); `%1`, `%2`, ... are replaced by [args]. A missing key is the key itself. */
    fun text(
        key: String,
        lang: String = "de",
        vararg args: String,
    ): String {
        var result = (tables[lang] ?: de)[key] ?: de[key] ?: key
        args.forEachIndexed { index, value -> result = result.replace("%${index + 1}", value) }
        return result
    }
}
