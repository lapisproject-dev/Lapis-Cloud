package network.lapis.cloud.client

import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.shared.domain.MyCollectiveReceiptDto
import network.lapis.cloud.shared.domain.collectiveReceiptPdfPath
import network.lapis.cloud.shared.rpc.IDonationReceiptService

/** V1.9.400 -- "Meine Daten": the member's own collective donation receipts. */
internal fun renderCollectiveReceiptsCard(root: SimplePanel) {
    root.h2(tr("Meine Spendenbescheinigungen")) { addCssClass("h5") }
    lateinit var data: DataSection
    data =
        root.vPanel(spacing = 4).dataSection<List<MyCollectiveReceiptDto>>(
            emptyText = gettext("Sie haben noch keine Sammelbestätigungen."),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<IDonationReceiptService>().listMyCollectiveReceipts() } },
            render = { body, receipts ->
                receipts.forEach { receipt ->
                    val row = body.div(className = "d-flex flex-wrap align-items-center gap-2")
                    row.div(gettext("Sammelbestätigung %1", receipt.year))
                    row.moneySpan(receipt.totalAmount)
                    row.link(tr("Herunterladen (PDF)"), url = collectiveReceiptPdfPath(receipt.id), target = "_blank")
                }
            },
        )
    data.reload()
}
