package network.lapis.cloud.client

import io.kvision.form.check.CheckBox
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.rpc.ICarpoolService

/*
 * V1.9.347 (T6) -- the author's consent to the machine translation of the NOTE of one carpool trip (box in the trip form, directly below the
 * note, above the partner consent). The pure decisions are the ones of the event box ([TranslationConsentUi]); the server is the only lock: it
 * refuses a consent the instance cannot honour. This box only decides what is OFFERED. Place, time, meeting point, contact data and the author's
 * name are never sent -- the hint says so.
 */

/** The DOM-free decisions of the carpool consent box. */
internal object CarpoolTranslationUiLogic {
    /** An edited trip starts with its stored value; a new and a DUPLICATED trip always start without consent. */
    fun initialConsent(prefill: CarpoolFormPrefill?): Boolean = prefill?.editing?.translationConsent ?: false

    /** Offered when the instance can translate OR the stored consent must stay visible (so it can be withdrawn). Does not depend on what is typed. */
    fun shown(
        available: Boolean?,
        stored: Boolean,
    ): Boolean =
        available != null && TranslationConsentUi.shouldShowConsent(available = available, storedConsent = stored, seriesLocked = false)

    /** `null` (= no call) when the box is invisible or the value did not change. */
    fun valueToSave(
        visible: Boolean,
        stored: Boolean,
        checked: Boolean,
    ): Boolean? = TranslationConsentUi.inputValue(visible = visible, storedConsent = stored, checked = checked)
}

/** The box inside the trip form. Built BEFORE the form buttons. */
internal class CarpoolTranslationConsentBox(
    form: LapisForm,
    private val stored: Boolean,
    private val readAvailable: suspend () -> Boolean,
) {
    private val host = form.panel.vPanel(spacing = 4)
    private var box: CheckBox? = null
    private val consent =
        form.checkField(
            label = tr("Notiz automatisch übersetzen lassen"),
            value = stored,
            host = host,
            init = { box = it },
        )
    private val help =
        host.div(
            tr(
                "Die Notiz darf beim Aufruf in einer anderen Sprache an den Übersetzungsdienst des Betreibers gesendet werden und wird dann als maschinell übersetzt gekennzeichnet; Orte, Uhrzeiten, Treffpunkt, Kontaktdaten und Ihr Name werden nie gesendet.",
            ),
        ) { addCssClasses("text-muted small") }
    private val revoke =
        host.div("") {
            addCssClasses("text-warning small")
            setAttribute("role", "status")
        }
    private var available: Boolean? = null

    private fun visibleNow() = CarpoolTranslationUiLogic.shown(available = available, stored = stored)

    private fun sync() {
        if (visibleNow()) host.show() else host.hide()
        val notice = TranslationConsentUi.revokeNotice(storedConsent = stored, checked = consent.value == "true")
        revoke.content = notice ?: ""
        revoke.visible = notice != null
    }

    /** For the call after saving: `null` = nothing to do. */
    fun valueToSave(): Boolean? =
        CarpoolTranslationUiLogic.valueToSave(visible = visibleNow(), stored = stored, checked = consent.value == "true")

    /** Reads the availability once (a failure keeps the box hidden unless a stored consent has to stay withdrawable). */
    fun load() {
        sync()
        AppScope.launch {
            available = quietly { readAvailable() } ?: false
            sync()
        }
    }

    init {
        help.setAttribute("id", HELP_ID)
        box?.input?.setAttribute("aria-describedby", HELP_ID)
        consent.subscribe { sync() }
        host.hide()
    }

    private companion object {
        const val HELP_ID = "lapis-carpool-translation-help"
    }
}

/** Reads the availability through the carpool service (members cannot call the admin service). */
internal suspend fun readCarpoolTranslationAvailable(): Boolean = rpcService<ICarpoolService>().carpoolTranslationAvailable()
