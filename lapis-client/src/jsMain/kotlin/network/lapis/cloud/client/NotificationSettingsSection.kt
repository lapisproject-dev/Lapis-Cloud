package network.lapis.cloud.client

import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.NotificationSettingInput
import network.lapis.cloud.shared.domain.NotificationSettingsDto
import network.lapis.cloud.shared.rpc.INotificationSettingsService
import org.w3c.dom.HTMLInputElement

internal const val NOTIFICATION_SECTION_ID = "lapis-notification-section"
private var notificationSerial = 0

/** The RPC surface of the section -- an interface so DOM tests can drive it without a server. */
internal interface NotificationSettingsApi {
    suspend fun load(): NotificationSettingsDto

    suspend fun save(input: NotificationSettingInput): NotificationSettingsDto
}

internal object RpcNotificationSettingsApi : NotificationSettingsApi {
    override suspend fun load() = rpcService<INotificationSettingsService>().getNotificationSettings()

    override suspend fun save(input: NotificationSettingInput) = rpcService<INotificationSettingsService>().setNotificationSetting(input)
}

private fun categoryLabel(category: NotificationCategory): String =
    when (category) {
        NotificationCategory.MESSAGES -> gettext("Nachrichten")
        NotificationCategory.DECISIONS -> gettext("Entscheidungen")
        NotificationCategory.APPOINTMENTS -> gettext("Termine")
    }

private fun channelLabel(channel: NotificationChannel): String =
    when (channel) {
        NotificationChannel.MAIL -> gettext("E-Mail")
        NotificationChannel.PUSH -> gettext("Push")
    }

/**
 * V1.9.396 -- the member's own notification switches: a table with row and column headers, native check boxes with their own accessible
 * name and a target of at least 44 px, saved at once. A failed save puts the box back.
 */
internal class NotificationSettingsSection(
    private val host: SimplePanel,
    private val api: NotificationSettingsApi,
) {
    private var status: Div? = null

    fun load() {
        AppScope.launch {
            val settings = guarded { api.load() } ?: return@launch
            render(settings)
        }
    }

    private fun render(settings: NotificationSettingsDto) {
        host.removeAll()
        val root = host.vPanel(spacing = 8) { addCssClasses("border rounded p-3") }
        root.setAttribute("id", NOTIFICATION_SECTION_ID)
        root.h2(tr("Benachrichtigungen")) { addCssClass("h5") }
        root.div(
            tr("Push-Benachrichtigungen erreichen nur Geräte, auf denen Sie sie eingeschaltet haben. Sie enthalten keinen Inhalt."),
        ) { addCssClasses("text-muted small") }
        val serial = ++notificationSerial
        // Three short columns: it fits a phone without a scroller of its own.
        val table = root.tag(TAG.TABLE, className = "table table-sm align-middle mb-0")
        table.tag(TAG.CAPTION, content = gettext("Benachrichtigungen"), className = "visually-hidden")
        val head = table.tag(TAG.THEAD).tag(TAG.TR)
        head.tag(TAG.TD)
        NotificationChannel.entries.forEach { head.tag(TAG.TH, content = channelLabel(it)).setAttribute("scope", "col") }
        val body = table.tag(TAG.TBODY)
        settings.rows
            .filter { settings.decisionsVisible || it.category != NotificationCategory.DECISIONS }
            .forEach { row ->
                val line = body.tag(TAG.TR)
                line.tag(TAG.TH, content = categoryLabel(row.category)).setAttribute("scope", "row")
                NotificationChannel.entries.forEach { channel ->
                    val cell = line.tag(TAG.TD)
                    val current = if (channel == NotificationChannel.MAIL) row.mail else row.push
                    if (current == null) {
                        cell.tag(TAG.SPAN, content = gettext("nicht verfügbar"), className = "text-muted small")
                    } else {
                        checkbox(
                            cell = cell,
                            id = "lapis-notification-$serial-${row.category.name}-${channel.name}",
                            name = gettext("%1, %2", categoryLabel(row.category), channelLabel(channel)),
                            checked = current,
                        ) { wanted -> NotificationSettingInput(category = row.category, channel = channel, enabled = wanted) }
                    }
                }
            }
        val live = root.div(className = "small")
        live.setAttribute("role", "status")
        live.setAttribute("aria-live", "polite")
        status = live
    }

    /** A native check box inside a 44 x 44 px label: the whole area is the target. */
    private fun checkbox(
        cell: Tag,
        id: String,
        name: String,
        checked: Boolean,
        input: (Boolean) -> NotificationSettingInput,
    ) {
        val label = cell.tag(TAG.LABEL, className = "lapis-notification-target")
        label.setAttribute("for", id)
        val box = Tag(TAG.INPUT, className = "form-check-input")
        box.setAttribute("type", "checkbox")
        box.setAttribute("id", id)
        box.setAttribute("aria-label", name)
        if (checked) box.setAttribute("checked", "checked")
        label.addWithLifecycle(box, onInsert = {
            val element = box.getElement() as? HTMLInputElement ?: return@addWithLifecycle
            element.checked = checked
            element.onchange = {
                val wanted = element.checked
                status?.content = ""
                AppScope.launch {
                    val saved = guarded { api.save(input(wanted)) }
                    if (saved == null) {
                        element.checked = !wanted
                    } else {
                        status?.content = gettext("Gespeichert")
                    }
                }
            }
        })
    }
}

/** Mounts the section below the push section on "Meine Daten". */
internal fun renderNotificationSettingsSection(
    root: SimplePanel,
    api: NotificationSettingsApi = RpcNotificationSettingsApi,
) {
    val session = AppState.session ?: return
    if (session.isGuest) return
    NotificationSettingsSection(host = root.simplePanel(), api = api).load()
}
