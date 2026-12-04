package network.lapis.cloud.client

import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MailingListDto
import network.lapis.cloud.shared.rpc.IMailingService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertTrue

/** V1.9.355: mailing-list administration as a linked table plus a page per list. */
class MailingListMasterDetailDomTest {
    private val list =
        MailingListDto(
            id = "ml-1",
            name = "Rundbrief",
            description = "Monatlich",
            createdBy = "caller-1",
            subscriberCount = 3,
            isSubscribedByCurrentMember = false,
        )

    private fun run(
        role: AccountRole,
        block: suspend (io.kvision.panel.Root, () -> HTMLElement, List<RecordedRequest>) -> Unit,
    ): Promise<Unit> =
        formTest {
            signIn(role)
            val listsRoute = routeOf { rpcService<IMailingService>().listMailingLists() }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listsRoute -> req.answerWith(jsonOf(ListSerializer(MailingListDto.serializer()), listOf(list)))
                        else -> req.answerWith("[]")
                    }
                },
            ) { calls ->
                mountedForm("mailing-md") { root, element -> block(root, element, calls) }
            }
            AppState.setSession(null)
        }

    @Test
    fun theAdminTab_isALinkedTableWithoutAnOpenButton(): Promise<Unit> =
        run(AccountRole.BOARD) { root, element, _ ->
            renderMailingListsScreen(root, mailingListsHash(MailingListsTab.MANAGE))
            awaitUntil("the link") { element().recordLinks().isNotEmpty() }
            element().assertRecordList(Routes.MAILING_LISTS, "ml-1", "Mailinglisten")
            assertTrue(element().allOf("button").none { it.textContent.orEmpty().trim() == "Öffnen" })
        }

    @Test
    fun theDetailPage_showsTheList(): Promise<Unit> =
        run(AccountRole.ADMIN) { root, element, _ ->
            renderMailingListDetailScreen(root, "ml-1")
            awaitUntil("the page") { element().querySelector("h1")?.textContent == "Rundbrief" }
            element().buttonNamed("Zur Übersicht")
            assertTrue(element().textContent.orEmpty().contains("Abonnenten"))
        }

    @Test
    fun withoutTheRole_thereIsOneSentence_andNoCall(): Promise<Unit> =
        run(AccountRole.MEMBER) { root, element, calls ->
            renderMailingListDetailScreen(root, "ml-1")
            awaitUntil("the sentence") { element().textContent.orEmpty().contains("Nicht verfügbar.") }
            delay(100)
            assertTrue(calls.none { it.isRpc }, "no RPC without the role")
        }
}
