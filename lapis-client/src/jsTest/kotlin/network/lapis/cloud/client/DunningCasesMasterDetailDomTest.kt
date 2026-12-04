package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDate
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ContributionPaymentMethod
import network.lapis.cloud.shared.domain.ContributionStatus
import network.lapis.cloud.shared.domain.DunningCaseDetailDto
import network.lapis.cloud.shared.domain.DunningCaseDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.IDunningService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

class DunningCasesMasterDetailDomTest {
    private val case =
        DunningCaseDto(
            contributionId = "a/b?c",
            memberId = "m",
            memberDisplayName = "Max Muster",
            periodStart = LocalDate(2026, 1, 1),
            periodEnd = LocalDate(2026, 12, 31),
            amountDue = 10.0.toDecimal(),
            dueDate = LocalDate(2026, 2, 1),
            contributionStatus = ContributionStatus.OVERDUE,
            paymentMethod = ContributionPaymentMethod.entries.first(),
            currentCycleNumber = 1,
            highestLevelNumber = null,
            lastNoticeIssuedAt = null,
            nextLevelNumber = 1,
            nextLevelDueOn = null,
            totalFeesCharged = 0.0.toDecimal(),
            memberStatus = MemberStatus.ACTIVE,
        )

    @Test
    fun list_isLinked(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            val listRoute =
                routeOf {
                    rpcService<IDunningService>().listDunningCases(
                        onlyOpen = true,
                        limit = 50,
                        afterDueDate = null,
                        afterContributionId = null,
                    )
                }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listRoute ->
                            req.answerWith(jsonOf(ListSerializer(DunningCaseDto.serializer()), listOf(case)))
                        else -> req.answerWith("null")
                    }
                },
            ) { _ ->
                mountedForm("dunning-md") { root, element ->
                    renderDunningCasesScreen(root)
                    awaitUntil("the link") { element().recordLinks().isNotEmpty() }
                    element().assertRecordList(Routes.DUNNING_CASES, case.contributionId, "Offene Mahnvorgänge")
                }
            }
            AppState.setSession(null)
        }

    private fun detail(role: AccountRole): Promise<Unit> =
        formTest {
            signIn(role)
            val getRoute = routeOf { rpcService<IDunningService>().getDunningCase("x") }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == getRoute ->
                            req.answerWith(
                                jsonOf(
                                    ListSerializer(DunningCaseDetailDto.serializer()),
                                    listOf(DunningCaseDetailDto(case, emptyList())),
                                ),
                            )
                        else -> serviceExceptionResult(req.json.id as Int, NOT_FOUND_EXCEPTION)
                    }
                },
            ) { _ ->
                mountedForm("dunning-md-detail") { root, element ->
                    renderDunningCaseDetailScreen(root, case.contributionId)
                    awaitUntil("the name") { element().querySelector("h1")?.textContent == "Max Muster" }
                    element().buttonNamed("Zur Übersicht")
                    val issue = element().allOf("button").count { it.textContent.orEmpty().contains("ausstellen") }
                    assertEquals(role != AccountRole.BOARD, issue > 0, "write actions follow the right")
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun detail_treasurer_hasTheActions(): Promise<Unit> = detail(AccountRole.TREASURER)

    @Test
    fun detail_board_hasNoWriteAction(): Promise<Unit> = detail(AccountRole.BOARD)

    @Test
    fun detail_unknownId_isOneSentence(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            withFetchStub(respond = { req -> if (req.isRpc) req.answerWith("[]") else StubResponse() }) { _ ->
                mountedForm("dunning-md-unknown") { root, element ->
                    renderDunningCaseDetailScreen(root, "gone")
                    element().assertNotFoundPage("Vorgang nicht gefunden.")
                }
            }
            AppState.setSession(null)
        }
}
