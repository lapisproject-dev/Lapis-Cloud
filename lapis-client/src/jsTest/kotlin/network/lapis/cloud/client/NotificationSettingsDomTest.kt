package network.lapis.cloud.client

import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.NotificationSettingInput
import network.lapis.cloud.shared.domain.NotificationSettingRowDto
import network.lapis.cloud.shared.domain.NotificationSettingsDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeNotificationApi(
    private val decisionsVisible: Boolean,
    var failSave: Boolean = false,
) : NotificationSettingsApi {
    val saved = mutableListOf<NotificationSettingInput>()

    private fun state() =
        NotificationSettingsDto(
            rows =
                NotificationCategory.entries.map {
                    NotificationSettingRowDto(
                        category = it,
                        mail = if (it == NotificationCategory.MESSAGES) null else true,
                        push = true,
                    )
                },
            decisionsVisible = decisionsVisible,
        )

    override suspend fun load() = state()

    override suspend fun save(input: NotificationSettingInput): NotificationSettingsDto {
        if (failSave) error("rejected")
        saved += input
        return state()
    }
}

/** V1.9.396 -- the settings table: names, hidden row, save, rollback on failure. */
class NotificationSettingsDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('./theme.css')")
                true
            }
    }

    private val session =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private fun withSection(
        api: FakeNotificationApi,
        id: String,
        block: suspend (() -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session)
            mountedForm(id) { root, element ->
                renderNotificationSettingsSection(root, api)
                block(element)
            }
        }

    private fun HTMLElement.box(
        category: String,
        channel: String,
    ) = querySelector("input[aria-label='$category, $channel']") as HTMLInputElement?

    @Test
    fun everyBoxHasAnAccessibleNameAndATargetOfAtLeast44Pixels(): Promise<Unit> =
        withSection(FakeNotificationApi(decisionsVisible = true), "notify-names") { el ->
            awaitUntil("table") { el().box("Termine", "E-Mail") != null }
            assertTrue(el().box("Entscheidungen", "Push") != null)
            assertEquals(null, el().box("Nachrichten", "E-Mail"), "no mail box for messages")
            val target = el().querySelector("label.lapis-notification-target") as HTMLElement
            assertTrue(target.offsetWidth >= 44 && target.offsetHeight >= 44, "target ${target.offsetWidth}x${target.offsetHeight}")
        }

    @Test
    fun theDecisionsRowIsHiddenForNonMembers(): Promise<Unit> =
        withSection(FakeNotificationApi(decisionsVisible = false), "notify-hidden") { el ->
            awaitUntil("table") { el().box("Termine", "Push") != null }
            assertEquals(null, el().box("Entscheidungen", "Push"))
        }

    @Test
    fun aChangeIsSavedAtOnce_andAFailureRevertsTheBox(): Promise<Unit> {
        val api = FakeNotificationApi(decisionsVisible = true)
        return withSection(api, "notify-save") { el ->
            awaitUntil("table") { el().box("Termine", "Push") != null }
            val box = el().box("Termine", "Push")!!
            box.click()
            awaitUntil("saved") { el().textContent.orEmpty().contains("Gespeichert") }
            assertEquals(
                NotificationSettingInput(NotificationCategory.APPOINTMENTS, NotificationChannel.PUSH, false),
                api.saved.single(),
            )
            api.failSave = true
            box.click()
            delay(200)
            assertFalse(box.checked, "the box went back")
        }
    }
}
