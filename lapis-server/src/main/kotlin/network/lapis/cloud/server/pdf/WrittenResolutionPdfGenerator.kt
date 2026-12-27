package network.lapis.cloud.server.pdf

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/** The stored values a written-resolution PDF shows. All times are wall-clock time of the organization. Figures only, never a name of a voter. */
internal data class WrittenResolutionPdfData(
    val committeeName: String,
    val title: String,
    val text: String,
    val rule: WrittenResolutionRule,
    val majority: WrittenResolutionMajority?,
    val startedAt: LocalDateTime,
    val closesAt: LocalDateTime,
    val electorateCount: Int,
    val electorateFrozenAt: LocalDateTime,
    val decidedAt: LocalDateTime,
    val status: WrittenResolutionStatus,
    val reason: WrittenResolutionNotReachedReason?,
    val votesYes: Int,
    val votesNo: Int,
    val votesAbstain: Int,
    val votesMissing: Int,
    val resolutionNumber: String?,
)

/** V1.9.402 -- the PDF of a decided written resolution, built from the stored values on every download (German, like every server PDF). */
internal object WrittenResolutionPdfGenerator {
    fun generate(
        data: WrittenResolutionPdfData,
        organizationName: String,
        organizationAddressLines: List<String>,
    ): ByteArray {
        val builder =
            LetterPdfBuilder(maxPages = 20, deadline = Instant.now().plusMillis(20.seconds.inWholeMilliseconds), maxBytes = 2 * 1024 * 1024)
        return try {
            fun t(
                key: String,
                vararg args: String,
            ) = ProtocolPdfTexts.text(key = key, args = args)

            fun at(value: LocalDateTime) =
                "${formatGermanDate(value.date)} ${value.hour.toString().padStart(2, '0')}:${value.minute.toString().padStart(2, '0')}"
            builder.info(title = "${t(ProtocolPdfTexts.WR_TITLE)} ${data.committeeName}")
            builder.letterhead(orgName = organizationName, orgAddressLines = organizationAddressLines)
            builder.heading("${t(ProtocolPdfTexts.WR_TITLE)}: ${data.committeeName}")
            builder.subHeading(data.title)
            builder.paragraph(data.text)
            builder.gap()
            val rule =
                when (data.rule) {
                    WrittenResolutionRule.UNANIMOUS_CONSENT -> t(ProtocolPdfTexts.WR_RULE_UNANIMOUS)
                    WrittenResolutionRule.ALL_VOTE_MAJORITY ->
                        t(
                            ProtocolPdfTexts.WR_RULE_ALL_VOTE,
                            t(
                                when (data.majority) {
                                    WrittenResolutionMajority.TWO_THIRDS -> ProtocolPdfTexts.WR_MAJORITY_TWO_THIRDS
                                    WrittenResolutionMajority.THREE_QUARTERS -> ProtocolPdfTexts.WR_MAJORITY_THREE_QUARTERS
                                    else -> ProtocolPdfTexts.WR_MAJORITY_SIMPLE
                                },
                            ),
                        )
                }
            builder.paragraph(rule)
            builder.paragraph("${t(ProtocolPdfTexts.WR_STARTED)}: ${at(data.startedAt)}")
            builder.paragraph("${t(ProtocolPdfTexts.WR_DEADLINE)}: ${at(data.closesAt)}")
            builder.paragraph(t(ProtocolPdfTexts.WR_CIRCLE, data.electorateCount.toString(), at(data.electorateFrozenAt)))
            builder.gap()
            val result =
                when (data.status) {
                    WrittenResolutionStatus.ADOPTED -> t(ProtocolPdfTexts.STATUS_ADOPTED)
                    WrittenResolutionStatus.REJECTED -> t(ProtocolPdfTexts.STATUS_REJECTED)
                    else -> t(ProtocolPdfTexts.WR_NOT_REACHED)
                }
            builder.paragraph("${t(ProtocolPdfTexts.WR_RESULT)}: $result (${at(data.decidedAt)})")
            data.reason?.let {
                builder.paragraph(
                    t(
                        when (it) {
                            WrittenResolutionNotReachedReason.REFUSED -> ProtocolPdfTexts.WR_REASON_REFUSED
                            WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES -> ProtocolPdfTexts.WR_REASON_DEADLINE
                            WrittenResolutionNotReachedReason.ELECTORATE_CHANGED -> ProtocolPdfTexts.WR_REASON_CHANGED
                        },
                    ),
                )
            }
            builder.paragraph(
                t(
                    ProtocolPdfTexts.WR_FIGURES,
                    data.votesYes.toString(),
                    data.votesNo.toString(),
                    data.votesAbstain.toString(),
                    data.votesMissing.toString(),
                ),
            )
            data.resolutionNumber?.let { builder.paragraph("${t(ProtocolPdfTexts.RESOLUTION)}: $it") }
            builder.gap()
            builder.paragraph(t(ProtocolPdfTexts.WR_DISCLAIMER))
            builder.toByteArray()
        } catch (e: Throwable) {
            builder.closeQuietly()
            throw e
        }
    }
}
