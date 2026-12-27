package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.div
import io.kvision.html.h3
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.FederationRelationshipDirection
import network.lapis.cloud.shared.domain.FederationRelationshipDto
import network.lapis.cloud.shared.domain.FederationRelationshipStatus
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.IFederationService

/** V1.9.403: the filter of the relationship lists; `statuses = null` means every status. */
internal enum class FederationFilter(
    val statuses: List<FederationRelationshipStatus>?,
) {
    OPEN(listOf(FederationRelationshipStatus.PENDING, FederationRelationshipStatus.ACTIVE)),
    REQUESTED(listOf(FederationRelationshipStatus.PENDING)),
    ACTIVE(listOf(FederationRelationshipStatus.ACTIVE)),
    ENDED(listOf(FederationRelationshipStatus.REJECTED, FederationRelationshipStatus.UNDONE)),
    ALL(null),
}

private const val PAGE_LIMIT = 200

private class RelationshipList(
    val items: List<FederationRelationshipDto>,
    val truncated: Boolean,
)

/** How many inbound requests wait (the number in the tab name); `null` when the call failed. */
internal suspend fun loadPendingInbound(): Int? = guarded { rpcService<IFederationService>().countPendingInbound() }

/** One request per status and direction, so that the limit applies to what the filter asks for. */
private suspend fun loadRelationships(
    filter: FederationFilter,
    direction: FederationRelationshipDirection,
): RelationshipList? {
    val service = rpcService<IFederationService>()
    val statuses: List<FederationRelationshipStatus?> = filter.statuses ?: listOf(null)
    val items = mutableListOf<FederationRelationshipDto>()
    var truncated = false
    for (status in statuses) {
        val page = guarded { service.listFederationRelationships(status, direction, PAGE_LIMIT) } ?: return null
        items += page.items
        truncated = truncated || page.truncated
    }
    return RelationshipList(items.sortedByDescending { it.updatedAt }, truncated)
}

/** V1.9.403: the server relationships of both directions, with the actions each state allows. */
internal fun renderFederationRelationships(
    panel: SimplePanel,
    onPendingCount: (Int) -> Unit,
) {
    panel.div(className = "alert alert-info small mb-0") {
        setAttribute("role", "note")
        content =
            tr(
                "Eine Server-Verbindung ist ein Vertrauensverhältnis zwischen zwei Servern. " +
                    "Mitglieder, Beiträge oder Dateien werden dabei nicht übertragen.",
            )
    }
    var filter = FederationFilter.OPEN
    val sections = mutableListOf<DataSection>()

    fun reloadAll() {
        sections.forEach { it.reload() }
        AppScope.launch { loadPendingInbound()?.let(onPendingCount) }
    }
    renderFollowForm(panel) { reloadAll() }
    panel.segmentedRadioGroup(
        options =
            listOf(
                SegmentOption(FederationFilter.OPEN, tr("Offen und aktiv")),
                SegmentOption(FederationFilter.REQUESTED, tr("Angefragt")),
                SegmentOption(FederationFilter.ACTIVE, tr("Aktiv")),
                SegmentOption(FederationFilter.ENDED, tr("Beendet oder abgelehnt")),
                SegmentOption(FederationFilter.ALL, tr("Alle")),
            ),
        selected = filter,
        ariaLabel = tr("Server-Verbindungen filtern"),
    ) { chosen ->
        filter = chosen
        reloadAll()
    }
    listOf(
        FederationRelationshipDirection.OUTBOUND to tr("Ausgehend"),
        FederationRelationshipDirection.INBOUND to tr("Eingehend"),
    ).forEach { (direction, title) ->
        panel.h3(title, className = "h6 mt-2") {
            setAttribute("tabindex", "-1")
        }
        sections +=
            panel.dataSection<RelationshipList>(
                emptyText = gettext("Keine Server-Verbindung in dieser Ansicht."),
                isEmpty = { it.items.isEmpty() },
                load = { loadRelationships(filter, direction) },
                render = { body, list ->
                    val rows = body.div { setAttribute("role", "list") }
                    list.items.forEach { renderRelationshipRow(rows, it) { reloadAll() } }
                    if (list.truncated) {
                        body.div(
                            tr("Es werden nur die neuesten 200 Einträge angezeigt."),
                            className = "text-muted small federation-truncated",
                        ) { setAttribute("role", "status") }
                    }
                },
            )
    }
    sections.forEach { it.reload() }
}

private fun renderFollowForm(
    panel: SimplePanel,
    onSent: () -> Unit,
) {
    val form = panel.lapisForm()
    val address =
        form.textField(
            label =
                tr(
                    "Adresse des Servers",
                ),
            required = true,
            hint = tr("Zum Beispiel https://partner.beispiel.de/federation/actor"),
            init = {
                it.setAttribute("spellcheck", "false")
                it.setAttribute("autocapitalize", "none")
            },
        )
    val send = newActionButton(ActionIcon.ADD, tr("Verbindung anfragen"), ButtonStyle.PRIMARY)
    form.buttons(primary = send, enterSubmits = true)
    val message = panel.federationMessage()
    send.onClick {
        form.submit(send) {
            val created =
                federationGuarded(message) { rpcService<IFederationService>().initiateFollow(address.value.trim()) }
                    ?: return@submit
            notifySuccess(gettext("Die Anfrage wurde gesendet."))
            address.reset()
            onSent()
        }
    }
}

/** One relationship. After an action only THIS row is reloaded. */
private fun renderRelationshipRow(
    list: Container,
    relationship: FederationRelationshipDto,
    reloadAll: () -> Unit,
) {
    val row =
        list.div(className = "border-bottom py-2 federation-row") {
            setAttribute("role", "listitem")
            setAttribute("data-relationship-id", relationship.id)
        }
    fillRelationshipRow(row, relationship, reloadAll)
}

private fun fillRelationshipRow(
    row: Div,
    relationship: FederationRelationshipDto,
    reloadAll: () -> Unit,
) {
    row.removeAll()
    val host = federationHostText(relationship.remoteHostAscii, relationship.remoteHostUnicode, relationship.remoteActorUri)
    row.untrustedDiv(host, className = "fw-bold text-break")
    row.untrustedDiv(relationship.remoteActorUri, className = "font-monospace small text-muted text-break")
    val badges = row.div(className = "d-flex flex-wrap align-items-center gap-2 small")
    badges.statusBadge(federationStatusLabel(relationship.status), federationStatusColor(relationship.status))
    badges.div(gettext("Geändert: %1", formatSystemDateTime(relationship.updatedAt)), className = "text-muted")
    val actions = row.div(className = "d-flex flex-wrap align-items-center gap-2")
    val message = row.federationMessage()

    fun reloadRow() {
        AppScope.launch {
            val fresh =
                federationGuarded(message) { rpcService<IFederationService>().getFederationRelationship(relationship.id) }
                    ?: return@launch
            fillRelationshipRow(row, fresh, reloadAll)
        }
    }
    renderRelationshipActions(actions, relationship, host, message, reloadRow = { reloadRow() }, reloadAll = reloadAll)
    renderHistory(row, relationship.id)
}

private fun renderRelationshipActions(
    actions: Div,
    relationship: FederationRelationshipDto,
    host: String,
    message: FederationMessage,
    reloadRow: () -> Unit,
    reloadAll: () -> Unit,
) {
    val inboundRequest =
        relationship.status == FederationRelationshipStatus.PENDING &&
            relationship.direction == FederationRelationshipDirection.INBOUND
    val outboundRequest =
        relationship.status == FederationRelationshipStatus.PENDING &&
            relationship.direction == FederationRelationshipDirection.OUTBOUND
    val id = relationship.id

    fun respond(accept: Boolean) {
        runGuardedAction(button = null) {
            val service = rpcService<IFederationService>()
            val done =
                federationGuarded(message) { if (accept) service.acceptInboundFollow(id) else service.rejectInboundFollow(id) }
            if (done != null) {
                reloadRow()
                reloadAll()
            }
        }
    }
    if (inboundRequest) {
        actions.actionButton(ActionIcon.APPROVE, tr("Annehmen"), style = ButtonStyle.OUTLINEPRIMARY, small = true) {
            onClick {
                confirmDialog(
                    title = tr("Verbindung annehmen?"),
                    message = gettext("Wir senden eine Zusage und führen diesen Server als verbunden."),
                    confirmLabel = tr("Annehmen"),
                    confirmIcon = ActionIcon.APPROVE,
                    confirmStyle = ButtonStyle.PRIMARY,
                    extraLines = listOf(sanitizeUntrustedI18nText(host)),
                    dangerNote =
                        relationship.remoteHostUnicode?.let {
                            tr(
                                "Der Servername enthält Sonderzeichen, die anderen Zeichen ähneln können. " +
                                    "Prüfen Sie ihn besonders genau.",
                            )
                        },
                    focusCancel = true,
                ) { respond(accept = true) }
            }
        }
        actions.actionButton(ActionIcon.REJECT, tr("Ablehnen"), style = ButtonStyle.OUTLINESECONDARY, small = true) {
            onClick { respond(accept = false) }
        }
    }
    if (relationship.status == FederationRelationshipStatus.ACTIVE || outboundRequest) {
        val label = if (outboundRequest) tr("Zurückziehen") else tr("Beenden")
        actions.actionButton(ActionIcon.REMOVE, label, style = ButtonStyle.OUTLINEDANGER, small = true) {
            onConsequentialClick {
                confirmDialog(
                    title = if (outboundRequest) tr("Anfrage zurückziehen?") else tr("Verbindung beenden?"),
                    message =
                        if (outboundRequest) {
                            gettext("Die Anfrage wird zurückgenommen. Eine spätere Zusage wird nicht mehr beachtet.")
                        } else {
                            gettext("Die Verbindung wird beendet. Für eine neue Verbindung braucht es eine neue Anfrage.")
                        },
                    confirmLabel = label,
                    confirmIcon = ActionIcon.REMOVE,
                    extraLines = listOf(sanitizeUntrustedI18nText(host)),
                    focusCancel = true,
                ) {
                    stepUpDialog(
                        StepUpPurpose.FEDERATION_RELATIONSHIP_END,
                        subject = id,
                        message = tr("Bitte bestätigen Sie diese Aktion mit Ihrem Passwort."),
                    ) {
                        runGuardedAction(button = null) {
                            val done = federationGuarded(message) { rpcService<IFederationService>().undoRelationship(id) }
                            if (done != null) {
                                reloadRow()
                                reloadAll()
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun renderHistory(
    row: Div,
    relationshipId: String,
) {
    val toggle = row.newToggle(tr("Verlauf"))
    val history = row.div(className = "small text-muted federation-history")
    val message = row.federationMessage()
    var open = false
    toggle.setAttribute("aria-expanded", "false")
    toggle.onClick {
        open = !open
        toggle.setAttribute("aria-expanded", open.toString())
        history.removeAll()
        if (!open) return@onClick
        AppScope.launch {
            val service = rpcService<IFederationService>()
            val relationship = federationGuarded(message) { service.getFederationRelationship(relationshipId) } ?: return@launch
            val events = federationGuarded(message) { service.listFederationEvents(relationshipId) } ?: return@launch
            history.removeAll()
            history.div(tr("Postfach des anderen Servers"))
            history.untrustedDiv(relationship.remoteInboxUri, className = "font-monospace text-break")
            events.forEach {
                history.div("${formatSystemDateTime(it.occurredAt)} · ${federationEventLabel(it.eventType)}")
            }
        }
    }
}

private fun Container.newToggle(label: String) = actionButton(ActionIcon.NEXT, label, style = ButtonStyle.OUTLINESECONDARY, small = true)
