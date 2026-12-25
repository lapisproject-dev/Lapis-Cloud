package network.lapis.cloud.client

import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.DocumentDto
import network.lapis.cloud.shared.domain.DocumentFolderDto
import network.lapis.cloud.shared.domain.DocumentVersionDto
import network.lapis.cloud.shared.rpc.IDocumentService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.355: documents as a linked list per folder plus a page per document. */
class DocumentsMasterDetailDomTest {
    private val folder = DocumentFolderDto("folder-1", "Satzungen", null, 1, DocumentAccessLevel.PUBLIC_MEMBERS)
    private val document =
        DocumentDto(
            id = "doc-1",
            folderId = "folder-1",
            title = "Satzung",
            accessLevel = DocumentAccessLevel.PUBLIC_MEMBERS,
            currentVersionId = null,
            createdBy = "m-1",
            createdByDisplayName = "Test",
            createdAt = LocalDateTime(2026, 1, 1, 0, 0),
            isDeleted = false,
        )

    private fun run(
        block: suspend (io.kvision.panel.Root, () -> org.w3c.dom.HTMLElement, List<RecordedRequest>, String) -> Unit,
    ): Promise<Unit> =
        formTest {
            signIn(AccountRole.MEMBER)
            val foldersRoute = routeOf { rpcService<IDocumentService>().listFolders() }
            val documentsRoute = routeOf { rpcService<IDocumentService>().listDocuments("folder-1") }
            val versionsRoute = routeOf { rpcService<IDocumentService>().listVersions("doc-1") }
            val getRoute = routeOf { rpcService<IDocumentService>().getDocument("doc-1") }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == foldersRoute ->
                            req.answerWith(jsonOf(ListSerializer(DocumentFolderDto.serializer()), listOf(folder)))
                        req.rpcRoute == documentsRoute ->
                            req.answerWith(jsonOf(ListSerializer(DocumentDto.serializer()), listOf(document)))
                        req.rpcRoute == getRoute ->
                            if (req.rpcParam(0) as String == "doc-1") {
                                req.answerWith(jsonOf(DocumentDto.serializer(), document))
                            } else {
                                serviceExceptionResult(req.json.id as Int, "network.lapis.cloud.shared.rpc.NotFoundException")
                            }
                        req.rpcRoute == versionsRoute ->
                            req.answerWith(jsonOf(ListSerializer(DocumentVersionDto.serializer()), emptyList()))
                        else -> req.answerWith("null")
                    }
                },
            ) { calls ->
                mountedForm("documents-md") { root, element -> block(root, element, calls, versionsRoute) }
            }
            AppState.setSession(null)
        }

    @Test
    fun theFolderOfTheQueryIsOpen_andTheTitleLinksToThePage(): Promise<Unit> =
        run { root, element, calls, versionsRoute ->
            MasterDetailFocus.remember(Routes.DOCUMENTS, "doc-1")
            renderDocumentsScreen(root, "#/documents?folder=folder-1")
            awaitUntil("the link") { element().recordLinks().isNotEmpty() }
            element().assertRecordList(Routes.DOCUMENTS, "doc-1", "Dokumente")
            assertEquals(0, calls.toRoute(versionsRoute).size)
        }

    @Test
    fun detail_showsTheVersionsOfAListedDocument(): Promise<Unit> =
        run { root, element, calls, versionsRoute ->
            renderDocumentDetailScreen(root, "doc-1")
            awaitUntil("the page") { element().textContent.orEmpty().contains("Noch keine Version hochgeladen.") }
            assertEquals("Satzung", element().querySelector("h1")?.textContent)
            assertEquals(1, calls.toRoute(versionsRoute).size)
        }

    @Test
    fun detail_ofAnIdThatIsNotListed_neverAsksForVersions(): Promise<Unit> =
        run { root, element, calls, versionsRoute ->
            renderDocumentDetailScreen(root, "foreign")
            element().assertNotFoundPage("Eintrag nicht gefunden.")
            delay(100)
            assertTrue(calls.toRoute(versionsRoute).isEmpty())
        }
}
