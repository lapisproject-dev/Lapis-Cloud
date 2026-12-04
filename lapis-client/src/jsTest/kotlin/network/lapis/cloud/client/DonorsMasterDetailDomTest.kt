package network.lapis.cloud.client

import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.ExternalDonorDto
import network.lapis.cloud.shared.rpc.IAccountingService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DonorsMasterDetailDomTest {
    private val donor =
        ExternalDonorDto("a/b?c", "Erika Spenderin", DonorCategory.GERMAN_NATURAL_PERSON, "Weg 1", "38100", "Braunschweig", "DE", true)

    private fun list(role: AccountRole): Promise<Unit> =
        formTest {
            signIn(role)
            val listRoute = routeOf { rpcService<IAccountingService>().listExternalDonors(true) }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listRoute ->
                            req.answerWith(jsonOf(ListSerializer(ExternalDonorDto.serializer()), listOf(donor)))
                        else -> req.answerWith("null")
                    }
                },
            ) { _ ->
                MasterDetailFocus.remember(Routes.DONORS, donor.id)
                mountedForm("donors-md") { root, element ->
                    renderDonorsScreen(root)
                    awaitUntil("the link") { element().recordLinks().isNotEmpty() }
                    element().assertRecordList(Routes.DONORS, donor.id, "Externe Spender")
                    awaitUntil("focus and marker") { element().allOf(".$ROW_MARKER_CLASS").size == 1 }
                    val deactivate = element().allOf("button").count { it.getAttribute("aria-label") == "Deaktivieren" }
                    assertEquals(if (role == AccountRole.BOARD) 0 else 1, deactivate)
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun treasurer_list_isLinked_andKeepsDeactivate(): Promise<Unit> = list(AccountRole.TREASURER)

    @Test
    fun board_list_hasNoWriteButton(): Promise<Unit> = list(AccountRole.BOARD)

    @Test
    fun detail_unknownId_isOneSentenceNextToTheBackButton(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) serviceExceptionResult(req.json.id as Int, NOT_FOUND_EXCEPTION) else StubResponse()
                },
            ) { _ ->
                mountedForm("donors-md-unknown") { root, element ->
                    renderDonorDetailScreen(root, "gone")
                    element().assertNotFoundPage("Eintrag nicht gefunden.")
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun detail_showsTheRecordUnderItsName(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) req.answerWith(jsonOf(ExternalDonorDto.serializer(), donor)) else StubResponse()
                },
            ) { _ ->
                mountedForm("donors-md-detail") { root, element ->
                    renderDonorDetailScreen(root, donor.id)
                    awaitUntil("the name") { element().querySelector("h1")?.textContent == "Erika Spenderin" }
                    assertTrue(element().textContent.orEmpty().contains("Weg 1"))
                    element().buttonNamed("Zur Übersicht")
                }
            }
            AppState.setSession(null)
        }
}
