package network.lapis.cloud.client

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationChannel
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.373 -- the DOM-free logic of the meeting-series screens (deadline states, form validation, template items, presets, query id). */
class MeetingSeriesLogicTest {
    private val today = LocalDate(2027, 1, 10)
    private val now = LocalDateTime(2027, 1, 10, 12, 0)
    private val tuesday = LocalDate(2027, 1, 5)
    private val weeklyRule = RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.TU))

    private fun meeting(
        deadline: LocalDate?,
        status: MeetingStatus = MeetingStatus.PLANNED,
        confirmed: Boolean = false,
    ) = MeetingDto(
        id = "m1",
        committeeId = "c1",
        committeeName = "Vorstand",
        title = "Sitzung",
        scheduledAt = LocalDateTime(2027, 2, 1, 19, 0),
        location = null,
        format = MeetingFormat.IN_PERSON,
        status = status,
        calledById = null,
        calledByDisplayName = null,
        calledAt = null,
        chairMemberId = null,
        chairDisplayName = null,
        minuteTakerMemberId = null,
        minuteTakerDisplayName = null,
        protocolDocumentId = null,
        createdAt = LocalDateTime(2027, 1, 1, 8, 0),
        noticeDeadline = deadline,
        invitationConfirmedAt = if (confirmed) LocalDateTime(2027, 1, 9, 8, 0) else null,
        invitationChannel = if (confirmed) MeetingInvitationChannel.EMAIL else null,
        invitationSentOn = if (confirmed) LocalDate(2027, 1, 9) else null,
    )

    private fun form(
        title: String = "Vorstandssitzung",
        lead: String = "14",
        notice: String = "",
        reminder: String = "3",
        start: LocalDateTime? = LocalDateTime(2027, 2, 2, 19, 0),
        rule: RecurrenceRuleInput? = weeklyRule,
        endsOn: LocalDate? = null,
        location: String = "",
    ) = MeetingSeriesFormState(title, start, rule, endsOn, lead, notice, reminder, location)

    private fun problems(
        f: MeetingSeriesFormState,
        requireFuture: Boolean = true,
    ) = validateMeetingSeriesForm(f, now, requireFuture).map { it.problem }

    @Test
    fun deadlineState_coversEveryStateAndBoundary() {
        assertNull(invitationDeadlineState(meeting(null), today))
        assertNull(invitationDeadlineState(meeting(today, status = MeetingStatus.HELD), today))
        assertNull(invitationDeadlineState(meeting(today, status = MeetingStatus.CANCELLED), today))
        assertEquals(InvitationDeadlineState.RECORDED, invitationDeadlineState(meeting(today.minusDays(5), confirmed = true), today))
        assertEquals(InvitationDeadlineState.OVERDUE, invitationDeadlineState(meeting(today.minusDays(1)), today))
        assertEquals(InvitationDeadlineState.DUE, invitationDeadlineState(meeting(today), today))
        assertEquals(InvitationDeadlineState.DUE, invitationDeadlineState(meeting(today.plusDays(7)), today))
        assertEquals(InvitationDeadlineState.OPEN, invitationDeadlineState(meeting(today.plusDays(8)), today))
    }

    @Test
    fun titleExample_isTemplateEnDashGermanDate() {
        assertEquals("Vorstand – 05.01.2027", meetingSeriesTitleExample("  Vorstand ", tuesday))
    }

    @Test
    fun validForm_hasNoProblems() {
        assertEquals(emptyList(), problems(form()))
    }

    @Test
    fun title_boundaries() {
        assertTrue(MeetingSeriesFieldProblem.TITLE_LENGTH in problems(form(title = "  ")))
        assertEquals(emptyList(), problems(form(title = "x".repeat(280))))
        assertTrue(MeetingSeriesFieldProblem.TITLE_LENGTH in problems(form(title = "x".repeat(281))))
    }

    @Test
    fun start_mustExistAndBeFutureOnlyWhenRequired() {
        assertTrue(MeetingSeriesFieldProblem.START_MISSING in problems(form(start = null)))
        val past = LocalDateTime(2027, 1, 1, 9, 0)
        assertTrue(MeetingSeriesFieldProblem.START_NOT_FUTURE in problems(form(start = past)))
        assertTrue(MeetingSeriesFieldProblem.START_NOT_FUTURE in problems(form(start = now)))
        assertEquals(emptyList(), problems(form(start = past), requireFuture = false))
    }

    @Test
    fun rule_endDate_andLocation() {
        assertTrue(MeetingSeriesFieldProblem.RULE_MISSING in problems(form(rule = null)))
        assertTrue(MeetingSeriesFieldProblem.END_BEFORE_START in problems(form(endsOn = LocalDate(2027, 2, 1))))
        assertEquals(emptyList(), problems(form(endsOn = LocalDate(2027, 2, 2))))
        assertTrue(MeetingSeriesFieldProblem.LOCATION_LENGTH in problems(form(location = "x".repeat(301))))
        assertEquals(emptyList(), problems(form(location = "x".repeat(300))))
    }

    @Test
    fun leadDays_boundaries() {
        for (bad in listOf("0", "181", "-1", "abc", "")) assertTrue(MeetingSeriesFieldProblem.LEAD_RANGE in problems(form(lead = bad)), bad)
        assertEquals(emptyList(), problems(form(lead = "1", reminder = "0")))
        assertEquals(emptyList(), problems(form(lead = "180", reminder = "90", notice = "90")))
    }

    @Test
    fun noticeAndReminder_boundaries() {
        assertEquals(emptyList(), problems(form(notice = "0")))
        assertTrue(MeetingSeriesFieldProblem.NOTICE_RANGE in problems(form(lead = "180", notice = "91")))
        assertTrue(MeetingSeriesFieldProblem.NOTICE_RANGE in problems(form(notice = "x")))
        assertTrue(MeetingSeriesFieldProblem.NOTICE_LONGER_THAN_LEAD in problems(form(lead = "5", reminder = "1", notice = "6")))
        assertEquals(emptyList(), problems(form(lead = "5", reminder = "1", notice = "5")))
        assertTrue(MeetingSeriesFieldProblem.REMINDER_RANGE in problems(form(lead = "180", reminder = "91")))
        assertTrue(MeetingSeriesFieldProblem.REMINDER_LONGER_THAN_LEAD in problems(form(lead = "5", reminder = "6")))
    }

    @Test
    fun buildInput_neverCarriesCountOrUntil_andBlankNoticeIsNull() {
        val withEnds = weeklyRule.copy(count = 5, until = LocalDate(2028, 1, 1))
        val input = buildMeetingSeriesInput("c1", form(rule = withEnds, location = " Raum 1 "))!!
        assertNull(input.rule.count)
        assertNull(input.rule.until)
        assertNull(input.noticeDays)
        assertEquals("Raum 1", input.defaultLocation)
        assertEquals(14, input.leadDays)
        assertEquals(7, buildMeetingSeriesInput("c1", form(notice = "7"))!!.noticeDays)
        assertNull(buildMeetingSeriesInput("c1", form(rule = null)))
        assertNull(buildMeetingSeriesInput("c1", form(start = null)))
        assertNull(buildMeetingSeriesInput("c1", form(lead = "x")))
    }

    @Test
    fun buildInput_carriesTheWave3SettingsThrough() {
        val input =
            buildMeetingSeriesInput(
                "c1",
                form().copy(minorityQuorumPercent = 30, minorityDeadlineDays = 14, termElectionLeadDays = 60, quorumReliefOnRepeat = true),
            )!!
        assertEquals(30, input.minorityQuorumPercent)
        assertEquals(14, input.minorityDeadlineDays)
        assertEquals(60, input.termElectionLeadDays)
        assertTrue(input.quorumReliefOnRepeat)
    }

    @Test
    fun moveListItem_movesAndIgnoresEdges() {
        val list = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), moveListItem(list, 1, -1))
        assertEquals(listOf("a", "c", "b"), moveListItem(list, 1, 1))
        assertEquals(list, moveListItem(list, 0, -1))
        assertEquals(list, moveListItem(list, 2, 1))
        assertEquals(list, moveListItem(list, 5, 1))
        assertEquals(list, moveListItem(list, 1, 0))
    }

    @Test
    fun addTemplateItem_stopsAtThirty() {
        var items = emptyList<TemplateItemDraft>()
        repeat(35) { items = addTemplateItem(items, TemplateItemDraft("Punkt $it")) }
        assertEquals(30, items.size)
        assertEquals("Punkt 29", items.last().title)
    }

    @Test
    fun templateItems_validationAndInputs() {
        assertFalse(isValidTemplateItem(TemplateItemDraft("  ")))
        assertTrue(isValidTemplateItem(TemplateItemDraft("x".repeat(300), "y".repeat(4000))))
        assertFalse(isValidTemplateItem(TemplateItemDraft("x".repeat(301))))
        assertFalse(isValidTemplateItem(TemplateItemDraft("x", "y".repeat(4001))))
        val inputs = listOf(TemplateItemDraft(" A ", " "), TemplateItemDraft("B", " text ")).toInputs()
        assertEquals("A", inputs[0].title)
        assertNull(inputs[0].description)
        assertEquals("text", inputs[1].description)
    }

    @Test
    fun presets_roundTrip() {
        assertEquals(weeklyRule, seriesPresetRule(SeriesRhythm.WEEKLY, tuesday))
        assertEquals(2, seriesPresetRule(SeriesRhythm.BIWEEKLY, tuesday)!!.interval)
        val monthly = seriesPresetRule(SeriesRhythm.MONTHLY_WEEKDAY, tuesday)!!
        assertEquals(1, monthly.byMonthlyWeekday!!.ordinal)
        assertEquals(RecurrenceWeekday.TU, monthly.byMonthlyWeekday!!.weekday)
        assertNull(seriesPresetRule(SeriesRhythm.CUSTOM, tuesday))
        for (rhythm in SeriesRhythm.entries.filter { it != SeriesRhythm.CUSTOM }) {
            assertEquals(rhythm, seriesPresetOf(seriesPresetRule(rhythm, tuesday)!!, tuesday))
        }
        assertEquals(SeriesRhythm.CUSTOM, seriesPresetOf(RecurrenceRuleInput(frequency = RecurrenceFrequency.DAILY), tuesday))
    }

    @Test
    fun customRule_weeklyKeepsStartWeekday_andIntervalIsClamped() {
        val rule = seriesCustomRule(RecurrenceFrequency.WEEKLY, 99, setOf(RecurrenceWeekday.FR), SeriesMonthlyVariant.ON_DAY, tuesday)
        assertEquals(setOf(RecurrenceWeekday.FR, RecurrenceWeekday.TU), rule.byWeekdays)
        assertEquals(CLIENT_MAX_INTERVAL, rule.interval)
        assertEquals(1, seriesCustomRule(RecurrenceFrequency.DAILY, 0, emptySet(), SeriesMonthlyVariant.ON_DAY, tuesday).interval)
        assertEquals(5, seriesCustomRule(RecurrenceFrequency.MONTHLY, 1, emptySet(), SeriesMonthlyVariant.ON_DAY, tuesday).byMonthDay)
        assertNull(seriesCustomRule(RecurrenceFrequency.MONTHLY, 1, emptySet(), SeriesMonthlyVariant.ON_DAY, tuesday).count)
    }

    @Test
    fun committeeQuery_acceptsOnlyUuids() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(id, committeeIdFromQuery("  $id "))
        assertNull(committeeIdFromQuery(null))
        assertNull(committeeIdFromQuery(""))
        assertNull(committeeIdFromQuery("../../etc"))
        assertNull(committeeIdFromQuery("<script>"))
    }

    @Test
    fun motionDeadline_isOptionalAndValidatedInItsRange() {
        assertTrue(problems(form().copy(motionDeadlineDays = "")).isEmpty())
        assertTrue(problems(form().copy(motionDeadlineDays = "1")).isEmpty())
        assertTrue(problems(form().copy(motionDeadlineDays = "14")).isEmpty())
        assertEquals(listOf(MeetingSeriesFieldProblem.MOTION_DEADLINE_RANGE), problems(form().copy(motionDeadlineDays = "0")))
        assertEquals(listOf(MeetingSeriesFieldProblem.MOTION_DEADLINE_RANGE), problems(form().copy(motionDeadlineDays = "abc")))
        assertEquals(
            listOf(MeetingSeriesFieldProblem.MOTION_DEADLINE_RANGE),
            problems(form(lead = "90").copy(motionDeadlineDays = "91")),
        )
        assertEquals(
            listOf(MeetingSeriesFieldProblem.MOTION_DEADLINE_LONGER_THAN_LEAD),
            problems(form(lead = "14").copy(motionDeadlineDays = "15")),
        )
    }

    @Test
    fun autoInvitation_needsNoticePeriodAndABufferThatFitsTheLeadTime() {
        val auto = form(notice = "7").copy(autoInvitationEnabled = true)
        assertTrue(problems(auto).isEmpty())
        assertTrue(problems(auto.copy(autoBufferDays = "0")).isEmpty())
        assertTrue(problems(auto.copy(autoBufferDays = "7")).isEmpty()) // 7 + 7 = lead 14
        assertEquals(listOf(MeetingSeriesFieldProblem.AUTO_BUFFER_EXCEEDS_LEAD), problems(auto.copy(autoBufferDays = "8")))
        assertEquals(listOf(MeetingSeriesFieldProblem.AUTO_BUFFER_RANGE), problems(auto.copy(autoBufferDays = "15")))
        assertEquals(listOf(MeetingSeriesFieldProblem.AUTO_BUFFER_RANGE), problems(auto.copy(autoBufferDays = "-1")))
        assertEquals(listOf(MeetingSeriesFieldProblem.AUTO_REQUIRES_NOTICE), problems(form(notice = "").copy(autoInvitationEnabled = true)))
        // switched off: a missing notice period is fine
        assertTrue(problems(form(notice = "").copy(autoInvitationEnabled = false)).isEmpty())
    }

    @Test
    fun autoInvitationBlock_namesTheReasonTheSwitchIsUnavailable() {
        assertEquals(AutoInvitationBlock.MAIL_NOT_READY, autoInvitationBlock(ready = false, noticeDays = 7))
        assertEquals(AutoInvitationBlock.MAIL_NOT_READY, autoInvitationBlock(ready = false, noticeDays = null))
        assertEquals(AutoInvitationBlock.NO_NOTICE, autoInvitationBlock(ready = true, noticeDays = null))
        assertNull(autoInvitationBlock(ready = true, noticeDays = 7))
    }

    @Test
    fun autoInvitationSendDate_isNoticePlusBufferDaysBeforeTheSitzung() {
        assertEquals(LocalDate(2027, 1, 3), autoInvitationSendDate(slot = LocalDate(2027, 1, 12), noticeDays = 7, bufferDays = 2))
        assertEquals(LocalDate(2026, 12, 29), autoInvitationSendDate(slot = LocalDate(2027, 1, 5), noticeDays = 7, bufferDays = 0))
    }

    @Test
    fun motionDeadlineAfterSend_warnsOnlyWhenTheDeadlineEndsAfterTheDispatch() {
        assertTrue(motionDeadlineAfterSend(motionDays = 5, noticeDays = 7, buffer = 2, auto = true))
        assertFalse(motionDeadlineAfterSend(motionDays = 9, noticeDays = 7, buffer = 2, auto = true))
        assertFalse(motionDeadlineAfterSend(motionDays = 10, noticeDays = 7, buffer = 2, auto = true))
        assertFalse(motionDeadlineAfterSend(motionDays = 5, noticeDays = 7, buffer = 2, auto = false))
        assertFalse(motionDeadlineAfterSend(motionDays = null, noticeDays = 7, buffer = 2, auto = true))
        assertFalse(motionDeadlineAfterSend(motionDays = 5, noticeDays = null, buffer = 2, auto = true))
    }

    private fun LocalDate.minusDays(n: Int) = LocalDate.fromEpochDays(toEpochDays() - n)

    private fun LocalDate.plusDays(n: Int) = LocalDate.fromEpochDays(toEpochDays() + n)
}
