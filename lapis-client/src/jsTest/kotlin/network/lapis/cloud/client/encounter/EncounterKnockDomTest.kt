package network.lapis.cloud.client.encounter

import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.client.RecordedRequest
import network.lapis.cloud.client.StubResponse
import network.lapis.cloud.client.answerWith
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.client.jsonOf
import network.lapis.cloud.client.routeOf
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.client.serviceExceptionResult
import network.lapis.cloud.shared.domain.EncounterKnockAnswerDto
import network.lapis.cloud.shared.domain.EncounterKnockIncomingDto
import network.lapis.cloud.shared.domain.EncounterKnockOutcome
import network.lapis.cloud.shared.domain.EncounterKnockOwnDto
import network.lapis.cloud.shared.domain.EncounterKnockStateDto
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import network.lapis.cloud.shared.domain.EncounterTableDto
import network.lapis.cloud.shared.domain.EncounterTableTokenDto
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.366 -- knocking in a real mounted room: the button at an occupied table, the RPC, the fixed status text, and nothing without the room option. */
class EncounterKnockDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }
    }

    private var clock = 1_000_000.0
    private val sitter = testPerson("c1", name = "Clara Muster", table = 0, tableSeat = 0)

    private suspend fun withRoom(
        knocking: Boolean,
        listedKnockRequired: Boolean = false,
        block: suspend (HTMLElement, () -> Int) -> Unit,
    ) {
        assertTrue(stylesLoaded)
        val knockRoute = routeOf { rpcService<IEncounterSpaceService>().knock("space-1", 0) }
        val listRoute = routeOf { rpcService<IEncounterSpaceService>().listTables("space-1") }
        val stateRoute = routeOf { rpcService<IEncounterSpaceService>().knockState("space-1") }
        var knocks = 0
        withEncounterRoom(
            entry = testEntry(),
            peopleOf = { listOf(testPerson("me", name = "Ich Selbst"), sitter) },
            clock = { clock },
            space = tablesSpace().copy(knockingEnabled = knocking),
            extraRespond = { request: RecordedRequest ->
                when (request.rpcRoute) {
                    knockRoute -> {
                        knocks++
                        request.answerWith(
                            jsonOf(EncounterKnockAnswerDto.serializer(), EncounterKnockAnswerDto(EncounterKnockOutcome.PENDING)),
                        )
                    }
                    listRoute ->
                        request.answerWith(
                            jsonOf(
                                ListSerializer(EncounterTableDto.serializer()),
                                (0 until 3).map {
                                    EncounterTableDto(
                                        table = it,
                                        seats = 6,
                                        occupiedSeats = if (it == 0) listOf(0) else emptyList(),
                                        quieted = false,
                                        knockRequired = listedKnockRequired && it == 0,
                                    )
                                },
                            ),
                        )
                    stateRoute ->
                        request.answerWith(
                            jsonOf(
                                EncounterKnockStateDto.serializer(),
                                EncounterKnockStateDto(
                                    enabled = true,
                                    own =
                                        if (knocks > 0) {
                                            EncounterKnockOwnDto(status = EncounterKnockStatus.PENDING, table = 0, secondsLeft = 55)
                                        } else {
                                            EncounterKnockOwnDto()
                                        },
                                ),
                            ),
                        )
                    else -> StubResponse()
                }
            },
        ) { _, element ->
            awaitUntil("the tables are drawn") { element.querySelectorAll(".lapis-encounter-table").length == 3 }
            block(element) { knocks }
        }
    }

    private fun HTMLElement.knockButton(): HTMLElement? =
        querySelector(".lapis-encounter-table[data-table=\"0\"] .lapis-encounter-table-knock button") as? HTMLElement

    @Test
    fun anOccupiedTable_offersKnocking_aClickKnocks_andTheStatusIsToldInWords(): Promise<Unit> =
        formTest {
            withRoom(knocking = true) { element, knocks ->
                awaitUntil("the knock button is there") { element.knockButton() != null }
                element.knockButton()!!.click()
                awaitUntil("the server saw the knock") { knocks() == 1 }
                awaitUntil("the status is shown") { element.textContent.orEmpty().contains("Angeklopft") }
                assertEquals(
                    "Zurückziehen",
                    element
                        .knockButton()!!
                        .textContent
                        .orEmpty()
                        .trim(),
                )
                val status = element.querySelector(".lapis-encounter-table-knock-status") as HTMLElement
                assertFalse(status.hasAttribute("aria-live"), "the countdown span is not a live region")
            }
        }

    @Test
    fun withoutTheRoomOption_thereIsNoKnockUi_andNoKnockCall(): Promise<Unit> =
        formTest {
            withRoom(knocking = false) { element, knocks ->
                kotlinx.coroutines.delay(300)
                assertTrue(element.knockButton()?.let { it.getBoundingClientRect().width == 0.0 } ?: true)
                assertEquals(0, knocks())
            }
        }

    @Test
    fun theRoomOptionSwitchedOnWhileTheRoomIsOpen_isNoticedFromTheTableList(): Promise<Unit> =
        formTest {
            // the room was entered with knocking OFF; the server's table list now says "knock required" for the occupied table
            withRoom(knocking = false, listedKnockRequired = true) { element, knocks ->
                awaitUntil("the knock button appears without re-entering the room") { element.knockButton() != null }
                element.knockButton()!!.click()
                awaitUntil("the server saw the knock") { knocks() == 1 }
            }
        }

    private fun tableList(occupiedAt: Int? = 0) =
        jsonOf(
            ListSerializer(EncounterTableDto.serializer()),
            (0 until 3).map {
                EncounterTableDto(table = it, seats = 6, occupiedSeats = if (it == occupiedAt) listOf(0) else emptyList(), quieted = false)
            },
        )

    private fun seatCell(
        element: HTMLElement,
        table: Int,
        seat: Int,
    ): HTMLElement = element.querySelector(".lapis-encounter-table-seat[data-table=\"$table\"][data-table-seat=\"$seat\"]") as HTMLElement

    @Test
    fun theOptionSwitchedOnWhileSeated_isNoticedByTheSeatedPerson_whoSeesTheIncomingRequest(): Promise<Unit> =
        formTest {
            // knocking was OFF when the room was entered; the viewer sits at an empty table (nothing there can say "knockRequired") and
            // the server's knock state then reports the option on, with a request at the viewer's table
            val joinRoute = routeOf { rpcService<IEncounterSpaceService>().joinTable("space-1", 1, 0) }
            val listRoute = routeOf { rpcService<IEncounterSpaceService>().listTables("space-1") }
            val stateRoute = routeOf { rpcService<IEncounterSpaceService>().knockState("space-1") }
            withEncounterRoom(
                entry = testEntry(),
                peopleOf = { listOf(testPerson("me", name = "Ich Selbst"), sitter) },
                clock = { clock },
                space = tablesSpace().copy(knockingEnabled = false),
                extraRespond = { request: RecordedRequest ->
                    when (request.rpcRoute) {
                        joinRoute ->
                            request.answerWith(jsonOf(EncounterTableTokenDto.serializer(), testTableToken(table = 1, seat = 0)))
                        listRoute -> request.answerWith(tableList(occupiedAt = null))
                        stateRoute ->
                            request.answerWith(
                                jsonOf(
                                    EncounterKnockStateDto.serializer(),
                                    EncounterKnockStateDto(
                                        enabled = true,
                                        incoming = listOf(EncounterKnockIncomingDto(requestId = "r1", initials = "BX", secondsLeft = 50)),
                                    ),
                                ),
                            )
                        else -> StubResponse()
                    }
                },
            ) { _, element ->
                awaitUntil("the tables are drawn") { element.querySelectorAll(".lapis-encounter-table").length == 3 }
                seatCell(element, table = 1, seat = 0).click()
                awaitUntil("the incoming request is shown to the seated person") {
                    element.querySelector(".lapis-encounter-table[data-table=\"1\"] .lapis-encounter-table-knock-row") != null
                }
            }
        }

    @Test
    fun theOptionSwitchedOffWhileOpen_aRefusedKnockFallsBackToTheOrdinaryJoin(): Promise<Unit> =
        formTest {
            val knockRoute = routeOf { rpcService<IEncounterSpaceService>().knock("space-1", 0) }
            val joinRoute = routeOf { rpcService<IEncounterSpaceService>().joinTable("space-1", 0, 1) }
            val listRoute = routeOf { rpcService<IEncounterSpaceService>().listTables("space-1") }
            val stateRoute = routeOf { rpcService<IEncounterSpaceService>().knockState("space-1") }
            var joins = 0
            withEncounterRoom(
                entry = testEntry(),
                peopleOf = { listOf(testPerson("me", name = "Ich Selbst"), sitter) },
                clock = { clock },
                space = tablesSpace().copy(knockingEnabled = true),
                extraRespond = { request: RecordedRequest ->
                    when (request.rpcRoute) {
                        knockRoute ->
                            serviceExceptionResult(request.json.id as Int, "network.lapis.cloud.shared.rpc.ForbiddenException")
                        joinRoute -> {
                            joins++
                            request.answerWith(jsonOf(EncounterTableTokenDto.serializer(), testTableToken(table = 0, seat = 1)))
                        }
                        listRoute -> request.answerWith(tableList())
                        stateRoute ->
                            request.answerWith(jsonOf(EncounterKnockStateDto.serializer(), EncounterKnockStateDto(enabled = false)))
                        else -> StubResponse()
                    }
                },
            ) { _, element ->
                awaitUntil("the tables are drawn") { element.querySelectorAll(".lapis-encounter-table").length == 3 }
                awaitUntil("the free seat is offered as a knock") { seatCell(element, table = 0, seat = 1) != null }
                seatCell(element, table = 0, seat = 1).click()
                awaitUntil("the person is seated the ordinary way") { joins == 1 }
            }
        }
}
