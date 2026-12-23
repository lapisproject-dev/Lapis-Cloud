package network.lapis.cloud.server.messaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readUTF8Line
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.groupchat.GroupChatFixture
import network.lapis.cloud.server.module
import network.lapis.cloud.server.security.SessionStore
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** V1.9.382 -- the live signal inside the REAL application: it is wired, and the compression plugin leaves the stream alone. */
class MessagingEventModuleTest :
    FunSpec({
        val fx = GroupChatFixture()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            transaction { SessionTable.deleteWhere { memberId inList fx.members.memberIds } }
            fx.cleanUp()
        }

        test("the real module serves the stream uncompressed, frame by frame") {
            fx.setEnabled(true)
            val member = fx.member()
            val raw = SessionStore.createSession(member).rawToken
            testApplication {
                application { module() }
                client
                    .prepareGet("/api/messaging/events") {
                        header(HttpHeaders.Cookie, "lapis_session=$raw")
                        header(HttpHeaders.AcceptEncoding, "gzip, deflate")
                    }.execute { response ->
                        response.status shouldBe HttpStatusCode.OK
                        response.headers[HttpHeaders.ContentEncoding] shouldBe null
                        response.headers[HttpHeaders.ContentType] shouldContain "text/event-stream"
                        response.bodyAsChannel().readUTF8Line() shouldBe "retry: 10000"
                    }
            }
        }
    })
