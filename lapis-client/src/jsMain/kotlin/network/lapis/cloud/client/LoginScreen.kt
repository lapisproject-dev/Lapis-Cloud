package network.lapis.cloud.client

import io.kvision.html.Autocomplete
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.InputType
import io.kvision.html.div
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.VPanel
import io.kvision.panel.vPanel
import io.kvision.utils.perc
import io.kvision.utils.px
import kotlinx.browser.window
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IAuthService

/**
 * Screen 1 of the V0.7.3 plan. Calls the real `POST /api/auth/login` HTTP route (see [AuthHttp])
 * -- NOT an RPC method, see `IAuthService` KDoc for why. On success, immediately calls
 * `getSessionInfo()` (RPC, the session cookie is already set by then) to populate
 * [AppState.session] with the real role/expiry, rather than trusting the login response body.
 *
 * Error handling: the server's own response text is shown verbatim -- it is already
 * account-enumeration-hardened (identical generic text for unknown email / wrong password / a
 * departed-or-rejected account, see `AuthRoutes` KDoc), so this screen adds NO further
 * differentiation on top of it; doing so would defeat the server's own hardening.
 */
fun renderLoginScreen(container: SimplePanel) {
    container.vPanel(spacing = 10) {
        addCssClass("mx-auto")
        maxWidth = AUTH_CARD_MAX_WIDTH_PX.px
        width = 100.perc
        marginTop = 64.px

        // V1.4.7 "Root-Verlinkung": das Marken-Lockup ersetzt hier `h1(Branding.title)` -- der
        // Screen behält dafür ein eigenes, screenspezifisches h1 (Design-Team-Review V1.4.7).
        brandLockup()
        pageHeader(tr("Anmelden"))

        // V1.9.89: only when a valid returnTo is present; static text, never the URL or a client name.
        if (currentReturnTo() != null) {
            p(tr("Nach der Anmeldung geht es mit der Verbindung Ihres Assistenten weiter."))
        } else if (!Branding.keycloakMode) {
            // V1.9.397: the page the person wanted before the login (kind only, never an id or a title). V1.9.398: not in the main view of
            // Keycloak mode -- the target is not carried through the SSO redirect; the emergency panel shows it instead.
            PendingRoute.peekKind()?.let { kind -> p(pendingRouteHint(kind), className = "text-muted lapis-pending-route") }
        }

        // V1.7.2 sub-wave 2b "Keycloak als externe Benutzerverwaltung -- UI": read BEFORE any RPC
        // round-trip, same as `Branding.title`/`logoUrl` -- see `Branding.keycloakMode` KDoc.
        if (Branding.keycloakMode) {
            renderKeycloakLoginPanel(this)
        } else {
            p(tr("Bitte melden Sie sich mit Ihrer E-Mail-Adresse an."))
            renderEmailPasswordLoginForm(this)
            renderForgotPasswordToggle(this)
        }

        // V1.9.315 -- hidden when the admin switched the online membership application off (or in Keycloak mode).
        if (membershipApplicationOpenNow()) {
            div {
                marginTop = 8.px
                link(tr("Noch kein Konto? Jetzt Mitglied werden."), url = "#${Routes.REGISTER}")
            }
        }

        // V0.11.0 FRIEND self-registration -- third entry link, for a caller who wants NOTHING but
        // video-conference access (no Beitritt, no board approval). Deliberately its own paragraph,
        // not merged into the REGISTER link above, so the copy can be honest about the narrower
        // scope right where the choice is made.
        div {
            marginTop = 8.px
            link(tr("Nur an einer Videokonferenz teilnehmen? Freund-Konto anlegen."), url = "#${Routes.REGISTER_FRIEND}")
        }

        // V0.8.2 OIDC-Gastzugang-Federation: a plain, full-page-navigation link (NOT an SPA hash
        // route) to the server-rendered "log in with your home server" entry point -- see
        // `network.lapis.cloud.server.routes.OidcRoutes` KDoc. This is the only UI touch-point this
        // wave makes; the guest timeline badge is a separate wave (V0.8.4).
        div {
            marginTop = 8.px
            link(
                tr("Gast eines anderen Lapis-Cloud-Servers? Mit Heimatserver anmelden."),
                url = "/federation/oidc/rp/login",
                // Echte volle Seitennavigation, keine SPA-Hash-Route -- ohne dieses Opt-out fängt
                // das globale `Link.useDataNavigoForLinks = true` (App.kt main()) den Klick ab und
                // navigo behandelt den Pfad faelschlich als unbekannte Client-Route (notFound).
                dataNavigo = false,
            )
        }

        // Welle V1.4.6 "Öffentliche Startseite" -- ein kleiner Rücklink zur neuen, server-
        // gerenderten Landingpage unter "/". Echte volle Seitennavigation (kein Hash-Routen-Ziel),
        // dasselbe dataNavigo = false-Opt-out wie beim OIDC-Federation-Link oben -- ohne dieses
        // Opt-out fängt das globale Link.useDataNavigoForLinks (App.kt main()) den Klick ab.
        div {
            marginTop = 8.px
            link(tr("Zur öffentlichen Startseite"), url = "/", dataNavigo = false)
        }
    }
}

/**
 * The classic email/password form -- extracted (V1.7.2 sub-wave 2b) so the SAME form can be
 * mounted either as the screen's primary content (non-Keycloak deployments) or collapsed behind
 * [renderEmergencyAdminLoginToggle]'s disclosure (Keycloak mode, vault spec decision 3). Behaviour
 * is byte-for-byte what [renderLoginScreen] always did: `POST /api/auth/login`, then
 * `getSessionInfo()` on success (see this file's class KDoc).
 */
private fun renderEmailPasswordLoginForm(parent: SimplePanel): LapisField {
    val form = parent.lapisForm()
    // Zwei Felder, beide Pflicht: weder Stern noch Legende -- `aria-required` steht trotzdem an beiden.
    val emailField =
        form.textField(
            label = tr("E-Mail"),
            type = InputType.EMAIL,
            required = true,
            autocomplete = Autocomplete.USERNAME,
        )
    // Regel NUR "nicht leer" (required): `Validation.passwordHint` wird hier nie aufgerufen -- ein altes, damals gültiges
    // Passwort darf die Oberfläche nicht für falsch erklären.
    val passwordField =
        form.passwordField(
            label = tr("Passwort"),
            required = true,
            autocomplete = Autocomplete.CURRENT_PASSWORD,
            reveal = true,
        )
    val loginButton = newActionButton(ActionIcon.ENTER, tr("Anmelden"), ButtonStyle.PRIMARY)
    form.buttons(primary = loginButton, enterSubmits = true)
    // V1.9.89: true once the page is being left for the consent page -- the button then stays disabled until the browser navigates.
    var leaving = false
    loginButton.onClick {
        form.submit(loginButton, restoreDisabled = { leaving }) {
            val email = emailField.value.trim()
            val pw = passwordField.value
            val loginError = AuthHttp.login(email, pw)
            if (loginError != null) {
                // Der Servertext wörtlich: er ist bereits gegen Kontoaufzählung gehärtet (siehe KDoc oben).
                form.showFormError(loginError)
                return@submit
            }
            val session = guarded { rpcService<IAuthService>().getSessionInfo() }
            if (session != null) {
                leaving = completeLogin(session)
            } else {
                form.showFormError(tr("Anmeldung erfolgreich, aber Sitzungsdaten konnten nicht geladen werden."))
            }
        }
    }
    return emailField
}

/**
 * V1.9.89: the single success path of every password login (classic form AND the emergency-admin form, which reuses
 * [renderEmailPasswordLoginForm]). With a valid `returnTo` (an OAuth authorize URL, see `safeReturnTo`) the browser jumps
 * there by a full-page `location.replace` -- no toast (it would flash and vanish), no dashboard. Otherwise: toast and dashboard, as always.
 * `true` = the page is being left. Known limitation: `aria-busy` returns to `false` in `runBusy`'s `finally` before the page changes.
 */
internal fun completeLogin(session: SessionInfoDto): Boolean {
    AppState.setSession(session)

    fun welcome() = notifySuccess(gettext("Willkommen, %1.", session.displayName))
    return continueAfterLogin(
        currentMemberId = session.memberId,
        dashboard = {
            welcome()
            navigateTo(Routes.DASHBOARD)
        },
        navigate = {
            welcome()
            navigateTo(it)
        },
    )
}

/** Binds to the JS global `encodeURIComponent` -- no Kotlin/JS stdlib wrapper (cf. `decodeURIComponent` in Routing.kt). */
private external fun encodeURIComponent(value: String): String

/**
 * V1.7.2 sub-wave 2b "Keycloak als externe Benutzerverwaltung -- UI" -- the Keycloak-mode branch of
 * the login screen ([Branding.keycloakMode] `== true`). Replaces the email/password form with a
 * single, clearly-labeled button doing a FULL PAGE navigation (not an SPA/navigo-intercepted link)
 * to `/auth/keycloak/start` (the server-side OIDC-RP entry point of Wave 1) -- same `dataNavigo =
 * false` opt-out the federation login link below already establishes, and for the same reason: KVision's
 * global `Link.useDataNavigoForLinks = true` (`App.kt` `main()`) would otherwise intercept the click and
 * navigo would treat the path as an unknown client route (`notFound`). Styled as a real button
 * (`btn btn-primary`) via `addCssClasses` -- it is still an `<a>` under the hood, which is exactly what
 * makes the `dataNavigo = false` opt-out apply.
 *
 * Keeps [renderEmergencyAdminLoginToggle]'s small, collapsed-by-default disclosure with the classic
 * email/password form underneath (vault spec decision 3, "Notfall-Login für Admins bleibt bestehen") --
 * reachable, but not the prominent default UI an ordinary member sees. No "Passwort vergessen?" toggle
 * here: password reset is a 404 server-side in Keycloak mode (Wave 1 `AuthRoutes`/`PasswordResetService`),
 * so offering the link would be a dead end.
 */
private fun renderKeycloakLoginPanel(parent: SimplePanel) {
    parent.p(tr("Bitte melden Sie sich über Ihre Organisation an."))
    parent.link(
        gettext("Mit %1 anmelden", Branding.title),
        // V1.9.89: carry a valid returnTo through the SSO round trip (the server keeps it in a short-lived cookie).
        url = currentReturnTo()?.let { "/auth/keycloak/start?returnTo=" + encodeURIComponent(it) } ?: "/auth/keycloak/start",
        dataNavigo = false,
    ) {
        addCssClasses("btn btn-primary")
        // V1.9.398: the SSO redirect does not carry the remembered page, so it is dropped here (the emergency form keeps it).
        onClick { PendingRoute.clear() }
    }
    // Review fix (MINOR 3): rendering this unconditionally made the form a dead end whenever this
    // deployment has `KeycloakConfig.emergencyAdminLoginEnabled == false` -- every local login is
    // then rejected server-side, indistinguishable in the UI from a wrong-password error. See
    // `Branding.emergencyAdminLoginEnabled` KDoc.
    if (Branding.emergencyAdminLoginEnabled) {
        renderEmergencyAdminLoginToggle(parent)
    }
}

/**
 * The emergency ADMIN path of Keycloak mode (vault spec decision 3): a discreet, collapsed-by-default
 * disclosure that reveals the classic email/password form on click -- same toggle mechanics as
 * [renderForgotPasswordToggle] (a `<button>` with `aria-expanded`, not a link). Deliberately
 * NOT offered to ordinary members as a prominent choice: only an ADMIN account can actually use it (a
 * non-ADMIN local password login is rejected server-side in Keycloak mode, see `AuthService
 * .changePassword` KDoc "keycloakConfig" for the mirrored server-side gate on the self-service path --
 * the LOGIN route itself has no role to check against before authentication, so this stays a UI-level
 * discretion, not an enforcement boundary).
 */
private fun renderEmergencyAdminLoginToggle(parent: SimplePanel) {
    val panel = VPanel(spacing = 10) { hide() }
    panel.id = EMERGENCY_PANEL_ID
    val toggle = disclosureButton(tr("Interner Notfall-Zugang für Administratoren"), EMERGENCY_PANEL_ID)
    parent.add(toggle)
    parent.add(panel)
    // V1.9.397/398: the remembered page is kept by this path, so it is named inside the panel.
    val hintId = "$EMERGENCY_PANEL_ID-hint"
    val pendingKind = PendingRoute.peekKind()
    if (pendingKind != null && currentReturnTo() == null) {
        panel.p(pendingRouteHint(pendingKind), className = "text-muted lapis-pending-route") { id = hintId }
    }
    val emailField = renderEmailPasswordLoginForm(panel)
    if (pendingKind != null && currentReturnTo() == null) emailField.addDescription(hintId)
    toggle.onClick { toggleDisclosure(toggle, panel, emailField) }
}

private const val EMERGENCY_PANEL_ID = "lapis-login-emergency-panel"
private const val RESET_PANEL_ID = "lapis-login-reset-panel"

/** V1.9.398 (UI-11): the toggle of a collapsed panel is a real button with `aria-expanded` and `aria-controls`. */
private fun disclosureButton(
    label: String,
    panelId: String,
): Button {
    val button = Button(label, style = ButtonStyle.LINK, className = "p-0 lapis-print-hide")
    button.addCssClasses("align-self-start text-start")
    button.setAttribute("aria-expanded", "false")
    button.setAttribute("aria-controls", panelId)
    return button
}

/** Opens or closes [panel]; on opening the first field gets the focus, on closing it stays on the [toggle]. */
private fun toggleDisclosure(
    toggle: Button,
    panel: VPanel,
    firstField: LapisField,
) {
    val opening = !panel.visible
    if (opening) panel.show() else panel.hide()
    toggle.setAttribute("aria-expanded", opening.toString())
    if (opening) window.setTimeout({ firstField.focus() }, 0)
}

/** Minimal request+confirm "forgot password" flow -- see V0.7.3 plan Open Question 3. Collapsed
 * behind a toggle link so it doesn't crowd the primary login form. */
private fun renderForgotPasswordToggle(parent: SimplePanel) {
    val panel = VPanel(spacing = 6) { hide() }
    panel.id = RESET_PANEL_ID
    val toggle = disclosureButton(tr("Passwort vergessen?"), RESET_PANEL_ID)
    parent.add(toggle)
    parent.add(panel)
    val explanationId = "$RESET_PANEL_ID-explanation"

    panel.p(
        tr(
            "Geben Sie Ihre E-Mail-Adresse ein, um einen Link zum Zurücksetzen anzufordern. " +
                "Erhalten Sie eine Bestätigung, tragen Sie anschließend den Token und Ihr neues Passwort ein.",
        ),
    ) {
        id = explanationId
    }
    val requestForm = panel.lapisForm()
    val resetEmail =
        requestForm.textField(
            label = tr("E-Mail"),
            type = InputType.EMAIL,
            required = true,
            autocomplete = Autocomplete.USERNAME,
        )
    resetEmail.addDescription(explanationId)
    toggle.onClick { toggleDisclosure(toggle, panel, resetEmail) }
    val requestButton = Button(tr("Zurücksetzen anfordern"), style = ButtonStyle.OUTLINEPRIMARY)
    requestForm.buttons(primary = requestButton)
    // V1.9.81: the mail can wait in the send queue (hourly budget, a busy relay). ALWAYS the same sentence -- it must never depend on
    // whether the address is registered or on the state of the budget (that would be an account-enumeration oracle).
    panel.div(tr("Die E-Mail kann einige Minuten brauchen."), className = "text-muted small")
    requestButton.onClick {
        requestForm.submit(requestButton) {
            val error = AuthHttp.requestPasswordReset(resetEmail.value.trim())
            if (error != null) {
                requestForm.showFormError(error)
            } else {
                notifyInfo(tr("Falls diese E-Mail registriert ist, wurde ein Link versendet."))
            }
        }
    }

    panel.div { marginTop = 8.px }
    val confirmForm = panel.lapisForm()
    val resetToken =
        confirmForm.textField(
            label = tr("Token (aus der E-Mail bzw. vom Betreiber)"),
            required = true,
            autocomplete = Autocomplete.ONE_TIME_CODE,
        )
    val newPassword =
        confirmForm.passwordField(
            label = tr("Neues Passwort"),
            required = true,
            autocomplete = Autocomplete.NEW_PASSWORD,
            reveal = true,
            hint = gettext("Mindestens %1 Zeichen.", Validation.PASSWORD_MIN_LENGTH),
            rule = { FormRules.newPassword(value = it, email = "") },
        )
    val confirmButton = Button(tr("Neues Passwort setzen"), style = ButtonStyle.OUTLINEPRIMARY)
    confirmForm.buttons(primary = confirmButton, enterSubmits = true)
    confirmButton.onClick {
        confirmForm.submit(confirmButton) {
            val error = AuthHttp.confirmPasswordReset(resetToken.value.trim(), newPassword.value)
            if (error != null) {
                confirmForm.showFormError(error)
            } else {
                notifySuccess(tr("Passwort wurde geändert -- bitte melden Sie sich neu an."))
                panel.hide()
            }
        }
    }
}
