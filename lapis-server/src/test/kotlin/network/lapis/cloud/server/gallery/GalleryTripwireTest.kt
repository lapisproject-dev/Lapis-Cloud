package network.lapis.cloud.server.gallery

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import network.lapis.cloud.shared.domain.SocialPostDto
import java.io.File

/**
 * V1.9.222 -- structural guards of the gallery, in the house style of `TenderAccessTripwireTest`: they read the production source and
 * fail
 * the
 * moment a rule that no behavioural test can see is broken.
 */
class GalleryTripwireTest :
    FunSpec({
        val files = SourceScan.mainFiles()

        fun usersOf(token: String): Set<String> = files.filter { SourceScan.blank(it.readText()).contains(token) }.map { it.name }.toSet()

        test("AttachedImageTable is touched only by the store, the DSGVO contributor (coveredTables) and its own generated file") {
            usersOf("AttachedImageTable") shouldBe setOf("AttachedImageStore.kt", "AttachedImagePersonalData.kt", "AttachedImageTable.kt")
        }

        test("the contributor does not query the table itself: it goes through the store") {
            val code = SourceScan.blank(files.single { it.name == "AttachedImagePersonalData.kt" }.readText())
            listOf(".selectAll(", ".deleteWhere", ".insert", ".update(").forEach { (code.contains("AttachedImageTable$it")) shouldBe false }
        }

        test("every code path that deletes an auction or a crowdfunding project also calls the gallery's orphan hook in the same file") {
            val deleters =
                listOf("AuctionTable", "CrowdfundingProjectTable", "BulletinNoticeTable")
                    .flatMap { table ->
                        files.filter { f ->
                            Regex("""$table\.(deleteWhere|deleteAll|delete)\b""").containsMatchIn(SourceScan.blank(f.readText()))
                        }
                    }.filterNot { it.name == "AttachedImageStore.kt" }
            // today the set is EMPTY (no path deletes an auction or a project); it must stay empty or call the hook
            deleters.filterNot { SourceScan.blank(it.readText()).contains("deleteAllForOwnerInTx") }.map { it.name }.shouldBeEmpty()
        }

        test("the gallery writes no caption, file name, storage key or path into a log line") {
            val sources =
                files.filter {
                    it.parentFile.name == "gallery" ||
                        it.name == "AttachedImageRoutes.kt" ||
                        it.name == "AttachedImagePersonalData.kt"
                }
            (sources.size >= 8) shouldBe true
            val offenders =
                sources.flatMap { file ->
                    file
                        .readLines()
                        .withIndex()
                        .filter { (_, line) -> line.contains("logger.") }
                        .filter { (_, line) ->
                            listOf("caption", "altText", "storageKey", "path", "File", "name", "bytes.").any {
                                line.contains(it) &&
                                    !line.contains("bytes=")
                            }
                        }.map { (index, _) -> "${file.name}:${index + 1}" }
                }
            offenders.shouldBeEmpty()
        }

        test(
            "the gallery RPC service is the eleventh to last registerService of Application.kt (the dashboard, the party report, the LupaBB sync, the Protokoll draft, the Protokoll finalising, the partner servers, the activism module and the bulletin board follow it)",
        ) {
            val code = SourceScan.blank(File(SourceScan.mainRoot(), "network/lapis/cloud/server/Application.kt").readText())
            val registrations =
                Regex("""registerService\(""")
                    .findAll(code)
                    .map { it.range.first }
                    .toList()
            registrations[registrations.size - 19] shouldBe code.indexOf("registerService(IAttachedImageService::class)")
            registrations[registrations.size - 18] shouldBe code.indexOf("registerService(IDashboardService::class)")
            registrations[registrations.size - 17] shouldBe code.indexOf("registerService(IPartyReportService::class)")
            registrations[registrations.size - 16] shouldBe code.indexOf("registerService(ILupaBbSyncService::class)")
            registrations[registrations.size - 15] shouldBe code.indexOf("registerService(IProtocolDraftService::class)")
            registrations[registrations.size - 14] shouldBe code.indexOf("registerService(IMeetingProtocolService::class)")
            registrations[registrations.size - 13] shouldBe code.indexOf("registerService(IPartnerServerService::class)")
            registrations[registrations.size - 12] shouldBe code.indexOf("registerService(IActivismService::class)")
            registrations[registrations.size - 11] shouldBe code.indexOf("registerService(INoticeBoardService::class)")
            registrations[registrations.size - 10] shouldBe code.indexOf("registerService(IConferenceRoomPollService::class)")
            registrations[registrations.size - 9] shouldBe code.indexOf("registerService(IMeetingRewardService::class)")
            registrations[registrations.size - 8] shouldBe code.indexOf("registerService(IMeetingSeriesService::class)")
            registrations[registrations.size - 7] shouldBe code.indexOf("registerService(IMeetingInvitationMailService::class)")
            registrations[registrations.size - 6] shouldBe code.indexOf("registerService(IInvitationConsentService::class)")
            // V1.9.379: the push service is appended after it.
            // V1.9.380: the group chat service is appended after the push service.
            registrations[registrations.size - 5] shouldBe code.indexOf("registerService(IPushService::class)")
            registrations[registrations.size - 4] shouldBe code.indexOf("registerService(IGroupChatService::class)")
            // V1.9.396: the notification settings are registered LAST.
            registrations[registrations.size - 3] shouldBe code.indexOf("registerService(INotificationSettingsService::class)")
            // V1.9.400: the cash audit and the donation receipt services follow.
            registrations[registrations.size - 2] shouldBe code.indexOf("registerService(ICashAuditService::class)")
            registrations.last() shouldBe code.indexOf("registerService(IDonationReceiptService::class)")
        }

        // ── V1.9.223: pictures in social posts ──────────────────────────────────────────────
        test("every file that writes the post-erasure tombstone also calls the orphan hook, except the member-level DSGVO contributor") {
            val tombstoneWriters =
                files.filter { SourceScan.blank(it.readText()).contains("SocialContentTombstone.ON_POST_REQUEST") }
            tombstoneWriters.map { it.name } shouldBe listOf("SocialNetworkService.kt")
            // SocialNetworkPersonalData.kt tombstones with ON_MEMBER_ERASURE only; the pictures of an erased member go through
            // AttachedImagePersonalData (they belong to their uploader, and only the author can upload to a post)
            tombstoneWriters.filterNot { SourceScan.blank(it.readText()).contains("deleteAllForOwnerInTx") }.map { it.name }.shouldBeEmpty()
        }

        test("the public pages, mails, MCP and the transparency routes never touch gallery pictures") {
            val sensitive =
                files.filter {
                    it.name.startsWith("SocialPublic") ||
                        it.name == "SocialReadPipeline.kt" ||
                        it.name == "PublicTransparencyRoutes.kt" ||
                        it.parentFile.name in setOf("mail", "mcp", "tools")
                }
            (sensitive.size >= 8) shouldBe true
            val offenders =
                sensitive.filter { file ->
                    val text = file.readText()
                    listOf("AttachedImage", "GalleryUrls", "/api/images").any { text.contains(it) }
                }
            offenders.map { it.name }.shouldBeEmpty()
        }

        // V1.9.297: the bulletin board is the ONE other DTO with a picture field, and it has no public path: no public page, no mail, no MCP
        // tool reads it (the sensitive-files test above covers them), and the DTO only ever reaches an ACTIVE member through INoticeBoardService.
        test("NoticeDto has exactly one picture field and no public path exists for it (the board is members only)") {
            val descriptor =
                network.lapis.cloud.shared.domain.NoticeDto
                    .serializer()
                    .descriptor
            (0 until descriptor.elementsCount)
                .map { descriptor.getElementName(it) }
                .filter { it.contains("image", ignoreCase = true) || it.contains("picture", ignoreCase = true) } shouldBe listOf("image")
            files
                .filter { it.name.startsWith("SocialPublic") || it.parentFile.name in setOf("mail", "mcp", "tools") }
                .filter { Regex("""NoticeDto|BulletinNotice|INoticeBoardService""").containsMatchIn(it.readText()) }
                .map { it.name }
                .shouldBeEmpty()
        }

        test("SocialPostDto has no image field: the public path renders the same DTO and must never carry pictures") {
            val descriptor = SocialPostDto.serializer().descriptor
            (0 until descriptor.elementsCount)
                .map { descriptor.getElementName(it) }
                .filter { it.contains("image", ignoreCase = true) || it.contains("picture", ignoreCase = true) }
                .shouldBeEmpty()
        }

        test("a social-level block or mute extends GalleryOwnerPolicy in the same change") {
            val token = Regex("Social(Block|Mute)|social_(block|mute)")
            val mentioning = files.filter { token.containsMatchIn(it.readText()) }.map { it.name }
            val policy = files.single { it.name == "GalleryOwnerPolicy.kt" }.readText()
            // empty today (only MCP and member-finder blocks exist); once a block exists the policy must name it
            if (mentioning.any { it != "GalleryOwnerPolicy.kt" }) token.containsMatchIn(policy) shouldBe true
        }
    })
