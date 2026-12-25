package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.module

/** V1.9.390 -- the real module serves /healthz anonymously and wires the shutdown coordinator first. */
class ApplicationHealthzTest :
    FunSpec({
        test("anonymous GET /healthz returns 200 ok through the full module (same-origin guard does not interfere)") {
            testApplication {
                application { module() }
                val r = client.get("/healthz")
                r.status shouldBe HttpStatusCode.OK
                r.bodyAsText() shouldBe "ok"
                r.headers[HttpHeaders.CacheControl] shouldBe "no-store"
            }
        }

        test("the module registers its BackgroundTasks as an application attribute") {
            testApplication {
                application { module() }
                startApplication()
                application.attributes.getOrNull(BackgroundTasksKey) shouldNotBe null
            }
        }

        test("the coordinator's ApplicationStopping hook runs before hooks subscribed later") {
            val order = java.util.concurrent.CopyOnWriteArrayList<String>()
            testApplication {
                application {
                    module()
                    val tasks = attributes[BackgroundTasksKey]
                    tasks.registerDrain(name = "probe") { order += "coordinator" }
                    monitor.subscribe(ApplicationStopping) { order += "later" }
                }
                startApplication()
            }
            order.toList() shouldBe listOf("coordinator", "later")
        }
    })
