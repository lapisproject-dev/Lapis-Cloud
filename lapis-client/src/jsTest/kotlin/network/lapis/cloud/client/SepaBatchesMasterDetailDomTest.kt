package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.SepaDebitBatchDetailDto
import network.lapis.cloud.shared.domain.SepaDebitBatchDto
import network.lapis.cloud.shared.domain.SepaDebitBatchStatus
import network.lapis.cloud.shared.domain.SepaSequenceType
import network.lapis.cloud.shared.rpc.ISepaService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

class SepaBatchesMasterDetailDomTest {
    private val batch =
        SepaDebitBatchDto(
            id = "a/b?c",
            messageId = "msg",
            paymentInfoId = "pi",
            requestedCollectionDate = LocalDate(2099, 1, 1),
            sequenceType = SepaSequenceType.entries.first(),
            status = SepaDebitBatchStatus.DRAFT,
            itemCount = 1,
            totalAmount = 10.0.toDecimal(),
            createdByDisplayName = "Kasse",
            createdAt = LocalDateTime(2026, 5, 1, 10, 0),
            notifiedAt = null,
            requiredNoticeDays = null,
            fileGenerationAllowedFrom = null,
            generatedAt = null,
            generatedDocumentId = null,
            prenotificationDocumentId = null,
            submittedAt = null,
            submittedNote = null,
            settledAt = null,
            settlementEligibleFrom = null,
            cancelledAt = null,
            cancellationReason = null,
        )

    @Test
    fun list_isLinked_andHasNoDetailPanel(): Promise<Unit> =
        formTest {
            signIn(AccountRole.TREASURER)
            val listRoute = routeOf { rpcService<ISepaService>().listBatches(beforeCreatedAt = null) }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listRoute ->
                            req.answerWith(jsonOf(ListSerializer(SepaDebitBatchDto.serializer()), listOf(batch)))
                        else -> req.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("sepa-md") { root, element ->
                    renderSepaBatchesScreen(root)
                    awaitUntil("the link") { element().recordLinks().isNotEmpty() }
                    element().assertRecordList(Routes.SEPA_BATCHES, batch.id, "SEPA-Läufe")
                }
            }
            AppState.setSession(null)
        }

    private fun HTMLElement.writeButtons(): Int = allOf("button").count { it.textContent.orEmpty().contains("Ankündigen") }

    private fun detail(role: AccountRole): Promise<Unit> =
        formTest {
            signIn(role)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) {
                        req.answerWith(jsonOf(SepaDebitBatchDetailDto.serializer(), SepaDebitBatchDetailDto(batch, emptyList())))
                    } else {
                        StubResponse()
                    }
                },
            ) { _ ->
                mountedForm("sepa-md-detail") { root, element ->
                    renderSepaBatchDetailScreen(root, batch.id)
                    awaitUntil("the status bar") { element().textContent.orEmpty().contains("Angekündigt") }
                    element().buttonNamed("Zur Übersicht")
                    assertEquals(role != AccountRole.BOARD, element().writeButtons() > 0, "write actions follow the right")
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
            signIn(AccountRole.BOARD)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) serviceExceptionResult(req.json.id as Int, NOT_FOUND_EXCEPTION) else StubResponse()
                },
            ) { _ ->
                mountedForm("sepa-md-unknown") { root, element ->
                    renderSepaBatchDetailScreen(root, "gone")
                    element().assertNotFoundPage("Eintrag nicht gefunden.")
                }
            }
            AppState.setSession(null)
        }
}
