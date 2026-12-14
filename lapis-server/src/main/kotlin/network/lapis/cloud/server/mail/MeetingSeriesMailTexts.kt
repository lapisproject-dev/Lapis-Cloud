package network.lapis.cloud.server.mail

/**
 * V1.9.372 -- the wording of the reminder "the invitation to a Sitzung of a series is due" in the eight supported languages.
 *
 * Placeholders are plain `{brand}` / `{committee}` / `{when}` / `{deadline}` tokens replaced in ONE pass by [fillMeetingSeries]: a value that itself
 * contains a token (a committee name is free text) is not expanded again. The German texts are the source; the other translations were written by
 * the model and are NOT reviewed by native speakers. No agenda, no names of persons.
 */
internal data class MeetingInvitationReminderTexts(
    val subject: String,
    val heading: String,
    val p1: String,
    val deadlineFuture: String,
    val deadlinePast: String,
    val p3: String,
    val linkLabel: String,
) {
    companion object {
        fun forLanguage(language: String?): MeetingInvitationReminderTexts = ALL.getValue(MembershipDecisionTexts.normalize(language))

        private val ALL: Map<String, MeetingInvitationReminderTexts> =
            mapOf(
                "de" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: Einladung zur Sitzung ist fällig",
                        heading = "Einladung zur Sitzung ist fällig",
                        p1 =
                            "Für die Sitzung des Gremiums „{committee}“" +
                                " am {when} ist noch nicht vermerkt, dass die Einladung versandt wurde.",
                        deadlineFuture = "Die Ladungsfrist endet am {deadline}.",
                        deadlinePast = "Die Ladungsfrist ist am {deadline} abgelaufen.",
                        p3 = "Bitte vermerken Sie den Versand der Einladung auf der Sitzungsseite.",
                        linkLabel = "Sitzung öffnen",
                    ),
                "en" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: Invitation to a meeting is due",
                        heading = "Invitation to a meeting is due",
                        p1 =
                            "For the meeting of the committee \"{committee}\"" +
                                " on {when}, it has not yet been recorded that the invitation was sent.",
                        deadlineFuture = "The notice period ends on {deadline}.",
                        deadlinePast = "The notice period expired on {deadline}.",
                        p3 = "Please record the dispatch of the invitation on the meeting page.",
                        linkLabel = "Open the meeting",
                    ),
                "es" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: La convocatoria a la reunión está pendiente",
                        heading = "La convocatoria a la reunión está pendiente",
                        p1 = "Para la reunión del órgano «{committee}» del {when} aún no consta que se haya enviado la convocatoria.",
                        deadlineFuture = "El plazo de convocatoria termina el {deadline}.",
                        deadlinePast = "El plazo de convocatoria expiró el {deadline}.",
                        p3 = "Registre el envío de la convocatoria en la página de la reunión.",
                        linkLabel = "Abrir la reunión",
                    ),
                "fr" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand} : La convocation à la réunion est due",
                        heading = "La convocation à la réunion est due",
                        p1 =
                            "Pour la réunion de l'organe « {committee} » du {when}," +
                                " l'envoi de la convocation n'est pas encore enregistré.",
                        deadlineFuture = "Le délai de convocation se termine le {deadline}.",
                        deadlinePast = "Le délai de convocation a expiré le {deadline}.",
                        p3 = "Veuillez enregistrer l'envoi de la convocation sur la page de la réunion.",
                        linkLabel = "Ouvrir la réunion",
                    ),
                "it" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: La convocazione alla riunione è dovuta",
                        heading = "La convocazione alla riunione è dovuta",
                        p1 =
                            "Per la riunione dell'organo «{committee}» del {when} no" +
                                "n risulta ancora registrato l'invio della convocazione.",
                        deadlineFuture = "Il termine di convocazione scade il {deadline}.",
                        deadlinePast = "Il termine di convocazione è scaduto il {deadline}.",
                        p3 = "Registri l'invio della convocazione nella pagina della riunione.",
                        linkLabel = "Apri la riunione",
                    ),
                "nl" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: De uitnodiging voor de vergadering is aan de orde",
                        heading = "De uitnodiging voor de vergadering is aan de orde",
                        p1 =
                            "Voor de vergadering van het orgaan \"{committee}\" op {whe" +
                                "n} is nog niet vastgelegd dat de uitnodiging is verzonden.",
                        deadlineFuture = "De oproepingstermijn eindigt op {deadline}.",
                        deadlinePast = "De oproepingstermijn is verstreken op {deadline}.",
                        p3 = "Leg de verzending van de uitnodiging vast op de vergaderpagina.",
                        linkLabel = "Vergadering openen",
                    ),
                "pl" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: Zaproszenie na posiedzenie jest należne",
                        heading = "Zaproszenie na posiedzenie jest należne",
                        p1 = "Dla posiedzenia organu „{committee}” w dniu {when} nie odnotowano jeszcze wysłania zaproszenia.",
                        deadlineFuture = "Termin zawiadomienia upływa {deadline}.",
                        deadlinePast = "Termin zawiadomienia upłynął {deadline}.",
                        p3 = "Proszę odnotować wysłanie zaproszenia na stronie posiedzenia.",
                        linkLabel = "Otwórz posiedzenie",
                    ),
                "ru" to
                    MeetingInvitationReminderTexts(
                        subject = "{brand}: Пора разослать приглашение на заседание",
                        heading = "Пора разослать приглашение на заседание",
                        p1 = "Для заседания органа «{committee}» {when} ещё не отмечено, что приглашение отправлено.",
                        deadlineFuture = "Срок уведомления истекает {deadline}.",
                        deadlinePast = "Срок уведомления истёк {deadline}.",
                        p3 = "Отметьте отправку приглашения на странице заседания.",
                        linkLabel = "Открыть заседание",
                    ),
            )
    }
}

private val TOKEN = Regex("\\{(brand|committee|when|deadline)}")

/** Replaces `{brand}`/`{committee}`/`{when}`/`{deadline}` in ONE pass: a value containing a token is not expanded again. */
internal fun fillMeetingSeries(
    template: String,
    values: Map<String, String>,
): String = TOKEN.replace(template) { m -> values[m.groupValues[1]] ?: m.value }
