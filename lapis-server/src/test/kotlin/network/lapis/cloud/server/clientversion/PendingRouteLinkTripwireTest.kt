package network.lapis.cloud.server.clientversion

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.string.shouldContain
import java.io.File

private fun source(path: String): File = File("../$path").let { if (it.exists()) it else File(path) }

private const val SERVER = "lapis-server/src/main/kotlin/network/lapis/cloud/server"
private const val CLIENT = "lapis-client/src/jsMain/kotlin/network/lapis/cloud/client"

/**
 * V1.9.397 -- every app link (`/app#/...`) that a mail or notice sends out either leads to a page that the client remembers across the
 * login (`PendingRoute`), or is on the exception list with its reason. A new link cannot be added without that decision.
 */
class PendingRouteLinkTripwireTest :
    FunSpec({
        /** Sections `PendingRoute.pattern` allows (mirrored here, checked against the client file below). */
        val remembered = setOf("meetings", "motions", "tenders", "events", "begegnung")

        val exceptions =
            mapOf(
                "password-reset" to "works without a login (token in the link)",
                "verify-email" to "works without a login (token in the link)",
                "revoke-email-change" to "works without a login (token in the link)",
                "privileged-action-veto" to "works without a login (token in the link)",
                "\$route" to "the e-mail change confirmation links, which work without a login (token in the link)",
                "api-keys" to "an account page reached from the menu; no record to come back to",
                "bank-accounts" to "an administration page reached from the menu; no record to come back to",
                "carpool" to "a list page reached from the menu; no record to come back to",
                "login" to "the login itself",
            )

        val files =
            listOf(
                "$SERVER/mail/MailTemplates.kt",
                "$SERVER/notice/NoticeContentResolver.kt",
                "$SERVER/events/EventRegistrationMessageNotifier.kt",
                "$SERVER/events/EventRegistrationSubmission.kt",
            )
        val sections =
            files.flatMap { path ->
                source(path)
                    .readLines()
                    .filterNot { it.trim().let { l -> l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") } }
                    .flatMap { line -> Regex("""#/([A-Za-z$][A-Za-z0-9_-]*)""").findAll(line).map { it.groupValues[1] } }
            }

        test("the scan finds the links") { sections.shouldNotBeEmpty() }

        test("every linked page is remembered across the login, or a listed exception") {
            val unknown = sections.filterNot { it in remembered || it in exceptions }.distinct()
            withClue("add the page to PendingRoute or to the exception list with a reason: $unknown") { unknown.shouldBeEmpty() }
        }

        test("the mirrored list is the client's list") {
            source("$CLIENT/PendingRoute.kt").readText() shouldContain "(${remembered.joinToString("|")})"
        }
    })
