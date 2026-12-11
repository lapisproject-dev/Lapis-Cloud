package network.lapis.cloud.server.mail

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode

class MailTransportFactoryTest :
    FunSpec({
        val smtpEnv =
            mapOf(
                SmtpConfig.ENV_HOST to "mail.example.invalid",
                SmtpConfig.ENV_USERNAME to "u@example.org",
                SmtpConfig.ENV_PASSWORD to "p",
                SmtpConfig.ENV_FROM_ADDRESS to "noreply@example.org",
                SmtpConfig.ENV_FROM_NAME to "Lapis",
            )
        val sgEnv =
            mapOf(
                MailProviderConfig.ENV_PROVIDER to "sendgrid",
                SendGridConfig.ENV_API_KEY to "SG.k",
                SmtpConfig.ENV_FROM_ADDRESS to "noreply@example.org",
                SmtpConfig.ENV_FROM_NAME to "Lapis",
            )

        test("every state yields the matching transport") {
            createMailTransport(state = MailProviderConfig.load(smtpEnv::get)).shouldBeInstanceOf<JakartaMailTransport>()
            createMailTransport(state = MailProviderConfig.load(emptyMap<String, String>()::get)).shouldBeInstanceOf<NoOpMailTransport>()
            createMailTransport(
                state = MailProviderState.Incomplete(missing = emptyList(), invalid = emptyList()),
            ).shouldBeInstanceOf<NoOpMailTransport>()
            val engine = MockEngine { respond("", HttpStatusCode.Accepted) }
            var built = 0
            val sg =
                createMailTransport(state = MailProviderConfig.load(sgEnv::get), sendGridHttpClient = {
                    built++
                    HttpClient(engine)
                })
            sg.shouldBeInstanceOf<SendGridMailTransport>()
            built shouldBe 1
            (sg as AutoCloseable).close()
        }

        test("SendGrid counts as configured: the mail gate is open (the former SMTP-only gate would have swallowed every mail)") {
            MailProviderConfig.load(sgEnv::get).isConfigured shouldBe true
            MailProviderConfig.load(sgEnv::get).sender?.fromDisplayName shouldBe "Lapis"
        }
    })
