package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberAdminPageDto
import network.lapis.cloud.shared.domain.MemberAdminQuery
import network.lapis.cloud.shared.domain.MemberImportAnalysisDto
import network.lapis.cloud.shared.domain.MemberImportCheckDto
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportRowError
import network.lapis.cloud.shared.domain.MemberImportRowResultDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.IMemberService
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService
import network.lapis.cloud.shared.rpc.IRegistrationService
import org.khronos.webgl.ArrayBuffer
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement
import org.w3c.dom.events.Event
import org.w3c.files.File
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.401 -- member import screen and export dialog. */
class MemberImportExportDomTest {
    private fun openModal(): HTMLElement? = document.querySelector(".modal.show") as? HTMLElement

    private suspend fun adminScreen(
        role: AccountRole,
        block: suspend (HTMLElement) -> Unit,
    ) {
        AppState.setSession(LupaSyncDomSupport.session(role))
        val list = routeOf { rpcService<IMemberService>().listMembersForAdministration(MemberAdminQuery()) }
        val chapters = routeOf { rpcService<IRegistrationService>().listRegionalChapterOptions() }
        val settings = routeOf { rpcService<IOrganizationSettingsService>().getOrganizationSettings() }
        withFetchStub(
            respond = { request ->
                when {
                    !request.isRpc -> StubResponse()
                    request.rpcRoute == list ->
                        request.answerWith(jsonOf(MemberAdminPageDto.serializer(), MemberAdminPageDto(emptyList(), 0, emptyMap(), 25, 0)))
                    request.rpcRoute == chapters || request.rpcRoute == settings -> request.answerWith("null")
                    else -> request.answerWith("[]")
                }
            },
        ) { _ ->
            mountedForm("v401-buttons-${role.name.lowercase()}") { root, element ->
                renderMemberAdministrationScreen(root)
                awaitAppScopeIdle("the screen finished loading")
                block(element())
            }
        }
    }

    private fun HTMLElement.buttonLabels(): List<String> = allOf("button").map { it.textContent.orEmpty().trim() }

    @Test
    fun everyRosterRole_canExport_onlyTheAdminCanImport(): Promise<Unit> =
        formTest {
            for (role in listOf(AccountRole.ADMIN, AccountRole.BOARD, AccountRole.TREASURER)) {
                adminScreen(role) { page ->
                    assertTrue("CSV exportieren" in page.buttonLabels(), role.name)
                    assertEquals(role == AccountRole.ADMIN, "Mitglieder importieren" in page.buttonLabels(), role.name)
                }
            }
        }

    @Test
    fun theImportRoute_staysUnderTheMemberAdministration() {
        assertTrue(NavRouteMatch.isActive(Routes.MEMBER_IMPORT, Routes.MEMBERS))
    }

    private val analysis =
        MemberImportAnalysisDto(
            headers = listOf("Name", "E-Mail", "Eintrittsdatum"),
            rowCount = 2,
            separator = ";",
            encoding = MemberImportEncoding.UTF_8,
            encodingGuessed = false,
            suggestedMapping =
                mapOf(MemberImportField.FULL_NAME to 0, MemberImportField.EMAIL to 1, MemberImportField.JOINED_AT to 2),
            columnValues = emptyMap(),
            suggestedStatusValues = emptyMap(),
        )

    private val check =
        MemberImportCheckDto(
            rows =
                listOf(
                    MemberImportRowResultDto(1, true, "Anna Beispiel", "anna@example.org", MemberStatus.ACTIVE),
                    MemberImportRowResultDto(2, false, "=Boese", "x@example.org", error = MemberImportRowError.INVALID_EMAIL),
                ),
            createCount = 1,
            skipCount = 1,
            createdByStatus = mapOf(MemberStatus.ACTIVE to 1),
            withoutChapterCount = 1,
            canSignInLaterCount = 1,
            chaptersExist = true,
            planToken = "token",
        )

    private fun chooseFile(element: HTMLElement) {
        val input = element.querySelector("input[type=file]") as HTMLInputElement
        val transfer = js("new DataTransfer()")
        transfer.items.add(File(arrayOf<dynamic>(ArrayBuffer(10)), "mitglieder.csv"))
        input.asDynamic().files = transfer.files
        input.dispatchEvent(Event("change"))
    }

    @Test
    fun theThreeSteps_requireAStatusChoice_andAskBeforeWriting(): Promise<Unit> =
        formTest {
            AppState.setSession(LupaSyncDomSupport.session(AccountRole.ADMIN))
            withFetchStub(
                respond = { request ->
                    when {
                        request.url.endsWith("/analyse") ->
                            StubResponse(text = Json.encodeToString(MemberImportAnalysisDto.serializer(), analysis))
                        request.url.endsWith("/check") ->
                            StubResponse(text = Json.encodeToString(MemberImportCheckDto.serializer(), check))
                        request.isRpc -> request.answerWith("[]")
                        else -> StubResponse()
                    }
                },
            ) { calls ->
                mountedForm("v401-import-steps") { root, element ->
                    renderMemberImportScreen(root)
                    awaitUntil("the screen is built") { element().textContent.orEmpty().contains("1. Datei") }
                    chooseFile(element())
                    element().buttonNamed("Datei analysieren").click()
                    awaitUntil("the mapping is shown") { element().textContent.orEmpty().contains("2. Zuordnung") }
                    awaitUntil("the focus is on the new heading") { document.activeElement?.textContent == "2. Zuordnung" }
                    val statusSelect =
                        assertNotNull(
                            element()
                                .allOf("select")
                                .map { it as HTMLSelectElement }
                                .firstOrNull { select ->
                                    element().allOf("label[for='${select.id}']").any {
                                        it.textContent.orEmpty().contains("Status für alle Zeilen")
                                    }
                                },
                        )
                    assertEquals("", statusSelect.value, "no status is preselected")
                    element().buttonNamed("Prüfbericht erstellen").click()
                    awaitUntil("the report is shown") { element().textContent.orEmpty().contains("3. Prüfbericht") }
                    awaitUntil("the focus is on the report heading") { document.activeElement?.textContent == "3. Prüfbericht" }
                    element().buttonNamed("1 Person importieren").click()
                    awaitUntil("the confirmation") { openModal() != null }
                    val modal = assertNotNull(openModal())
                    assertTrue(modal.textContent.orEmpty().contains("Der Import kann nicht rückgängig gemacht werden."))
                    assertNotNull(modal.querySelector(".btn-primary"), "the confirming button is not a danger button")
                    awaitUntil("the focus is on Cancel") { document.activeElement?.textContent?.trim() == "Abbrechen" }
                    assertEquals(0, calls.count { it.url.endsWith("/apply") }, "nothing is written before the confirmation")
                }
            }
        }

    @Test
    fun theDownloadableReport_holdsNoNamesAndGuardsFormulas() {
        val csv =
            memberImportReportCsv(
                rows = check.rows,
                header = listOf("Zeile", "Ergebnis", "Grund", "Feld"),
                createdLabel = "ja",
                skippedLabel = "=nein",
                reason = { it.error?.name.orEmpty() },
                field = { it.name },
            )
        assertFalse(csv.contains("Anna"))
        assertFalse(csv.contains("example.org"))
        assertFalse(csv.contains("Boese"))
        assertTrue(csv.contains("\"'=nein\""))
    }

    private suspend fun exportDialog(
        privileged: Boolean,
        chapterScoped: Boolean,
        totalCount: Int,
        block: suspend (HTMLElement) -> Unit,
    ) {
        closeOpenModals(timeoutMs = 300)
        mountedForm("v401-export-dialog") { _, _ ->
            openMemberExportDialog(MemberAdminQuery(), totalCount, privileged = privileged, chapterScoped = chapterScoped)
            awaitUntil("the export dialog") { openModal() != null }
            block(assertNotNull(openModal()))
            closeOpenModals(timeoutMs = 300)
        }
    }

    @Test
    fun theExportDialog_offersOnlyTheAllowedColumns(): Promise<Unit> =
        formTest {
            exportDialog(privileged = true, chapterScoped = false, totalCount = 3) { modal ->
                val text = modal.textContent.orEmpty()
                assertTrue(text.contains("Anschrift mit exportieren") && text.contains("Land"))
                assertNotNull(modal.buttonNamed("3 Einträge exportieren"))
            }
            exportDialog(privileged = false, chapterScoped = false, totalCount = 1) { modal ->
                assertFalse(modal.textContent.orEmpty().contains("Anschrift"))
                assertTrue(modal.textContent.orEmpty().contains("Personennummer"))
            }
            exportDialog(privileged = false, chapterScoped = true, totalCount = 1) { modal ->
                val text = modal.textContent.orEmpty()
                assertFalse(text.contains("Anschrift") || text.contains("Personennummer") || text.contains("Rolle"))
            }
        }

    @Test
    fun moreThanTenThousandEntries_disableTheExportWithAReason(): Promise<Unit> =
        formTest {
            exportDialog(privileged = true, chapterScoped = false, totalCount = 10_001) { modal ->
                val button = modal.buttonNamed("10001 Einträge exportieren")
                assertTrue(button.asDynamic().disabled as Boolean)
                val reason = assertNotNull(button.getAttribute("aria-describedby"))
                assertNotNull(modal.querySelector("#$reason"))
            }
        }
}
