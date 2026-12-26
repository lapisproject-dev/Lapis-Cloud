package network.lapis.cloud.server.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import network.lapis.cloud.shared.rpc.FormRefusalCode
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.FormRefusalField

private val logger = KotlinLogging.logger {}

/**
 * V1.9.397 -- throws the typed form refusal. [diagnostic] is a fixed English text WITHOUT ids (typed exceptions reach the client untouched);
 * an id belongs, if at all, into [logDetail], which is only written to the debug log.
 */
internal fun formRefusal(
    code: FormRefusalCode,
    field: FormRefusalField? = null,
    row: Int? = null,
    diagnostic: String,
    logDetail: (() -> String)? = null,
): Nothing {
    logger.debug { "form refusal ${code.name}" + logDetail?.let { " (${it()})" }.orEmpty() }
    throw FormRefusalException(message = diagnostic, code = code.name, field = field?.name, row = row)
}

/** A refused choice of the previous meeting, always at that field. */
internal fun refusePreviousMeeting(diagnostic: String): Nothing =
    formRefusal(
        code = FormRefusalCode.PREVIOUS_MEETING_NOT_ELIGIBLE,
        field = FormRefusalField.PREVIOUS_MEETING,
        diagnostic = diagnostic,
    )
