package network.lapis.cloud.server.routes

import kotlinx.html.FlowContent
import kotlinx.html.HEAD
import kotlinx.html.a
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.header
import kotlinx.html.img
import kotlinx.html.link
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.summary
import network.lapis.cloud.server.branding.HEADER_LOGO_KIND
import network.lapis.cloud.server.branding.LogoMode
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.branding.resolveLogo
import network.lapis.cloud.server.branding.urlFor

/**
 * Welle "Einheitlicher Kopfbereich + Sprachumschalter" -- the shared visual chrome (skip-link,
 * branded header, primary nav, language switcher, login CTA) rendered as the FIRST
 * children of `<body class="has-chrome">` on all five unauthenticated, account-less public HTML
 * route families this codebase has ([SocialPublicHtml] `/s`, [PublicTransparencyHtml]
 * `/transparenz`, [PublicLandingHtml] `/`, and, since V1.4.7 "Rechtstexte", [LegalHtml]
 * `/impressum` + `/datenschutz`) and, since V1.9.128, [EventPublicHtml] in its standard mode and, since V1.9.130,
 * [ArticlePublicHtml] in its standard mode. Since V1.9.135 [renderAuthChrome] is a slimmer variant for the account pages
 * ([AuthPageHtml]). Never used by [EmbedHtml]/[EmbedDonationHtml] nor by the `?embed=1` variants of [EventPublicHtml]/[ArticlePublicHtml] -- those keep
 * their own, narrower `<body>` shape unchanged (see `SocialPublicHtmlTest`'s Embed byte-identity
 * regression test).
 *
 * Same five non-negotiable rendering-safety properties [SocialPublicHtml]'s own class KDoc
 * establishes apply here verbatim (escape-only `kotlinx.html` API, no request-time-dependent
 * output, identical output for crawler and human, etc.) -- this file adds NO new bypass of any of
 * them: [branding].title is the one operator-controlled string here, and it already flows through
 * `kotlinx.html`'s ordinary text-node/attribute APIs everywhere it appears (nav wordmark,
 * `alt="..."` on the optional logo).
 */
internal enum class PublicLanguage(
    val code: String,
    val nativeName: String,
) {
    DE("de", "Deutsch"),
    EN("en", "English"),
    FR("fr", "Français"),
    ES("es", "Español"),
    IT("it", "Italiano"),
    NL("nl", "Nederlands"),
    PL("pl", "Polski"),
    RU("ru", "Русский"),
    ;

    companion object {
        /**
         * Must stay reihenfolge- und mengengleich zu `network.lapis.cloud.client.App.kt`'s eigener,
         * privater `SUPPORTED_LANGUAGES`-Liste -- siehe `PublicChromeTest` "language codes match the
         * SPA's own switcher" für den Cross-Modul-Abgleich (ein echter Import ist wegen der JVM/JS-
         * Modulgrenze nicht möglich).
         */
        val DEFAULT: PublicLanguage = DE

        /** Nie werfend -- unbekannter/fehlender Code liefert `null`, niemals eine Exception. */
        fun parse(raw: String?): PublicLanguage? = entries.firstOrNull { it.code == raw }
    }
}

/**
 * Every user-facing chrome/page string across the three public route families, in every supported
 * [PublicLanguage]. Deliberately a `data class` (not a `Map<String, String>`) -- a missing
 * translation for a NEW field is a compile error in [PublicChrome.STRINGS], not a silent runtime
 * blank/fallback.
 *
 * Deliberately EXCLUDES `consentNote` ("Ihr Name erscheint nur, wenn mindestens fünf Mitglieder
 * zugestimmt haben.") -- that ranking-consent disclaimer is a legal text tied to a specific,
 * German-language consent flow ([network.lapis.cloud.server.rpc.PublicRankingConsentDisclaimer])
 * and stays German (`lang="de"`) regardless of the chrome's language, see
 * [PublicTransparencyHtml.renderRankingSection]. Also excludes every string on the report form
 * (`GET`/`POST /s/{id}/report`) -- that DSA Art. 16 legal workflow stays entirely German for the
 * same reason, see [SocialPublicHtml.reportFormPage].
 */
internal data class PublicUiStrings(
    // -- Chrome (shared across all three route families) --
    val navHome: String,
    val navTransparency: String,
    val navSocial: String,
    /**
     * Welle V1.9.11 "Öffentliche Icon-Navigation" -- `aria-label` of the `<nav class="chrome-nav">`
     * element itself (distinct from [navHome] etc., which label the individual links inside it).
     */
    val navMain: String,
    /** Welle V1.9.11 -- `aria-label`/tooltip text AND `<h1>` of `GET /aktuelles`, see [PublicOverviewHtml]. */
    val navArticles: String,
    /** Welle V1.9.11 -- `aria-label`/tooltip text AND `<h1>` of `GET /veranstaltungen`, see [PublicOverviewHtml]. */
    val navEvents: String,
    /** Welle V1.9.11 -- empty-state text on `GET /aktuelles` when no article is published yet. */
    val articlesEmpty: String,
    /** Welle V1.9.11 -- empty-state text on `GET /veranstaltungen` when no event is upcoming. */
    val eventsEmpty: String,
    /** Welle V1.9.20 -- `aria-label`/tooltip AND `<h1>` of `GET /vorstand` (reuses [boardEmpty] for the empty state). */
    val navBoard: String,
    /** Welle V1.9.20 -- `aria-label`/tooltip AND `<h1>` of `GET /politiker`. */
    val navPoliticians: String,
    /** Welle V1.9.20 -- `aria-label`/tooltip AND `<h1>` of `GET /landesverbaende`. */
    val navChapters: String,
    /** Welle V1.9.20 -- empty-state text on `GET /politiker`. */
    val politiciansEmpty: String,
    /** Welle V1.9.20 -- empty-state text on `GET /landesverbaende`. */
    val chaptersEmpty: String,
    /** Welle V1.9.20 -- prefix of the crest `alt` text; the chapter name follows, e.g. "Wappen Bayern". */
    val crestAltPrefix: String,
    /** Welle V1.9.20 -- link text on `/transparenz` towards `/vorstand`. */
    val transparencyBoardLink: String,
    val login: String,
    val register: String,
    val languageLabel: String,
    val skipToContent: String,
    /** Footer line, e.g. "Powered by Lapis Cloud". */
    val operatedBy: String,
    /**
     * V1.4.7 "Rechtstexte" -- footer link LABEL for `/impressum`. The FULL TEXT behind this link is
     * German-only regardless of [PublicLanguage] (see [LegalHtml]); only this label is translated,
     * with `hreflang="de"` on the `<a>` itself making the discrepancy explicit rather than silent.
     */
    val legalImprint: String,
    /** V1.4.7 "Rechtstexte" -- footer link LABEL for `/datenschutz`, see [legalImprint] KDoc. */
    val legalPrivacy: String,
    /**
     * V1.4.7 "Rechtstexte" -- ONE sentence at the top of `/impressum`/`/datenschutz`, in the CHROME
     * language, telling the reader the full text below is German-only. Deliberately no more than one
     * sentence (Design-Team-Sitzung V1.4.7, Jobs).
     */
    val legalGermanOnlyNote: String,
    // -- "/" (PublicLandingHtml) --
    val tagline: String,
    val statMembers: String,
    val statLtr: String,
    val statPosts: String,
    val linkTransparency: String,
    // -- "/s" (SocialPublicHtml) --
    val socialH1: String,
    val noPosts: String,
    val prevPage: String,
    val nextPage: String,
    val backToTimeline: String,
    val replies: String,
    val moreRepliesHidden: String,
    // -- "/transparenz" (PublicTransparencyHtml) --
    val transparencyH1: String,
    val jumpStats: String,
    val jumpBoard: String,
    val jumpPosts: String,
    val jumpLtr: String,
    val jumpDonors: String,
    val boardEmpty: String,
    val topPosts: String,
    val topLtrHolders: String,
    /** Format string with ONE `%d` placeholder for the donation year, e.g. "Top donors %d". */
    val topDonorsFormat: String,
    // -- share bar on the public detail pages (V1.9.217) --
    val shareHeading: String,
    val shareNative: String,
    val shareCopy: String,
    val shareCopied: String,
    val shareCopyFailed: String,
    val shareEmail: String,
    /** Format string with ONE `%s` placeholder for the network's brand name, e.g. "Share on %s". */
    val shareOnFormat: String,
    // -- shared between "/" and "/transparenz" --
    val allPosts: String,
    // -- committee roles (network.lapis.cloud.shared.domain.CommitteeRole), used on "/transparenz" --
    val committeeRoleChair: String,
    val committeeRoleDeputyChair: String,
    val committeeRoleSecretary: String,
    val committeeRoleAssessor: String,
    val committeeRoleMember: String,
    /** "committee-role-titles" wave -- three additional Vorstand titles. */
    val committeeRoleGeneralSecretary: String,
    val committeeRolePressSpokesperson: String,
    val committeeRoleManagingDirector: String,
    val committeeRoleTreasurer: String,
    /**
     * Marking line above a machine-translated text (V1.9.344, with the eight fields below). Only the German reference is reviewed; the other seven
     * are model-translated, not checked by a native speaker.
     */
    val mtLabel: String,
    /** Link text "show original"; contains EXACTLY ONE `{0}` placeholder for the language name (split at it, never formatted). */
    val mtShowOriginal: String,
    /** Marking line above the original text when the visitor asked for it. */
    val mtOriginalLabel: String,
    /** Link text back to the translation. */
    val mtShowTranslation: String,
    /** Status line while the translation is still being prepared. */
    val mtPending: String,
    /** Short tag behind a translated list entry. */
    val mtTag: String,
    /** Note above a list that contains translated entries. */
    val mtListNote: String,
    /** Link text "show originals" of the list note. */
    val mtShowOriginals: String,
    /** Status line above a list with entries that are still being translated. */
    val mtListPending: String,
)

internal object PublicChrome {
    /**
     * One [PublicUiStrings] instance per [PublicLanguage], all 8 mandatory -- a missing entry is a
     * compile error (a `mapOf` literal that omits a key still type-checks, so completeness is
     * additionally verified at runtime by `PublicChromeTest` "every PublicLanguage has a STRINGS
     * entry, no field blank").
     *
     * Translation provenance (Umsetzungsplan § 3): the CHROME-level strings (nav labels,
     * login/register, committee roles, "Powered by ...") were cross-checked against
     * `lapis-client/src/jsMain/resources/modules/i18n/messages-*.po` where an unambiguous match
     * exists. Several German words are FALSE FRIENDS between the two contexts, though --
     * `"Beiträge"` means "membership dues" in the SPA's own catalog (`CrmContactsScreen` etc., see
     * French "Cotisations"/Spanish "Cuotas") but means "social network posts" here -- so every
     * post-related string below was translated fresh for THIS meaning, never copied from the SPA
     * catalog's "Beiträge" entries. The remaining, `/transparenz`- and `/s`-specific strings have no
     * SPA precedent at all (that surface never existed in the authenticated app) and are best-effort
     * translations, not yet reviewed by a native speaker of each language -- see plan § 9 "offene
     * Fragen".
     */
    val STRINGS: Map<PublicLanguage, PublicUiStrings> =
        mapOf(
            PublicLanguage.DE to
                PublicUiStrings(
                    navHome = "Startseite",
                    navTransparency = "Transparenz",
                    navSocial = "Soziales Netzwerk",
                    navMain = "Hauptnavigation",
                    navArticles = "Aktuelles",
                    navEvents = "Veranstaltungen",
                    articlesEmpty = "Noch keine veröffentlichten Artikel.",
                    eventsEmpty = "Derzeit keine bevorstehenden Veranstaltungen.",
                    navBoard = "Vorstand",
                    navPoliticians = "Politiker",
                    navChapters = "Landesverbände",
                    politiciansEmpty = "Derzeit sind keine Politiker gelistet.",
                    chaptersEmpty = "Noch keine Landesverbände angelegt.",
                    crestAltPrefix = "Wappen",
                    transparencyBoardLink = "Vorstand vorgestellt →",
                    login = "Anmelden",
                    register = "Mitglied werden",
                    languageLabel = "Sprache",
                    skipToContent = "Zum Inhalt springen",
                    operatedBy = "Betrieben mit Lapis Cloud",
                    legalImprint = "Impressum",
                    legalPrivacy = "Datenschutz",
                    legalGermanOnlyNote = "Dieser Rechtstext liegt ausschließlich auf Deutsch vor.",
                    tagline = "Mitgliederverwaltung -- föderiert, transparent, in Ihrer Hand.",
                    statMembers = "Mitglieder",
                    statLtr = "Insgesamt ausgegebene LTR",
                    statPosts = "Öffentliche Beiträge",
                    linkTransparency = "Vorstand, Ranglisten und Finanzkennzahlen",
                    socialH1 = "Soziales Netzwerk",
                    noPosts = "Noch keine öffentlichen Beiträge.",
                    prevPage = "Vorherige Seite",
                    nextPage = "Nächste Seite",
                    backToTimeline = "Zur Timeline",
                    replies = "Antworten",
                    moreRepliesHidden = "Weitere Antworten werden hier nicht angezeigt.",
                    transparencyH1 = "Transparenz",
                    jumpStats = "Kennzahlen",
                    jumpBoard = "Vorstand",
                    jumpPosts = "Beiträge",
                    jumpLtr = "LTR-Halter",
                    jumpDonors = "Spender",
                    boardEmpty = "Derzeit kein besetzter Vorstand.",
                    topPosts = "Top-Beiträge",
                    topLtrHolders = "Top-LTR-Halter",
                    topDonorsFormat = "Top-Spender %d",
                    shareHeading = "Teilen",
                    shareNative = "Mit Gerät teilen",
                    shareCopy = "Link kopieren",
                    shareCopied = "Link kopiert",
                    shareCopyFailed = "Kopieren nicht möglich, Link bitte manuell kopieren",
                    shareEmail = "Per E-Mail teilen",
                    shareOnFormat = "Auf %s teilen",
                    allPosts = "Alle Beiträge",
                    committeeRoleChair = "Vorsitz",
                    committeeRoleDeputyChair = "Stellv. Vorsitz",
                    committeeRoleSecretary = "Schriftführung",
                    committeeRoleAssessor = "Beisitz",
                    committeeRoleMember = "Mitglied",
                    committeeRoleGeneralSecretary = "Generalsekretariat",
                    committeeRolePressSpokesperson = "Pressesprecher",
                    committeeRoleManagingDirector = "Geschäftsführung",
                    committeeRoleTreasurer = "Finanzvorstand",
                    mtLabel = "Maschinell übersetzt (KI)",
                    mtShowOriginal = "Original ({0}) anzeigen",
                    mtOriginalLabel = "Originaltext",
                    mtShowTranslation = "Übersetzung anzeigen",
                    mtPending = "Die Übersetzung wird vorbereitet. Laden Sie die Seite in Kürze neu.",
                    mtTag = "KI-übersetzt",
                    mtListNote = "Einige Einträge sind maschinell übersetzt (KI).",
                    mtShowOriginals = "Originale anzeigen",
                    mtListPending = "Einige Übersetzungen werden noch vorbereitet.",
                ),
            PublicLanguage.EN to
                PublicUiStrings(
                    navHome = "Home",
                    navTransparency = "Transparency",
                    navSocial = "Social network",
                    navMain = "Main navigation",
                    navArticles = "News",
                    navEvents = "Events",
                    articlesEmpty = "No published articles yet.",
                    eventsEmpty = "No upcoming events at the moment.",
                    navBoard = "Board",
                    navPoliticians = "Politicians",
                    navChapters = "Regional chapters",
                    politiciansEmpty = "No politicians are listed at the moment.",
                    chaptersEmpty = "No regional chapters yet.",
                    crestAltPrefix = "Crest of",
                    transparencyBoardLink = "Meet the board →",
                    login = "Log in",
                    register = "Become a member",
                    languageLabel = "Language",
                    skipToContent = "Skip to content",
                    operatedBy = "Powered by Lapis Cloud",
                    legalImprint = "Legal notice",
                    legalPrivacy = "Privacy",
                    legalGermanOnlyNote = "This legal text is available in German only.",
                    tagline = "Membership management -- federated, transparent, in your hands.",
                    statMembers = "Members",
                    statLtr = "Total LTR issued",
                    statPosts = "Public posts",
                    linkTransparency = "Board, rankings, and financial key figures",
                    socialH1 = "Social network",
                    noPosts = "No public posts yet.",
                    prevPage = "Previous page",
                    nextPage = "Next page",
                    backToTimeline = "Back to timeline",
                    replies = "Replies",
                    moreRepliesHidden = "Further replies are not shown here.",
                    transparencyH1 = "Transparency",
                    jumpStats = "Key figures",
                    jumpBoard = "Board",
                    jumpPosts = "Posts",
                    jumpLtr = "LTR holders",
                    jumpDonors = "Donors",
                    boardEmpty = "No board currently in office.",
                    topPosts = "Top posts",
                    topLtrHolders = "Top LTR holders",
                    topDonorsFormat = "Top donors %d",
                    shareHeading = "Share",
                    shareNative = "Share via device",
                    shareCopy = "Copy link",
                    shareCopied = "Link copied",
                    shareCopyFailed = "Copying failed, please copy the link manually",
                    shareEmail = "Share by email",
                    shareOnFormat = "Share on %s",
                    allPosts = "All posts",
                    committeeRoleChair = "Chair",
                    committeeRoleDeputyChair = "Deputy Chair",
                    committeeRoleSecretary = "Secretary",
                    committeeRoleAssessor = "Assessor",
                    committeeRoleMember = "Member",
                    committeeRoleGeneralSecretary = "General Secretary",
                    committeeRolePressSpokesperson = "Press Spokesperson",
                    committeeRoleManagingDirector = "Managing Director",
                    committeeRoleTreasurer = "Treasurer",
                    mtLabel = "Machine-translated (AI)",
                    mtShowOriginal = "Show original ({0})",
                    mtOriginalLabel = "Original text",
                    mtShowTranslation = "Show translation",
                    mtPending = "The translation is being prepared. Please reload the page shortly.",
                    mtTag = "AI-translated",
                    mtListNote = "Some entries are machine-translated (AI).",
                    mtShowOriginals = "Show originals",
                    mtListPending = "Some translations are still being prepared.",
                ),
            PublicLanguage.FR to
                PublicUiStrings(
                    navHome = "Accueil",
                    navTransparency = "Transparence",
                    navSocial = "Réseau social",
                    navMain = "Navigation principale",
                    navArticles = "Actualités",
                    navEvents = "Événements",
                    articlesEmpty = "Aucun article publié pour le moment.",
                    eventsEmpty = "Aucun événement à venir pour le moment.",
                    navBoard = "Conseil d'administration",
                    navPoliticians = "Politiciens",
                    navChapters = "Sections régionales",
                    politiciansEmpty = "Aucun politicien n'est répertorié pour le moment.",
                    chaptersEmpty = "Aucune section régionale pour le moment.",
                    crestAltPrefix = "Blason",
                    transparencyBoardLink = "Découvrir le conseil →",
                    login = "Se connecter",
                    register = "Devenir membre",
                    languageLabel = "Langue",
                    skipToContent = "Aller au contenu",
                    operatedBy = "Propulsé par Lapis Cloud",
                    legalImprint = "Mentions légales",
                    legalPrivacy = "Confidentialité",
                    legalGermanOnlyNote = "Ce texte juridique n'est disponible qu'en allemand.",
                    tagline = "Gestion des membres -- fédérée, transparente, entre vos mains.",
                    statMembers = "Membres",
                    statLtr = "Total des LTR émis",
                    statPosts = "Publications publiques",
                    linkTransparency = "Conseil d'administration, classements et indicateurs financiers",
                    socialH1 = "Réseau social",
                    noPosts = "Aucune publication publique pour le moment.",
                    prevPage = "Page précédente",
                    nextPage = "Page suivante",
                    backToTimeline = "Retour à la chronologie",
                    replies = "Réponses",
                    moreRepliesHidden = "D'autres réponses ne sont pas affichées ici.",
                    transparencyH1 = "Transparence",
                    jumpStats = "Indicateurs",
                    jumpBoard = "Conseil d'administration",
                    jumpPosts = "Publications",
                    jumpLtr = "Détenteurs de LTR",
                    jumpDonors = "Donateurs",
                    boardEmpty = "Aucun conseil d'administration en fonction actuellement.",
                    topPosts = "Publications les mieux notées",
                    topLtrHolders = "Principaux détenteurs de LTR",
                    topDonorsFormat = "Principaux donateurs %d",
                    shareHeading = "Partager",
                    shareNative = "Partager via l'appareil",
                    shareCopy = "Copier le lien",
                    shareCopied = "Lien copié",
                    shareCopyFailed = "Copie impossible, veuillez copier le lien manuellement",
                    shareEmail = "Partager par e-mail",
                    shareOnFormat = "Partager sur %s",
                    allPosts = "Toutes les publications",
                    committeeRoleChair = "Présidence",
                    committeeRoleDeputyChair = "Présidence adjointe",
                    committeeRoleSecretary = "Secrétariat",
                    committeeRoleAssessor = "Assesseur",
                    committeeRoleMember = "Membre",
                    committeeRoleGeneralSecretary = "Secrétariat général",
                    committeeRolePressSpokesperson = "Porte-parole",
                    committeeRoleManagingDirector = "Direction générale",
                    committeeRoleTreasurer = "Trésorerie",
                    mtLabel = "Traduit automatiquement (IA)",
                    mtShowOriginal = "Afficher l'original ({0})",
                    mtOriginalLabel = "Texte original",
                    mtShowTranslation = "Afficher la traduction",
                    mtPending = "La traduction est en cours de préparation. Veuillez recharger la page dans un instant.",
                    mtTag = "Traduit par IA",
                    mtListNote = "Certaines entrées sont traduites automatiquement (IA).",
                    mtShowOriginals = "Afficher les originaux",
                    mtListPending = "Certaines traductions sont encore en préparation.",
                ),
            PublicLanguage.ES to
                PublicUiStrings(
                    navHome = "Inicio",
                    navTransparency = "Transparencia",
                    navSocial = "Red social",
                    navMain = "Navegación principal",
                    navArticles = "Noticias",
                    navEvents = "Eventos",
                    articlesEmpty = "Todavía no hay artículos publicados.",
                    eventsEmpty = "No hay eventos próximos por el momento.",
                    navBoard = "Junta directiva",
                    navPoliticians = "Políticos",
                    navChapters = "Agrupaciones regionales",
                    politiciansEmpty = "Por ahora no hay políticos en la lista.",
                    chaptersEmpty = "Todavía no hay agrupaciones regionales.",
                    crestAltPrefix = "Escudo",
                    transparencyBoardLink = "Conocer a la junta directiva →",
                    login = "Iniciar sesión",
                    register = "Hacerse miembro",
                    languageLabel = "Idioma",
                    skipToContent = "Saltar al contenido",
                    operatedBy = "Desarrollado con Lapis Cloud",
                    legalImprint = "Aviso legal",
                    legalPrivacy = "Privacidad",
                    legalGermanOnlyNote = "Este texto legal solo está disponible en alemán.",
                    tagline = "Gestión de miembros -- federada, transparente, en sus manos.",
                    statMembers = "Miembros",
                    statLtr = "Total de LTR emitidos",
                    statPosts = "Publicaciones públicas",
                    linkTransparency = "Junta directiva, clasificaciones e indicadores financieros",
                    socialH1 = "Red social",
                    noPosts = "Todavía no hay publicaciones públicas.",
                    prevPage = "Página anterior",
                    nextPage = "Página siguiente",
                    backToTimeline = "Volver a la cronología",
                    replies = "Respuestas",
                    moreRepliesHidden = "Aquí no se muestran más respuestas.",
                    transparencyH1 = "Transparencia",
                    jumpStats = "Indicadores",
                    jumpBoard = "Junta directiva",
                    jumpPosts = "Publicaciones",
                    jumpLtr = "Titulares de LTR",
                    jumpDonors = "Donantes",
                    boardEmpty = "Actualmente no hay una junta directiva en funciones.",
                    topPosts = "Publicaciones destacadas",
                    topLtrHolders = "Principales titulares de LTR",
                    topDonorsFormat = "Principales donantes %d",
                    shareHeading = "Compartir",
                    shareNative = "Compartir desde el dispositivo",
                    shareCopy = "Copiar enlace",
                    shareCopied = "Enlace copiado",
                    shareCopyFailed = "No se pudo copiar, copie el enlace manualmente",
                    shareEmail = "Compartir por correo electrónico",
                    shareOnFormat = "Compartir en %s",
                    allPosts = "Todas las publicaciones",
                    committeeRoleChair = "Presidencia",
                    committeeRoleDeputyChair = "Vicepresidencia",
                    committeeRoleSecretary = "Secretaría",
                    committeeRoleAssessor = "Vocalía",
                    committeeRoleMember = "Miembro",
                    committeeRoleGeneralSecretary = "Secretaría General",
                    committeeRolePressSpokesperson = "Portavoz",
                    committeeRoleManagingDirector = "Dirección Gerencial",
                    committeeRoleTreasurer = "Tesorería",
                    mtLabel = "Traducido automáticamente (IA)",
                    mtShowOriginal = "Mostrar original ({0})",
                    mtOriginalLabel = "Texto original",
                    mtShowTranslation = "Mostrar traducción",
                    mtPending = "La traducción se está preparando. Vuelva a cargar la página en unos instantes.",
                    mtTag = "Traducido por IA",
                    mtListNote = "Algunas entradas están traducidas automáticamente (IA).",
                    mtShowOriginals = "Mostrar originales",
                    mtListPending = "Algunas traducciones aún se están preparando.",
                ),
            PublicLanguage.IT to
                PublicUiStrings(
                    navHome = "Home",
                    navTransparency = "Trasparenza",
                    navSocial = "Rete sociale",
                    navMain = "Navigazione principale",
                    navArticles = "Notizie",
                    navEvents = "Eventi",
                    articlesEmpty = "Nessun articolo pubblicato per ora.",
                    eventsEmpty = "Nessun evento in programma al momento.",
                    navBoard = "Consiglio direttivo",
                    navPoliticians = "Politici",
                    navChapters = "Sezioni regionali",
                    politiciansEmpty = "Al momento non ci sono politici in elenco.",
                    chaptersEmpty = "Non ci sono ancora sezioni regionali.",
                    crestAltPrefix = "Stemma",
                    transparencyBoardLink = "Conosci il consiglio direttivo →",
                    login = "Accedi",
                    register = "Diventa membro",
                    languageLabel = "Lingua",
                    skipToContent = "Vai al contenuto",
                    operatedBy = "Realizzato con Lapis Cloud",
                    legalImprint = "Note legali",
                    legalPrivacy = "Privacy",
                    legalGermanOnlyNote = "Questo testo legale è disponibile solo in tedesco.",
                    tagline = "Gestione dei soci -- federata, trasparente, nelle vostre mani.",
                    statMembers = "Membri",
                    statLtr = "Totale LTR emessi",
                    statPosts = "Post pubblici",
                    linkTransparency = "Consiglio direttivo, classifiche e indicatori finanziari",
                    socialH1 = "Rete sociale",
                    noPosts = "Ancora nessun post pubblico.",
                    prevPage = "Pagina precedente",
                    nextPage = "Pagina successiva",
                    backToTimeline = "Torna alla timeline",
                    replies = "Risposte",
                    moreRepliesHidden = "Ulteriori risposte non vengono mostrate qui.",
                    transparencyH1 = "Trasparenza",
                    jumpStats = "Indicatori",
                    jumpBoard = "Consiglio direttivo",
                    jumpPosts = "Post",
                    jumpLtr = "Detentori di LTR",
                    jumpDonors = "Donatori",
                    boardEmpty = "Al momento nessun consiglio direttivo in carica.",
                    topPosts = "Post principali",
                    topLtrHolders = "Principali detentori di LTR",
                    topDonorsFormat = "Principali donatori %d",
                    shareHeading = "Condividi",
                    shareNative = "Condividi dal dispositivo",
                    shareCopy = "Copia il link",
                    shareCopied = "Link copiato",
                    shareCopyFailed = "Copia non riuscita, copia il link manualmente",
                    shareEmail = "Condividi via e-mail",
                    shareOnFormat = "Condividi su %s",
                    allPosts = "Tutti i post",
                    committeeRoleChair = "Presidenza",
                    committeeRoleDeputyChair = "Vicepresidenza",
                    committeeRoleSecretary = "Segreteria",
                    committeeRoleAssessor = "Assessorato",
                    committeeRoleMember = "Membro",
                    committeeRoleGeneralSecretary = "Segreteria Generale",
                    committeeRolePressSpokesperson = "Portavoce",
                    committeeRoleManagingDirector = "Direzione Generale",
                    committeeRoleTreasurer = "Tesoreria",
                    mtLabel = "Tradotto automaticamente (IA)",
                    mtShowOriginal = "Mostra originale ({0})",
                    mtOriginalLabel = "Testo originale",
                    mtShowTranslation = "Mostra traduzione",
                    mtPending = "La traduzione è in preparazione. Ricarichi la pagina tra poco.",
                    mtTag = "Tradotto con IA",
                    mtListNote = "Alcune voci sono tradotte automaticamente (IA).",
                    mtShowOriginals = "Mostra gli originali",
                    mtListPending = "Alcune traduzioni sono ancora in preparazione.",
                ),
            PublicLanguage.NL to
                PublicUiStrings(
                    navHome = "Startpagina",
                    navTransparency = "Transparantie",
                    navSocial = "Sociaal netwerk",
                    navMain = "Hoofdnavigatie",
                    navArticles = "Nieuws",
                    navEvents = "Evenementen",
                    articlesEmpty = "Nog geen gepubliceerde artikelen.",
                    eventsEmpty = "Op dit moment geen aankomende evenementen.",
                    navBoard = "Bestuur",
                    navPoliticians = "Politici",
                    navChapters = "Regionale afdelingen",
                    politiciansEmpty = "Er staan momenteel geen politici op de lijst.",
                    chaptersEmpty = "Nog geen regionale afdelingen.",
                    crestAltPrefix = "Wapen",
                    transparencyBoardLink = "Maak kennis met het bestuur →",
                    login = "Aanmelden",
                    register = "Lid worden",
                    languageLabel = "Taal",
                    skipToContent = "Naar de inhoud",
                    operatedBy = "Mogelijk gemaakt door Lapis Cloud",
                    legalImprint = "Colofon",
                    legalPrivacy = "Privacybeleid",
                    legalGermanOnlyNote = "Deze juridische tekst is alleen in het Duits beschikbaar.",
                    tagline = "Ledenbeheer -- gefedereerd, transparant, in uw handen.",
                    statMembers = "Leden",
                    statLtr = "Totaal uitgegeven LTR",
                    statPosts = "Openbare berichten",
                    linkTransparency = "Bestuur, ranglijsten en financiële kengetallen",
                    socialH1 = "Sociaal netwerk",
                    noPosts = "Nog geen openbare berichten.",
                    prevPage = "Vorige pagina",
                    nextPage = "Volgende pagina",
                    backToTimeline = "Terug naar de tijdlijn",
                    replies = "Antwoorden",
                    moreRepliesHidden = "Verdere antwoorden worden hier niet weergegeven.",
                    transparencyH1 = "Transparantie",
                    jumpStats = "Kengetallen",
                    jumpBoard = "Bestuur",
                    jumpPosts = "Berichten",
                    jumpLtr = "LTR-houders",
                    jumpDonors = "Donateurs",
                    boardEmpty = "Momenteel geen bezet bestuur.",
                    topPosts = "Topberichten",
                    topLtrHolders = "Grootste LTR-houders",
                    topDonorsFormat = "Grootste donateurs %d",
                    shareHeading = "Delen",
                    shareNative = "Delen via apparaat",
                    shareCopy = "Link kopiëren",
                    shareCopied = "Link gekopieerd",
                    shareCopyFailed = "Kopiëren mislukt, kopieer de link handmatig",
                    shareEmail = "Delen per e-mail",
                    shareOnFormat = "Delen op %s",
                    allPosts = "Alle berichten",
                    committeeRoleChair = "Voorzitterschap",
                    committeeRoleDeputyChair = "Vicevoorzitterschap",
                    committeeRoleSecretary = "Secretariaat",
                    committeeRoleAssessor = "Bijzitter",
                    committeeRoleMember = "Lid",
                    committeeRoleGeneralSecretary = "Secretaris-generaal",
                    committeeRolePressSpokesperson = "Woordvoerder",
                    committeeRoleManagingDirector = "Directie",
                    committeeRoleTreasurer = "Penningmeester",
                    mtLabel = "Automatisch vertaald (AI)",
                    mtShowOriginal = "Origineel ({0}) tonen",
                    mtOriginalLabel = "Brontekst",
                    mtShowTranslation = "Vertaling tonen",
                    mtPending = "De vertaling wordt voorbereid. Laad de pagina zo opnieuw.",
                    mtTag = "AI-vertaald",
                    mtListNote = "Sommige items zijn automatisch vertaald (AI).",
                    mtShowOriginals = "Originelen tonen",
                    mtListPending = "Sommige vertalingen worden nog voorbereid.",
                ),
            PublicLanguage.PL to
                PublicUiStrings(
                    navHome = "Strona główna",
                    navTransparency = "Przejrzystość",
                    navSocial = "Sieć społecznościowa",
                    navMain = "Nawigacja główna",
                    navArticles = "Aktualności",
                    navEvents = "Wydarzenia",
                    articlesEmpty = "Brak opublikowanych artykułów.",
                    eventsEmpty = "Obecnie brak nadchodzących wydarzeń.",
                    navBoard = "Zarząd",
                    navPoliticians = "Politycy",
                    navChapters = "Oddziały regionalne",
                    politiciansEmpty = "Obecnie na liście nie ma żadnych polityków.",
                    chaptersEmpty = "Brak jeszcze oddziałów regionalnych.",
                    crestAltPrefix = "Herb",
                    transparencyBoardLink = "Poznaj zarząd →",
                    login = "Zaloguj się",
                    register = "Zostań członkiem",
                    languageLabel = "Język",
                    skipToContent = "Przejdź do treści",
                    operatedBy = "Obsługiwane przez Lapis Cloud",
                    legalImprint = "Nota prawna",
                    legalPrivacy = "Prywatność",
                    legalGermanOnlyNote = "Ten tekst prawny jest dostępny wyłącznie w języku niemieckim.",
                    tagline = "Zarządzanie członkostwem -- sfederowane, przejrzyste, w Twoich rękach.",
                    statMembers = "Członkowie",
                    statLtr = "Łącznie wyemitowane LTR",
                    statPosts = "Publiczne wpisy",
                    linkTransparency = "Zarząd, rankingi i wskaźniki finansowe",
                    socialH1 = "Sieć społecznościowa",
                    noPosts = "Brak publicznych wpisów.",
                    prevPage = "Poprzednia strona",
                    nextPage = "Następna strona",
                    backToTimeline = "Powrót do osi czasu",
                    replies = "Odpowiedzi",
                    moreRepliesHidden = "Kolejne odpowiedzi nie są tu wyświetlane.",
                    transparencyH1 = "Przejrzystość",
                    jumpStats = "Wskaźniki",
                    jumpBoard = "Zarząd",
                    jumpPosts = "Wpisy",
                    jumpLtr = "Posiadacze LTR",
                    jumpDonors = "Darczyńcy",
                    boardEmpty = "Obecnie brak urzędującego zarządu.",
                    topPosts = "Najlepsze wpisy",
                    topLtrHolders = "Najwięksi posiadacze LTR",
                    topDonorsFormat = "Najwięksi darczyńcy %d",
                    shareHeading = "Udostępnij",
                    shareNative = "Udostępnij z urządzenia",
                    shareCopy = "Kopiuj link",
                    shareCopied = "Skopiowano link",
                    shareCopyFailed = "Nie udało się skopiować, skopiuj link ręcznie",
                    shareEmail = "Udostępnij e-mailem",
                    shareOnFormat = "Udostępnij na %s",
                    allPosts = "Wszystkie wpisy",
                    committeeRoleChair = "Przewodnictwo",
                    committeeRoleDeputyChair = "Zastępca przewodniczącego",
                    committeeRoleSecretary = "Sekretariat",
                    committeeRoleAssessor = "Członek zwyczajny",
                    committeeRoleMember = "Członek",
                    committeeRoleGeneralSecretary = "Sekretariat Generalny",
                    committeeRolePressSpokesperson = "Rzecznik prasowy",
                    committeeRoleManagingDirector = "Dyrekcja Zarządzająca",
                    committeeRoleTreasurer = "Skarbnik",
                    mtLabel = "Przetłumaczone maszynowo (AI)",
                    mtShowOriginal = "Pokaż oryginał ({0})",
                    mtOriginalLabel = "Tekst oryginalny",
                    mtShowTranslation = "Pokaż tłumaczenie",
                    mtPending = "Tłumaczenie jest przygotowywane. Proszę odświeżyć stronę za chwilę.",
                    mtTag = "Tłumaczenie AI",
                    mtListNote = "Niektóre wpisy są tłumaczone maszynowo (AI).",
                    mtShowOriginals = "Pokaż oryginały",
                    mtListPending = "Niektóre tłumaczenia są jeszcze przygotowywane.",
                ),
            PublicLanguage.RU to
                PublicUiStrings(
                    navHome = "Главная",
                    navTransparency = "Прозрачность",
                    navSocial = "Социальная сеть",
                    navMain = "Главная навигация",
                    navArticles = "Новости",
                    navEvents = "Мероприятия",
                    articlesEmpty = "Пока нет опубликованных статей.",
                    eventsEmpty = "В настоящее время нет предстоящих мероприятий.",
                    navBoard = "Правление",
                    navPoliticians = "Политики",
                    navChapters = "Региональные отделения",
                    politiciansEmpty = "Сейчас в списке нет политиков.",
                    chaptersEmpty = "Региональных отделений пока нет.",
                    crestAltPrefix = "Герб",
                    transparencyBoardLink = "Познакомиться с правлением →",
                    login = "Войти",
                    register = "Стать участником",
                    languageLabel = "Язык",
                    skipToContent = "Перейти к содержимому",
                    operatedBy = "Работает на базе Lapis Cloud",
                    legalImprint = "Правовая информация",
                    legalPrivacy = "Конфиденциальность",
                    legalGermanOnlyNote = "Этот правовой текст доступен только на немецком языке.",
                    tagline = "Управление членством -- федеративно, прозрачно, в ваших руках.",
                    statMembers = "Участники",
                    statLtr = "Всего выпущено LTR",
                    statPosts = "Публичные записи",
                    linkTransparency = "Правление, рейтинги и финансовые показатели",
                    socialH1 = "Социальная сеть",
                    noPosts = "Пока нет публичных записей.",
                    prevPage = "Предыдущая страница",
                    nextPage = "Следующая страница",
                    backToTimeline = "К ленте записей",
                    replies = "Ответы",
                    moreRepliesHidden = "Дальнейшие ответы здесь не показаны.",
                    transparencyH1 = "Прозрачность",
                    jumpStats = "Показатели",
                    jumpBoard = "Правление",
                    jumpPosts = "Записи",
                    jumpLtr = "Держатели LTR",
                    jumpDonors = "Жертвователи",
                    boardEmpty = "В настоящее время правление не сформировано.",
                    topPosts = "Лучшие записи",
                    topLtrHolders = "Крупнейшие держатели LTR",
                    topDonorsFormat = "Крупнейшие жертвователи %d",
                    shareHeading = "Поделиться",
                    shareNative = "Поделиться через устройство",
                    shareCopy = "Скопировать ссылку",
                    shareCopied = "Ссылка скопирована",
                    shareCopyFailed = "Не удалось скопировать, скопируйте ссылку вручную",
                    shareEmail = "Поделиться по электронной почте",
                    shareOnFormat = "Поделиться в %s",
                    allPosts = "Все записи",
                    committeeRoleChair = "Председательство",
                    committeeRoleDeputyChair = "Заместитель председателя",
                    committeeRoleSecretary = "Секретариат",
                    committeeRoleAssessor = "Заседатель",
                    committeeRoleMember = "Участник",
                    committeeRoleGeneralSecretary = "Генеральный секретариат",
                    committeeRolePressSpokesperson = "Пресс-секретарь",
                    committeeRoleManagingDirector = "Исполнительное руководство",
                    committeeRoleTreasurer = "Казначей",
                    mtLabel = "Машинный перевод (ИИ)",
                    mtShowOriginal = "Показать оригинал ({0})",
                    mtOriginalLabel = "Оригинальный текст",
                    mtShowTranslation = "Показать перевод",
                    mtPending = "Перевод готовится. Пожалуйста, обновите страницу через некоторое время.",
                    mtTag = "Перевод ИИ",
                    mtListNote = "Некоторые записи переведены автоматически (ИИ).",
                    mtShowOriginals = "Показать оригиналы",
                    mtListPending = "Некоторые переводы ещё готовятся.",
                ),
        )

    fun stringsFor(lang: PublicLanguage): PublicUiStrings = STRINGS.getValue(lang)

    /**
     * Which nav entry (if any) is the "you are here" page. [ARTICLES]/[EVENTS] (Welle V1.9.11) are
     * the two OPTIONAL tabs -- see [PublicNavAvailability] -- rendered only when the corresponding
     * overview is non-empty; every OTHER value here is always rendered.
     */
    internal enum class NavTarget { HOME, TRANSPARENCY, SOCIAL, ARTICLES, EVENTS, BOARD, POLITICIANS, CHAPTERS }

    /**
     * `"$baseUrl$currentPath"`, with a `?lang=`/`&lang=` suffix appended UNLESS [lang] is
     * [PublicLanguage.DEFAULT] -- German is the unparameterized, canonical default, exactly the same
     * "no `?page=1`" convention `SocialPublicRoutes.timelineCanonicalUrl` already establishes for
     * pagination. [currentPath] must already be query-string-free of any `lang` parameter (every
     * caller constructs it that way, see each route file's own "Ablauf").
     */
    fun languageUrl(
        baseUrl: String,
        currentPath: String,
        lang: PublicLanguage,
    ): String {
        if (lang == PublicLanguage.DEFAULT) return "$baseUrl$currentPath"
        val separator = if (currentPath.contains('?')) "&" else "?"
        return "$baseUrl$currentPath${separator}lang=${lang.code}"
    }

    /**
     * Welle V1.9.11 -- one icon-only nav link: no text node, `aria-label` for the accessible name AND
     * the CSS tooltip ([SocialPublicHtml.STYLESHEET] `::after { content: attr(aria-label) }`), NO
     * `title=` (see [renderChrome] KDoc guarantee 2), `aria-current="page"` when [isActive].
     */
    private fun FlowContent.navLink(
        href: String,
        cssClass: String,
        label: String,
        isActive: Boolean,
    ) {
        a(href = href, classes = cssClass) {
            attributes["aria-label"] = label
            if (isActive) attributes["aria-current"] = "page"
        }
    }

    private fun FlowContent.renderBrand(
        baseUrl: String,
        branding: ResolvedBranding,
    ) {
        a(href = baseUrl, classes = "chrome-brand") {
            // V1.9.265: wordmark (or, via the fallback chain, signet/legacy logo) per colour scheme. Equal light/dark source -> one <img>
            // (a legacy-only instance renders exactly what it did before); different sources -> two <img>, switched by CSS.
            val lightUrl = branding.urlFor(branding.resolveLogo(mode = LogoMode.LIGHT, kind = HEADER_LOGO_KIND))
            val darkUrl = branding.urlFor(branding.resolveLogo(mode = LogoMode.DARK, kind = HEADER_LOGO_KIND))
            if (lightUrl != null && darkUrl != null && lightUrl == darkUrl) {
                img(src = lightUrl, alt = branding.title, classes = "chrome-logo")
            } else if (lightUrl != null || darkUrl != null) {
                // Built-in mark for the one missing side is not possible: with any variant or legacy logo the chain reaches a file.
                lightUrl?.let { img(src = it, alt = branding.title, classes = "chrome-logo chrome-logo--light") }
                darkUrl?.let { img(src = it, alt = branding.title, classes = "chrome-logo chrome-logo--dark") }
            } else {
                // V1.9.214: without an operator logo the Lapis Cloud mark shows next to the title, whatever the title is.
                span(classes = "chrome-mark") { with(LapisCloudMarkHtml) { lapisCloudMark() } }
                span(classes = "chrome-wordmark") { +branding.title }
            }
        }
    }

    /**
     * Welle V1.9.135 -- the chrome of the sign-in / consent pages: brand only, no navigation, no language switcher, no
     * call-to-action. Deliberately a mode without exits (Tesler): leaving a sign-in flow loses `state` and PKCE, so a nav
     * would only offer ways to break the flow. The brand link is the one way out.
     */
    fun FlowContent.renderAuthChrome(
        lang: PublicLanguage,
        baseUrl: String,
        branding: ResolvedBranding,
    ) {
        a(href = "#main", classes = "skip-link") { +stringsFor(lang).skipToContent }
        header(classes = "chrome") {
            attributes["lang"] = lang.code
            attributes["role"] = "banner"
            div(classes = "chrome-inner") { renderBrand(baseUrl = baseUrl, branding = branding) }
        }
    }

    /**
     * Renders the skip-link + `<header class="chrome">` -- the caller emits these as the FIRST
     * children of `<body class="has-chrome">`, before its own `<main id="main">`. [currentPath] is
     * used ONLY to build the language-switcher links ([languageUrl]) -- never echoed back into any
     * `href`/`src` untransformed (it is always one of a small, caller-constructed set of fixed
     * shapes, never raw request input, see each route file's own "Ablauf" KDoc).
     *
     * Nutzer-Feedback 2026-09-09: nur EIN CTA hier -- "Anmelden". [PublicUiStrings.register]
     * ("Mitglied werden") lebte hier zusätzlich zum bereits eigenen, primären Hero-CTA auf `/`
     * ([PublicLandingHtml.renderHero]) -- auf `/transparenz` und `/s` gab es dafür GAR keinen Hero,
     * die Chrome-Kopie war dort der einzige Beleg. Ergebnis: doppelt auf der Startseite, aber nicht
     * konsequent überall. Jetzt einheitlich: "Mitglied werden" bleibt ausschließlich der primäre
     * Hero-CTA von `/`, der Kopfbereich zeigt nur noch den seitenübergreifend sinnvollen "Anmelden"-
     * Link. [PublicUiStrings.register] selbst bleibt im Datensatz (weiterhin vom Hero verwendet).
     *
     * **Welle V1.9.11 "Öffentliche Icon-Navigation"**: the nav switched from text links to
     * ICON-ONLY links (Kare/Ive/Jobs Design-Team-Review) -- each `<a>` carries NO text node at all,
     * only an `aria-label` (read by a screen reader) and a CSS-only tooltip
     * (`::after { content: attr(aria-label) }`, see [SocialPublicHtml.STYLESHEET]) that appears on
     * `:hover`/`:focus-visible`. Four guarantees this makes to every future caller of this function
     * (Jobs' closing review):
     *
     * 1. **Never a silent icon-only trap** -- every link's meaning is ALWAYS available via
     *    `aria-label`, never solely via the decorative icon. The former residual gap (V1.9.11
     *    follow-up: on touch devices `:focus-visible` does not reliably fire, so a sighted touch user
     *    never saw the tooltip) is CLOSED since Welle V1.9.20: at `max-width: 30rem` the nav becomes a
     *    four-column grid that shows the label under each icon permanently (at most two lines), see
     *    [SocialPublicHtml.STYLESHEET]. Above that width the hover/focus tooltip is unchanged.
     * 2. **No `title=` attribute** -- a native browser tooltip would double up with the CSS one and
     *    behave inconsistently across browsers; the CSS `::after` tooltip is the ONE tooltip.
     * 3. **Keyboard-reachable tooltip** -- `:focus-visible` shows the SAME tooltip `:hover` shows
     *    (see stylesheet), so a keyboard user is never worse off than a mouse user. Known residual
     *    gap: the tooltip cannot be dismissed with Escape without JavaScript (WCAG 1.4.13) -- this
     *    page has no script on this path (`/`'s hash-bridge is the one narrow exception, unrelated to
     *    this nav), so this is accepted, not fixed, in this wave.
     * 4. **Fixed link order, bound to CSS CLASSES not `:nth-child`** (`.nav-home`, `.nav-transparency`,
     *    `.nav-social`, `.nav-articles`, `.nav-events`, and since V1.9.20 `.nav-board`,
     *    `.nav-politicians`, `.nav-chapters`) -- Raskin/Atkinson: every tab after `.nav-social`
     *    ([NavTarget.ARTICLES], [NavTarget.EVENTS], [NavTarget.BOARD], [NavTarget.POLITICIANS],
     *    [NavTarget.CHAPTERS]) is CONDITIONAL (only present in the DOM when [nav] says so), so an
     *    `:nth-child`-indexed icon rule (the pre-V1.9.11 scheme) would silently apply the WRONG icon
     *    to whichever link happens to occupy that position once a conditional tab is missing.
     *
     * [nav] (Welle V1.9.11) decides whether the two OPTIONAL tabs (`/aktuelles`, `/veranstaltungen`)
     * appear at all -- see [PublicNavAvailability] KDoc. Every error page passes
     * [PublicNavAvailability.NONE] (never touches the DB, see that value's own KDoc "Fehlerseiten").
     * Deliberately NO default value for this parameter (Breaking Change, bewusst) -- a caller that
     * forgets to pass it is a production bug (an always-empty nav), not a test convenience case, same
     * discipline `registerSocialPublicRoutes`'s `branding` parameter already establishes.
     *
     * Review fix (V1.9.11 follow-up): ALL five links -- the three fixed ones (`.nav-home`,
     * `.nav-transparency`, `.nav-social`) and the two conditional ones -- now carry `?lang=` via
     * [languageUrl] when [lang] is not [PublicLanguage.DEFAULT]. Before this fix only the two
     * conditional tabs did, so navigating from an `?lang=en` page via "Home"/"Transparenz"/"Sozial"
     * silently dropped back to German. `/`'s home link uses `currentPath = ""` (not `"/"`) so that
     * [PublicLanguage.DEFAULT] still renders the bare `baseUrl`, byte-identical to before this fix.
     */
    fun FlowContent.renderChrome(
        lang: PublicLanguage,
        active: NavTarget?,
        baseUrl: String,
        branding: ResolvedBranding,
        currentPath: String,
        nav: PublicNavAvailability,
    ) {
        val strings = stringsFor(lang)
        a(href = "#main", classes = "skip-link") { +strings.skipToContent }
        header(classes = "chrome") {
            attributes["lang"] = lang.code
            attributes["role"] = "banner"
            div(classes = "chrome-inner") {
                renderBrand(baseUrl = baseUrl, branding = branding)
                nav(classes = "chrome-nav") {
                    attributes["aria-label"] = strings.navMain
                    navLink(
                        // currentPath = "" (not "/"): keeps `href == baseUrl` byte-for-byte for
                        // [PublicLanguage.DEFAULT] (no gratuitous trailing slash on the common case),
                        // while still appending `?lang=xx` for every other language -- see
                        // [languageUrl] KDoc.
                        href = languageUrl(baseUrl = baseUrl, currentPath = "", lang = lang),
                        cssClass = "nav-home",
                        label = strings.navHome,
                        isActive = active == NavTarget.HOME,
                    )
                    navLink(
                        href = languageUrl(baseUrl = baseUrl, currentPath = "/transparenz", lang = lang),
                        cssClass = "nav-transparency",
                        label = strings.navTransparency,
                        isActive = active == NavTarget.TRANSPARENCY,
                    )
                    navLink(
                        href = languageUrl(baseUrl = baseUrl, currentPath = "/s", lang = lang),
                        cssClass = "nav-social",
                        label = strings.navSocial,
                        isActive = active == NavTarget.SOCIAL,
                    )
                    if (nav.articles) {
                        navLink(
                            href = languageUrl(baseUrl = baseUrl, currentPath = "/aktuelles", lang = lang),
                            cssClass = "nav-articles",
                            label = strings.navArticles,
                            isActive = active == NavTarget.ARTICLES,
                        )
                    }
                    if (nav.events) {
                        navLink(
                            href = languageUrl(baseUrl = baseUrl, currentPath = "/veranstaltungen", lang = lang),
                            cssClass = "nav-events",
                            label = strings.navEvents,
                            isActive = active == NavTarget.EVENTS,
                        )
                    }
                    // Welle V1.9.20 -- appended LAST (never reorder the existing tabs), conditional like the two above.
                    if (nav.board) {
                        navLink(
                            href = languageUrl(baseUrl = baseUrl, currentPath = "/vorstand", lang = lang),
                            cssClass = "nav-board",
                            label = strings.navBoard,
                            isActive = active == NavTarget.BOARD,
                        )
                    }
                    if (nav.politicians) {
                        navLink(
                            href = languageUrl(baseUrl = baseUrl, currentPath = "/politiker", lang = lang),
                            cssClass = "nav-politicians",
                            label = strings.navPoliticians,
                            isActive = active == NavTarget.POLITICIANS,
                        )
                    }
                    if (nav.chapters) {
                        navLink(
                            href = languageUrl(baseUrl = baseUrl, currentPath = "/landesverbaende", lang = lang),
                            cssClass = "nav-chapters",
                            label = strings.navChapters,
                            isActive = active == NavTarget.CHAPTERS,
                        )
                    }
                }
                details(classes = "chrome-lang") {
                    summary { +"${lang.nativeName} ▾" }
                    div {
                        attributes["role"] = "menu"
                        attributes["aria-label"] = strings.languageLabel
                        PublicLanguage.entries.forEach { entry ->
                            a(href = languageUrl(baseUrl = baseUrl, currentPath = currentPath, lang = entry)) {
                                if (entry == lang) attributes["aria-current"] = "true"
                                attributes["hreflang"] = entry.code
                                +entry.nativeName
                            }
                        }
                    }
                }
                a(href = "$baseUrl/app#/login", classes = "chrome-cta") { +strings.login }
            }
        }
    }

    /**
     * V1.4.7 "Rechtstexte" -- the shared footer of ALL `body.has-chrome` pages. Up to this wave,
     * `footer { p { +"${branding.title} · ${strings.operatedBy}" } }` stood WORD FOR WORD in ten
     * render methods across three files ([PublicLandingHtml], [PublicTransparencyHtml],
     * [SocialPublicHtml] eight times) -- adding two legal links would have meant the same edit ten
     * times, and forgetting the eleventh (Kay, Design-Team-Sitzung V1.4.7; Jobs: "Vorbedingung,
     * nicht Nachbereitung"). Head and foot are ONE component, hence living next to [renderChrome]
     * (Raskin).
     *
     * Deliberately NOT used by [EmbedHtml]/[EmbedDonationHtml] nor by the `?embed=1` variants of
     * [EventPublicHtml]/[ArticlePublicHtml] -- those never set `has-chrome` and have their own `<body>` shapes (see
     * [renderChrome] KDoc). The standard mode of [EventPublicHtml] uses it since V1.9.128, that of [ArticlePublicHtml] since V1.9.130.
     *
     * The Impressum/Datenschutz FULL TEXTS are German-only (see [LegalHtml]); only these LINK
     * LABELS are translated. `hreflang="de"` on the link is the standard mechanism that makes this
     * discrepancy explicit rather than silent (Tesler vs. Kare, Jobs decided for Tesler).
     *
     * Deliberately NO `?lang=` parameter on either link -- the target pages have only one language
     * version of the full text, so the footer link always points at the canonical, unparameterized
     * URL even when the surrounding chrome is currently in another language.
     *
     * [extra], when given, renders BEFORE the brand/legal line -- its one caller is
     * [SocialPublicHtml.legallyRemovedPage], whose footer additionally carries the "back to
     * timeline" link.
     *
     * V1.4.18 -- Nutzer-Beschwerde 2026-09-15: this line named the operator and "Lapis Cloud" as
     * plain text with no link to either. [branding].title is now wrapped in an `<a>` to
     * [ResolvedBranding.websiteUrl] when the operator configured one (`LAPIS_BRAND_WEBSITE_URL`,
     * see [network.lapis.cloud.server.branding.BrandConfig] KDoc) -- if not, it stays plain text,
     * unchanged from before. The "Lapis Cloud" substring inside [PublicUiStrings.operatedBy] is
     * ALWAYS linked to [LAPIS_CLOUD_PLATFORM_URL] (unconditional, mirrors the existing
     * `LegalHtml.renderImprintBody` precedent) -- every one of the eight [operatedBy] translations
     * ends with the literal words "Lapis Cloud" verbatim (untranslated brand name), so a plain
     * substring split suffices without per-language special-casing.
     */
    private const val LAPIS_CLOUD_PLATFORM_URL = "https://cloud.lapisproject.dev"
    private const val LAPIS_CLOUD_BRAND_NAME = "Lapis Cloud"

    fun FlowContent.renderPublicFooter(
        lang: PublicLanguage,
        baseUrl: String,
        branding: ResolvedBranding,
        extra: (FlowContent.() -> Unit)? = null,
    ) {
        val strings = stringsFor(lang)
        footer {
            extra?.invoke(this)
            p {
                if (branding.websiteUrl != null) {
                    a(href = branding.websiteUrl) {
                        attributes["rel"] = "noopener noreferrer"
                        +branding.title
                    }
                } else {
                    +branding.title
                }
                +" · "
                renderOperatedBy(strings.operatedBy)
            }
            p(classes = "footer-legal") {
                a(href = "$baseUrl/impressum") {
                    attributes["hreflang"] = "de"
                    +strings.legalImprint
                }
                span {
                    attributes["aria-hidden"] = "true"
                    +" · "
                }
                a(href = "$baseUrl/datenschutz") {
                    attributes["hreflang"] = "de"
                    +strings.legalPrivacy
                }
            }
        }
    }

    /**
     * Renders [operatedBy] with its trailing "Lapis Cloud" substring linked to
     * [LAPIS_CLOUD_PLATFORM_URL] (see [renderPublicFooter] KDoc). Falls back to plain text for the
     * (currently impossible, but non-throwing by design -- same posture as the rest of this file)
     * case where a future translation drops the literal brand name.
     */
    private fun FlowContent.renderOperatedBy(operatedBy: String) {
        val index = operatedBy.indexOf(LAPIS_CLOUD_BRAND_NAME)
        if (index < 0) {
            +operatedBy
            return
        }
        +operatedBy.substring(0, index)
        a(href = LAPIS_CLOUD_PLATFORM_URL) {
            attributes["rel"] = "noopener noreferrer"
            +LAPIS_CLOUD_BRAND_NAME
        }
        +operatedBy.substring(index + LAPIS_CLOUD_BRAND_NAME.length)
    }

    /**
     * `<link rel="alternate" hreflang="...">` for every [PublicLanguage] plus one `x-default` entry
     * pointing at [PublicLanguage.DEFAULT] -- only ever called for `index,follow` pages (`/`, `/s`,
     * `/s/{id}`), never `/transparenz` (stays `noindex,follow`, see [PublicTransparencyHtml]'s own
     * KDoc on why it must not be crawled at all).
     */
    fun HEAD.renderHreflangAlternates(
        baseUrl: String,
        currentPath: String,
    ) {
        PublicLanguage.entries.forEach { entry ->
            link(rel = "alternate", href = languageUrl(baseUrl = baseUrl, currentPath = currentPath, lang = entry)) {
                attributes["hreflang"] = entry.code
            }
        }
        link(rel = "alternate", href = languageUrl(baseUrl = baseUrl, currentPath = currentPath, lang = PublicLanguage.DEFAULT)) {
            attributes["hreflang"] = "x-default"
        }
    }
}
