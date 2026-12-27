package network.lapis.cloud.server.mail

/**
 * V1.9.388 -- the wording of the mails around administrator access to private data: a DSGVO export made by an administrator, a full backup
 * export, a restore (and its four-eyes request), and a lock-out of the password confirmation. German = the original wording; the other
 * languages were written by the model and are NOT reviewed by native speakers. Placeholders only through [fillMail].
 */
internal object PrivateDataAccessTexts {
    val dsgvoHeading =
        MailText(
            de = "Auskunft über Ihre Daten erstellt",
            en = "A copy of your data was created",
            es = "Se ha creado una copia de sus datos",
            fr = "Une copie de vos données a été établie",
            it = "È stata creata una copia dei suoi dati",
            nl = "Er is een afschrift van uw gegevens gemaakt",
            pl = "Utworzono zestawienie Pana/Pani danych",
            ru = "Создана выписка о ваших данных",
        )
    val dsgvoBody =
        MailText(
            de =
                "Ein Administrator hat am {when} eine Auskunft über Ihre bei {brand} gespeicherten Daten erstellt. " +
                    "Nachrichteninhalte und private Notizen waren darin nicht enthalten.",
            en =
                "An administrator created a copy of the data {brand} stores about you on {when}. " +
                    "Message contents and private notes were not part of it.",
            es =
                "Un administrador creó el {when} una copia de los datos que {brand} guarda sobre usted. " +
                    "El contenido de los mensajes y las notas privadas no estaban incluidos.",
            fr =
                "Un administrateur a établi le {when} une copie des données que {brand} conserve à votre sujet. " +
                    "Le contenu des messages et les notes privées n'y figuraient pas.",
            it =
                "Un amministratore ha creato il {when} una copia dei dati che {brand} conserva su di lei. " +
                    "I contenuti dei messaggi e le note private non erano inclusi.",
            nl =
                "Een beheerder heeft op {when} een afschrift gemaakt van de gegevens die {brand} over u bewaart. " +
                    "Berichtinhoud en privénotities waren daar niet in opgenomen.",
            pl =
                "Administrator utworzył {when} zestawienie danych, które {brand} przechowuje na Pana/Pani temat. " +
                    "Treść wiadomości i prywatne notatki nie były w nim zawarte.",
            ru =
                "Администратор создал {when} выписку о данных, которые {brand} хранит о вас. " +
                    "Содержимое сообщений и личные заметки в неё не входили.",
        )
    val backupHeading =
        MailText(
            de = "Vollbackup der Organisationsdaten exportiert",
            en = "Full backup of the organization data exported",
            es = "Copia de seguridad completa de los datos exportada",
            fr = "Sauvegarde complète des données exportée",
            it = "Backup completo dei dati esportato",
            nl = "Volledige back-up van de gegevens geëxporteerd",
            pl = "Wyeksportowano pełną kopię zapasową danych",
            ru = "Выполнен экспорт полной резервной копии данных",
        )
    val backupBody =
        MailText(
            de =
                "{actor} hat am {when} ein Vollbackup der Organisationsdaten exportiert ({outcome}). Private " +
                    "Texte sind darin verschlüsselt.",
            en = "{actor} exported a full backup of the organization data on {when} ({outcome}). Private texts are encrypted in it.",
            es = "{actor} exportó el {when} una copia de seguridad completa de los datos ({outcome}). Los textos privados van cifrados.",
            fr = "{actor} a exporté le {when} une sauvegarde complète des données ({outcome}). Les textes privés y sont chiffrés.",
            it = "{actor} ha esportato il {when} un backup completo dei dati ({outcome}). I testi privati sono cifrati.",
            nl = "{actor} heeft op {when} een volledige back-up van de gegevens geëxporteerd ({outcome}). Privéteksten zijn versleuteld.",
            pl = "{actor} wyeksportował(a) {when} pełną kopię zapasową danych ({outcome}). Prywatne teksty są w niej zaszyfrowane.",
            ru = "{actor} экспортировал(а) {when} полную резервную копию данных ({outcome}). Личные тексты в ней зашифрованы.",
        )
    val backupOmittedBody =
        MailText(
            de =
                "{actor} hat am {when} ein Backup der Organisationsdaten ohne private Inhalte exportiert ({outcome}). Private " +
                    "Texte und Anhänge sind darin nicht enthalten.",
            en =
                "{actor} exported a backup of the organization data without private content on {when} ({outcome}). Private texts " +
                    "and attachments are not in it.",
            es =
                "{actor} exportó el {when} una copia de seguridad de los datos sin contenido privado ({outcome}). Los textos " +
                    "y archivos adjuntos privados no están incluidos.",
            fr =
                "{actor} a exporté le {when} une sauvegarde des données sans contenu privé ({outcome}). Les textes privés " +
                    "et les pièces jointes n'y figurent pas.",
            it =
                "{actor} ha esportato il {when} un backup dei dati senza contenuti privati ({outcome}). I testi privati " +
                    "e gli allegati non sono inclusi.",
            nl =
                "{actor} heeft op {when} een back-up van de gegevens zonder privé-inhoud geëxporteerd ({outcome}). Privéteksten " +
                    "en bijlagen zijn er niet in opgenomen.",
            pl =
                "{actor} wyeksportował(a) {when} kopię zapasową danych bez treści prywatnych ({outcome}). Prywatne teksty " +
                    "i załączniki nie są w niej zawarte.",
            ru =
                "{actor} экспортировал(а) {when} резервную копию данных без личного содержимого ({outcome}). Личные тексты " +
                    "и вложения в неё не входят.",
        )
    val restoreHeading =
        MailText(
            de = "Wiederherstellung einer Sicherung",
            en = "Restore of a backup",
            es = "Restauración de una copia de seguridad",
            fr = "Restauration d'une sauvegarde",
            it = "Ripristino di un backup",
            nl = "Herstel van een back-up",
            pl = "Przywracanie kopii zapasowej",
            ru = "Восстановление из резервной копии",
        )
    val restoreBody =
        MailText(
            de = "Am {when} wurde durch {actor} eine Wiederherstellung ausgeführt ({outcome}).",
            en = "On {when}, {actor} carried out a restore ({outcome}).",
            es = "El {when}, {actor} ejecutó una restauración ({outcome}).",
            fr = "Le {when}, {actor} a exécuté une restauration ({outcome}).",
            it = "Il {when}, {actor} ha eseguito un ripristino ({outcome}).",
            nl = "Op {when} heeft {actor} een herstel uitgevoerd ({outcome}).",
            pl = "W dniu {when} {actor} wykonał(a) przywracanie ({outcome}).",
            ru = "{when} {actor} выполнил(а) восстановление ({outcome}).",
        )
    val approvalHeading =
        MailText(
            de = "Antrag auf Wiederherstellung einer Sicherung",
            en = "Request to restore a backup",
            es = "Solicitud de restauración de una copia de seguridad",
            fr = "Demande de restauration d'une sauvegarde",
            it = "Richiesta di ripristino di un backup",
            nl = "Verzoek om een back-up te herstellen",
            pl = "Wniosek o przywrócenie kopii zapasowej",
            ru = "Запрос на восстановление из резервной копии",
        )
    val approvalBody =
        MailText(
            de =
                "{actor} hat am {when} die Wiederherstellung einer Sicherung {event}. Eine Wiederherstellung " +
                    "überschreibt die gesamten Daten der Instanz.",
            en = "On {when}, {actor} {event} the restore of a backup. A restore overwrites all data of the instance.",
            es =
                "El {when}, {actor} {event} la restauración de una copia de seguridad. Una restauración " +
                    "sobrescribe todos los datos de la instancia.",
            fr = "Le {when}, {actor} {event} la restauration d'une sauvegarde. Une restauration écrase toutes les données de l'instance.",
            it = "Il {when}, {actor} {event} il ripristino di un backup. Un ripristino sovrascrive tutti i dati dell'istanza.",
            nl = "Op {when} heeft {actor} het herstel van een back-up {event}. Een herstel overschrijft alle gegevens van de instantie.",
            pl = "W dniu {when} {actor} {event} przywrócenie kopii zapasowej. Przywrócenie nadpisuje wszystkie dane instancji.",
            ru = "{when} {actor} {event} восстановление из резервной копии. Восстановление перезаписывает все данные экземпляра.",
        )
    val lockoutHeading =
        MailText(
            de = "Passwort-Bestätigung gesperrt",
            en = "Password confirmation locked",
            es = "Confirmación de contraseña bloqueada",
            fr = "Confirmation par mot de passe verrouillée",
            it = "Conferma con password bloccata",
            nl = "Wachtwoordbevestiging geblokkeerd",
            pl = "Potwierdzanie hasłem zablokowane",
            ru = "Подтверждение паролем заблокировано",
        )
    val lockoutBody =
        MailText(
            de =
                "Für {actor} wurde die Passwort-Bestätigung für folgenreiche Verwaltungsfunktionen am {when} " +
                    "nach mehreren Fehlversuchen gesperrt.",
            en =
                "The password confirmation for consequential administration functions of {actor} was locked on {when} " +
                    "after several failed attempts.",
            es =
                "La confirmación de contraseña de {actor} para las funciones de administración de gran alcance se bloqueó el " +
                    "{when} tras varios intentos fallidos.",
            fr =
                "La confirmation par mot de passe de {actor} pour les fonctions d'administration sensibles a été verrouillée " +
                    "le {when} après plusieurs échecs.",
            it =
                "La conferma con password di {actor} per le funzioni di amministrazione rilevanti è stata bloccata il {when} " +
                    "dopo diversi tentativi falliti.",
            nl =
                "De wachtwoordbevestiging van {actor} voor ingrijpende beheerfuncties is op {when} geblokkeerd na meerdere " +
                    "mislukte pogingen.",
            pl =
                "Potwierdzanie hasłem dla istotnych funkcji administracyjnych użytkownika {actor} zablokowano {when} po kilku " +
                    "nieudanych próbach.",
            ru =
                "Подтверждение паролем для ответственных административных функций у {actor} заблокировано {when} после " +
                    "нескольких неудачных попыток.",
        )
    val outcomeOk =
        MailText(
            de = "erfolgreich",
            en = "successful",
            es = "con éxito",
            fr = "réussie",
            it = "riuscito",
            nl = "geslaagd",
            pl = "zakończone powodzeniem",
            ru = "успешно",
        )
    val outcomeFailed =
        MailText(
            de = "mit Fehler abgebrochen",
            en = "aborted with an error",
            es = "interrumpido con error",
            fr = "interrompue avec une erreur",
            it = "interrotto con errore",
            nl = "afgebroken met een fout",
            pl = "przerwane z błędem",
            ru = "прервано с ошибкой",
        )
    val eventRequested =
        MailText(
            de = "beantragt",
            en = "requested",
            es = "solicitó",
            fr = "a demandé",
            it = "ha richiesto",
            nl = "aangevraagd",
            pl = "zażądał(a)",
            ru = "запросил(а)",
        )
    val eventApproved =
        MailText(
            de = "freigegeben",
            en = "approved",
            es = "aprobó",
            fr = "a approuvé",
            it = "ha approvato",
            nl = "goedgekeurd",
            pl = "zatwierdził(a)",
            ru = "одобрил(а)",
        )
    val eventRejected =
        MailText(
            de = "abgelehnt",
            en = "rejected",
            es = "rechazó",
            fr = "a rejeté",
            it = "ha rifiutato",
            nl = "afgewezen",
            pl = "odrzucił(a)",
            ru = "отклонил(а)",
        )
}
