package network.lapis.cloud.server.routes

import kotlinx.datetime.LocalDateTime
import kotlinx.html.ButtonType
import kotlinx.html.DD
import kotlinx.html.DL
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.FlowOrPhrasingContent
import kotlinx.html.FormMethod
import kotlinx.html.OL
import kotlinx.html.a
import kotlinx.html.aside
import kotlinx.html.body
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.dd
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.emailInput
import kotlinx.html.figure
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.hiddenInput
import kotlinx.html.hr
import kotlinx.html.html
import kotlinx.html.id
import kotlinx.html.img
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.textArea
import kotlinx.html.textInput
import kotlinx.html.title
import kotlinx.html.unsafe
import network.lapis.cloud.server.events.EventPolicy
import network.lapis.cloud.server.events.EventText
import network.lapis.cloud.server.share.ShareBarModel
import network.lapis.cloud.server.share.renderShareBar
import network.lapis.cloud.server.share.renderShareScript
import network.lapis.cloud.server.theme.publicStylesheetLinks
import network.lapis.cloud.shared.domain.EventRegistrationMessageLimits
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventTicketCode
import kotlin.uuid.Uuid

/**
 * Welle V1.4.3.1 "Veranstaltungen" -- the server-rendered, unauthenticated public surface (see
 * `registerEventPublicRoutes` KDoc). Same rendering discipline as [EmbedDonationHtml]/[EmbedHtml]:
 * `kotlinx.html`'s ordinary, HTML-escaping text-node/attribute APIs only, no `unsafe { }`/raw-string
 * concatenation anywhere in this file, same pattern `EmbedDonationHtml`/`EmbedHtml` already
 * establish. No `<script src>` except the share bar's same-origin `share.js` (V1.9.217, detail page only), and one
 * `application/ld+json` data block (the only `unsafe`, escaped).
 *
 * **Occupancy is always BINARY** ("Plätze frei" / "Warteliste"), never an exact remaining count --
 * no digit of a remaining-seats count may ever appear in the rendered HTML.
 *
 * V1.9.128 "Veranstaltungsseite: Kopfbereich, Layout, ?embed=1": the page now has TWO presentations ([EventPageMode]). The standard
 * mode carries the full [PublicChrome] header (brand, icon navigation, language switcher), a wide layout and the shared footer
 * (Impressum/Datenschutz as `$baseUrl/impressum`/`/datenschutz`). `?embed=1` keeps the slim, header-less `embed-page` shape for an
 * `<iframe>` on a partner website, with site-relative footer links that leave the frame (`target="_top"`). Every family-internal link
 * and redirect goes through [EventPageContext.href] so the mode (and the language) survive the whole registration flow. The page BODY
 * is German in every UI language (the event texts are); only the chrome is translated.
 *
 * V1.9.140: the detail page reads facts -> cover image -> description -> status callout -> registration card (the form used to sit above
 * the description). The card carries `id="anmeldung"`; the "Plätze" row links to it ("Zur Anmeldung") only when registration is possible
 * AND the description is not blank (otherwise there is nothing to skip). Token and follow-up pages and every error page pass
 * `noIndex = true` to [skeleton] (`<meta name="robots" content="noindex, nofollow">`, next to the `X-Robots-Tag` header the route sets);
 * the detail page (200) never does.
 */
internal object EventPublicHtml {
    /** One event's publicly-safe view -- assembled by the route handler OUTSIDE any transaction (Slowloris rule, see `SocialPublicRoutes` KDoc). */
    data class View(
        val title: String,
        val slug: String,
        val description: String,
        val locationText: String?,
        val onlineUrl: String?,
        val startsAt: LocalDateTime,
        val endsAt: LocalDateTime,
        val feeLabel: String,
        val full: Boolean,
        val registrationOpen: Boolean,
        /** Welle "Veranstaltungs-Titelbild" (Event Cover Image) -- additive. Absolute URL, non-null iff the event has a cover image set. See `EventCoverPolicy.coverImageUrl`. */
        val coverImageUrl: String? = null,
        /** V1.9.82 -- alt text of the cover image; falls back to the title when null. */
        val coverImageAlt: String? = null,
        /** V1.9.82 -- `true` once the event is over (`endsAt <= wallNow`): the page then says so and offers no registration form. */
        val hasEnded: Boolean = false,
        /**
         * V1.9.113 -- the public link to the online participation page of this event (`<base>/#/event-join/<slug>`), non-null only for a
         * Lapis online kind of a public, not yet ended event. It is the PAGE, never a room, a token or an external meeting link; the
         * window and the authorization are decided there.
         */
        val onlineJoinUrl: String? = null,
        /** Numeric fee for the schema.org `Offer` (JSON-LD); [feeLabel] stays the display text and is never parsed. */
        val feeAmount: java.math.BigDecimal = java.math.BigDecimal.ZERO,
        /** Currency of [feeAmount]; only emitted into JSON-LD if it is a three-letter upper-case code. */
        val feeCurrency: String = "EUR",
        /** End of the registration window (JSON-LD `Offer.validThrough`); `null` when open-ended. */
        val registrationClosesAt: LocalDateTime? = null,
        /**
         * Offer start for JSON-LD `Offer.validFrom`: the wall-time creation moment of the event, NOT a publication timestamp
         * (the data model has none). `null` omits `validFrom`.
         */
        val registrationOpensAt: LocalDateTime? = null,
        /** V1.9.243 -- the "Weitere Termine dieser Serie" block; `null` for a single event or when no other public upcoming date exists. */
        val series: SeriesSection? = null,
        /** V1.9.259 -- the event's id, for the signed-in visitor's link into the member area; `null` where a render test does not need it. */
        val eventId: Uuid? = null,
    )

    /** V1.9.243 -- the other upcoming public dates of the series this event belongs to. */
    data class SeriesSection(
        val sentence: String,
        /** All OTHER public upcoming dates of the series (the shown [items] plus [overflow]). */
        val moreCount: Int,
        val lastStartsAt: LocalDateTime,
        val items: List<SeriesItem>,
        /** How many further dates are not listed ([items] is capped); `0` when nothing was cut. */
        val overflow: Int,
    )

    data class SeriesItem(
        val slug: String,
        val startsAt: LocalDateTime,
        val changed: Boolean,
        val waitlist: Boolean,
    )

    /** V1.9.217 -- Open Graph description, preview image and JSON-LD of the STANDARD detail page, assembled by the route. */
    data class EventOgMeta(
        val description: String,
        val image: String?,
        val jsonLd: String,
    )

    fun eventPage(
        ctx: EventPageContext,
        view: View,
        /** V1.9.217 -- the share bar (STANDARD mode only; the route passes `null` in EMBED mode and when sharing is off). */
        share: ShareBarModel? = null,
        ogMeta: EventOgMeta? = null,
        /** V1.9.259 -- the signed-in visitor (STANDARD mode only; the route passes `null` in EMBED mode and for a signed-out visitor). */
        viewer: EventPublicViewer? = null,
        /** V1.9.344 -- the language choice of the page; `null` and [PublicContentMode.PLAIN] render exactly as before the translation existed. */
        content: PublicEventContent? = null,
    ): String =
        skeleton(
            ctx = ctx,
            heading = view.title,
            currentPath = "/veranstaltung/${view.slug}",
            ogImage = view.coverImageUrl,
            canonicalPath = "/veranstaltung/${view.slug}",
            share = share,
            ogMeta = ogMeta,
            translation = content?.takeIf { it.mode != PublicContentMode.PLAIN },
        ) {
            // The language of the TEXT blocks: the translation's language, or the content language of the original (PENDING/ORIGINAL_VIEW).
            val textLang =
                content?.takeIf { it.mode != PublicContentMode.PLAIN }?.let {
                    if (it.mode == PublicContentMode.TRANSLATED) it.deliveredLang else it.sourceLang
                }
            val canRegister = !view.hasEnded && view.registrationOpen
            // The jump link only makes sense when the description pushes the form down (V1.9.140).
            val showJump = canRegister && view.description.isNotBlank()
            factList {
                fact(label = "Wann") { +formatEventRange(start = view.startsAt, end = view.endsAt) }
                if (view.locationText != null || view.onlineUrl != null || view.onlineJoinUrl != null) {
                    fact(label = "Wo") {
                        whereLines(
                            locationText = view.locationText,
                            onlineUrl = view.onlineUrl,
                            onlineJoinUrl = view.onlineJoinUrl,
                            joinHint = true,
                        )
                    }
                }
                fact(label = "Teilnahme") { +view.feeLabel }
                // Occupancy stays BINARY -- never a count (see class KDoc).
                if (!view.hasEnded) {
                    fact(label = "Plätze") {
                        +(if (view.full) "Ausgebucht – Warteliste möglich" else "Plätze frei")
                        if (showJump) {
                            +" · "
                            a(href = "#anmeldung") { +"Zur Anmeldung" }
                        }
                    }
                }
            }
            if (view.coverImageUrl != null) {
                img(src = view.coverImageUrl, alt = view.coverImageAlt ?: view.title, classes = "event-cover") {
                    if (textLang != null) attributes["lang"] = textLang
                }
            }
            div(classes = "event-description") {
                if (textLang != null) attributes["lang"] = textLang
                // Plain text only: one <p> per paragraph (empty line), single line breaks become <br>. Text nodes are escaped by kotlinx.html.
                for (paragraph in EventText.paragraphs(EventText.normalizeMultiline(view.description))) {
                    p {
                        paragraph.forEachIndexed { index, line ->
                            if (index > 0) br()
                            +line
                        }
                    }
                }
            }
            when {
                view.hasEnded -> callout(text = "Diese Veranstaltung hat stattgefunden.")
                !view.registrationOpen -> callout(text = "Die Anmeldung ist für diese Veranstaltung derzeit nicht möglich.")
                view.full ->
                    callout(
                        text = "Diese Veranstaltung ist ausgebucht. Sie können sich auf die Warteliste setzen.",
                        waitlist = true,
                    )
            }
            if (canRegister) {
                registrationCard(
                    ctx = ctx,
                    slug = view.slug,
                    waitlist = view.full,
                    paid = view.feeAmount.signum() != 0,
                    view = view,
                    viewer = viewer,
                )
            }
            // Links are site-relative and would leave the frame in the slim embed variant, so the block is STANDARD-only.
            if (!ctx.isEmbed && view.series != null && view.series.items.isNotEmpty()) seriesSection(ctx = ctx, series = view.series)
        }

    private const val SERIES_VISIBLE_ROWS = 5

    private fun FlowContent.seriesSection(
        ctx: EventPageContext,
        series: SeriesSection,
    ) {
        section(classes = "event-series") {
            id = "weitere-termine"
            attributes["aria-labelledby"] = "weitere-termine-titel"
            h2 {
                id = "weitere-termine-titel"
                +"Weitere Termine dieser Serie"
            }
            p(classes = "section-note") {
                +"${series.sentence.replaceFirstChar { it.uppercase() }}. "
                +(if (series.moreCount == 1) "Noch 1 Termin" else "Noch ${series.moreCount} Termine")
                +", bis ${germanShortDate(series.lastStartsAt)}"
            }
            val head = series.items.take(SERIES_VISIBLE_ROWS)
            val rest = series.items.drop(SERIES_VISIBLE_ROWS)
            ol { head.forEach { seriesRow(ctx = ctx, item = it) } }
            if (rest.isNotEmpty()) {
                details {
                    summary { +"Alle anzeigen (${rest.size} weitere)" }
                    ol { rest.forEach { seriesRow(ctx = ctx, item = it) } }
                }
            }
            if (series.overflow > 0) {
                p(classes = "section-note") { +"… und ${series.overflow} weitere Termine" }
            }
        }
    }

    private fun OL.seriesRow(
        ctx: EventPageContext,
        item: SeriesItem,
    ) {
        li {
            a(href = ctx.href("/veranstaltung/${item.slug}")) {
                +"${germanShortDate(item.startsAt)}, ${germanTime(item.startsAt)} Uhr"
            }
            if (item.changed) span(classes = "event-tag") { +"geändert" }
            if (item.waitlist) span(classes = "event-tag") { +"Warteliste" }
        }
    }

    private fun FlowContent.factList(block: DL.() -> Unit) {
        dl(classes = "event-facts") { block() }
    }

    private fun DL.fact(
        label: String,
        value: DD.() -> Unit,
    ) {
        dt { +label }
        dd { value() }
    }

    /** Location, the optional public online link (plain text) and the optional link to the Lapis online participation page. */
    private fun DD.whereLines(
        locationText: String?,
        onlineUrl: String?,
        onlineJoinUrl: String?,
        joinHint: Boolean,
    ) {
        var first = true

        fun separator() {
            if (!first) br()
            first = false
        }
        if (locationText != null) {
            separator()
            +locationText
        }
        // Only set by the route when the administrator ticked "show the online link publicly" AND it is an https link (F1).
        if (onlineUrl != null) {
            separator()
            +"Online: $onlineUrl"
        }
        if (onlineJoinUrl != null) {
            separator()
            a(href = onlineJoinUrl) { +"Zur Online-Teilnahme" }
            if (joinHint) +" (der Zugang öffnet kurz vor Beginn)"
        }
    }

    private fun FlowContent.callout(
        text: String,
        waitlist: Boolean = false,
    ) {
        div(classes = if (waitlist) "event-callout event-callout--waitlist" else "event-callout") {
            attributes["role"] = "status"
            +text
        }
    }

    private fun FlowContent.registrationCard(
        ctx: EventPageContext,
        slug: String,
        waitlist: Boolean,
        paid: Boolean,
        view: View,
        viewer: EventPublicViewer?,
    ) {
        section(classes = "event-card") {
            id = "anmeldung"
            attributes["aria-labelledby"] = "anmeldung-titel"
            h2 {
                id = "anmeldung-titel"
                +(if (waitlist) "Auf die Warteliste" else "Anmeldung")
            }
            if (viewer != null && !ctx.isEmbed) {
                signedInBlock(ctx = ctx, slug = slug, waitlist = waitlist, paid = paid, view = view, viewer = viewer)
            } else if (!ctx.isEmbed) {
                // V1.9.259 -- signed-out STANDARD visitors who are members are pointed at their own account first.
                div(classes = "event-member-hint") {
                    p {
                        +MEMBER_HINT_TEXT
                        +" "
                        a(href = "${ctx.baseUrl}/app#/login") { +"Anmelden" }
                    }
                }
            }
            guestForm(ctx = ctx, slug = slug, waitlist = waitlist, forAdditionalGuests = viewer != null && !ctx.isEmbed)
        }
    }

    /** The paragraph above the guest form for a visitor who is not signed in (STANDARD mode only). */
    internal const val MEMBER_HINT_TEXT: String =
        "Sie sind Mitglied? Dann melden Sie sich bitte zuerst an und melden Sie sich danach im Mitgliederbereich " +
            "zur Veranstaltung an. So ist Ihre Anmeldung Ihrem Konto zugeordnet."

    /** The sentence under "Weitere Gäste anmelden": this form is NOT for the signed-in visitor. */
    internal const val ADDITIONAL_GUESTS_TEXT: String =
        "Dieses Formular ist nicht für Ihre eigene Anmeldung gedacht, sondern für weitere Gäste. " +
            "Tragen Sie hier Name und E-Mail-Adresse der Person ein, die Sie zusätzlich anmelden möchten."

    /**
     * V1.9.259 -- the signed-in visitor's block: "Angemeldet als ...", the one-click registration button (a bodiless POST, cookie-authenticated)
     * and, once registered, the disabled button with the reason. The guest form follows below, labelled as being for further guests.
     */
    private fun FlowContent.signedInBlock(
        ctx: EventPageContext,
        slug: String,
        waitlist: Boolean,
        paid: Boolean,
        view: View,
        viewer: EventPublicViewer,
    ) {
        val own = viewer.own
        val memberAreaUrl = "${ctx.baseUrl}/app#/events" + (view.eventId?.let { "/$it" } ?: "")
        p(classes = "event-signed-in") {
            +"Angemeldet als "
            strong { +viewer.displayName }
        }
        form(action = ctx.href("/veranstaltung/$slug/anmeldung/konto"), method = FormMethod.post, classes = "event-form") {
            button(type = ButtonType.submit, classes = "event-submit") {
                if (own != null) {
                    attributes["disabled"] = "disabled"
                    attributes["aria-disabled"] = "true"
                    attributes["aria-describedby"] = "anmeldung-status"
                }
                +(if (waitlist) "Auf die Warteliste setzen" else "Zur Veranstaltung anmelden")
            }
        }
        if (own == null) {
            if (paid) p(classes = "event-hint") { +"Danach geht es zur Zahlung." }
        } else {
            val note =
                when (own.status) {
                    EventRegistrationStatus.WAITLISTED -> "Sie stehen auf der Warteliste."
                    EventRegistrationStatus.PENDING_PAYMENT -> "Ihre Anmeldung ist noch nicht bezahlt."
                    else -> "Sie sind für diese Veranstaltung angemeldet."
                }
            p(classes = "event-registered-note") {
                id = "anmeldung-status"
                span {
                    attributes["aria-hidden"] = "true"
                    +"✓ "
                }
                +note
            }
            p(classes = "event-hint") {
                a(href = memberAreaUrl) {
                    +(if (own.status == EventRegistrationStatus.PENDING_PAYMENT) "Jetzt bezahlen" else "Im Mitgliederbereich verwalten")
                }
            }
        }
        hr(classes = "event-divider")
        h3 { +"Weitere Gäste anmelden" }
        p(classes = "event-hint") { +ADDITIONAL_GUESTS_TEXT }
    }

    private fun FlowContent.guestForm(
        ctx: EventPageContext,
        slug: String,
        waitlist: Boolean,
        forAdditionalGuests: Boolean,
    ) {
        form(action = ctx.href("/veranstaltung/$slug/anmeldung"), method = FormMethod.post, classes = "event-form") {
            honeypotField()
            div(classes = "event-field") {
                label {
                    htmlFor = "guestName"
                    +"Name"
                }
                textInput(name = "guestName") {
                    id = "guestName"
                    required = true
                    attributes["autocomplete"] = "name"
                    attributes["maxlength"] = EventPolicy.MAX_GUEST_NAME_LENGTH.toString()
                }
            }
            div(classes = "event-field") {
                label {
                    htmlFor = "guestEmail"
                    +"E-Mail-Adresse"
                }
                emailInput(name = "guestEmail") {
                    id = "guestEmail"
                    required = true
                    attributes["autocomplete"] = "email"
                    attributes["maxlength"] = EventPolicy.MAX_GUEST_EMAIL_LENGTH.toString()
                }
            }
            // V1.9.204 -- optional message to the organisers. Plain page without JavaScript, so no live character counter.
            div(classes = "event-field") {
                label {
                    htmlFor = "guestMessage"
                    +"Nachricht an die Veranstalter (optional)"
                }
                textArea(rows = "3") {
                    id = "guestMessage"
                    name = "nachricht"
                    attributes["maxlength"] = EventRegistrationMessageLimits.MAX_LENGTH.toString()
                    attributes["aria-describedby"] = "guestMessageHint"
                }
                p(classes = "event-hint") {
                    id = "guestMessageHint"
                    +(
                        "Ihre Nachricht sehen die Veranstalter. Gültig ist Ihre Anmeldung durch die Bestätigung, " +
                            "nicht durch eine Antwort auf Ihre Frage. Höchstens ${EventRegistrationMessageLimits.MAX_LENGTH} Zeichen."
                    )
                }
            }
            button(
                type = ButtonType.submit,
                classes = if (forAdditionalGuests) "event-submit event-submit--secondary" else "event-submit",
            ) {
                +(
                    when {
                        forAdditionalGuests && waitlist -> "Gast auf die Warteliste setzen"
                        forAdditionalGuests -> "Gast anmelden"
                        waitlist -> "Auf die Warteliste setzen"
                        else -> "Verbindlich anmelden"
                    }
                )
            }
            p(classes = "event-hint") { +"Sie erhalten eine Bestätigung per E-Mail." }
        }
    }

    private fun FORM.honeypotField() {
        // Klassischer No-JS-Bot-Schutz, siehe registerEventPublicRoutes KDoc -- ein echter Mensch
        // sieht/füllt dieses Feld nie aus. Versteckt per CSS-Klasse `.hp` (NICHT per Inline-Style: die CSP
        // `style-src 'self'` blockiert style-Attribute, das Feld wäre sonst sichtbar -- V1.9.128).
        div(classes = "hp") {
            attributes["aria-hidden"] = "true"
            label {
                htmlFor = "kommentar"
                +"Bitte freilassen"
            }
            textArea {
                id = "kommentar"
                name = "kommentar"
                attributes["tabindex"] = "-1"
                attributes["autocomplete"] = "off"
            }
        }
    }

    /** Validation failure of the registration form (400) -- never reflects the submitted values. */
    fun invalidInputPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Angaben unvollständig", currentPath = "/veranstaltung/$slug", noIndex = true) {
            callout(
                text =
                    "Bitte geben Sie Ihren Namen und eine gültige E-Mail-Adresse an. " +
                        "Eine Nachricht darf höchstens 500 Zeichen lang sein.",
            )
            p { a(href = ctx.href("/veranstaltung/$slug")) { +"Zurück zur Anmeldung" } }
        }

    /**
     * V1.9.259 -- the ONE answer of the public guest form for every accepted submission (new guest, duplicate, address of an account):
     * it must not tell the three apart, so it promises nothing about the outcome and shows no registration id.
     */
    fun thanksPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Danke", currentPath = "/veranstaltung/$slug/danke", noIndex = true) {
            callout(
                text =
                    "Danke. Wir haben Ihnen eine E-Mail geschickt. Falls Sie bereits Mitglied sind, finden Sie darin " +
                        "den Hinweis, wie Sie sich im Mitgliederbereich anmelden.",
            )
        }

    /** V1.9.259 -- where the payment provider returns to after a successful payment; replaces the former `/danke?r=` target. */
    fun paidPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Danke für Ihre Zahlung", currentPath = "/veranstaltung/$slug/bezahlt", noIndex = true) {
            callout(text = "Die Bestätigung mit Ihrem Ticket erhalten Sie per E-Mail.")
        }

    /** V1.9.259 -- 403 of the signed-in button POST when the same-origin check fails: a fixed text, nothing reflected, no effect. */
    fun forbiddenPage(ctx: EventPageContext): String =
        skeleton(ctx = ctx, heading = "Nicht erlaubt", currentPath = "/veranstaltungen", noIndex = true) {
            callout(text = "Diese Anfrage wurde abgelehnt. Bitte melden Sie sich über die Veranstaltungsseite an.")
        }

    fun waitlistPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Auf der Warteliste", currentPath = "/veranstaltung/$slug/warteliste", noIndex = true) {
            callout(
                text =
                    "Diese Veranstaltung ist ausgebucht. Sie stehen auf der Warteliste und werden " +
                        "benachrichtigt, sobald ein Platz frei wird.",
                waitlist = true,
            )
        }

    fun cancelledPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Vorgang abgebrochen", currentPath = "/veranstaltung/$slug/abgebrochen", noIndex = true) {
            callout(text = "Der Vorgang wurde abgebrochen. Es wurden keine Daten gespeichert.")
        }

    fun notFoundPage(ctx: EventPageContext): String =
        skeleton(ctx = ctx, heading = "Nicht gefunden", currentPath = "/veranstaltungen", noIndex = true) {
            callout(text = "Diese Seite existiert nicht oder ist nicht öffentlich zugänglich.")
        }

    fun tooManyRequestsPage(ctx: EventPageContext): String =
        skeleton(ctx = ctx, heading = "Zu viele Anfragen", currentPath = "/veranstaltungen", noIndex = true) {
            callout(text = "Bitte versuchen Sie es später erneut.")
        }

    fun serverErrorPage(ctx: EventPageContext): String =
        skeleton(ctx = ctx, heading = "Fehler", currentPath = "/veranstaltungen", noIndex = true) {
            callout(text = "Es ist ein Fehler aufgetreten. Bitte versuchen Sie es später erneut.")
        }

    fun malformedRequestPage(ctx: EventPageContext): String =
        skeleton(ctx = ctx, heading = "Ungültige Anfrage", currentPath = "/veranstaltungen", noIndex = true) {
            callout(text = "Die Anfrage konnte nicht verarbeitet werden.")
        }

    /**
     * Token pages (storno, zahlung, ticket) pass the DETAIL page as `currentPath` -- a bearer token or ticket code must never end up in a
     * link of the chrome (language switcher).
     */
    fun cancelConfirmPage(
        ctx: EventPageContext,
        slug: String,
        token: String,
    ): String =
        skeleton(ctx = ctx, heading = "Anmeldung stornieren", currentPath = "/veranstaltung/$slug", noIndex = true) {
            section(classes = "event-card") {
                p { +"Möchten Sie Ihre Anmeldung wirklich stornieren?" }
                form(action = ctx.href("/veranstaltung/$slug/storno"), method = FormMethod.post, classes = "event-form") {
                    hiddenInput(name = "token") { value = token }
                    button(type = ButtonType.submit, classes = "event-submit event-submit--danger") { +"Ja, stornieren" }
                }
            }
        }

    fun cancelledSuccessPage(
        ctx: EventPageContext,
        slug: String,
    ): String =
        skeleton(ctx = ctx, heading = "Anmeldung storniert", currentPath = "/veranstaltung/$slug", noIndex = true) {
            callout(text = "Ihre Anmeldung wurde storniert.")
        }

    /** Counterpart of [cancelConfirmPage] for `POST /veranstaltung/{slug}/zahlung` (Review MAJOR fix) -- same GET-renders/POST-mutates split, see `registerEventPublicRoutes` KDoc. */
    fun paymentConfirmPage(
        ctx: EventPageContext,
        slug: String,
        token: String,
    ): String =
        skeleton(ctx = ctx, heading = "Zahlung abschließen", currentPath = "/veranstaltung/$slug", noIndex = true) {
            section(classes = "event-card") {
                p { +"Bitte schließen Sie die Zahlung für Ihren Platz ab." }
                form(action = ctx.href("/veranstaltung/$slug/zahlung"), method = FormMethod.post, classes = "event-form") {
                    hiddenInput(name = "token") { value = token }
                    button(type = ButtonType.submit, classes = "event-submit") { +"Weiter zur Zahlung" }
                }
            }
        }

    /**
     * EMBED mode only: a payment service provider (Stripe Checkout) cannot be framed, so instead of a `303` inside the iframe the
     * visitor gets this page with a link that opens the checkout in the full browser window (`target="_top"`). [redirectUrl] comes
     * from the server (the PSP gateway), never from the request, and is escaped by kotlinx.html like every other attribute.
     */
    fun paymentHandoffPage(
        ctx: EventPageContext,
        slug: String,
        redirectUrl: String,
        /** V1.9.259 -- the sentence above the link; the default is the EMBED wording. */
        lead: String = "Die Zahlung öffnet sich im vollen Browserfenster.",
    ): String =
        skeleton(ctx = ctx, heading = "Zahlung abschließen", currentPath = "/veranstaltung/$slug", noIndex = true) {
            section(classes = "event-card") {
                p { +lead }
                a(href = redirectUrl, target = "_top", classes = "event-submit") {
                    attributes["rel"] = "noopener"
                    +"Weiter zur Zahlung"
                }
            }
        }

    /**
     * Welle V1.4.3.2 "Veranstaltungen: Ticketing/QR-Codes" -- the public ticket page's view model.
     * [canonicalCode] is the raw ticket code (canonical form, no separators) -- carried through so
     * the page's own `<img>`/PDF-download links can build the `?code=` query string; NEVER logged
     * (see `EventPublicRoutes`' own "never logs the full URI" discipline).
     *
     * **Carries NO personally identifying detail** (no name, no email, no registration id) -- the
     * strongest reading of the data-protection requirement in the wave plan: if this page's URL
     * leaks, it leaks nothing about who holds the ticket, only which event and when.
     */
    data class TicketView(
        val title: String,
        val startsAt: LocalDateTime,
        val endsAt: LocalDateTime,
        val locationText: String?,
        val onlineUrl: String?,
        val slug: String,
        val canonicalCode: String,
        /** V1.9.113 -- link to the online participation page of a Lapis online event (see [View.onlineJoinUrl]); null otherwise. */
        val onlineJoinUrl: String? = null,
    )

    /**
     * Deliberately server-rendered, not a KVision screen -- see `39-events.kuml.kts` file header
     * addendum "Why the ticket page is server-rendered, not KVision" for the full reasoning (the
     * ticket holder has no account and gets none).
     */
    fun ticketPage(
        ctx: EventPageContext,
        view: TicketView,
    ): String =
        skeleton(ctx = ctx, heading = view.title, currentPath = "/veranstaltung/${view.slug}", noIndex = true) {
            factList {
                fact(label = "Wann") { +formatEventRange(start = view.startsAt, end = view.endsAt) }
                if (view.locationText != null || view.onlineUrl != null || view.onlineJoinUrl != null) {
                    fact(label = "Wo") {
                        whereLines(
                            locationText = view.locationText,
                            onlineUrl = view.onlineUrl,
                            onlineJoinUrl = view.onlineJoinUrl,
                            joinHint = false,
                        )
                    }
                }
            }
            figure(classes = "event-qr") {
                img(
                    src = ctx.href("/veranstaltung/${view.slug}/ticket.svg?code=${view.canonicalCode}"),
                    alt = "QR-Code für den Einlass",
                ) {
                    attributes["width"] = "260"
                    attributes["height"] = "260"
                }
            }
            p(classes = "event-ticket-code") { +EventTicketCode.formatForDisplay(view.canonicalCode) }
            p { a(href = ctx.href("/veranstaltung/${view.slug}/ticket.pdf?code=${view.canonicalCode}")) { +"Als PDF herunterladen" } }
        }

    /** A valid-code-but-not-yet-ticketable status -- rendered with the TRUE reason (the caller holds a genuine code, so an honest status line is the right posture here, unlike the neutral 404 an unknown/wrong-event code gets). */
    fun ticketNotConfirmedPage(
        ctx: EventPageContext,
        slug: String,
        status: EventRegistrationStatus,
    ): String {
        val message =
            when (status) {
                EventRegistrationStatus.PENDING_PAYMENT -> "Die Zahlung für diese Anmeldung ist noch nicht abgeschlossen."
                EventRegistrationStatus.WAITLISTED -> "Diese Anmeldung steht auf der Warteliste -- es wurde noch kein Ticket ausgestellt."
                EventRegistrationStatus.CANCELLED -> "Diese Anmeldung wurde storniert."
                EventRegistrationStatus.EXPIRED -> "Diese Anmeldung ist abgelaufen."
                // CONFIRMED never reaches this function -- EventPublicRoutes renders ticketPage() instead.
                EventRegistrationStatus.CONFIRMED -> "Diese Anmeldung ist bestätigt."
            }
        return skeleton(ctx = ctx, heading = "Kein Ticket verfügbar", currentPath = "/veranstaltung/$slug", noIndex = true) {
            callout(text = message)
        }
    }

    /**
     * [PublicChrome] header + wide layout in [EventPageMode.STANDARD]; the slim `embed-page` shape in [EventPageMode.EMBED].
     * [currentPath] is the site-relative path (NO query) the language switcher points to; [canonicalPath], when non-null, adds the
     * canonical link (plus hreflang alternates in STANDARD mode). The EMBED variant is always `noindex` and canonicalises onto the
     * STANDARD URL, so it never creates duplicate content.
     */
    private fun skeleton(
        ctx: EventPageContext,
        heading: String,
        currentPath: String,
        /** Welle "Veranstaltungs-Titelbild" (Event Cover Image) -- when non-null, rendered as `og:image` so a shared event link previews with the cover image. `kotlinx.html`'s ordinary attribute API escapes it, same as every other value this file ever writes -- see class KDoc. */
        ogImage: String? = null,
        canonicalPath: String? = null,
        /** V1.9.140 -- token/follow-up and error pages: `noindex, nofollow` (replaces, never duplicates, the EMBED `noindex`). */
        noIndex: Boolean = false,
        /** V1.9.217 -- only the 200 detail page passes it; a `noIndex` page or the EMBED mode never renders it. */
        share: ShareBarModel? = null,
        ogMeta: EventOgMeta? = null,
        /** V1.9.344 -- the marking of a machine-translated / original / pending text; `null` = nothing is added to the page (byte-identical output). */
        translation: PublicEventContent? = null,
        content: FlowContent.() -> Unit,
    ): String =
        createHTML(prettyPrint = false).html {
            check(share == null || !noIndex) { "The share bar must never render on a noindex page" }
            val shareBar = if (ctx.isEmbed || noIndex) null else share
            attributes["lang"] = if (ctx.isEmbed) "de" else ctx.lang.code
            head {
                meta(charset = "utf-8")
                meta(name = "viewport", content = "width=device-width, initial-scale=1")
                title { +"$heading – ${ctx.brandTitle}" }
                publicStylesheetLinks()
                val robots =
                    when {
                        noIndex -> "noindex, nofollow"
                        ctx.isEmbed -> "noindex"
                        // The original view of a translated page is a duplicate of the canonical page; the share bar and OG stay (no `nofollow`).
                        translation?.mode == PublicContentMode.ORIGINAL_VIEW -> "noindex"
                        else -> null
                    }
                if (robots != null) meta(name = "robots", content = robots)
                if (ctx.isEmbed) {
                    if (canonicalPath != null) link(rel = "canonical", href = "${ctx.baseUrl}$canonicalPath")
                } else if (canonicalPath != null) {
                    link(
                        rel = "canonical",
                        href = PublicChrome.languageUrl(baseUrl = ctx.baseUrl, currentPath = canonicalPath, lang = ctx.lang),
                    )
                    with(PublicChrome) { renderHreflangAlternates(baseUrl = ctx.baseUrl, currentPath = canonicalPath) }
                }
                if (ogMeta != null && !ctx.isEmbed && !noIndex && canonicalPath != null) {
                    val pageUrl = PublicChrome.languageUrl(baseUrl = ctx.baseUrl, currentPath = canonicalPath, lang = ctx.lang)
                    for (
                    (property, value) in
                    listOf(
                        "og:title" to heading,
                        "og:description" to ogMeta.description,
                        "og:url" to pageUrl,
                        "og:type" to "website",
                        "og:site_name" to ctx.brandTitle,
                    )
                    ) {
                        meta {
                            attributes["property"] = property
                            attributes["content"] = value
                        }
                    }
                    meta(name = "twitter:card", content = "summary")
                    if (ogMeta.image != null) {
                        meta {
                            attributes["property"] = "og:image"
                            attributes["content"] = ogMeta.image
                        }
                    }
                    // The only `unsafe` of this file: a data block whose JSON is escaped by EventShareMeta.escapeForScriptBlock.
                    script(type = "application/ld+json") { unsafe { +ogMeta.jsonLd } }
                } else if (ogImage != null) {
                    meta {
                        attributes["property"] = "og:image"
                        attributes["content"] = ogImage
                    }
                }
                renderShareScript(shareBar)
            }
            if (ctx.isEmbed) {
                body {
                    div("embed-page event-embed") {
                        h1 { +ctx.brandTitle }
                        h2 { +heading }
                        content()
                        // Site-relative, `target="_top"`: leaves the iframe; the start page has no embed mode.
                        p { a(href = "/", target = "_top") { +"Zur Startseite" } }
                        p(classes = "section-note") {
                            a(href = "/impressum", target = "_top") { +"Impressum" }
                            +" · "
                            a(href = "/datenschutz", target = "_top") { +"Datenschutz" }
                        }
                    }
                }
            } else {
                body(classes = "has-chrome event-wide") {
                    with(PublicChrome) {
                        renderChrome(
                            lang = ctx.lang,
                            active = PublicChrome.NavTarget.EVENTS,
                            baseUrl = ctx.baseUrl,
                            branding = ctx.branding,
                            currentPath = currentPath,
                            nav = ctx.nav,
                        )
                    }
                    main {
                        attributes["id"] = "main"
                        // The page content is German in every UI language (see PublicOverviewHtml's event list).
                        div {
                            attributes["lang"] = "de"
                            if (translation != null) renderTranslationNote(ctx = ctx, translation = translation, slug = canonicalPath)
                            h1(classes = "event-title") {
                                if (translation != null) {
                                    attributes["lang"] =
                                        if (translation.mode ==
                                            PublicContentMode.TRANSLATED
                                        ) {
                                            translation.deliveredLang
                                        } else {
                                            translation.sourceLang
                                        }
                                }
                                +heading
                            }
                            content()
                        }
                        // Outside the lang="de" wrapper on purpose: the labels follow the UI language (V1.9.217).
                        if (shareBar != null) renderShareBar(model = shareBar, strings = PublicChrome.stringsFor(ctx.lang))
                    }
                    with(PublicChrome) { renderPublicFooter(lang = ctx.lang, baseUrl = ctx.baseUrl, branding = ctx.branding) }
                }
            }
        }

    /**
     * V1.9.344 -- the marking line right above the heading. Every text in the chrome language inside the `lang="de"` wrapper carries its own `lang`.
     * Links are site-relative and built from the page's own path plus a validated language code (never from request input).
     */
    private fun FlowContent.renderTranslationNote(
        ctx: EventPageContext,
        translation: PublicEventContent,
        slug: String?,
    ) {
        val strings = PublicChrome.stringsFor(ctx.lang)
        val path = slug ?: return
        val withLang = PublicChrome.languageUrl(baseUrl = "", currentPath = path, lang = ctx.lang)
        when (translation.mode) {
            PublicContentMode.TRANSLATED -> {
                val originalHref = withLang + (if (withLang.contains('?')) "&" else "?") + "original=1"
                aside(classes = "mt-note") {
                    attributes["role"] = "note"
                    attributes["lang"] = ctx.lang.code
                    +strings.mtLabel
                    +" · "
                    a(href = originalHref) { renderTemplate(template = strings.mtShowOriginal) { sourceName(translation.sourceLang) } }
                }
            }
            PublicContentMode.ORIGINAL_VIEW ->
                p(classes = "mt-note") {
                    attributes["lang"] = ctx.lang.code
                    +strings.mtOriginalLabel
                    +" · "
                    a(href = withLang) { +strings.mtShowTranslation }
                }
            PublicContentMode.PENDING ->
                p(classes = "mt-note") {
                    attributes["role"] = "status"
                    attributes["lang"] = ctx.lang.code
                    +strings.mtPending
                }
            PublicContentMode.PLAIN -> Unit
        }
    }

    /** The language name in its own language, as a `lang`-marked span (for the "show original ({0})" link). */
    private fun FlowOrPhrasingContent.sourceName(code: String) {
        span {
            attributes["lang"] = code
            +(PublicLanguage.parse(code)?.nativeName ?: code)
        }
    }

    /** Splits [template] at its ONE `{0}` and renders the placeholder through [placeholder]. Never formats (nothing in the template is trusted as a format). */
    private fun FlowOrPhrasingContent.renderTemplate(
        template: String,
        placeholder: FlowOrPhrasingContent.() -> Unit,
    ) {
        val index = template.indexOf("{0}")
        if (index < 0) {
            +template
            return
        }
        +template.substring(0, index)
        placeholder()
        +template.substring(index + 3)
    }
}
