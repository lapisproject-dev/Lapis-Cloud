package network.lapis.cloud.client

import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.StepUpRequest
import org.w3c.fetch.INCLUDE
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit

/** The answer of `POST /api/auth/step-up` (V1.9.388): one password confirmation for ONE action, valid 120 seconds, usable once. */
sealed interface StepUpResult {
    data object Confirmed : StepUpResult

    data object WrongPassword : StepUpResult

    /** 429: five wrong attempts, locked for 15 minutes. */
    data object Locked : StepUpResult

    /** 409: this account has no local password (or Keycloak without emergency login). */
    data object Unavailable : StepUpResult

    data class Failed(
        val status: Int,
    ) : StepUpResult
}

object StepUpHttp {
    private const val URL = "/api/auth/step-up"

    /** Never throws for a network failure ([StepUpResult.Failed] with status 0); the password is sent once and never kept. */
    suspend fun confirm(
        password: String,
        purpose: StepUpPurpose,
        subject: String? = null,
    ): StepUpResult =
        try {
            val body =
                Json.encodeToString(
                    StepUpRequest.serializer(),
                    StepUpRequest(password = password, purpose = purpose, subject = subject),
                )
            val headers = js("({})")
            headers["Content-Type"] = "application/json"
            val response =
                window
                    .fetch(URL, RequestInit(method = "POST", body = body, headers = headers, credentials = RequestCredentials.INCLUDE))
                    .await()
            stepUpResultOf(response.status.toInt())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Throwable,
        ) {
            StepUpResult.Failed(status = 0)
        }
}

/** Pure status mapping, unit-testable without a browser. */
fun stepUpResultOf(status: Int): StepUpResult =
    when (status) {
        204 -> StepUpResult.Confirmed
        401 -> StepUpResult.WrongPassword
        429 -> StepUpResult.Locked
        409 -> StepUpResult.Unavailable
        else -> StepUpResult.Failed(status)
    }
