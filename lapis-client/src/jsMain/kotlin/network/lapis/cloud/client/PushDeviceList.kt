package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.PushDeviceDto

internal const val PUSH_DEVICES_HEADING_ID = "lapis-push-devices-heading"

internal fun pushRemoveButtonId(deviceId: String): String = "lapis-push-remove-$deviceId"

internal fun pushDeviceLabel(label: String): String =
    when (label) {
        "CHROMIUM" -> gettext("Chrome oder Chromium")
        "FIREFOX" -> "Firefox"
        "SAFARI" -> "Safari"
        "EDGE" -> "Microsoft Edge"
        "APP" -> gettext("Mobile App")
        else -> label
    }

/**
 * V1.9.379 -- "Meine Geräte": the caller's registered devices. No confirm dialog: removing is harmless and reversible by switching on again.
 */
internal fun SimplePanel.pushDeviceList(
    devices: List<PushDeviceDto>,
    thisDeviceHash: String?,
    onRemove: (PushDeviceDto, io.kvision.html.Button) -> Unit,
) {
    val heading = tag(TAG.H3, tr("Meine Geräte")) { addCssClass("h6") }
    heading.setAttribute("id", PUSH_DEVICES_HEADING_ID)
    heading.setAttribute("tabindex", "-1")
    if (devices.isEmpty()) {
        div(tr("Es ist kein Gerät angemeldet.")) { addCssClasses("text-muted small") }
        return
    }
    val list: Tag = tag(TAG.UL) { addCssClasses("list-unstyled mb-0") }
    for (device in devices) {
        list.add(
            Tag(TAG.LI).apply {
                addCssClasses("d-flex flex-wrap align-items-center gap-2 border-top py-2")
                val isThis = thisDeviceHash != null && device.endpointHash == thisDeviceHash
                val name = pushDeviceLabel(device.label)
                div {
                    addCssClass("me-auto")
                    div(if (isThis) gettext("%1 (dieses Gerät)", name) else name) { addCssClass("fw-bold") }
                    val delivered = device.lastSuccessAt
                    div(
                        gettext("Angemeldet am %1", formatDate(device.createdAt.date)) + " · " +
                            if (delivered == null) {
                                gettext("noch keine Zustellung")
                            } else {
                                gettext("letzte Zustellung am %1", formatDate(delivered.date))
                            },
                    ) { addCssClasses("text-muted small") }
                    if (device.disabled) {
                        div(gettext("Abgeschaltet nach wiederholten Zustellfehlern. Zum Aktivieren erneut einschalten.")) {
                            addCssClasses("text-danger small")
                        }
                    }
                }
                val remove = actionButton(ActionIcon.REMOVE, tr("Entfernen"), style = ButtonStyle.OUTLINEPRIMARY)
                remove.setAttribute("id", pushRemoveButtonId(device.id))
                remove.setAttribute("aria-label", gettext("Gerät %1 entfernen, angemeldet am %2", name, formatDate(device.createdAt.date)))
                remove.onClick { onRemove(device, remove) }
            },
        )
    }
}
