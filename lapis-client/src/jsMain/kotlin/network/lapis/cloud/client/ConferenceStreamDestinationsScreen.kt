package network.lapis.cloud.client

import io.kvision.core.Widget
import io.kvision.form.select.Select
import io.kvision.form.text.Text
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.icon
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import network.lapis.cloud.shared.domain.ConferenceStreamDestinationDto
import network.lapis.cloud.shared.domain.ConferenceStreamKeyKind
import network.lapis.cloud.shared.domain.ConferenceStreamPlatform
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IConferenceStreamingService

/**
 * V1.0 Videokonferenzen (Kleinsitzung), Wave 3 "Externes Streaming" -- the ADMIN-only Stream-Ziele
 * (destination) CRUD screen. Ran the same mandatory UI/UX-Design-Team review as `ConferenceScreen.kt`'s
 * own Wave 3 section (root `CLAUDE.md`) -- see that file's KDoc for the full cross-file D-item list;
 * this file's own load-bearing decisions:
 *
 * - **D1 (Kare/Atkinson/Jobs "never relaxed") -- the stream key is write-only, exactly like a
 *   password field, and STAYS that way.** [renderDestinationEditModal]'s key field is `password`,
 *   ALWAYS starts empty with the literal placeholder text "unverändert lassen" (never prefilled --
 *   [ConferenceStreamDestinationDto.streamKeyMask] is always the constant `"********"`, never real
 *   key material, see that field's own KDoc), and carries a small lock icon (Font Awesome `fa-lock`, `aria-hidden`; the guideline forbids emoji) next to it -- the
 *   one non-technical visual cue that this field behaves differently from every other text field on
 *   the page. On save, [renderDestinationEditModal] shows a real, VISIBLE re-masking confirmation
 *   ("Gespeichert -- Schlüssel wird nicht erneut angezeigt.") rather than silently closing the modal,
 *   so the admin SEES the secret leave their control (Atkinson's "gulf of evaluation" fix) -- the
 *   modal only closes a beat after that message is shown, via `onSaved` running after a brief pause
 *   is deliberately NOT implemented as an artificial timeout here; instead the confirmation renders
 *   inline in the modal body and the admin closes it themselves via "Fertig", so there is no
 *   race between "did it save?" and the modal disappearing.
 * - **D9 (Zhuo/Rams) -- the list view is plain CRUD, no unearned decoration**: `label`, a small
 *   PLATFORM-TYPE glyph (never a trademarked logo, see [conferenceStreamPlatformGlyph] -- brand risk),
 *   `enabled`, and `streamKeySetAt` ("Schlüssel gesetzt am …") so an admin managing several
 *   destinations over months can tell a stale/never-rotated destination from a fresh one WITHOUT
 *   opening edit mode. [ConferenceStreamDestinationDto.rtmpUrl]/`createdByDisplayName` are shown too
 *   (ADMIN-only view, non-secret) but the masked key itself never appears outside edit mode either.
 *
 * **Never returns/reads the plaintext stream key anywhere** -- there is no RPC method on
 * [IConferenceStreamingService] whose return type CAN carry it (see that interface's own KDoc
 * "credential storage model"); this screen simply has nothing to display even if it wanted to.
 *
 * **Role gating**: every method this screen calls (`listDestinations`/`createDestination`/
 * `updateDestination`/`setDestinationEnabled`/`deleteDestination`) is ADMIN-only server-side (see
 * [IConferenceStreamingService] KDoc "Why ADMIN-only for destination CRUD") -- `Routing.kt` gates the
 * whole route at ADMIN, mirroring [Routes.BACKUP]'s own precedent (the first ADMIN-only route in this
 * client), so there is no narrower in-screen role split to make, unlike `CostCentersScreen.kt`'s own
 * `canManage`.
 */
fun renderConferenceStreamDestinationsScreen(container: SimplePanel) {
    val root =
        container.pageShell(PageWidth.FORM, spacing = 14)
    val header = root.pageHeader(tr("Stream-Ziele"), intro = PageIntros.forRoute(Routes.CONFERENCE_STREAM_DESTINATIONS))

    val createHost = root.vPanel(spacing = 8)
    val listPanel = root.vPanel(spacing = 8)

    fun refreshList() {
        listPanel.removeAll()
        listPanel.div(tr("Wird geladen …")) { addCssClasses("text-muted small") }
        AppScope.launch {
            val destinations =
                try {
                    rpcService<IConferenceStreamingService>().listDestinations()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    listPanel.removeAll()
                    when (
                        streamDestinationsLoadState(e) {
                            rpcService<IConferenceStreamingService>().getStreamingAvailability().enabled
                        }
                    ) {
                        StreamLoadState.UNAVAILABLE -> {
                            // Not an error: the server has no video conference / streaming set up. Say so, offer no retry and no create button.
                            (header.actionSlot as? Widget)?.visible = false
                            listPanel.div(
                                tr(
                                    "Stream-Ziele sind auf diesem Server derzeit nicht verfügbar. " +
                                        "Dafür müssen Videokonferenzen und externes Streaming beim Betrieb des Servers eingerichtet sein.",
                                ),
                            ) {
                                addCssClasses("alert alert-secondary")
                                setAttribute("role", "status")
                            }
                        }
                        StreamLoadState.ERROR -> {
                            (header.actionSlot as? Widget)?.visible = true
                            handleGuardedFailure(e)
                            ClientVersionWatcher.notifyRpcFailure()
                            listPanel.dataErrorState(onRetry = ::refreshList)
                        }
                    }
                    return@launch
                }
            (header.actionSlot as? Widget)?.visible = true
            listPanel.removeAll()
            if (destinations.isEmpty()) {
                listPanel.div(tr("Noch keine Stream-Ziele angelegt.")) { addCssClasses("text-muted small") }
            } else {
                destinations
                    .sortedBy { it.label }
                    .forEach { destination -> renderDestinationRow(listPanel, destination, ::refreshList) }
            }
        }
    }

    collapsibleCreateForm<Unit>(
        actionSlot = header.actionSlot,
        formHost = createHost,
        buttonLabel = tr("Neues Stream-Ziel"),
        formId = "stream-destination-create",
    ) { _, close -> renderDestinationCreateForm(close, ::refreshList) }

    refreshList()
}

/** How loading the destination list ended when it failed. */
internal enum class StreamLoadState { UNAVAILABLE, ERROR }

/**
 * A server `ConflictException` on the list call is ambiguous: it means "streaming is not set up on this server" but ALSO
 * "Too many requests -- try again later" (rate limit, `requireWithinRate`). Only the first is a permanent configuration state, so on a
 * conflict the server's own availability signal ([streamingEnabled], `getStreamingAvailability().enabled`, which never throws) decides:
 * `false` -> [StreamLoadState.UNAVAILABLE]; `true` (or the probe itself failing) -> [StreamLoadState.ERROR] with a retry. Classified by
 * the exception TYPE, never by the message -- Kilua RPC does not transmit the server's message.
 */
internal suspend fun streamDestinationsLoadState(
    e: Throwable,
    streamingEnabled: suspend () -> Boolean,
): StreamLoadState {
    if (e !is ConflictException) return StreamLoadState.ERROR
    val enabled =
        try {
            streamingEnabled()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            true // cannot tell -> treat as a transient error (retry), not as a permanent "not set up"
        }
    return if (enabled) StreamLoadState.ERROR else StreamLoadState.UNAVAILABLE
}

// ================================================================================================
// List row + create/edit forms
// ================================================================================================

private fun renderDestinationRow(
    panel: SimplePanel,
    destination: ConferenceStreamDestinationDto,
    onChanged: () -> Unit,
) {
    val row = panel.vPanel(spacing = 4) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    // W5: a generic Font Awesome icon per platform TYPE (decorative, `aria-hidden`; the platform name is the badge below).
    headerRow.icon(conferenceStreamPlatformIconClass(destination.platform)) {
        addCssClass("text-muted")
        setAttribute("aria-hidden", "true")
    }
    headerRow.untrustedCardTitle(destination.label)
    headerRow.typeBadge(conferenceStreamDestinationLabel(destination.platform, destination.rtmpUrl), "secondary")
    headerRow.activeStatusBadge(destination.enabled)

    if (destination.keyKind == ConferenceStreamKeyKind.PER_BROADCAST) {
        headerRow.typeBadge(tr("Schlüssel pro Sendung"), "info")
    }

    row.untrustedDiv(destination.rtmpUrl, className = "text-muted small")
    val keySetAt = destination.streamKeySetAt
    when {
        // V1.9.274: nothing is stored on purpose -- the key is typed at every start.
        destination.keyKind == ConferenceStreamKeyKind.PER_BROADCAST -> Unit
        // V1.9.274: a persistent destination without a key (restored from a backup): not startable until it is entered again.
        keySetAt == null -> row.div(tr("Schlüssel fehlt -- bitte neu eingeben")) { addCssClasses("text-danger small") }
        else ->
            row.div(
                gettext(
                    "Schlüssel gesetzt am %1 von %2",
                    conferenceStreamDestinationDateLabel(keySetAt),
                    destination.createdByDisplayName,
                ),
            ) { addCssClasses("text-muted small") }
    }

    val actionRow = row.hPanel(spacing = 8) { addCssClasses("flex-wrap") }
    val editButton = actionRow.actionButton(ActionIcon.EDIT, tr("Bearbeiten"), style = ButtonStyle.OUTLINEPRIMARY)
    editButton.onClick { renderDestinationEditModal(destination, onChanged) }

    // "Deaktivieren" is the revoke verb (icon); "Aktivieren" is a state change without a verb in the icon table (action-icons.adoc).
    val toggleButton =
        if (destination.enabled) {
            actionRow.actionButton(ActionIcon.REVOKE, tr("Deaktivieren"), style = ButtonStyle.OUTLINESECONDARY)
        } else {
            actionRow.button(tr("Aktivieren"), style = ButtonStyle.OUTLINESUCCESS)
        }
    toggleButton.onClick {
        toggleButton.disabled = true
        AppScope.launch {
            val result =
                guarded {
                    rpcService<IConferenceStreamingService>().setDestinationEnabled(destination.id, !destination.enabled)
                }
            toggleButton.disabled = false
            if (result != null) {
                notifySuccess(if (result.enabled) tr("Stream-Ziel aktiviert.") else tr("Stream-Ziel deaktiviert."))
                onChanged()
            }
        }
    }

    val deleteButton = actionRow.actionButton(ActionIcon.DELETE, tr("Löschen"), style = ButtonStyle.OUTLINEDANGER)
    deleteButton.onClick {
        confirmDialog(
            title = tr("Stream-Ziel löschen"),
            message =
                gettext(
                    "\"%1\" wirklich löschen? Dies ist nur möglich, solange kein aktiver oder unterbrochener " +
                        "Live-Stream dieses Ziel verwendet.",
                    destination.label,
                ),
            confirmLabel = tr("Löschen"),
            confirmIcon = ActionIcon.DELETE,
        ) {
            AppScope.launch {
                val result = guarded { rpcService<IConferenceStreamingService>().deleteDestination(destination.id) }
                if (result == true) {
                    notifyInfo(gettext("Stream-Ziel \"%1\" wurde gelöscht.", destination.label))
                    onChanged()
                }
            }
        }
    }
}

/**
 * Client-side non-blank/URL-scheme pre-check only (mirrors `Validation`'s own "loose mirror, not the
 * security boundary" posture) -- the server remains the authority on a duplicate label
 * ([ConflictException][network.lapis.cloud.shared.rpc.ConflictException]) or malformed URL.
 */
private fun SimplePanel.renderDestinationCreateForm(
    collapse: (Boolean) -> Unit,
    onCreated: () -> Unit,
): FormSnapshot {
    val card = vPanel(spacing = 8) { addCssClasses("border rounded p-3") }
    // Formular-Grammatik (V1.4.28): vier Felder, alle Pflicht => Legende "Alle Felder sind Pflichtfelder." (Fall b).
    val form = card.lapisForm()
    val labelField = form.textField(label = tr("Bezeichnung (z. B. \"PdV YouTube-Kanal\")"), required = true)
    val platformOptions = conferenceStreamPlatformOptions()
    val platformField =
        form.selectField(
            label = tr("Plattform"),
            options = platformOptions,
            value = ConferenceStreamPlatform.GENERIC_RTMP.name,
            required = true,
        )
    val platformSelect = platformField.control as Select
    val urlField =
        form.textField(
            label = tr("RTMP-Basis-URL"),
            required = true,
            rule = { rtmpUrlCheck(it) },
        )
    val hintLine = form.panel.div { addCssClasses("text-muted small") }

    // V1.9.274: does the platform issue a new key for every broadcast? Then nothing is stored, the key is typed at each start.
    var keyKindRadios: KeyKindRadios? = null
    var keyFieldRef: LapisField? = null

    // D1: the lock glyph is the one non-technical cue this field behaves differently from every other text field on the
    // page (Kare). Der Schlüssel ist ein Geheimnis: keine Passwortmanager-Angebote, kein Aufdecken (er soll den Bildschirm
    // nicht mehr als nötig sehen).
    keyKindRadios =
        KeyKindRadios(form.panel, serial = nextDestinationFormSerial++, initial = ConferenceStreamKeyKind.PERSISTENT) { kind ->
            // The key field is hidden (and emptied) for a per-broadcast destination: it is neither read nor sent.
            val persistent = kind == ConferenceStreamKeyKind.PERSISTENT
            keyFieldRef?.let {
                if (!persistent) it.reset()
                it.setVisible(persistent)
            }
        }
    val keyField =
        form.passwordField(
            label = tr("Stream-Schlüssel"),
            required = true,
            suppressManagers = true,
            actions = { it.lockIcon() },
        )
    keyFieldRef = keyField
    val createButton = newActionButton(ActionIcon.ADD, tr("Stream-Ziel anlegen"), ButtonStyle.PRIMARY)
    form.buttons(primary = createButton, cancel = collapseCancelButton(collapse))

    fun applyPlatformDefaults() {
        val (platform, preset) = conferenceStreamSelection(platformSelect.value)
        // Ersetzt oder leert nur einen Preset-Wert; eine getippte Adresse bleibt unangetastet (conferenceStreamUrlAfterPlatformSwitch).
        conferenceStreamUrlAfterSelectionSwitch(urlField.value, platform, preset)?.let { next ->
            // Über das LapisField, nicht am Control vorbei: sonst bliebe ein schon gezeigter Feldfehler (und
            // aria-invalid) an der nun gültigen URL stehen.
            urlField.setValue(next)
            urlField.validate(force = false)
        }
        // Bei jedem Wechsel neu gesetzt, sonst bliebe der Platzhalter von X bei einer anderen Plattform stehen.
        (urlField.control as? Text)?.placeholder = conferenceStreamUrlPlaceholder(platform, preset)
        hintLine.content = (preset?.keyHint?.invoke() ?: conferenceStreamPlatformHint(platform)).orEmpty()
    }
    platformSelect.subscribe { applyPlatformDefaults() }
    applyPlatformDefaults()

    createButton.onClick {
        form.submit(createButton) {
            val label = labelField.value.trim()
            // A preset is stored as GENERIC_RTMP; the stream key field is never read or written by presets.
            val platform = conferenceStreamSelection(platformSelect.value).first
            val kind = keyKindRadios?.value ?: ConferenceStreamKeyKind.PERSISTENT
            // A per-broadcast destination sends no key at all (the field is hidden, nothing is read).
            val storedKey = if (kind == ConferenceStreamKeyKind.PERSISTENT) keyField.value else null
            val result =
                guarded {
                    rpcService<IConferenceStreamingService>().createDestination(label, platform, urlField.value.trim(), storedKey, kind)
                }
            if (result != null) {
                notifySuccess(gettext("Stream-Ziel \"%1\" wurde angelegt.", label))
                labelField.reset()
                urlField.reset()
                keyField.reset()
                collapse(true)
                onCreated()
            }
        }
    }
    return form.snapshot()
}

/** Feldregel der RTMP-URL (lose gespiegelt, der Server bleibt Autorität). */
private var nextDestinationFormSerial = 0

private fun rtmpUrlCheck(url: String): FieldCheck =
    if (conferenceStreamUrlLooksValid(url)) {
        FieldCheck.Ok
    } else {
        FieldCheck.Invalid(gettext("Bitte eine gültige RTMP-URL (rtmp:// oder rtmps://) angeben."))
    }

/**
 * D1 -- the key field starts EMPTY with placeholder "unverändert lassen" (never prefilled with
 * anything, not even the mask), and on a successful save shows a real, visible re-masking
 * confirmation line INSIDE the modal before the admin dismisses it themselves ("Fertig") -- so the
 * transition from "I just typed a secret" to "it is gone from my screen" is legible, not a silent
 * reset that reads as "did it save?" (Atkinson's gulf-of-evaluation fix).
 */
private fun renderDestinationEditModal(
    destination: ConferenceStreamDestinationDto,
    onChanged: () -> Unit,
) {
    val modal = Modal(caption = tr("Stream-Ziel bearbeiten"))
    // Formular-Grammatik (V1.4.28): Bezeichnung und URL Pflicht, der neue Schlüssel optional => Fall (a).
    val form = modal.lapisForm()
    val labelField = form.textField(label = tr("Bezeichnung"), value = destination.label, required = true)
    val urlField =
        form.textField(
            label = tr("RTMP-Basis-URL"),
            value = destination.rtmpUrl,
            required = true,
            rule = { rtmpUrlCheck(it) },
        )
    var keyKindRadios: KeyKindRadios? = null
    var keyFieldRef: LapisField? = null
    val switchWarning =
        Div().apply {
            addCssClasses("text-warning-emphasis small")
            content = tr("Der gespeicherte Schlüssel wird dabei gelöscht.")
            hide()
        }
    keyKindRadios =
        KeyKindRadios(form.panel, serial = nextDestinationFormSerial++, initial = destination.keyKind) { kind ->
            val persistent = kind == ConferenceStreamKeyKind.PERSISTENT
            keyFieldRef?.let {
                if (!persistent) it.reset()
                it.setVisible(persistent)
            }
            // Only a switch AWAY from a stored key deletes something.
            if (!persistent && destination.keyKind == ConferenceStreamKeyKind.PERSISTENT) switchWarning.show() else switchWarning.hide()
        }
    form.panel.add(switchWarning)
    val keyField =
        form.passwordField(
            label = tr("Neuer Stream-Schlüssel (leer lassen = unverändert lassen)"),
            suppressManagers = true,
            actions = { it.lockIcon() },
        )
    keyFieldRef = keyField
    if (destination.keyKind == ConferenceStreamKeyKind.PER_BROADCAST) keyField.setVisible(false)
    // Back from per-broadcast to a stored key: the key is mandatory then.
    keyField.extraChecks +=
        {
            val backToPersistent =
                destination.keyKind == ConferenceStreamKeyKind.PER_BROADCAST && keyKindRadios?.value == ConferenceStreamKeyKind.PERSISTENT
            if (backToPersistent && keyField.value.isEmpty()) {
                FieldCheck.Invalid(gettext("Bitte geben Sie den Stream-Schlüssel ein."))
            } else {
                FieldCheck.Ok
            }
        }
    if (destination.platform == ConferenceStreamPlatform.X) {
        // X wechselt den Schlüssel unter Umständen pro Übertragung; nur dieses Ziel bekommt den Hinweis.
        form.panel.div(tr("Bei X kann sich der Schlüssel pro Übertragung ändern. Tragen Sie ihn dann hier neu ein.")) {
            addCssClasses("text-muted small")
        }
    }
    if (destination.streamKeySetAt != null) {
        form.panel.div(gettext("Aktueller Schlüssel: %1 -- wird hier nie im Klartext angezeigt.", destination.streamKeyMask)) {
            addCssClasses("text-muted small")
        }
    }
    val savedBox =
        form.panel.div().apply {
            addCssClasses("text-success fw-bold")
            hide()
        }
    form.finish()

    // Fußleiste: die Verwerfer stehen IMMER links der Primäraktion (R27). Vor dem ersten erfolgreichen Speichern ist das
    // "Abbrechen"; danach wird es durch "Fertig" ersetzt -- die Re-Maskierungs-Quittung (D1) bleibt erhalten.
    val cancelButton = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } }
    val doneButton = Button(tr("Fertig"), style = ButtonStyle.SECONDARY).apply { onClick { modal.hide() } }
    doneButton.hide()
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Speichern"), ButtonStyle.PRIMARY)
    saveButton.onClick {
        form.submit(saveButton) {
            val kind = keyKindRadios?.value ?: destination.keyKind
            // A per-broadcast destination sends no key (the field is hidden); `null` kind = unchanged.
            val newKey = if (kind == ConferenceStreamKeyKind.PERSISTENT) keyField.value.takeIf { it.isNotEmpty() } else null
            val newKind = kind.takeIf { it != destination.keyKind }
            val result =
                guarded {
                    rpcService<IConferenceStreamingService>()
                        .updateDestination(destination.id, labelField.value.trim(), urlField.value.trim(), newKey, newKind)
                }
            if (result != null) {
                // D1: re-masks visibly INSTEAD OF silently -- the key field itself clears and this confirmation line appears,
                // proving to the admin the secret left their control, before the modal is dismissed (by the admin's own
                // "Fertig" click).
                keyField.reset()
                savedBox.content = tr("Gespeichert -- Schlüssel wird nicht erneut angezeigt.")
                savedBox.show()
                cancelButton.hide()
                doneButton.show()
                onChanged()
            }
        }
    }

    modal.addButton(cancelButton)
    modal.addButton(doneButton)
    modal.addButton(saveButton)
    modal.show()
}

// ================================================================================================
// Pure, DOM-independent logic -- see [ConferenceStreamingUiTest] for coverage (no rendering harness
// exists in this module, same posture every other screen's own pure-helper section documents).
// ================================================================================================

/** German platform labels -- used both here (create/edit forms, list badges) and by
 * `ConferenceScreen.kt`'s own `startStreamDialog` (moderator-facing destination checklist),
 * `internal` so it is shared across this package without duplication. */
internal fun conferenceStreamPlatformLabel(platform: ConferenceStreamPlatform): String =
    when (platform) {
        ConferenceStreamPlatform.YOUTUBE -> gettext("YouTube Live")
        ConferenceStreamPlatform.TWITCH -> gettext("Twitch")
        ConferenceStreamPlatform.PEERTUBE -> gettext("PeerTube")
        ConferenceStreamPlatform.OWNCAST -> gettext("Owncast")
        ConferenceStreamPlatform.GENERIC_RTMP -> gettext("Generisches RTMP")
        ConferenceStreamPlatform.X -> gettext("X")
    }

/** D9 (Zhuo/Rams) -- generic PLATFORM-TYPE iconography, deliberately NOT a trademarked platform
 * logo (brand risk, per the design review's own note). A single, distinguishable Font Awesome icon per type
 * (W5: was a text glyph/emoji per type). */
internal fun conferenceStreamPlatformIconClass(platform: ConferenceStreamPlatform): String =
    when (platform) {
        ConferenceStreamPlatform.YOUTUBE -> "fas fa-play"
        ConferenceStreamPlatform.TWITCH -> "fas fa-gamepad"
        ConferenceStreamPlatform.PEERTUBE -> "fas fa-share-nodes"
        ConferenceStreamPlatform.OWNCAST -> "fas fa-tower-broadcast"
        ConferenceStreamPlatform.GENERIC_RTMP -> "fas fa-gem"
        ConferenceStreamPlatform.X -> "fas fa-hashtag" // bewusst kein Markenlogo (kein fa-x-twitter)
    }

/** Pure UX/validation metadata only -- the SERVER has zero platform-specific code paths (every
 * platform is `<rtmpUrl>/<streamKey>` built from the same two stored columns, see
 * [ConferenceStreamDestinationDto] KDoc). `YOUTUBE`/`TWITCH` have a single, stable, global ingest
 * endpoint worth prefilling; `PEERTUBE`/`OWNCAST`/`GENERIC_RTMP` do not (self-hosted or genuinely
 * arbitrary), see [conferenceStreamPlatformHint] for their hint text instead. */
internal fun conferenceStreamPresetUrl(platform: ConferenceStreamPlatform): String? =
    when (platform) {
        ConferenceStreamPlatform.YOUTUBE -> "rtmp://a.rtmp.youtube.com/live2"
        ConferenceStreamPlatform.TWITCH -> "rtmp://live.twitch.tv/app"
        // X: keine Vorbelegung, die Server-Adresse von X ist nicht gesichert (nur der Hinweis, siehe conferenceStreamPlatformHint).
        ConferenceStreamPlatform.PEERTUBE,
        ConferenceStreamPlatform.OWNCAST,
        ConferenceStreamPlatform.GENERIC_RTMP,
        ConferenceStreamPlatform.X,
        -> null
    }

/**
 * Was das URL-Feld nach einem Plattformwechsel zeigen soll. `null` heißt: den Wert nicht anfassen (eine selbst getippte Adresse
 * wird nie überschrieben). Gilt der getrimmte Wert als Preset irgendeiner Plattform, wird er durch das Preset der neuen Plattform
 * ersetzt (oder geleert, wenn diese keins hat); ein leeres Feld bekommt das Preset der neuen Plattform, falls es eins gibt.
 */
internal fun conferenceStreamUrlAfterPlatformSwitch(
    current: String,
    newPlatform: ConferenceStreamPlatform,
): String? = conferenceStreamUrlAfterSelectionSwitch(current, newPlatform, null)

/** Platzhalter des URL-Felds: nur bei X (ohne Vorbelegung) ein Formhinweis, sonst keiner. */
internal fun conferenceStreamUrlPlaceholder(
    platform: ConferenceStreamPlatform,
    preset: ConferenceStreamPreset? = null,
): String? = if (platform == ConferenceStreamPlatform.X || preset?.perEventUrl == true) "rtmps://…" else null

/** Select options: presets first (`preset:<id>`), then the fixed platform order; GENERIC_RTMP stays the default. */
internal fun conferenceStreamPlatformOptions(): List<Pair<String, String>> =
    conferenceStreamPresets.map { (PRESET_OPTION_PREFIX + it.id) to it.label } +
        listOf(
            ConferenceStreamPlatform.YOUTUBE,
            ConferenceStreamPlatform.TWITCH,
            ConferenceStreamPlatform.X,
            ConferenceStreamPlatform.PEERTUBE,
            ConferenceStreamPlatform.OWNCAST,
            ConferenceStreamPlatform.GENERIC_RTMP,
        ).map { it.name to conferenceStreamPlatformLabel(it) }

/** Select value -> (platform, preset). A preset maps to GENERIC_RTMP; an unknown id or value falls back to GENERIC_RTMP. */
internal fun conferenceStreamSelection(value: String?): Pair<ConferenceStreamPlatform, ConferenceStreamPreset?> {
    if (value == null) return ConferenceStreamPlatform.GENERIC_RTMP to null
    if (value.startsWith(PRESET_OPTION_PREFIX)) {
        return ConferenceStreamPlatform.GENERIC_RTMP to conferenceStreamPresetById(value.removePrefix(PRESET_OPTION_PREFIX))
    }
    val platform = ConferenceStreamPlatform.entries.firstOrNull { it.name == value } ?: ConferenceStreamPlatform.GENERIC_RTMP
    return platform to null
}

/**
 * As [conferenceStreamUrlAfterPlatformSwitch], but aware of presets: a value counts as a prefill when it equals a platform preset URL
 * or a catalog `serverUrl`; a typed address is never overwritten. `null` = leave the field alone.
 */
internal fun conferenceStreamUrlAfterSelectionSwitch(
    current: String,
    platform: ConferenceStreamPlatform,
    preset: ConferenceStreamPreset?,
): String? {
    val target = if (preset != null) preset.serverUrl else conferenceStreamPresetUrl(platform)
    val trimmed = current.trim()
    if (trimmed.isEmpty()) return target
    val isPrefill =
        ConferenceStreamPlatform.entries.any { conferenceStreamPresetUrl(it) == trimmed } ||
            conferenceStreamPresets.any { it.serverUrl == trimmed }
    return if (isPrefill) target ?: "" else null
}

/** List badge: a generic destination whose host is a known preset shows the brand, everything else the platform label. */
internal fun conferenceStreamDestinationLabel(
    platform: ConferenceStreamPlatform,
    rtmpUrl: String,
): String =
    if (platform == ConferenceStreamPlatform.GENERIC_RTMP) {
        conferenceStreamPresetForUrl(rtmpUrl)?.label ?: conferenceStreamPlatformLabel(platform)
    } else {
        conferenceStreamPlatformLabel(platform)
    }

internal fun conferenceStreamPlatformHint(platform: ConferenceStreamPlatform): String? =
    when (platform) {
        ConferenceStreamPlatform.PEERTUBE -> tr("RTMP-URL Ihrer PeerTube-Instanz, z. B. rtmp://peertube.example.org:1935/live")
        ConferenceStreamPlatform.OWNCAST -> tr("RTMP-URL Ihrer Owncast-Instanz, z. B. rtmp://owncast.example.org:1935/live")
        ConferenceStreamPlatform.GENERIC_RTMP -> tr("RTMP-Ziel-URL Ihrer Plattform")
        ConferenceStreamPlatform.X ->
            tr(
                "X (ehemals Twitter): Server-URL und Stream-Schlüssel finden Sie im Media Studio von X unter \"Producer\". " +
                    "Der Schlüssel kann sich pro Übertragung ändern. " +
                    "Getestet wurde nur das Layout \"Einzelne Person\". " +
                    "Prüfen Sie vorab, ob Ihr Konto die Zugangsbedingungen für Live-Übertragungen auf X erfüllt.",
            )
        ConferenceStreamPlatform.YOUTUBE, ConferenceStreamPlatform.TWITCH -> null
    }

/** Client-side UX pre-check only, mirroring the server's own scheme validation
 * (`ConferenceStreamingService`: `rtmp://`/`rtmps://` with a parseable host, deliberately NOT run
 * through the SSRF private-range blocklist -- see [IConferenceStreamingService.createDestination]
 * KDoc) -- never the security boundary itself, same "Validation.kt" posture this whole client
 * follows. */
internal fun conferenceStreamUrlLooksValid(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("rtmp://") || trimmed.startsWith("rtmps://")
}

/** D9's "Schlüssel gesetzt am …" list-row copy -- zero-padded date, no time component (the exact
 * minute is not operationally interesting for this field, unlike the in-call "gestartet um HH:MM"
 * labels, which are). Review-Befund 2026-09-24: this used to read `.monthNumber`/`.dayOfMonth`
 * (deprecated in kotlinx-datetime 0.8.0, hence the now-removed `@Suppress("DEPRECATION")`) and its own
 * `.toString().padStart(...)` -- now the non-deprecated `.day`/`.month.number`/`.year` API via
 * `DateTime.kt`'s [pad2]/[pad4] (W7, tripwire T3 in `ClientTemporalFormatTripwireTest`), same as
 * `ConferenceScreen.kt`'s `conferenceDefaultRoomTitle`. Deliberately still ISO order regardless of UI
 * language, NOT [formatDate] -- this is a technical "key rotated at" audit marker, not a localized
 * display date. */
internal fun conferenceStreamDestinationDateLabel(dateTime: LocalDateTime): String {
    val year = pad4(dateTime.year)
    val month = pad2(dateTime.month.number)
    val day = pad2(dateTime.day)
    return "$year-$month-$day"
}
