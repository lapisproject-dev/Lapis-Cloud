package network.lapis.cloud.client

import io.kvision.form.check.radioGroup
import io.kvision.html.Div
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingRsvpDto
import network.lapis.cloud.shared.domain.MeetingRsvpSummaryDto

private const val NO_ANSWER = "none"

internal interface MeetingRsvpApi {
    suspend fun load(meetingId: String): MeetingRsvpDto

    suspend fun save(
        meetingId: String,
        answer: MeetingRsvpAnswer,
    ): MeetingRsvpDto
}

private fun answerLabel(answer: MeetingRsvpAnswer): String =
    when (answer) {
        MeetingRsvpAnswer.YES -> gettext("Ich komme")
        MeetingRsvpAnswer.NO -> gettext("Ich komme nicht")
        MeetingRsvpAnswer.MAYBE -> gettext("Vielleicht")
    }

internal fun rsvpSummaryText(summary: MeetingRsvpSummaryDto): String =
    gettext("Zusagen %1 · Absagen %2 · Vielleicht %3 · Ohne Antwort %4", summary.yes, summary.no, summary.maybe, summary.noAnswer)

/** V1.9.396 -- "I come / I do not come / maybe" on the meeting page, and the counters for the leadership. Silent without a view. */
internal fun renderMeetingRsvp(
    panel: SimplePanel,
    meetingId: String,
    api: MeetingRsvpApi = RpcMeetingRsvpApi,
) {
    val host = panel.simplePanel()
    AppScope.launch {
        val first =
            try {
                api.load(meetingId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Not part of the audience (or a guest session): nothing is shown.
                return@launch
            }
        val body = host.vPanel(spacing = 4)
        val choice = body.simplePanel()
        val summary: Div = body.div(className = "text-muted small")
        val quorum: Div = body.div(className = "text-muted small")

        fun showSummary(state: MeetingRsvpDto) {
            val counters = state.summary
            summary.content = counters?.let { rsvpSummaryText(it) }.orEmpty()
            quorum.content =
                when (counters?.expectedQuorumReached) {
                    true -> gettext("Erwartetes Quorum: erreicht")
                    false -> gettext("Erwartetes Quorum: nicht erreicht")
                    null -> ""
                }
        }
        showSummary(first)
        if (!first.canAnswer) return@launch
        val radio =
            choice.radioGroup(
                options = MeetingRsvpAnswer.entries.map { it.name to answerLabel(it) },
                value = first.own?.name ?: NO_ANSWER,
                label = tr("Ihre Rückmeldung"),
            )
        var saved = first.own?.name ?: NO_ANSWER
        radio.subscribe { value ->
            if (value == null || value == saved || value == NO_ANSWER) return@subscribe
            AppScope.launch {
                val state = guarded { api.save(meetingId, MeetingRsvpAnswer.valueOf(value)) }
                if (state == null) {
                    radio.value = saved
                } else {
                    saved = value
                    showSummary(state)
                    notifySuccess(tr("Ihre Rückmeldung wurde gespeichert."))
                }
            }
        }
    }
}
