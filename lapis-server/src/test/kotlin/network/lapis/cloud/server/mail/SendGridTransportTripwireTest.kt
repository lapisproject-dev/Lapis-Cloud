package network.lapis.cloud.server.mail

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/** V1.9.361 -- structural guards around the SendGrid transport and the single "is mail on?" gate. */
class SendGridTransportTripwireTest :
    FunSpec({
        val files = SourceScan.mainFiles()
        val raw = files.single { it.name == "SendGridMailTransport.kt" }.readText()
        val code = SourceScan.blank(raw)

        test("the transport keeps its safety switches and never logs or reads bodies/messages") {
            code.contains("override suspend fun sendWithAttachments(") shouldBe true
            code.contains("followRedirects = false") shouldBe true
            code.contains("expectSuccess = false") shouldBe true
            code.contains("install(Logging") shouldBe false
            code.contains("bodyAsText") shouldBe false
            code.contains("bodyAsChannel") shouldBe false
            Regex("""\.(message|localizedMessage)\b""").containsMatchIn(code) shouldBe false
            code.contains("getenv") shouldBe false
            code.contains("SecretEnv") shouldBe false
            code.contains("LAPIS_") shouldBe false
        }

        test("the SendGrid host literals live only in SendGridConfig.kt (main)") {
            val offenders =
                files
                    .filter { it.name != "SendGridConfig.kt" }
                    .filter { it.readText().contains("api.sendgrid.com") || it.readText().contains("api.eu.sendgrid.com") }
            offenders.map { it.name } shouldBe emptyList()
        }

        test("concrete transports are only constructed in MailTransportFactory.kt") {
            // PspWebhookRoutes/PaypalWebhookRoutes keep a NoOpMailTransport() default parameter; that is the only allowed exception
            val allowed = setOf("MailTransportFactory.kt", "PspWebhookRoutes.kt", "PaypalWebhookRoutes.kt")
            val offenders =
                files
                    .filter { it.name !in allowed }
                    .filter {
                        Regex("""(?<!class )\b(JakartaMailTransport|SendGridMailTransport|NoOpMailTransport)\(""")
                            .containsMatchIn(SourceScan.blank(it.readText()))
                    }
            offenders.map { it.name } shouldBe emptyList()
        }

        test("SmtpConfigState.Configured is only used inside the mail provider files (no gate fall-back)") {
            val allowed = setOf("SmtpConfig.kt", "SmtpStartupCheck.kt", "MailProviderConfig.kt", "MailStartupCheck.kt")
            val offenders =
                files
                    .filter { it.name !in allowed }
                    .filter { SourceScan.blank(it.readText()).contains("SmtpConfigState") }
            offenders.map { it.name } shouldBe emptyList()
        }

        test("the compose file passes the API key through only as an empty-default substitution") {
            val compose = findRepoFile("deploy/example/docker-compose.yml")
            val lines = compose.readLines().filter { it.contains("LAPIS_SENDGRID_API_KEY") && !it.trim().startsWith("#") }
            (lines.isNotEmpty()) shouldBe true
            lines.forEach { it.trim() shouldBe "LAPIS_SENDGRID_API_KEY: \${LAPIS_SENDGRID_API_KEY:-}" }
        }
    })

private fun findRepoFile(rel: String): File {
    var dir: File? = File(".").absoluteFile
    while (dir != null) {
        val c = File(dir, rel)
        if (c.exists()) return c
        dir = dir.parentFile
    }
    error("repo file not found: $rel")
}
