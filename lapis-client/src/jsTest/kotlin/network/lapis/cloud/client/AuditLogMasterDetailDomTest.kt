package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.AuditLogEntryDto
import network.lapis.cloud.shared.domain.AuditLogListQuery
import network.lapis.cloud.shared.rpc.IAuditLogService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertTrue

class AuditLogMasterDetailDomTest {
    private val entry =
        AuditLogEntryDto(
            id = "a/b?c",
            sequenceNumber = 7,
            occurredAt = LocalDateTime(2026, 5, 1, 10, 0),
            actorMemberId = null,
            actorMemberDisplayName = null,
            actorRole = null,
            entityType = AuditEntityType.MEMBER,
            entityId = "member-1",
            action = AuditAction.entries.first(),
            beforeSnapshot = null,
            afterSnapshot = null,
            entryHash = "h",
            previousEntryHash = null,
        )

    @Test
    fun list_isLinked_andHasNoActionsColumn(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            val listRoute = routeOf { rpcService<IAuditLogService>().listAuditLog(AuditLogListQuery()) }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == listRoute ->
                            req.answerWith(jsonOf(ListSerializer(AuditLogEntryDto.serializer()), listOf(entry)))
                        else -> req.answerWith("null")
                    }
                },
            ) { _ ->
                mountedForm("audit-md") { root, element ->
                    renderAuditLogScreen(root)
                    awaitUntil("the link") { element().recordLinks().isNotEmpty() }
                    element().assertRecordList(Routes.AUDIT_LOG, entry.id, "Einträge des Prüfprotokolls")
                    assertTrue(element().allOf("tbody button").isEmpty(), "R58: no empty actions column")
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun detail_unknownId_isOneSentenceNextToTheBackButton(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) serviceExceptionResult(req.json.id as Int, NOT_FOUND_EXCEPTION) else StubResponse()
                },
            ) { _ ->
                mountedForm("audit-md-unknown") { root, element ->
                    renderAuditLogDetailScreen(root, "gone")
                    element().assertNotFoundPage("Eintrag nicht gefunden.")
                }
            }
            AppState.setSession(null)
        }
}
