package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.Span
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.TrustAnchorEventDto
import network.lapis.cloud.shared.rpc.ITrustAnchorService

/** The most entries of the pool that are listed; the rest is only counted. */
private const val POOL_DISPLAY_LIMIT = 200

/** One entry of the pool or of the trusted anchors. */
private class AnchorEntry(
    val storedUri: String,
    val host: String,
    val addedAt: kotlinx.datetime.LocalDateTime,
)

/** What differs between the two lists. */
private class AnchorListSpec(
    val heading: String,
    val intro: String,
    val addLabel: String,
    val removeTitle: String,
    val removePurpose: StepUpPurpose,
    val firstEntryNote: String?,
    val load: suspend (ITrustAnchorService) -> List<AnchorEntry>,
    val add: suspend (ITrustAnchorService, String) -> Unit,
    val remove: suspend (ITrustAnchorService, String) -> Unit,
)

/** V1.9.403: the pool of this server, the anchors it trusts, the chain check and the log. */
internal fun renderFederationTrustAnchor(panel: SimplePanel) {
    panel.div(className = "alert alert-info small mb-0") {
        setAttribute("role", "note")
        content =
            tr(
                "Ein Vertrauensanker ist eine Empfehlung, keine Zugangssperre: " +
                    "Er ändert nichts daran, wer sich anmelden oder verbinden darf.",
            )
    }
    renderAnchorList(panel, poolSpec())
    renderAnchorList(panel, trustedSpec())
    renderChainCheck(panel)
    renderTrustEvents(panel)
}

private fun poolSpec() =
    AnchorListSpec(
        heading = tr("Von diesem Server bestätigte Server"),
        intro = tr("Diese Server bestätigt Ihr Server als vertrauenswürdig."),
        addLabel = tr("Bestätigen"),
        removeTitle = tr("Bestätigung entfernen?"),
        removePurpose = StepUpPurpose.FEDERATION_POOL_REMOVE,
        firstEntryNote = tr("Mit dem ersten Eintrag veröffentlicht dieser Server seine Angaben als Vertrauensanker."),
        load = { service ->
            service.listPoolMembers().map {
                AnchorEntry(it.homeServerUri, federationHostText(it.remoteHostAscii, it.remoteHostUnicode, it.homeServerUri), it.addedAt)
            }
        },
        add = { service, uri -> service.addPoolMember(uri) },
        remove = { service, uri -> service.removePoolMember(uri) },
    )

private fun trustedSpec() =
    AnchorListSpec(
        heading = tr("Anerkannte Vertrauensanker"),
        intro = tr("Diesen fremden Vertrauensankern glaubt Ihr Server bei der Prüfung eines Servers."),
        addLabel = tr("Anerkennen"),
        removeTitle = tr("Anerkennung entfernen?"),
        removePurpose = StepUpPurpose.FEDERATION_ANCHOR_REMOVE,
        firstEntryNote = null,
        load = { service ->
            service.listTrustedAnchors().map {
                AnchorEntry(
                    it.anchorEntityUri,
                    federationHostText(it.remoteHostAscii, it.remoteHostUnicode, it.anchorEntityUri),
                    it.addedAt,
                )
            }
        },
        add = { service, uri -> service.addTrustedAnchor(uri) },
        remove = { service, uri -> service.removeTrustedAnchor(uri) },
    )

private fun renderAnchorList(
    panel: SimplePanel,
    spec: AnchorListSpec,
) {
    // Both are `tr(...)` texts of the specification, not server data.
    val (heading, intro) = spec.heading to spec.intro
    panel.h2(heading, className = "h5 mt-3")
    panel.div(intro, className = "text-muted small")
    lateinit var data: DataSection
    var empty = false
    val form = panel.lapisForm()
    val address =
        form.textField(label = tr("Adresse des Servers"), required = true, init = {
            it.setAttribute("spellcheck", "false")
            it.setAttribute("autocapitalize", "none")
        })
    val add = newActionButton(ActionIcon.ADD, spec.addLabel, ButtonStyle.PRIMARY)
    form.buttons(primary = add, enterSubmits = true)
    val message = panel.federationMessage()

    fun addNow() {
        form.submit(add) {
            val done = federationGuarded(message) { spec.add(rpcService<ITrustAnchorService>(), address.value.trim()) }
            if (done != null) {
                address.reset()
                data.reload()
            }
        }
    }
    add.onClick {
        val note = spec.firstEntryNote
        if (note != null && empty && address.value.isNotBlank()) {
            confirmDialog(
                title = tr("Ersten Server bestätigen?"),
                message = note,
                confirmLabel = spec.addLabel,
                confirmStyle = ButtonStyle.PRIMARY,
                focusCancel = true,
            ) { addNow() }
        } else {
            addNow()
        }
    }
    data =
        panel.dataSection<List<AnchorEntry>>(
            emptyText = gettext("Noch kein Eintrag."),
            isEmpty = { it.isEmpty() },
            onSettled = { empty = it?.isEmpty() == true },
            load = { guarded { spec.load(rpcService<ITrustAnchorService>()) } },
            render = { body, entries ->
                val list = body.div { setAttribute("role", "list") }
                entries.take(POOL_DISPLAY_LIMIT).forEach { renderAnchorRow(list, spec, it) { data.reload() } }
                if (entries.size > POOL_DISPLAY_LIMIT) {
                    body.div(gettext("und %1 weitere", entries.size - POOL_DISPLAY_LIMIT), className = "text-muted small")
                }
            },
        )
    data.reload()
}

private fun renderAnchorRow(
    list: Container,
    spec: AnchorListSpec,
    entry: AnchorEntry,
    reload: () -> Unit,
) {
    val row = list.div(className = "border-bottom py-2 federation-anchor-row") { setAttribute("role", "listitem") }
    row.untrustedDiv(entry.host, className = "fw-bold text-break")
    row.untrustedDiv(entry.storedUri, className = "font-monospace small text-muted text-break")
    row.div(gettext("Eingetragen: %1", formatSystemDateTime(entry.addedAt)), className = "text-muted small")
    val message = row.federationMessage()
    row.actionButton(ActionIcon.REMOVE, tr("Entfernen"), style = ButtonStyle.OUTLINEDANGER, small = true) {
        onConsequentialClick {
            confirmDialog(
                title = spec.removeTitle,
                message = gettext("Der Eintrag wird sofort entfernt."),
                confirmLabel = tr("Entfernen"),
                confirmIcon = ActionIcon.REMOVE,
                extraLines = listOf(sanitizeUntrustedI18nText(entry.host)),
                focusCancel = true,
            ) {
                stepUpDialog(
                    spec.removePurpose,
                    subject = entry.storedUri,
                    message = tr("Bitte bestätigen Sie diese Aktion mit Ihrem Passwort."),
                ) {
                    runGuardedAction(button = null) {
                        val done = federationGuarded(message) { spec.remove(rpcService<ITrustAnchorService>(), entry.storedUri) }
                        if (done != null) reload()
                    }
                }
            }
        }
    }
}

private fun renderChainCheck(panel: SimplePanel) {
    panel.h2(tr("Vertrauenskette prüfen")) { addCssClasses("h5 mt-3") }
    val form = panel.lapisForm()
    val address =
        form.textField(label = tr("Adresse des zu prüfenden Servers"), required = true, init = {
            it.setAttribute("spellcheck", "false")
            it.setAttribute("autocapitalize", "none")
        })
    val check = newActionButton(ActionIcon.SEARCH, tr("Prüfen"), ButtonStyle.PRIMARY)
    form.buttons(primary = check, enterSubmits = true)
    val result =
        panel.div(className = "federation-chain-result") {
            setAttribute("role", "status")
            setAttribute("aria-live", "polite")
        }
    val message = panel.federationMessage()
    panel.div(tr("Das Ergebnis ist ein Hinweis und sperrt niemanden aus."), className = "text-muted small")
    check.onClick {
        form.submit(check) {
            result.removeAll()
            val answer =
                federationGuarded(message) { rpcService<ITrustAnchorService>().resolveTrustChain(address.value.trim()) }
                    ?: return@submit
            if (answer.trusted) {
                result.div(tr("Bestätigt durch:"), className = "text-success")
                result.untrustedDiv(answer.anchorEntityUri.orEmpty(), className = "font-monospace small text-break")
            } else {
                result.div(tr("Nicht bestätigt."), className = "fw-bold")
                answer.reasonCode?.let { result.div(trustChainReasonText(it), className = "small") }
            }
        }
    }
}

private fun renderTrustEvents(panel: SimplePanel) {
    val details = Tag(TAG.DETAILS, className = "small mt-3 federation-trust-log")
    details.add(Tag(TAG.SUMMARY).apply { add(Span(tr("Protokoll der Vertrauensanker-Änderungen"))) })
    panel.add(details)
    val data =
        details.dataSection<List<TrustAnchorEventDto>>(
            emptyText = gettext("Noch kein Eintrag."),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<ITrustAnchorService>().listEvents() } },
            render = { body, events ->
                events.forEach {
                    body.div("${formatSystemDateTime(it.occurredAt)} · ${trustEventLabel(it.eventType)}")
                    body.untrustedDiv(it.subject, className = "font-monospace text-muted text-break")
                }
            },
        )
    data.reload()
}
