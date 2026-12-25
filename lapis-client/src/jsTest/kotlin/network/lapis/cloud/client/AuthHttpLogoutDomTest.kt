package network.lapis.cloud.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.promise
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * V1.9.389 (SEC-06): the sign-out request carries `application/json` (the server refuses a cookie-authenticated logout without it)
 * and Kilua's RPC calls are JSON POSTs, which no cross-site form can imitate.
 */
class AuthHttpLogoutDomTest {
    @Test
    fun logout_sendsAJsonPost(): Promise<Unit> =
        CoroutineScope(SupervisorJob()).promise {
            withFetchStub { calls ->
                AuthHttp.logout()
                val logout = calls.single { it.url == "/api/auth/logout" }
                assertEquals("POST", logout.method)
                assertEquals("application/json", logout.contentType)
            }
        }
}
