package network.lapis.cloud.client.encounter

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import network.lapis.cloud.client.confirmDialog
import network.lapis.cloud.client.notifyError
import network.lapis.cloud.client.untrustedContent
import network.lapis.cloud.shared.rpc.IEncounterSpaceService

/** One person within hearing distance: the display name and whether the proximity microphone is open. */
internal class EncounterEarshotEntry(
    val name: String,
    val micOpen: Boolean,
)

/**
 * V1.9.362 -- the controls of "Hoeren in der Naehe" inside the map layer: the moderation switch (office holders and BOARD/ADMIN, with a
 * confirmation), the standing notice while the function is on, the two toggles "Mikrofon fuer die Naehe" and "Mono", "Ton aktivieren",
 * "Erneut verbinden" and the list "In Hoerweite".
 *
 * Built ONLY for a member (the room constructs it after the guest guard of the map); the function is also off in the DOM unless the instance and
 * the room both offer it. Every button is a plain `button` with `aria-pressed` where it toggles (never the native `disabled`), reachable with Tab
 * and operated with Space/Enter; there is no global shortcut. The announcements are four fixed sentences without a name. Nothing is stored.
 */
internal class EncounterProximityControls(
    parent: Div,
    private val spaceId: String,
    private val rpc: IEncounterSpaceService,
    private val scope: CoroutineScope,
    private val session: EncounterProximitySession,
    private val canModerate: Boolean,
    private val canWalk: Boolean,
    private val announce: (String) -> Unit,
    private val earshot: () -> List<EncounterEarshotEntry>,
) {
    private val root: Div = parent.div(className = "lapis-encounter-proximity")
    private val notice: Div = root.div(className = "small lapis-encounter-proximity__notice")
    private val trouble: Div = root.div(className = "small text-danger lapis-encounter-proximity__trouble")
    private val buttons: Div = root.div(className = "lapis-encounter-proximity__buttons")
    private val switchButton: Tag = button("btn btn-outline-primary btn-sm")
    private val micButton: Tag = button("btn btn-outline-secondary btn-sm")
    private val monoButton: Tag = button("btn btn-outline-secondary btn-sm")
    private val audioButton: Tag = button("btn btn-outline-secondary btn-sm")
    private val reconnectButton: Tag = button("btn btn-outline-secondary btn-sm")
    private val listHeading: Div = root.div(className = "small fw-semibold lapis-encounter-proximity__heading")
    private val list: Tag = root.tag(TAG.UL, className = "small lapis-encounter-proximity__list")
    private var last: EncounterProximityUiState? = null
    private var announcedOn: Boolean? = null
    private var announcedMic: Boolean? = null
    private var busy = false

    init {
        switchButton.onClick { onSwitch() }
        micButton.onClick { last?.let { session.toggleMicrophone(!it.micOpen) } }
        monoButton.onClick { last?.let { session.setMono(!it.mono) } }
        audioButton.onClick { session.resumeAudio() }
        reconnectButton.onClick { session.reconnect() }
        root.hide()
    }

    /** Repaints from [ui]; [offered] = instance switch AND room option. Idempotent. */
    fun render(
        ui: EncounterProximityUiState,
        offered: Boolean,
    ) {
        last = ui
        if (!offered) {
            root.hide()
            return
        }
        root.show()
        if (canModerate) {
            switchButton.show()
            switchButton.content = if (ui.on) gettext("Hören in der Nähe ausschalten") else gettext("Hören in der Nähe einschalten")
            switchButton.setAttribute("aria-pressed", ui.on.toString())
        } else {
            switchButton.hide()
        }
        if (ui.on) {
            notice.show()
            notice.content =
                gettext("Hören in der Nähe ist eingeschaltet. Andere in der Nähe hören mit, wenn Ihr Mikrofon dafür offen ist.")
        } else {
            notice.hide()
            notice.content = ""
        }
        val active = ui.on && canWalk
        micButton.show(active && ui.connected)
        monoButton.show(active)
        audioButton.show(active && ui.audioBlocked)
        reconnectButton.show(active && ui.gaveUp)
        if (active && !ui.connected && ui.gaveUp) {
            trouble.show()
            trouble.content = gettext("Hören in der Nähe ist gerade nicht verfügbar. Hauptraum und Tische funktionieren weiter.")
        } else {
            trouble.hide()
            trouble.content = ""
        }
        micButton.content = gettext("Mikrofon für die Nähe")
        micButton.setAttribute("aria-pressed", ui.micOpen.toString())
        monoButton.content = gettext("Mono")
        monoButton.setAttribute("aria-pressed", ui.mono.toString())
        audioButton.content = gettext("Ton aktivieren")
        reconnectButton.content = gettext("Erneut verbinden")
        renderEarshot(ui)
        speak(ui)
    }

    private fun renderEarshot(ui: EncounterProximityUiState) {
        list.removeAll()
        val entries = if (ui.on && canWalk) earshot() else emptyList()
        if (entries.isEmpty()) {
            listHeading.hide()
            list.hide()
            return
        }
        listHeading.show()
        listHeading.content = tr("In Hörweite")
        list.show()
        entries.forEach { entry ->
            val item = Tag(TAG.LI)
            untrustedContent(item, if (entry.micOpen) gettext("%1, Mikrofon offen", entry.name) else entry.name)
            list.add(item)
        }
    }

    /** Four fixed sentences, each only when its value changed (never a name, never a position). */
    private fun speak(ui: EncounterProximityUiState) {
        if (announcedOn != ui.on) {
            if (announcedOn != null || ui.on) {
                announce(if (ui.on) gettext("Hören in der Nähe ist eingeschaltet.") else gettext("Hören in der Nähe ist ausgeschaltet."))
            }
            announcedOn = ui.on
        }
        if (announcedMic != ui.micOpen) {
            if (announcedMic != null || ui.micOpen) {
                announce(
                    if (ui.micOpen) {
                        gettext(
                            "Ihr Mikrofon für die Nähe ist offen.",
                        )
                    } else {
                        gettext("Ihr Mikrofon für die Nähe ist geschlossen.")
                    },
                )
            }
            announcedMic = ui.micOpen
        }
    }

    private fun onSwitch() {
        val ui = last ?: return
        if (busy) return
        if (ui.on) {
            change(false)
        } else {
            confirmDialog(
                title = tr("Hören in der Nähe einschalten?"),
                message =
                    gettext(
                        "Wer in der Nähe steht, kann mithören, solange das Mikrofon dafür offen ist. Das ist kein vertraulicher Raum. " +
                            "Es wird nichts aufgezeichnet und nichts gespeichert.",
                    ),
                confirmLabel = tr("Einschalten"),
                confirmStyle = ButtonStyle.PRIMARY,
                focusCancel = true,
            ) { change(true) }
        }
    }

    private fun change(active: Boolean) {
        busy = true
        scope.launch {
            try {
                session.applyState(rpc.setProximityAudio(spaceId, active))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                notifyError(gettext("Hören in der Nähe konnte nicht geändert werden."))
            } finally {
                busy = false
            }
        }
    }

    private fun button(classes: String): Tag {
        val tag = buttons.tag(TAG.BUTTON, className = "$classes lapis-encounter-proximity__button")
        tag.setAttribute("type", "button")
        return tag
    }

    private fun Tag.show(visible: Boolean) {
        if (visible) show() else hide()
    }
}
