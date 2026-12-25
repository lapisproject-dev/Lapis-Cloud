package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.ops.DatabaseProbe
import network.lapis.cloud.server.ops.HealthCheck
import network.lapis.cloud.server.ops.PollerLiveness
import kotlin.time.Duration.Companion.seconds

class HealthRoutesTest :
    FunSpec({
        fun check(
            dbOk: Boolean,
            pollers: List<PollerLiveness> = emptyList(),
        ) = HealthCheck(
            db =
                DatabaseProbe(
                    dataSource = {
                        if (dbOk) FakeDataSource() else throw java.sql.SQLException("jdbc:postgresql://geheim")
                    },
                ),
            pollers = { pollers },
        )

        test("healthy: 200 ok, text/plain, no-store, no cookie, no auth needed") {
            testApplication {
                application { routing { healthRoutes(check(dbOk = true)) } }
                val r = client.get("/healthz")
                r.status shouldBe HttpStatusCode.OK
                r.bodyAsText() shouldBe "ok"
                r.headers[HttpHeaders.ContentType]!!.startsWith("text/plain") shouldBe true
                r.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                r.headers[HttpHeaders.SetCookie] shouldBe null
            }
        }

        test("unhealthy: 503 not ok") {
            testApplication {
                application { routing { healthRoutes(check(dbOk = false)) } }
                val r = client.get("/healthz")
                r.status shouldBe HttpStatusCode.ServiceUnavailable
                r.bodyAsText() shouldBe "not ok"
                r.headers[HttpHeaders.CacheControl] shouldBe "no-store"
            }
        }

        test("a dead poller makes it not ok, and neither poller name nor exception text leaks") {
            val dead = PollerLiveness(name = "SecretPollerName", expectedInterval = { 1.seconds })
            dead.markStarted()
            dead.markDead()
            testApplication {
                application { routing { healthRoutes(check(dbOk = false, pollers = listOf(dead))) } }
                val r = client.get("/healthz")
                r.status shouldBe HttpStatusCode.ServiceUnavailable
                val everything = r.bodyAsText() + r.headers.entries().joinToString { it.key + it.value.joinToString() }
                everything shouldNotContain "SecretPollerName"
                everything shouldNotContain "geheim"
                everything shouldNotContain "jdbc"
            }
        }

        test("POST /healthz is not a healthy answer and carries no details") {
            testApplication {
                application { routing { healthRoutes(check(dbOk = true)) } }
                val r = client.post("/healthz")
                (r.status == HttpStatusCode.OK) shouldBe false
                r.bodyAsText() shouldNotBe "ok"
            }
        }
    })

/** A DataSource whose connection is a trivial JDBC proxy answering `SELECT 1`. */
internal class FakeDataSource : javax.sql.DataSource {
    private fun proxy(
        type: Class<*>,
        handler: (String, Array<out Any?>?) -> Any?,
    ): Any =
        java.lang.reflect.Proxy
            .newProxyInstance(type.classLoader, arrayOf(type)) { _, m, args -> handler(m.name, args) }

    override fun getConnection(): java.sql.Connection =
        proxy(type = java.sql.Connection::class.java) { name, _ ->
            when (name) {
                "createStatement" ->
                    proxy(type = java.sql.Statement::class.java) { n, _ ->
                        when (n) {
                            "executeQuery" ->
                                proxy(type = java.sql.ResultSet::class.java) { rn, _ -> if (rn == "next") true else null }
                            "setQueryTimeout", "close" -> null
                            else -> null
                        }
                    }
                else -> null
            }
        } as java.sql.Connection

    override fun getConnection(
        username: String?,
        password: String?,
    ): java.sql.Connection = connection

    override fun getLogWriter(): java.io.PrintWriter? = null

    override fun setLogWriter(out: java.io.PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): java.util.logging.Logger =
        java.util.logging.Logger
            .getGlobal()

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw java.sql.SQLException()

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
