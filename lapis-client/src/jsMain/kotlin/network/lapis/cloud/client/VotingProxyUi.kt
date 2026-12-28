package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.DirectMessageRules
import network.lapis.cloud.shared.domain.PaperProxyInput
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ProxyCandidateRole
import network.lapis.cloud.shared.domain.VotingProxyDto
import network.lapis.cloud.shared.domain.VotingProxyOverviewDto
import network.lapis.cloud.shared.rpc.IVotingProxyService

/**
 * V1.9.402 -- "Stimmrechtsübertragungen" of one Sitzung, used on the meeting page and in the conference panel. The section stays empty for a
 * committee without the function. It loads itself and reloads after every write; the server decides every rule.
 */
internal fun Container.votingProxySection(
    meetingId: String,
    onChanged: () -> Unit = {},
) {
    lateinit var section: DataSection
    section =
        dataSection<VotingProxyOverviewDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IVotingProxyService>().getVotingProxies(meetingId) } },
            render = { panel, overview ->
                if (overview.enabled || overview.proxies.isNotEmpty()) {
                    panel.renderVotingProxies(overview) {
                        section.reload()
                        onChanged()
                    }
                }
            },
        )
    section.reload()
}

/** Pure rendering of an overview (tests drive it directly). */
internal fun SimplePanel.renderVotingProxies(
    overview: VotingProxyOverviewDto,
    reload: () -> Unit,
) {
    h2(tr("Stimmrechtsübertragungen")) { addCssClass("h5") }
    p(tr("Bei geheimen Wahlen und im Umlaufbeschluss gibt es keine Stimmrechtsübertragung.")) { addCssClasses("text-muted small mb-0") }
    p(tr("Ob dieses Verfahren zulässig ist, richtet sich nach der Satzung und dem Gesetz.")) { addCssClasses("text-muted small mb-0") }
    admissionLine(overview)
    if (overview.proxies.isEmpty()) {
        p(tr("Für diese Sitzung wurde keine Stimme übertragen.")) { addCssClasses("text-muted mb-0") }
    } else {
        overview.proxies.forEach { proxyRow(it, reload) }
    }
    if (overview.ownHeldCount > 0) {
        div(
            ngettext(
                "Sie führen %1 übertragene Stimme.",
                "Sie führen %1 übertragene Stimmen.",
                overview.ownHeldCount,
                overview.ownHeldCount,
            ),
        ) { addCssClasses("fw-bold") }
    }
    // V1.9.405: each disclosure toggle sits on its own line -- side by side the three links ran together without a gap.
    if (overview.canDeclare) declareForm(overview, reload)
    if (overview.canRecordPaper) paperForm(overview, reload)
    if (overview.canDecideAdmission) admissionForm(overview, reload)
}

private fun SimplePanel.admissionLine(overview: VotingProxyOverviewDto) {
    val admission = overview.admission
    val text =
        when (admission.decision) {
            ProxyAdmissionDecision.ADMITTED ->
                gettext("Zugelassen mit Beschluss %1, höchstens %2 je Person.", admission.resolutionNumber.orEmpty(), admission.max ?: 0)
            ProxyAdmissionDecision.NOT_ADMITTED -> gettext("Für diese Sitzung nicht zugelassen.")
            null ->
                if (overview.admissionMode == ProxyAdmissionMode.ALL_MEETINGS) {
                    gettext("Für alle Sitzungen zugelassen, höchstens %1 je Person. Gilt ab Eröffnung der Sitzung.", overview.maxPerHolder)
                } else {
                    gettext("Über die Zulassung muss vor der ersten Abstimmung beschlossen werden.")
                }
        }
    div(sanitizeUntrustedI18nText(text)) { addCssClasses("mb-0") }
}

private fun SimplePanel.proxyRow(
    proxy: VotingProxyDto,
    reload: () -> Unit,
) {
    val row = hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    row.div(sanitizeUntrustedI18nText(gettext("%1 an %2", proxy.grantorDisplayName, proxy.holderDisplayName)))
    row.statusBadge(votingProxyStatusLabel(proxy.status), votingProxyStatusColor(proxy.status))
    row.div(votingProxyChannelLabel(proxy.channel)) { addCssClasses("text-muted small") }
    proxy.statusReason?.let { reason -> row.div(votingProxyReasonLabel(reason)) { addCssClasses("text-muted small") } }
    if (!proxy.canRevoke) return
    // V1.9.405: the button names the action, never the bare status word "Widerrufen" (a state in every catalog: "Revoked", "Odwołano").
    val revoke = row.actionButton(ActionIcon.REMOVE, tr("Übertragung widerrufen"), style = ButtonStyle.OUTLINEDANGER)
    revoke.onClick {
        confirmDialog(
            title = tr("Übertragung widerrufen"),
            message =
                tr(
                    "Bereits abgegebene Stimmen bleiben bestehen. Ab jetzt kann die andere Person nicht mehr für diese Stimme abstimmen.",
                ),
            confirmLabel = tr("Übertragung widerrufen"),
            focusCancel = true,
        ) {
            runGuardedAction(revoke) {
                if (guarded { rpcService<IVotingProxyService>().revokeProxy(proxy.id) } != null) {
                    notifySuccess(tr("Die Übertragung wurde widerrufen."))
                    reload()
                }
            }
        }
    }
}

/** A [disclosure] whose toggle is a line of its own with a full-width target (V1.9.405). */
private fun SimplePanel.proxyDisclosure(
    label: String,
    bodyId: String,
    build: SimplePanel.() -> Unit,
) {
    disclosure(label, bodyId, build = build).addCssClasses("d-block text-start")
}

/** A person picker that searches on the server: the electorate is never loaded into the browser. */
private fun LapisForm.proxyPersonField(
    label: String,
    meetingId: String,
    role: ProxyCandidateRole,
): LapisField =
    remoteMemberPickerField(
        label = label,
        search = { query, _ -> guarded { rpcService<IVotingProxyService>().searchProxyCandidates(meetingId, role, query) } },
        required = true,
        minQueryLength = DirectMessageRules.RECIPIENT_QUERY_MIN,
    )

private fun SimplePanel.declareForm(
    overview: VotingProxyOverviewDto,
    reload: () -> Unit,
) {
    proxyDisclosure(tr("Meine Stimme übertragen"), "lapis-declare-proxy") {
        val form = lapisForm()
        val holder = form.proxyPersonField(tr("Stimme übertragen an"), overview.meetingId, ProxyCandidateRole.HOLDER)
        form.panel.div(tr("Die Übertragung muss vor Eröffnung der Sitzung erklärt werden.")) { addCssClasses("text-muted small") }
        form.panel.div(gettext("Höchstens %1 übertragene Stimmen je Person.", overview.maxPerHolder)) {
            addCssClasses("text-muted small")
        }
        val save = newActionButton(ActionIcon.SAVE, tr("Stimme übertragen"), ButtonStyle.PRIMARY)
        form.buttons(primary = save)
        save.onClick {
            form.submit(save) {
                if (guarded { rpcService<IVotingProxyService>().declareProxy(overview.meetingId, holder.value) } != null) {
                    notifySuccess(tr("Die Übertragung wurde erfasst."))
                    reload()
                }
            }
        }
    }
}

private fun SimplePanel.paperForm(
    overview: VotingProxyOverviewDto,
    reload: () -> Unit,
) {
    proxyDisclosure(tr("Schriftliche Übertragung erfassen"), "lapis-paper-proxy") {
        val form = lapisForm()
        val grantor = form.proxyPersonField(tr("Übertragende Person"), overview.meetingId, ProxyCandidateRole.GRANTOR)
        val holder = form.proxyPersonField(tr("Stimme geht an"), overview.meetingId, ProxyCandidateRole.HOLDER)
        val presented = form.localDateTimeFields(label = gettext("Schriftlich vorgelegt am"), required = true)
        val save = newActionButton(ActionIcon.SAVE, tr("Erfassen"), ButtonStyle.PRIMARY)
        form.buttons(primary = save)
        save.onClick {
            form.submit(save) {
                val at = presented.dateTimeOrNull() ?: return@submit
                val input =
                    PaperProxyInput(
                        meetingId = overview.meetingId,
                        grantorMemberId = grantor.value,
                        holderMemberId = holder.value,
                        presentedAt = at,
                    )
                if (guarded { rpcService<IVotingProxyService>().recordPaperProxy(input) } != null) {
                    notifySuccess(tr("Die Übertragung wurde erfasst."))
                    reload()
                }
            }
        }
    }
}

private const val WITHOUT_RESOLUTION = "without"

private fun SimplePanel.admissionForm(
    overview: VotingProxyOverviewDto,
    reload: () -> Unit,
) {
    proxyDisclosure(tr("Über die Zulassung entscheiden"), "lapis-proxy-admission") {
        val form = lapisForm()
        val decision =
            form.selectField(
                label = tr("Entscheidung"),
                options =
                    listOf(
                        ProxyAdmissionDecision.ADMITTED.name to gettext("Zugelassen"),
                        ProxyAdmissionDecision.NOT_ADMITTED.name to gettext("Nicht zugelassen"),
                    ),
                value = ProxyAdmissionDecision.ADMITTED.name,
                required = true,
            )
        // For an admission only adopted headcount resolutions of this meeting are offered.
        val resolutions = overview.resolutions.filter { it.quorumResolution }
        val resolution =
            form.selectField(
                label = tr("Beschluss dieser Sitzung"),
                options =
                    untrustedOptions(resolutions.map { it.id to "${it.number} ${it.title}" }) +
                        (WITHOUT_RESOLUTION to gettext("Ohne eigenen Beschluss (nur bei \"Nicht zugelassen\")")),
                value = resolutions.firstOrNull { it.adopted }?.id ?: WITHOUT_RESOLUTION,
                required = true,
            )
        val max =
            form.textField(
                label = tr("Höchstzahl je Person"),
                value = overview.maxPerHolder.toString(),
                required = true,
                rule = { FormRules.intInRange(value = it, min = 1, max = overview.maxPerHolder) },
            )
        val save = newActionButton(ActionIcon.SAVE, tr("Entscheidung speichern"), ButtonStyle.PRIMARY)
        form.buttons(primary = save)
        save.onClick {
            form.submit(save) {
                val admitted = decision.value == ProxyAdmissionDecision.ADMITTED.name
                val resolutionId = resolution.value.takeIf { it.isNotBlank() && it != WITHOUT_RESOLUTION }
                val input =
                    ProxyAdmissionInput(
                        meetingId = overview.meetingId,
                        decision = if (admitted) ProxyAdmissionDecision.ADMITTED else ProxyAdmissionDecision.NOT_ADMITTED,
                        max = if (admitted) max.value.trim().toInt() else null,
                        resolutionId = resolutionId,
                        withoutResolution = !admitted && resolutionId == null,
                    )
                confirmDialog(
                    title = tr("Über die Zulassung entscheiden"),
                    message = tr("Diese Entscheidung kann für diese Sitzung nicht mehr geändert werden."),
                    confirmLabel = tr("Entscheidung speichern"),
                    confirmStyle = ButtonStyle.PRIMARY,
                    focusCancel = true,
                ) {
                    AppScope.launch {
                        if (guarded { rpcService<IVotingProxyService>().decideProxyAdmission(input) } != null) {
                            notifySuccess(tr("Die Entscheidung wurde gespeichert."))
                            reload()
                        }
                    }
                }
            }
        }
    }
}
