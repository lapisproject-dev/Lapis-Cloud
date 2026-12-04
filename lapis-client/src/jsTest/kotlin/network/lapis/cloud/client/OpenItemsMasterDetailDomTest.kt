package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.OpenItemDetailDto
import network.lapis.cloud.shared.domain.OpenItemDirection
import network.lapis.cloud.shared.domain.OpenItemDto
import network.lapis.cloud.shared.domain.OpenItemStatus
import network.lapis.cloud.shared.rpc.IOpenItemService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertTrue

/** V1.9.355: open items as a linked list plus a page per item. */
class OpenItemsMasterDetailDomTest {
    private val item =
        OpenItemDto(
            id = "0b8a1d2e-1c3f-4a5b-9c7d-1234567890ab",
            direction = OpenItemDirection.PAYABLE,
            counterpartyName = "Bäckerei Beispiel",
            counterpartyKey = "k",
            reference = "R-1",
            itemDate = LocalDate(2026, 1, 1),
            dueDate = LocalDate(2026, 2, 1),
            amount = 100.0.toDecimal(),
            openAmount = 100.0.toDecimal(),
            contraAccountId = "acc-1",
            contraAccountNumber = "50000",
            contraAccountName = "Wareneinsatz",
            sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
            status = OpenItemStatus.OPEN,
            daysOverdue = 0,
            asOf = LocalDate(2026, 3, 1),
            createdByMemberId = "m-1",
            createdAt = LocalDateTime(2026, 1, 1, 10, 0),
        )

    private fun run(
        mount: String,
        details: List<OpenItemDetailDto>,
        block: suspend (io.kvision.panel.Root, () -> org.w3c.dom.HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            val listRoute = routeOf { rpcService<IOpenItemService>().listOpenItems() }
            val detailRoute = routeOf { rpcService<IOpenItemService>().getOpenItem("x") }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listRoute -> req.answerWith(jsonOf(ListSerializer(OpenItemDto.serializer()), listOf(item)))
                        req.rpcRoute == detailRoute ->
                            req.answerWith(jsonOf(ListSerializer(OpenItemDetailDto.serializer()), details))
                        else -> req.answerWith("null")
                    }
                },
            ) { _ ->
                mountedForm(mount) { root, element -> block(root, element) }
            }
            AppState.setSession(null)
        }

    @Test
    fun list_linksTheCounterparty_andHasNoDetailSection(): Promise<Unit> =
        run("open-items-md-list", emptyList()) { root, element ->
            renderOpenItemsScreen(root)
            awaitUntil("the link") { element().recordLinks().isNotEmpty() }
            element().assertRecordList(Routes.OPEN_ITEMS, item.id, "Offene Posten")
        }

    @Test
    fun detail_showsTheItemUnderItsCounterparty(): Promise<Unit> =
        run("open-items-md-detail", listOf(OpenItemDetailDto(item))) { root, element ->
            renderOpenItemDetailScreen(root, item.id)
            awaitUntil("the name") { element().querySelector("h1")?.textContent == "Bäckerei Beispiel" }
            assertTrue(element().textContent.orEmpty().contains("Beleg: R-1"))
            element().buttonNamed("Zur Übersicht")
        }

    @Test
    fun detail_unknownId_isOneSentenceNextToTheBackButton(): Promise<Unit> =
        run("open-items-md-unknown", emptyList()) { root, element ->
            renderOpenItemDetailScreen(root, item.id)
            element().assertNotFoundPage("Posten nicht gefunden.")
        }
}
