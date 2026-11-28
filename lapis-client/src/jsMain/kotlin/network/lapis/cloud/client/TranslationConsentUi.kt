package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.form.check.CheckBox
import io.kvision.form.check.checkBox
import io.kvision.html.Div
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.EventDto
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.rpc.IEventService

/*
 * V1.9.344 -- the author's consent to the automatic translation of the public text of ONE event (box in the event form, below "Sichtbarkeit").
 * The pure decisions live in [TranslationConsentUi] (testable without a DOM). The server is the only lock: it refuses a consent the instance
 * cannot honour and ignores the field for series; this box only decides what is OFFERED.
 */

/** Pure decisions of the consent box. */
internal object TranslationConsentUi {
    /** The box is offered when the instance can translate OR the stored consent must stay visible (so it can be revoked); never for a series event. */
    fun shouldShowConsent(
        available: Boolean,
        storedConsent: Boolean,
        seriesLocked: Boolean,
    ): Boolean = (available || storedConsent) && !seriesLocked

    /** Basic hint plus, for a non-public event, the note that it only takes effect once the event is public. Every line is already translated (`tr`). */
    fun hintLines(visibility: EventVisibility): List<String> =
        buildList {
            add(
                tr(
                    "Der öffentliche Text dieser Veranstaltung (Titel, Kurztext, Beschreibung, Bildbeschreibung) darf beim Aufruf in einer anderen Sprache an den Übersetzungsdienst des Betreibers gesendet werden. Übersetzte Texte sind als maschinell übersetzt gekennzeichnet. Ort, Preis, Datum und Links werden nie gesendet.",
                ),
            )
            if (visibility != EventVisibility.PUBLIC) add(tr("Wirkt nur bei öffentlichen Veranstaltungen."))
        }

    /** Shown while an already given consent is being withdrawn (the stored translations are deleted on save). Already translated (`tr`). */
    fun revokeNotice(
        storedConsent: Boolean,
        checked: Boolean,
    ): String? = if (storedConsent && !checked) tr("Beim Speichern werden die gespeicherten Übersetzungen gelöscht.") else null

    /** What goes into `EventInput.translationConsent`: `null` (= unchanged) when the box is invisible or the value did not change. */
    fun inputValue(
        visible: Boolean,
        storedConsent: Boolean,
        checked: Boolean,
    ): Boolean? = if (!visible || checked == storedConsent) null else checked
}

internal class TranslationConsentRefs(
    val box: Container,
    val check: CheckBox,
    private val stored: Boolean,
    private val isVisible: () -> Boolean,
    private val resync: () -> Unit,
    private val setSeriesPending: (Boolean) -> Unit = {},
) {
    /** The creation form's recurrence editor was switched on/off: a series is not translatable, so the box is hidden while it is on. */
    fun onSeriesPendingChanged(pending: Boolean) = setSeriesPending(pending)

    /** Re-evaluates the hint lines (the visibility select changed). */
    fun onVisibilityChanged() = resync()

    /** The value for `EventInput.translationConsent`, see [TranslationConsentUi.inputValue]. */
    fun inputValue(): Boolean? = TranslationConsentUi.inputValue(visible = isVisible(), storedConsent = stored, checked = check.value)

    fun fingerprint(): String = if (check.value) "1" else "0"
}

private var translationConsentSerial = 0

/**
 * Builds the consent box. It starts hidden and appears when the server says translation is available (or the event already holds a consent).
 * [seriesLocked]: the event is part of a series that is not detached -- the server ignores the field there, so the box is not offered at all.
 */
internal fun buildTranslationConsentBox(
    panel: SimplePanel,
    prefill: EventDto?,
    visibility: () -> EventVisibility,
    seriesLocked: Boolean,
): TranslationConsentRefs {
    val stored = prefill?.translationConsent == true
    val box = panel.vPanel(spacing = 4)
    val serial = ++translationConsentSerial
    val helpId = "lapis-translation-consent-help-$serial"
    val check = box.checkBox(value = stored, label = tr("Automatische Übersetzung anbieten"))
    check.input.setAttribute("aria-describedby", helpId)
    val help: Div = box.div("") { setAttribute("id", helpId) }
    help.addCssClasses("text-muted small")
    val revoke: Div = box.div("")
    revoke.addCssClasses("text-warning small")
    revoke.setAttribute("role", "status")
    var available: Boolean? = null
    var seriesPending = false

    fun shown(): Boolean =
        available != null && !seriesPending && TranslationConsentUi.shouldShowConsent(available == true, stored, seriesLocked)

    fun sync() {
        box.visible = shown()
        val hint = TranslationConsentUi.hintLines(visibility()).joinToString(" ")
        help.content = hint
        val notice = TranslationConsentUi.revokeNotice(storedConsent = stored, checked = check.value)
        val warning = notice ?: ""
        revoke.content = warning
        revoke.visible = notice != null
    }
    box.visible = false
    sync()
    check.subscribe { sync() }
    if (!seriesLocked) {
        AppScope.launch {
            available = quietly { rpcService<IEventService>().translationAvailable() } ?: false
            sync()
        }
    }
    return TranslationConsentRefs(
        box = box,
        check = check,
        stored = stored,
        isVisible = { shown() },
        resync = { sync() },
        setSeriesPending = {
            seriesPending = it
            sync()
        },
    )
}
