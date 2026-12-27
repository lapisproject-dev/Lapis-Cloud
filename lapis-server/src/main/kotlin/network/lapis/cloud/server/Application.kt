package network.lapis.cloud.server

import dev.kilua.rpc.applyRoutes
import dev.kilua.rpc.getAllServiceManagers
import dev.kilua.rpc.initRpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.http.content.staticFiles
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.sync.Semaphore
import network.lapis.cloud.server.accounting.audit.CashAuditChainProgress
import network.lapis.cloud.server.accounting.export.AccountingExportConfig
import network.lapis.cloud.server.accounting.export.AccountingExportPoller
import network.lapis.cloud.server.accounting.export.AccountingExportProviderAdapter
import network.lapis.cloud.server.accounting.export.AccountingExportStartupCheck
import network.lapis.cloud.server.accounting.export.lexoffice.LexofficeAdapter
import network.lapis.cloud.server.accounting.export.lexoffice.LexofficeApiClient
import network.lapis.cloud.server.accounting.export.lexoffice.LexofficeRateLimiter
import network.lapis.cloud.server.accounting.export.sevdesk.SevDeskAdapter
import network.lapis.cloud.server.accounting.export.sevdesk.SevDeskApiClient
import network.lapis.cloud.server.accounting.export.sevdesk.SevDeskRateLimiter
import network.lapis.cloud.server.accounting.journal.JournalConsistency
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptRunWorker
import network.lapis.cloud.server.activism.ActivismRateLimiter
import network.lapis.cloud.server.ai.audit.DbAiCallAuditRecorder
import network.lapis.cloud.server.ai.config.AiConfig
import network.lapis.cloud.server.ai.config.AiStartupCheck
import network.lapis.cloud.server.ai.kb.KnowledgeIndexer
import network.lapis.cloud.server.ai.llm.AiProviderFactory
import network.lapis.cloud.server.ai.qa.StatuteQaPipeline
import network.lapis.cloud.server.ai.ratelimit.AiQuestionRateLimiter
import network.lapis.cloud.server.ai.retrieval.KnowledgeRetrievers
import network.lapis.cloud.server.ai.retrieval.PostgresFullTextIndexInitializer
import network.lapis.cloud.server.auction.AuctionPaymentDetailsRetentionPoller
import network.lapis.cloud.server.auction.AuctionTranslationRateLimiter
import network.lapis.cloud.server.auction.federation.AuctionFederationKey
import network.lapis.cloud.server.auction.federation.AuctionPullCounters
import network.lapis.cloud.server.auction.federation.AuctionTeaserIds
import network.lapis.cloud.server.auction.federation.feed.AuctionTeaserFeedCounters
import network.lapis.cloud.server.auction.federation.feed.AuctionTeaserFeedLimits
import network.lapis.cloud.server.auction.federation.feed.registerAuctionTeaserFeedRoutes
import network.lapis.cloud.server.auction.federation.pull.AuctionPullPoller
import network.lapis.cloud.server.backup.BackupAssetRoots
import network.lapis.cloud.server.bootstrap.DonorRoleDowngrade
import network.lapis.cloud.server.branding.BrandConfig
import network.lapis.cloud.server.branding.BrandingHtml
import network.lapis.cloud.server.branding.BrandingStartupCheck
import network.lapis.cloud.server.branding.LogoVariant
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.branding.ResolvedLogoFile
import network.lapis.cloud.server.branding.brandingLogoContentType
import network.lapis.cloud.server.branding.legacyRouteFile
import network.lapis.cloud.server.bulletin.NoticeBoardDeps
import network.lapis.cloud.server.bulletin.NoticeBoardRateLimiter
import network.lapis.cloud.server.bulletin.NoticeRetentionPoller
import network.lapis.cloud.server.carpool.CarpoolDeps
import network.lapis.cloud.server.carpool.CarpoolNotifier
import network.lapis.cloud.server.carpool.CarpoolPullCounters
import network.lapis.cloud.server.carpool.CarpoolRetentionConfig
import network.lapis.cloud.server.carpool.CarpoolRetentionPoller
import network.lapis.cloud.server.carpool.CarpoolWithdrawalKey
import network.lapis.cloud.server.carpool.SmtpCarpoolNoticeMailer
import network.lapis.cloud.server.carpool.feed.CarpoolTeaserFeedCounters
import network.lapis.cloud.server.carpool.feed.CarpoolTeaserFeedLimits
import network.lapis.cloud.server.carpool.feed.CarpoolTeaserIds
import network.lapis.cloud.server.carpool.feed.registerCarpoolTeaserFeedRoutes
import network.lapis.cloud.server.carpool.pull.CarpoolPullPoller
import network.lapis.cloud.server.chapters.ChapterCrestStorage
import network.lapis.cloud.server.clientversion.ClientShell
import network.lapis.cloud.server.conference.CachedConferenceConnectedMembers
import network.lapis.cloud.server.conference.ConferenceAudioGrantState
import network.lapis.cloud.server.conference.ConferenceAudioPolicyReconciler
import network.lapis.cloud.server.conference.ConferenceConfig
import network.lapis.cloud.server.conference.ConferenceConnectedMembers
import network.lapis.cloud.server.conference.ConferenceHandQueueReconciler
import network.lapis.cloud.server.conference.ConferenceHandQueueState
import network.lapis.cloud.server.conference.ConferenceModerationPackets
import network.lapis.cloud.server.conference.ConferenceNotesState
import network.lapis.cloud.server.conference.ConferenceRecordingConfig
import network.lapis.cloud.server.conference.ConferenceRoomPauseCoordinator
import network.lapis.cloud.server.conference.ConferenceStreamingConfig
import network.lapis.cloud.server.conference.ConferenceTimerReconciler
import network.lapis.cloud.server.conference.ConferenceTimerState
import network.lapis.cloud.server.conference.ConferenceWhiteboardState
import network.lapis.cloud.server.conference.DefaultSecretBallotStreamGuard
import network.lapis.cloud.server.conference.EventGuestScreenShareGrants
import network.lapis.cloud.server.conference.EventGuestScreenShareReconciler
import network.lapis.cloud.server.conference.FfmpegBlankVideoDetector
import network.lapis.cloud.server.conference.FfmpegProcessRunner
import network.lapis.cloud.server.conference.FfmpegSegmentedComposer
import network.lapis.cloud.server.conference.FfmpegSpeechActivityAnalyzer
import network.lapis.cloud.server.conference.FfprobeMediaProber
import network.lapis.cloud.server.conference.HttpLiveKitAdminClient
import network.lapis.cloud.server.conference.HttpLiveKitEgressClient
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.LiveKitEgressClient
import network.lapis.cloud.server.conference.RecordingComposer
import network.lapis.cloud.server.conference.RecordingMediaProber
import network.lapis.cloud.server.conference.RecordingPoller
import network.lapis.cloud.server.conference.SecretBallotStreamGuard
import network.lapis.cloud.server.conference.StreamPoller
import network.lapis.cloud.server.conference.pausefeed.DbPauseFeedDataSource
import network.lapis.cloud.server.conference.pausefeed.FfmpegPauseFeedLauncher
import network.lapis.cloud.server.conference.pausefeed.FfprobeAudioProber
import network.lapis.cloud.server.conference.pausefeed.PauseFeedSupervisor
import network.lapis.cloud.server.conference.pausefeed.PauseFeedTargetPolicy
import network.lapis.cloud.server.conference.pausefeed.PauseFeeds
import network.lapis.cloud.server.conference.pausefeed.PauseMediaStore
import network.lapis.cloud.server.conference.pausefeed.PauseMusicProcessor
import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.contribution.ContributionReliefRedactionPoller
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.dashboard.DashboardCaches
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.StagingSeedData
import network.lapis.cloud.server.db.StagingSeedTopUp
import network.lapis.cloud.server.db.dbFailureKind
import network.lapis.cloud.server.db.generated.ConferenceRoomTable
import network.lapis.cloud.server.documents.DocumentStorageSpaceReader
import network.lapis.cloud.server.dsgvo.MailOutboxPersonalData
import network.lapis.cloud.server.economy.LedgerBackedLtrBalanceProvider
import network.lapis.cloud.server.economy.oracle.FlywayRawValuesCutoff
import network.lapis.cloud.server.economy.oracle.OracleSourceConfig
import network.lapis.cloud.server.economy.oracle.PriceOracleOrchestrator
import network.lapis.cloud.server.economy.oracle.PriceOracleSnapshotConfig
import network.lapis.cloud.server.economy.oracle.PriceOracleSnapshotPoller
import network.lapis.cloud.server.economy.oracle.PriceOracleStartupCheck
import network.lapis.cloud.server.economy.oracle.RawValuesCutoffHolder
import network.lapis.cloud.server.economy.oracle.defaultOracleSources
import network.lapis.cloud.server.embed.EmbedAssets
import network.lapis.cloud.server.embed.EmbedConfig
import network.lapis.cloud.server.encounter.EncounterBellState
import network.lapis.cloud.server.encounter.EncounterBlessingState
import network.lapis.cloud.server.encounter.EncounterEntryNoticeState
import network.lapis.cloud.server.encounter.EncounterEntryNotifier
import network.lapis.cloud.server.encounter.EncounterFloorEnforcer
import network.lapis.cloud.server.encounter.EncounterFloorState
import network.lapis.cloud.server.encounter.EncounterKnockState
import network.lapis.cloud.server.encounter.EncounterKnockStats
import network.lapis.cloud.server.encounter.EncounterMapBroadcaster
import network.lapis.cloud.server.encounter.EncounterMapState
import network.lapis.cloud.server.encounter.EncounterModerationState
import network.lapis.cloud.server.encounter.EncounterProximityAnnouncer
import network.lapis.cloud.server.encounter.EncounterProximityConfig
import network.lapis.cloud.server.encounter.EncounterProximityCoordinator
import network.lapis.cloud.server.encounter.EncounterProximityPlanner
import network.lapis.cloud.server.encounter.EncounterProximityState
import network.lapis.cloud.server.encounter.EncounterProximityStats
import network.lapis.cloud.server.encounter.EncounterSeatState
import network.lapis.cloud.server.encounter.EncounterSpacePoller
import network.lapis.cloud.server.encounter.EncounterTableReconciler
import network.lapis.cloud.server.encounter.EncounterTableState
import network.lapis.cloud.server.encounter.EncounterVideoBubbleConfig
import network.lapis.cloud.server.encounter.PulpitRecordingCoordinator
import network.lapis.cloud.server.encounter.PulpitRecordingDocuments
import network.lapis.cloud.server.encounter.PulpitRecordingState
import network.lapis.cloud.server.events.EventCaptureConsentGate
import network.lapis.cloud.server.events.EventCaptureLiveBroadcaster
import network.lapis.cloud.server.events.EventConferencePoller
import network.lapis.cloud.server.events.EventCoverStorage
import network.lapis.cloud.server.events.EventGuestHands
import network.lapis.cloud.server.events.EventNoticeMailLimiter
import network.lapis.cloud.server.events.EventOnlineServices
import network.lapis.cloud.server.events.EventRegistrationMessageNotifier
import network.lapis.cloud.server.events.EventRegistrationSubmission
import network.lapis.cloud.server.events.series.EventSeriesLimits
import network.lapis.cloud.server.federation.FederationActorKeyProvisioner
import network.lapis.cloud.server.federation.FederationConfig
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.federation.FederationReplayGuard
import network.lapis.cloud.server.federation.OidcSigningKeyProvisioner
import network.lapis.cloud.server.federation.TrustAnchorSigningKeyProvisioner
import network.lapis.cloud.server.gallery.AttachedImageOrphanSweep
import network.lapis.cloud.server.gallery.AttachedImageService
import network.lapis.cloud.server.gallery.AttachedImageStorage
import network.lapis.cloud.server.governance.attachments.MotionAttachmentPendingPoller
import network.lapis.cloud.server.governance.deadline.DecisionDeadlinePoller
import network.lapis.cloud.server.governance.invitation.MailDispatcherInvitationSender
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatcher
import network.lapis.cloud.server.governance.invitation.MeetingInvitationMailConfig
import network.lapis.cloud.server.governance.invitation.MeetingInvitationMailWorker
import network.lapis.cloud.server.governance.invitation.NoMailConfiguredInvitationSender
import network.lapis.cloud.server.governance.series.MeetingSeriesConfig
import network.lapis.cloud.server.governance.series.MeetingSeriesPoller
import network.lapis.cloud.server.groupchat.GroupChatRateLimiter
import network.lapis.cloud.server.groupchat.GroupChatRetentionPoller
import network.lapis.cloud.server.http.installRequestOffload
import network.lapis.cloud.server.http.lapisEmbeddedServer
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.keycloak.KeycloakExternalIdSync
import network.lapis.cloud.server.keycloak.KeycloakMemberProvisioner
import network.lapis.cloud.server.keycloak.KeycloakOidcMetadata
import network.lapis.cloud.server.keycloak.KeycloakProfileSync
import network.lapis.cloud.server.keycloak.KeycloakStartupCheck
import network.lapis.cloud.server.legal.LegalConfig
import network.lapis.cloud.server.legal.LegalStartupCheck
import network.lapis.cloud.server.logging.AccessLogFormat
import network.lapis.cloud.server.lupabb.LupaBbSuppression
import network.lapis.cloud.server.lupabb.LupaBbSyncRuntime
import network.lapis.cloud.server.mail.AdminPasswordResetNotificationMailer
import network.lapis.cloud.server.mail.ArticleReviewNotificationMailer
import network.lapis.cloud.server.mail.CollectiveReceiptMailer
import network.lapis.cloud.server.mail.FriendVerificationMailer
import network.lapis.cloud.server.mail.KeycloakLinkNotificationMailer
import network.lapis.cloud.server.mail.MailBranding
import network.lapis.cloud.server.mail.MailBudgetConfig
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.MailLanguage
import network.lapis.cloud.server.mail.MailProviderConfig
import network.lapis.cloud.server.mail.MailStartupCheck
import network.lapis.cloud.server.mail.MailTemplates
import network.lapis.cloud.server.mail.MailTransport
import network.lapis.cloud.server.mail.MeetingInvitationReminderMailer
import network.lapis.cloud.server.mail.MembershipDecisionMailer
import network.lapis.cloud.server.mail.NoOpMembershipDecisionMailer
import network.lapis.cloud.server.mail.PARTG_REVIEWER_CODE_PURPOSE
import network.lapis.cloud.server.mail.PasswordResetMailer
import network.lapis.cloud.server.mail.SmtpAdminPasswordResetNotificationMailer
import network.lapis.cloud.server.mail.SmtpArticleReviewNotificationMailer
import network.lapis.cloud.server.mail.SmtpCollectiveReceiptMailer
import network.lapis.cloud.server.mail.SmtpEmailChangeMailer
import network.lapis.cloud.server.mail.SmtpEncounterEntryNoticeMailer
import network.lapis.cloud.server.mail.SmtpFinTsReauthNotificationMailer
import network.lapis.cloud.server.mail.SmtpFriendVerificationMailer
import network.lapis.cloud.server.mail.SmtpKeycloakLinkNotificationMailer
import network.lapis.cloud.server.mail.SmtpKeycloakProvisioningMailer
import network.lapis.cloud.server.mail.SmtpMeetingInvitationReminderMailer
import network.lapis.cloud.server.mail.SmtpMembershipDecisionMailer
import network.lapis.cloud.server.mail.SmtpPasswordResetMailer
import network.lapis.cloud.server.mail.SmtpPeerNotificationMailer
import network.lapis.cloud.server.mail.SmtpPrivateDataAccessMailer
import network.lapis.cloud.server.mail.SmtpTenderPayoutNotificationMailer
import network.lapis.cloud.server.mail.TenderPayoutNotificationMailer
import network.lapis.cloud.server.mail.budget.MailBudgetStore
import network.lapis.cloud.server.mail.createMailTransport
import network.lapis.cloud.server.mail.newsletter.MailingDeliveryConfig
import network.lapis.cloud.server.mail.newsletter.MailingDeliveryWorker
import network.lapis.cloud.server.mail.newsletter.MailingTrackingConfig
import network.lapis.cloud.server.mail.newsletter.MailingTrackingRetentionPoller
import network.lapis.cloud.server.mail.newsletter.MailingTrackingToken
import network.lapis.cloud.server.mail.outbox.MailOutbox
import network.lapis.cloud.server.mail.outbox.MailOutboxConfig
import network.lapis.cloud.server.mcp.config.McpConfig
import network.lapis.cloud.server.mcp.config.McpStartupCheck
import network.lapis.cloud.server.mcp.ratelimit.McpToolCallRateLimiter
import network.lapis.cloud.server.mcp.tools.McpToolDispatcher
import network.lapis.cloud.server.member.EmailChangePoller
import network.lapis.cloud.server.member.EmailChangeService
import network.lapis.cloud.server.member.ExternalMemberIdConfig
import network.lapis.cloud.server.member.KeycloakProvisioningNotifier
import network.lapis.cloud.server.member.MemberStatusHistoryConsistency
import network.lapis.cloud.server.member.PeerNotifier
import network.lapis.cloud.server.member.PrivilegedActionPoller
import network.lapis.cloud.server.member.PrivilegedActionService
import network.lapis.cloud.server.memberfinder.MemberFinderPoller
import network.lapis.cloud.server.memberfinder.MemberFinderRateLimiter
import network.lapis.cloud.server.membermap.MemberMapConfig
import network.lapis.cloud.server.membermap.MemberMapStartupCheck
import network.lapis.cloud.server.membermap.PlaceSearchIndex
import network.lapis.cloud.server.membermap.PmtilesBasemap
import network.lapis.cloud.server.membermap.PostalCodeCentroidIndex
import network.lapis.cloud.server.memberphoto.MemberPhotoStorage
import network.lapis.cloud.server.messaging.DirectMessageAttachmentPendingPoller
import network.lapis.cloud.server.messaging.DirectMessageRateLimiter
import network.lapis.cloud.server.messaging.MessagingEventHub
import network.lapis.cloud.server.messaging.MessagingEventTrigger
import network.lapis.cloud.server.messaging.MessagingStreamRevalidator
import network.lapis.cloud.server.messaging.registerMessagingEventRoutes
import network.lapis.cloud.server.notice.MailDispatcherNoticeSender
import network.lapis.cloud.server.notice.NoMailNoticeSender
import network.lapis.cloud.server.notice.NoticeDeliveryWorker
import network.lapis.cloud.server.openitem.dunning.ReceivableDunningConfig
import network.lapis.cloud.server.openitem.dunning.ReceivableDunningPoller
import network.lapis.cloud.server.openitem.dunning.ReceivableDunningService
import network.lapis.cloud.server.ops.BackgroundTasks
import network.lapis.cloud.server.ops.BackgroundTasksKey
import network.lapis.cloud.server.ops.DatabaseProbe
import network.lapis.cloud.server.ops.HealthCheck
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.partg.PartgImportPreviewStore
import network.lapis.cloud.server.partg.PartgReviewerAccess
import network.lapis.cloud.server.partg.PartgReviewerRetentionPoller
import network.lapis.cloud.server.partner.PartnerFeedPoller
import network.lapis.cloud.server.partner.registerPartnerFeedRoutes
import network.lapis.cloud.server.payment.bankstatement.BankAccountStore
import network.lapis.cloud.server.payment.bankstatement.BankPaymentReceivedAtRepair
import network.lapis.cloud.server.payment.bankstatement.BankStatementImportService
import network.lapis.cloud.server.payment.dunning.DunningConfig
import network.lapis.cloud.server.payment.dunning.DunningPoller
import network.lapis.cloud.server.payment.fints.FinTsConfig
import network.lapis.cloud.server.payment.fints.FinTsPoller
import network.lapis.cloud.server.payment.fints.Hbci4jFinTsClient
import network.lapis.cloud.server.payment.psp.PaypalConfig
import network.lapis.cloud.server.payment.psp.PaypalConfigState
import network.lapis.cloud.server.payment.psp.PaypalOrdersClient
import network.lapis.cloud.server.payment.psp.PaypalStartupCheck
import network.lapis.cloud.server.payment.psp.PspCheckoutGateway
import network.lapis.cloud.server.payment.psp.PspConfig
import network.lapis.cloud.server.payment.psp.PspConfigState
import network.lapis.cloud.server.payment.psp.PspStartupCheck
import network.lapis.cloud.server.payment.psp.StripeCheckoutClient
import network.lapis.cloud.server.payment.sepa.SepaBatchPoller
import network.lapis.cloud.server.payment.sepa.SepaConfig
import network.lapis.cloud.server.postal.LetterxpressPostalMailProvider
import network.lapis.cloud.server.push.FcmSender
import network.lapis.cloud.server.push.KtorPushHttp
import network.lapis.cloud.server.push.PushConfig
import network.lapis.cloud.server.push.PushOutboxPoller
import network.lapis.cloud.server.push.PushService
import network.lapis.cloud.server.push.PushTrigger
import network.lapis.cloud.server.push.WebPushSender
import network.lapis.cloud.server.routes.DsgvoExportRateLimits
import network.lapis.cloud.server.routes.EmbedFeedTranslation
import network.lapis.cloud.server.routes.PartgReviewerRateLimits
import network.lapis.cloud.server.routes.PublicNavAvailabilityProvider
import network.lapis.cloud.server.routes.SameOriginGuard
import network.lapis.cloud.server.routes.healthRoutes
import network.lapis.cloud.server.routes.installArticleImportImagesBodyLimit
import network.lapis.cloud.server.routes.mobileWebviewBridgeEnabled
import network.lapis.cloud.server.routes.parseCanonicalOrigin
import network.lapis.cloud.server.routes.registerAgendaItemAttachmentRoutes
import network.lapis.cloud.server.routes.registerArticleCoverRoutes
import network.lapis.cloud.server.routes.registerArticleImportImageRoutes
import network.lapis.cloud.server.routes.registerArticlePublicRoutes
import network.lapis.cloud.server.routes.registerAttachedImageRoutes
import network.lapis.cloud.server.routes.registerAuthRoutes
import network.lapis.cloud.server.routes.registerBackupRoutes
import network.lapis.cloud.server.routes.registerBankStatementRoutes
import network.lapis.cloud.server.routes.registerChapterCrestRoutes
import network.lapis.cloud.server.routes.registerClientAssetRoutes
import network.lapis.cloud.server.routes.registerClientBundleRoutes
import network.lapis.cloud.server.routes.registerClientVersionRoutes
import network.lapis.cloud.server.routes.registerConferenceBackgroundRoutes
import network.lapis.cloud.server.routes.registerConferenceRecordingRoutes
import network.lapis.cloud.server.routes.registerCrmRoutes
import network.lapis.cloud.server.routes.registerDatevRoutes
import network.lapis.cloud.server.routes.registerDirectMessageAttachmentRoutes
import network.lapis.cloud.server.routes.registerDocumentRoutes
import network.lapis.cloud.server.routes.registerDonationReceiptRoutes
import network.lapis.cloud.server.routes.registerDsgvoRoutes
import network.lapis.cloud.server.routes.registerDunningRoutes
import network.lapis.cloud.server.routes.registerEmailChangeRoutes
import network.lapis.cloud.server.routes.registerEmbedRoutes
import network.lapis.cloud.server.routes.registerEventCoverRoutes
import network.lapis.cloud.server.routes.registerEventOnlineGuestRoutes
import network.lapis.cloud.server.routes.registerEventPublicRoutes
import network.lapis.cloud.server.routes.registerEventRegistrationCsvRoutes
import network.lapis.cloud.server.routes.registerFederationRoutes
import network.lapis.cloud.server.routes.registerKeycloakAuthRoutes
import network.lapis.cloud.server.routes.registerLegalRoutes
import network.lapis.cloud.server.routes.registerMailingAttachmentRoutes
import network.lapis.cloud.server.routes.registerMailingTrackingRoutes
import network.lapis.cloud.server.routes.registerMailmergeRoutes
import network.lapis.cloud.server.routes.registerManifestRoute
import network.lapis.cloud.server.routes.registerMcpRoutes
import network.lapis.cloud.server.routes.registerMeetingProtocolRoutes
import network.lapis.cloud.server.routes.registerMemberCardPublicRoutes
import network.lapis.cloud.server.routes.registerMemberCardRoutes
import network.lapis.cloud.server.routes.registerMemberExportRoutes
import network.lapis.cloud.server.routes.registerMemberImportRoutes
import network.lapis.cloud.server.routes.registerMemberMapRoutes
import network.lapis.cloud.server.routes.registerMemberPhotoRoutes
import network.lapis.cloud.server.routes.registerMobileConferenceRoutes
import network.lapis.cloud.server.routes.registerMobileWebviewSessionRoutes
import network.lapis.cloud.server.routes.registerMotionAttachmentRoutes
import network.lapis.cloud.server.routes.registerOidcRoutes
import network.lapis.cloud.server.routes.registerPartgReportExportRoutes
import network.lapis.cloud.server.routes.registerPartgReportRoutes
import network.lapis.cloud.server.routes.registerPartgReviewerRoutes
import network.lapis.cloud.server.routes.registerPauseMediaRoutes
import network.lapis.cloud.server.routes.registerPaypalWebhookRoutes
import network.lapis.cloud.server.routes.registerPrivilegedActionRoutes
import network.lapis.cloud.server.routes.registerPspWebhookRoutes
import network.lapis.cloud.server.routes.registerPublicApiRoutes
import network.lapis.cloud.server.routes.registerPublicArticlesOverviewRoutes
import network.lapis.cloud.server.routes.registerPublicBoardOverviewRoutes
import network.lapis.cloud.server.routes.registerPublicChaptersOverviewRoutes
import network.lapis.cloud.server.routes.registerPublicEventsOverviewRoutes
import network.lapis.cloud.server.routes.registerPublicLandingRoutes
import network.lapis.cloud.server.routes.registerPublicPoliticiansOverviewRoutes
import network.lapis.cloud.server.routes.registerPublicTransparencyRoutes
import network.lapis.cloud.server.routes.registerPushServiceWorkerRoute
import network.lapis.cloud.server.routes.registerSepaRoutes
import network.lapis.cloud.server.routes.registerSocialPublicRoutes
import network.lapis.cloud.server.routes.registerStepUpRoutes
import network.lapis.cloud.server.routes.registerTravelExpenseAttachmentRoutes
import network.lapis.cloud.server.routes.registerTravelExpenseDocumentRoutes
import network.lapis.cloud.server.routes.registerTravelExpenseReceiptRoutes
import network.lapis.cloud.server.routes.registerTravelExpenseSepaRoutes
import network.lapis.cloud.server.routes.registerTrustAnchorRoutes
import network.lapis.cloud.server.routes.registerVideoOverlayRoutes
import network.lapis.cloud.server.routes.registerWrittenResolutionPdfRoutes
import network.lapis.cloud.server.routes.respondPublicCanonicalRedirect
import network.lapis.cloud.server.rpc.AccountingExportService
import network.lapis.cloud.server.rpc.AccountingService
import network.lapis.cloud.server.rpc.ActivismService
import network.lapis.cloud.server.rpc.AgreementTextAdminService
import network.lapis.cloud.server.rpc.AiAssistantService
import network.lapis.cloud.server.rpc.ApiKeyService
import network.lapis.cloud.server.rpc.ArticleImportService
import network.lapis.cloud.server.rpc.ArticleService
import network.lapis.cloud.server.rpc.AuctionService
import network.lapis.cloud.server.rpc.AuditLogService
import network.lapis.cloud.server.rpc.AuthService
import network.lapis.cloud.server.rpc.BackupService
import network.lapis.cloud.server.rpc.BankAccountService
import network.lapis.cloud.server.rpc.BankStatementService
import network.lapis.cloud.server.rpc.BoardMemberMapService
import network.lapis.cloud.server.rpc.BoardMembershipService
import network.lapis.cloud.server.rpc.CarpoolService
import network.lapis.cloud.server.rpc.CashAuditService
import network.lapis.cloud.server.rpc.CateringService
import network.lapis.cloud.server.rpc.ConferenceBackgroundService
import network.lapis.cloud.server.rpc.ConferenceBreakoutService
import network.lapis.cloud.server.rpc.ConferenceHandService
import network.lapis.cloud.server.rpc.ConferenceModerationService
import network.lapis.cloud.server.rpc.ConferenceNotesService
import network.lapis.cloud.server.rpc.ConferenceRecordingService
import network.lapis.cloud.server.rpc.ConferenceRoomPollService
import network.lapis.cloud.server.rpc.ConferenceService
import network.lapis.cloud.server.rpc.ConferenceStreamingService
import network.lapis.cloud.server.rpc.ConferenceTimerService
import network.lapis.cloud.server.rpc.ConferenceWhiteboardService
import network.lapis.cloud.server.rpc.ContributionReliefService
import network.lapis.cloud.server.rpc.ContributionService
import network.lapis.cloud.server.rpc.CrmService
import network.lapis.cloud.server.rpc.CrowdfundingService
import network.lapis.cloud.server.rpc.DASHBOARD_RATE_MAX
import network.lapis.cloud.server.rpc.DashboardService
import network.lapis.cloud.server.rpc.DirectMessageService
import network.lapis.cloud.server.rpc.DisabledAiAssistantService
import network.lapis.cloud.server.rpc.DisabledMcpAccessService
import network.lapis.cloud.server.rpc.DocumentService
import network.lapis.cloud.server.rpc.DonationReceiptService
import network.lapis.cloud.server.rpc.DsgvoComplianceService
import network.lapis.cloud.server.rpc.DsgvoService
import network.lapis.cloud.server.rpc.DunningService
import network.lapis.cloud.server.rpc.ElectionService
import network.lapis.cloud.server.rpc.EncounterSpaceService
import network.lapis.cloud.server.rpc.EventImportService
import network.lapis.cloud.server.rpc.EventRoomService
import network.lapis.cloud.server.rpc.EventService
import network.lapis.cloud.server.rpc.EventVolunteerService
import network.lapis.cloud.server.rpc.FederationService
import network.lapis.cloud.server.rpc.FiscalYearCloseService
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.GroupChatService
import network.lapis.cloud.server.rpc.InvitationConsentService
import network.lapis.cloud.server.rpc.KeycloakLinkService
import network.lapis.cloud.server.rpc.LtrLedgerService
import network.lapis.cloud.server.rpc.LupaBbSyncService
import network.lapis.cloud.server.rpc.MailDeliveryStatusService
import network.lapis.cloud.server.rpc.MailLanguageStore
import network.lapis.cloud.server.rpc.MailingService
import network.lapis.cloud.server.rpc.McpAccessService
import network.lapis.cloud.server.rpc.MeetingInvitationMailService
import network.lapis.cloud.server.rpc.MeetingProtocolService
import network.lapis.cloud.server.rpc.MeetingRewardService
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.rpc.MemberAnniversaryService
import network.lapis.cloud.server.rpc.MemberEmailChangeService
import network.lapis.cloud.server.rpc.MemberFamilyService
import network.lapis.cloud.server.rpc.MemberFinancialHistoryService
import network.lapis.cloud.server.rpc.MemberFinderService
import network.lapis.cloud.server.rpc.MemberFinderSettingsStore
import network.lapis.cloud.server.rpc.MemberHonorService
import network.lapis.cloud.server.rpc.MemberPhotoService
import network.lapis.cloud.server.rpc.MemberPublicProfileService
import network.lapis.cloud.server.rpc.MemberService
import network.lapis.cloud.server.rpc.MemberStatisticsService
import network.lapis.cloud.server.rpc.MembershipApplicationStore
import network.lapis.cloud.server.rpc.NoticeBoardService
import network.lapis.cloud.server.rpc.NotificationSettingsService
import network.lapis.cloud.server.rpc.OnlineCountsService
import network.lapis.cloud.server.rpc.OpenItemService
import network.lapis.cloud.server.rpc.OrganizationSettingsService
import network.lapis.cloud.server.rpc.OrganizationTimeZoneService
import network.lapis.cloud.server.rpc.PartnerServerService
import network.lapis.cloud.server.rpc.PartyReportService
import network.lapis.cloud.server.rpc.PaymentGatewayService
import network.lapis.cloud.server.rpc.PeerTransferService
import network.lapis.cloud.server.rpc.PingService
import network.lapis.cloud.server.rpc.PoliticianService
import network.lapis.cloud.server.rpc.PollService
import network.lapis.cloud.server.rpc.PostalMailService
import network.lapis.cloud.server.rpc.PriceOracleService
import network.lapis.cloud.server.rpc.PrivilegedActionRpcService
import network.lapis.cloud.server.rpc.ProtocolDraftService
import network.lapis.cloud.server.rpc.PulpitRecordingService
import network.lapis.cloud.server.rpc.RegionalChapterEnforcementConfig
import network.lapis.cloud.server.rpc.RegionalChapterService
import network.lapis.cloud.server.rpc.RegistrationService
import network.lapis.cloud.server.rpc.SepaService
import network.lapis.cloud.server.rpc.SocialNetworkService
import network.lapis.cloud.server.rpc.SystemicConsensusService
import network.lapis.cloud.server.rpc.TenderService
import network.lapis.cloud.server.rpc.TravelExpenseSepaExport
import network.lapis.cloud.server.rpc.TravelExpenseService
import network.lapis.cloud.server.rpc.TrustAnchorService
import network.lapis.cloud.server.rpc.VatService
import network.lapis.cloud.server.rpc.VideoOverlayService
import network.lapis.cloud.server.rpc.VolunteerAllowanceService
import network.lapis.cloud.server.rpc.VotingProxyService
import network.lapis.cloud.server.rpc.WebhookService
import network.lapis.cloud.server.rpc.WrittenResolutionService
import network.lapis.cloud.server.rpc.installArticleImportBodyLimit
import network.lapis.cloud.server.rpc.installEventImportBodyLimit
import network.lapis.cloud.server.rpc.installRpcErrorSanitizer
import network.lapis.cloud.server.security.BcryptGate
import network.lapis.cloud.server.security.LapisSecurityHeaders
import network.lapis.cloud.server.security.LoginEmailThrottle
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.ShellCsp
import network.lapis.cloud.server.security.ShellSecurityPolicy
import network.lapis.cloud.server.security.applyShellSecurityHeaders
import network.lapis.cloud.server.share.ShareConfig
import network.lapis.cloud.server.social.PostDraftRetentionPoller
import network.lapis.cloud.server.theme.ThemeConfig
import network.lapis.cloud.server.theme.ThemeStartupCheck
import network.lapis.cloud.server.theme.WOFF2_CONTENT_TYPE
import network.lapis.cloud.server.theme.registerThemeRoutes
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.server.translation.TranslationIpRateLimiter
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.server.translation.config.TranslateStartupCheck
import network.lapis.cloud.server.videooverlays.VideoOverlayInstanceLogo
import network.lapis.cloud.server.videooverlays.VideoOverlayStorage
import network.lapis.cloud.server.webhook.WebhookConfig
import network.lapis.cloud.server.webhook.WebhookDeactivationNotifier
import network.lapis.cloud.server.webhook.WebhookDeliveryPoller
import network.lapis.cloud.server.webhook.WebhookEventPublisher
import network.lapis.cloud.shared.Greeting
import network.lapis.cloud.shared.domain.AccountingExportProvider
import network.lapis.cloud.shared.domain.CONFERENCE_MODERATION_TOPIC
import network.lapis.cloud.shared.domain.GalleryRules
import network.lapis.cloud.shared.domain.MailingDeliveryMode
import network.lapis.cloud.shared.domain.PaymentProvider
import network.lapis.cloud.shared.domain.RoomPollRules
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IAccountingExportService
import network.lapis.cloud.shared.rpc.IAccountingService
import network.lapis.cloud.shared.rpc.IActivismService
import network.lapis.cloud.shared.rpc.IAgreementTextAdminService
import network.lapis.cloud.shared.rpc.IAiAssistantService
import network.lapis.cloud.shared.rpc.IApiKeyService
import network.lapis.cloud.shared.rpc.IArticleImportService
import network.lapis.cloud.shared.rpc.IArticleService
import network.lapis.cloud.shared.rpc.IAttachedImageService
import network.lapis.cloud.shared.rpc.IAuctionService
import network.lapis.cloud.shared.rpc.IAuditLogService
import network.lapis.cloud.shared.rpc.IAuthService
import network.lapis.cloud.shared.rpc.IBackupService
import network.lapis.cloud.shared.rpc.IBankAccountService
import network.lapis.cloud.shared.rpc.IBankStatementService
import network.lapis.cloud.shared.rpc.IBoardMemberMapService
import network.lapis.cloud.shared.rpc.IBoardMembershipService
import network.lapis.cloud.shared.rpc.ICarpoolService
import network.lapis.cloud.shared.rpc.ICashAuditService
import network.lapis.cloud.shared.rpc.ICateringService
import network.lapis.cloud.shared.rpc.IConferenceBackgroundService
import network.lapis.cloud.shared.rpc.IConferenceBreakoutService
import network.lapis.cloud.shared.rpc.IConferenceHandService
import network.lapis.cloud.shared.rpc.IConferenceModerationService
import network.lapis.cloud.shared.rpc.IConferenceNotesService
import network.lapis.cloud.shared.rpc.IConferenceRecordingService
import network.lapis.cloud.shared.rpc.IConferenceRoomPollService
import network.lapis.cloud.shared.rpc.IConferenceService
import network.lapis.cloud.shared.rpc.IConferenceStreamingService
import network.lapis.cloud.shared.rpc.IConferenceTimerService
import network.lapis.cloud.shared.rpc.IConferenceWhiteboardService
import network.lapis.cloud.shared.rpc.IContributionReliefService
import network.lapis.cloud.shared.rpc.IContributionService
import network.lapis.cloud.shared.rpc.ICrmService
import network.lapis.cloud.shared.rpc.ICrowdfundingService
import network.lapis.cloud.shared.rpc.IDashboardService
import network.lapis.cloud.shared.rpc.IDirectMessageService
import network.lapis.cloud.shared.rpc.IDocumentService
import network.lapis.cloud.shared.rpc.IDonationReceiptService
import network.lapis.cloud.shared.rpc.IDsgvoComplianceService
import network.lapis.cloud.shared.rpc.IDsgvoService
import network.lapis.cloud.shared.rpc.IDunningService
import network.lapis.cloud.shared.rpc.IElectionService
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import network.lapis.cloud.shared.rpc.IEventImportService
import network.lapis.cloud.shared.rpc.IEventRoomService
import network.lapis.cloud.shared.rpc.IEventService
import network.lapis.cloud.shared.rpc.IEventVolunteerService
import network.lapis.cloud.shared.rpc.IFederationService
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService
import network.lapis.cloud.shared.rpc.IGovernanceService
import network.lapis.cloud.shared.rpc.IGroupChatService
import network.lapis.cloud.shared.rpc.IInvitationConsentService
import network.lapis.cloud.shared.rpc.IKeycloakLinkService
import network.lapis.cloud.shared.rpc.ILtrLedgerService
import network.lapis.cloud.shared.rpc.ILupaBbSyncService
import network.lapis.cloud.shared.rpc.IMailDeliveryStatusService
import network.lapis.cloud.shared.rpc.IMailingService
import network.lapis.cloud.shared.rpc.IMcpAccessService
import network.lapis.cloud.shared.rpc.IMeetingInvitationMailService
import network.lapis.cloud.shared.rpc.IMeetingProtocolService
import network.lapis.cloud.shared.rpc.IMeetingRewardService
import network.lapis.cloud.shared.rpc.IMeetingSeriesService
import network.lapis.cloud.shared.rpc.IMemberAnniversaryService
import network.lapis.cloud.shared.rpc.IMemberEmailChangeService
import network.lapis.cloud.shared.rpc.IMemberFamilyService
import network.lapis.cloud.shared.rpc.IMemberFinancialHistoryService
import network.lapis.cloud.shared.rpc.IMemberFinderService
import network.lapis.cloud.shared.rpc.IMemberHonorService
import network.lapis.cloud.shared.rpc.IMemberPhotoService
import network.lapis.cloud.shared.rpc.IMemberPublicProfileService
import network.lapis.cloud.shared.rpc.IMemberService
import network.lapis.cloud.shared.rpc.IMemberStatisticsService
import network.lapis.cloud.shared.rpc.INoticeBoardService
import network.lapis.cloud.shared.rpc.INotificationSettingsService
import network.lapis.cloud.shared.rpc.IOnlineCountsService
import network.lapis.cloud.shared.rpc.IOpenItemService
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService
import network.lapis.cloud.shared.rpc.IOrganizationTimeZoneService
import network.lapis.cloud.shared.rpc.IPartnerServerService
import network.lapis.cloud.shared.rpc.IPartyReportService
import network.lapis.cloud.shared.rpc.IPaymentGatewayService
import network.lapis.cloud.shared.rpc.IPeerTransferService
import network.lapis.cloud.shared.rpc.IPingService
import network.lapis.cloud.shared.rpc.IPoliticianService
import network.lapis.cloud.shared.rpc.IPollService
import network.lapis.cloud.shared.rpc.IPostalMailService
import network.lapis.cloud.shared.rpc.IPriceOracleService
import network.lapis.cloud.shared.rpc.IPrivilegedActionService
import network.lapis.cloud.shared.rpc.IProtocolDraftService
import network.lapis.cloud.shared.rpc.IPulpitRecordingService
import network.lapis.cloud.shared.rpc.IPushService
import network.lapis.cloud.shared.rpc.IReceivableDunningService
import network.lapis.cloud.shared.rpc.IRegionalChapterService
import network.lapis.cloud.shared.rpc.IRegistrationService
import network.lapis.cloud.shared.rpc.ISepaService
import network.lapis.cloud.shared.rpc.ISocialNetworkService
import network.lapis.cloud.shared.rpc.ISystemicConsensusService
import network.lapis.cloud.shared.rpc.ITenderService
import network.lapis.cloud.shared.rpc.ITravelExpenseService
import network.lapis.cloud.shared.rpc.ITrustAnchorService
import network.lapis.cloud.shared.rpc.IVatService
import network.lapis.cloud.shared.rpc.IVideoOverlayService
import network.lapis.cloud.shared.rpc.IVolunteerAllowanceService
import network.lapis.cloud.shared.rpc.IVotingProxyService
import network.lapis.cloud.shared.rpc.IWebhookService
import network.lapis.cloud.shared.rpc.IWrittenResolutionService
import network.lapis.cloud.shared.rpc.ServiceBusyException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

fun main() {
    SecretEnv.preflight()
    // V1.4.35 Wiederkehrende Veranstaltungen: ical4j system properties, set before the library is
    // ever classloaded (first real use is inside RecurrenceExpander, triggered from RPC calls much
    // later -- but main() is the one place guaranteed to run before any of that). Two properties:
    // `timezone.update.enabled=false` prevents ical4j from making an OUTBOUND network call to
    // refresh its bundled tzdata on first VTimeZone/Recur use (SSRF/egress risk this repo's posture
    // forbids -- see docs/architecture/event-series.adoc); `recur.maxincrementcount` bounds how many
    // internal increments Recur.getDates() may perform before giving up on a pathological rule,
    // independent of RecurrenceExpander's own MAX_INSTANCES_PER_SERIES check (defense in depth
    // against a DoS via a rule that increments many times without producing in-range results).
    System.setProperty("net.fortuna.ical4j.timezone.update.enabled", "false")
    System.setProperty("net.fortuna.ical4j.recur.maxincrementcount", "1000")
    DatabaseConfig.connect()
    // V1.9.298 review fix: legacy DONOR accounts that kept an administrative role must not regain it now that donors may sign in.
    DonorRoleDowngrade.run()
    BankPaymentReceivedAtRepair.run()
    DevSeedData.seedIfEmpty()
    // Staging-Instanz-Welle: deliberately ONLY here, never in `module()` below -- see
    // StagingSeedData KDoc "Production entry point" for why (module() re-runs on every
    // testApplication { application { module() } } across this whole test suite). A no-op
    // everywhere except a real deployment with LAPIS_STAGING_MODE=true set explicitly.
    StagingSeedData.seedIfEmpty()
    // V1.9.197: additive LTR balances for the seeded test members; same rule -- ONLY here, never in module(). Guarded by the
    // staging env AND an instance check (see StagingSeedTopUp KDoc); a no-op everywhere else.
    StagingSeedTopUp.topUpIfEligible()
    // Welle V1.4.14 "Mehrere Bankkonten" -- deliberately ONLY here, never in `module()` below.
    // Unlike DevSeedData.seedIfEmpty() (whose "already seeded?" check is a stable, ambient-state-
    // independent fact), this backfill's own "anything to do?" check reads
    // `organization_settings.bank_iban` -- a value dozens of OTHER tests set/clear transiently for
    // their own scenarios. `module()` is re-invoked on every single `testApplication { application
    // { module() } }` across this whole test suite (thousands of times); calling this from there
    // would non-deterministically create a real, persistent `bank_account` row depending on
    // whichever unrelated test happened to have `bank_iban` set at that exact moment -- a row no
    // test cleanup anywhere expects, polluting every later test that assumes an empty
    // `bank_account` table (see BankAccountStore KDoc). `main()` is never exercised by the test
    // suite at all, so keeping it here is both correct for real deployments (idempotent, runs once
    // per process start, no-op thereafter) and inert for tests.
    BankAccountStore.backfillLegacyDefaultAccountIfNeeded()
    // Welle V1.9.59 -- operations signal only (the NUMBER of members whose status history disagrees with member.status, never an id);
    // never blocks the start. Deliberately ONLY here: it reads the whole member table.
    runCatching { MemberStatusHistoryConsistency.warnIfInconsistent(transaction { MemberStatusHistoryConsistency.countMismatches() }) }
    // V1.9.399 (REL-10) -- report-only journal checks (counts, never ids); never blocks the start.
    runCatching {
        transaction {
            JournalConsistency.warnIfInconsistent(
                unbalanced = JournalConsistency.countUnbalancedPostedEntries(),
                nonPositive = JournalConsistency.countNonPositivePostings(),
            )
        }
    }
    val server = lapisEmbeddedServer(module = Application::module)
    // V1.9.390 (REL-08): the pool is closed here, after the application (and every poller) has stopped -- never in module(), whose pool is a
    // JVM singleton shared by thousands of test applications.
    server.monitor.subscribe(ApplicationStopped) { DatabaseConfig.closePool() }
    server.start(wait = true)
}

private val applicationLogger = KotlinLogging.logger {}

/** V1.9.390: time the mail queue gets to drain on shutdown (see [BackgroundTasks]). */
private val DEFAULT_MAIL_DRAIN_LIMIT = 8.seconds

fun Application.module() = module(aiConfig = AiConfig.load(), mcpConfig = McpConfig.load(), memberMapConfig = MemberMapConfig.load())

/**
 * The real module body. [aiConfig] is a parameter (production always passes [AiConfig.load]) so
 * tests can start the application with an explicit AI configuration without touching process-wide
 * environment variables -- the kill-switch/registration tests depend on that. [mcpConfig] (Welle
 * V1.8.1) follows the identical pattern, defaulted to [McpConfig.disabled] so every one of the
 * ~700 pre-existing `module(aiConfig = ...)` test call sites keeps compiling and running with MCP
 * off, unchanged.
 */
internal fun Application.module(
    aiConfig: AiConfig,
    mcpConfig: McpConfig = McpConfig.disabled(),
    // Welle V1.9.5 "Vorstands-Karte" -- same "explicit parameter with a production-safe default"
    // pattern as [aiConfig]/[mcpConfig] above, so every pre-existing `module(aiConfig = ...)` test
    // call site keeps compiling unchanged, with the map feature simply unconfigured/off.
    memberMapConfig: MemberMapConfig = MemberMapConfig.notConfigured(),
    postalCodeCentroids: PostalCodeCentroidIndex? = PostalCodeCentroidIndex.bundled,
    // Welle V1.9.9 "Ortssuche" -- same "explicit parameter with a production-safe default" pattern as
    // [postalCodeCentroids] just above.
    placeSearchIndex: PlaceSearchIndex? = PlaceSearchIndex.bundled,
    // Welle V1.9.342 "Uebersetzung oeffentlicher Inhalte" -- an explicit parameter so tests can set it; the default reads the environment (off unless
    // LAPIS_TRANSLATE_* is complete), exactly what production gets from the zero-argument entry point above.
    translateConfig: TranslateConfig = TranslateConfig.load(),
) {
    // Idempotent (see DatabaseConfig/DevSeedData KDoc) — safe to call again here so that
    // ApplicationTest's `testApplication { application { module() } }` also gets a migrated,
    // seeded H2 database without needing its own main()/DB bootstrap.
    DatabaseConfig.connect()
    DevSeedData.seedIfEmpty()

    // V1.9.390 (REL-08): the one coordinator that stops, joins and drains everything running in the background. Its ApplicationStopping hook is
    // deliberately the FIRST subscription of this module (Ktor raises handlers in subscription order), so pollers are quiet before any
    // later hook closes the things they use.
    val backgroundTasks = BackgroundTasks()
    attributes.put(BackgroundTasksKey, backgroundTasks)
    monitor.subscribe(ApplicationStopping) { backgroundTasks.stopAll() }
    val databaseProbe = DatabaseProbe(dataSource = { DatabaseConfig.applicationDataSource() })
    backgroundTasks.afterStop(name = "databaseProbe") { databaseProbe.close() }
    val healthCheck = HealthCheck(db = databaseProbe, pollers = { backgroundTasks.liveness() })

    val documentStorageRoot = File(SecretEnv.get("LAPIS_DOCUMENT_STORAGE_ROOT") ?: "build/document-storage")
    documentStorageRoot.mkdirs()
    // V1.9.263: one shared limiter for the ADMIN storage-space RPC (DocumentService is rebuilt per call).
    val documentStorageSpaceReader =
        DocumentStorageSpaceReader(
            root = documentStorageRoot,
            rateLimiter = FederationInboxRateLimiter(maxRequests = DocumentStorageSpaceReader.MAX_CALLS, window = 1.minutes),
        )

    // V1.9.276: one shared limiter for the dashboard card "Heute" RPC (MemberAnniversaryService is rebuilt per call).
    val memberAnniversaryTodayLimiter =
        FederationInboxRateLimiter(maxRequests = MemberAnniversaryService.TODAY_MAX_CALLS, window = 1.minutes)

    // Welle "Veranstaltungs-Titelbild" (Event Cover Image) -- reuses documentStorageRoot's
    // durable-volume guarantee with an "event-covers/" subdirectory as the default, same pattern
    // "travel-expenses/" (`registerTravelExpenseReceiptRoutes`) already establishes: logically a
    // separate code path (no document access-control model applies, no per-document UUID folder
    // structure), but physically on the SAME durable volume `deploy/example/docker-compose.yml`
    // already mounts -- avoids adding a brand-new Docker volume just for this feature. See
    // `EventCoverStorage` KDoc.
    val eventCoverStorageRoot =
        File(SecretEnv.get("LAPIS_EVENT_COVER_STORAGE_ROOT") ?: documentStorageRoot.resolve("event-covers").path)
    val eventCoverStorage = EventCoverStorage(eventCoverStorageRoot)

    // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- exact mirror of eventCoverStorage
    // above: same durable volume as documentStorageRoot, own "article-covers/" subdirectory, own
    // env override. Reuses EventCoverStorage/EventCoverImageProcessor 1:1, see ArticleCoverPolicy
    // KDoc "kein Neubau".
    val articleCoverStorageRoot =
        File(SecretEnv.get("LAPIS_ARTICLE_COVER_STORAGE_ROOT") ?: documentStorageRoot.resolve("article-covers").path)
    val articleCoverStorage = EventCoverStorage(articleCoverStorageRoot)

    // Welle V1.9.19 "Mitglieder-Foto" -- same durable volume as documentStorageRoot (already mounted
    // on every real instance, so no compose change), own "member-photos/" subdirectory, own env
    // override LAPIS_MEMBER_PHOTO_STORAGE_ROOT. MemberPhotoStorage.fromEnvironment() is the ONLY
    // place that derives this root -- the DSGVO contributor calls the same function.
    val memberPhotoStorage = MemberPhotoStorage.fromEnvironment()

    // Welle V1.9.20 "Öffentliche Seiten" -- regional chapter crest images. Same durable volume as
    // documentStorageRoot, own "chapter-crests/" subdirectory, own env override
    // LAPIS_CHAPTER_CREST_STORAGE_ROOT. Uses ChapterCrestStorage (same semantics as EventCoverStorage, plus
    // the .svg extension of V1.9.21); file name = server UUID + fixed format enum, never client input.
    val chapterCrestStorageRoot =
        File(SecretEnv.get("LAPIS_CHAPTER_CREST_STORAGE_ROOT") ?: documentStorageRoot.resolve("chapter-crests").path)
    val chapterCrestStorage = ChapterCrestStorage(chapterCrestStorageRoot)

    // Welle V1.9.129 "Video-Overlays" -- the admin's library of logos and frames. Same durable volume as documentStorageRoot, own
    // "video-overlays/" subdirectory, own env override LAPIS_VIDEO_OVERLAY_STORAGE_ROOT. File name = server UUID + fixed format
    // enum, never client input. Organization data: part of the admin backup (BackupAssetRoots below).
    val videoOverlayStorageRoot =
        File(SecretEnv.get("LAPIS_VIDEO_OVERLAY_STORAGE_ROOT") ?: documentStorageRoot.resolve("video-overlays").path)
    val videoOverlayStorage = VideoOverlayStorage(videoOverlayStorageRoot)

    // Welle V1.9.222 "Bildergalerie" -- the gallery pictures of crowdfunding projects and auctions. Same durable volume as
    // documentStorageRoot, own
    // "attached-images/" subdirectory, own env override LAPIS_ATTACHED_IMAGE_STORAGE_ROOT. File name = server storage_key UUID + fixed
    // format enum,
    // never client input. AttachedImageStorage.fromEnvironment is the single place the root is derived (the DSGVO contributor calls it
    // too).
    // Organization data: part of the admin backup (BackupAssetRoots below). The start sweep removes files no row points to any more.
    val attachedImageStorage = AttachedImageStorage.fromEnvironment(documentStorageRoot = documentStorageRoot)
    AttachedImageOrphanSweep.startInBackground(attachedImageStorage)

    // V0.7.3 Basis-Mehrseiten-UI: same-origin static serving of the KVision/Kotlin-JS client
    // bundle, replacing the previous "separate origin, no CORS story" gap (see lapis-client's
    // Routing.kt KDoc for why same-origin was chosen over CORS+credentials). Default path assumes
    // this process runs with `lapis-server/` as its working directory (true for
    // `./gradlew :lapis-server:run` and `./gradlew :lapis-server:test`) and the client was built via
    // `./gradlew :lapis-client:jsBrowserDistribution` (verified empirically during V0.7.3 review
    // round 1, against the pinned Kotlin Gradle Plugin version -- NOT `jsBrowserProductionWebpack`,
    // which this KDoc originally named: that task alone only emits `main.bundle.js` under
    // `lapis-client/build/kotlin-webpack/js/productionExecutable/`, WITHOUT `index.html` next to it,
    // so `staticFiles` would 404 on "/" even though the bundle exists. `jsBrowserDistribution`
    // additionally copies the processed `index.html` resource alongside the bundle into
    // `lapis-client/build/dist/js/productionExecutable/` -- the actual directory this default
    // matches. Re-verify against the actual Kotlin Gradle Plugin version if this path ever drifts.
    // Deliberately NOT eagerly validated: Route.staticFiles resolves files lazily per-request, so an
    // empty/missing directory (e.g. in a `./gradlew clean check` run that never built the client) is
    // harmless -- requests to "/" just 404 instead of breaking server startup or the test suite.
    val clientDistRoot = File(SecretEnv.get("LAPIS_CLIENT_DIST_ROOT") ?: "../lapis-client/build/dist/js/productionExecutable")
    clientDistRoot.mkdirs()

    // Welle V1.9.5 "Vorstands-Karte" -- see MemberMapConfig/PmtilesBasemap/MemberMapStartupCheck
    // KDoc. Never fail-fast (same posture as branding/SMTP): an unset/invalid/missing PMTiles file
    // degrades to `tilesAvailable = false`, the server starts either way.
    val memberMapBasemap = PmtilesBasemap(memberMapConfig.pmtilesPath)
    MemberMapStartupCheck.log(config = memberMapConfig, basemap = memberMapBasemap)

    // V1.7.1b/V1.7.2 "Keycloak als externe Benutzerverwaltung" -- loaded here, BEFORE
    // resolvedBranding/clientShell below (V1.7.2 sub-wave 2a: clientShell's lazy block needs
    // keycloakConfig.isOperational to populate BrandingHtml's pre-login `keycloakMode` payload
    // field, and Kotlin's local-variable definite-assignment analysis requires this declaration to
    // textually precede any lambda that captures it, even though the lambda itself only executes
    // later). Same "never fail-fast unless enabled-but-broken" posture as SmtpConfig/
    // SmtpStartupCheck elsewhere in this function.
    val keycloakConfig = KeycloakConfig.load()
    KeycloakStartupCheck.verifyAndLog(
        config = keycloakConfig,
        logger = applicationLogger,
        regionalChapterEnforcementEnabled = RegionalChapterEnforcementConfig.load().enabled,
    )
    // V1.9.307 external member id: loaded once, independent of Keycloak (an instance without Keycloak uses the source too); an unusable
    // combination refuses the start with a reason code. The voting policy is injected everywhere below -- never read from a global.
    val externalMemberIdConfig = ExternalMemberIdConfig.load()
    externalMemberIdConfig.verifyAndLog(logger = applicationLogger, keycloakEnabled = keycloakConfig.isOperational)
    val votingRightPolicy = externalMemberIdConfig.votingPolicy()

    // V1.2.5 White-Label-Branding -- operator-supplied web-UI title/optional logo (see BrandConfig
    // KDoc). Constructed here, right after clientDistRoot above (clientShell below needs it).
    // Deliberately NEVER fail-fast, unlike SmtpConfig/SmtpStartupCheck above -- see
    // BrandingStartupCheck KDoc "why branding is never fail-fast": broken cosmetic configuration
    // (a bad title, a missing/oversized logo file) must never stop this server from starting.
    val brandConfig = BrandConfig.load()
    val resolvedBranding = BrandingStartupCheck.resolve(config = brandConfig)

    // V1.9.216 "Themes per Datei" -- operator-supplied colour/font/radius theme from LAPIS_THEME_PATH (see ThemeStartupCheck KDoc).
    // Same never-fail-fast posture as branding: a broken theme degrades to the compiled-in default and a WARN, never an outage.
    val resolvedTheme = ThemeStartupCheck.resolve(config = ThemeConfig.load())

    // V1.9.129 -- whether the operator logo is offered as the first element of the video overlay library (PNG/WebP only), decided once.
    val videoOverlayInstanceLogo = VideoOverlayInstanceLogo.resolve(resolvedBranding)

    // V1.4.7 "Rechtstexte" -- operator-supplied Impressum/Datenschutz details (see LegalConfig
    // KDoc). Same "never fail-fast" posture as BrandConfig/BrandingStartupCheck above: broken or
    // missing legal configuration must never stop this server from starting -- the affected pages
    // render an operator-addressed notice instead (see LegalHtml).
    val legalConfig = LegalConfig.load()
    LegalStartupCheck.check(config = legalConfig)
    // Injected exactly ONCE, not per-request -- branding is process-constant for the lifetime of
    // this deployment (no restart-free hot-reload). Unlike staticFiles' own per-request file
    // resolution, a deployment whose client build appears on disk only AFTER this `by lazy` first
    // resolves would keep serving the pre-build 404 for "/" until the process restarts -- a
    // deliberate, documented divergence (V1.2.5 plan, stolperfalle 8.4), not a bug.
    // V1.4.20: the lazy value now also carries the client build id (ClientShell KDoc) -- same
    // "once per process, never per request" property, and it now also covers the (multi-MB)
    // bundle hash.
    val clientShell: ClientShell by lazy {
        ClientShell.load(
            clientDistRoot = clientDistRoot,
            branding = resolvedBranding,
            keycloakEnabled = keycloakConfig.isOperational,
            // Review fix (MINOR 3): the pre-login emergency-admin disclosure must only render when
            // this deployment can actually accept a local ADMIN login in Keycloak mode.
            emergencyAdminLoginEnabled = keycloakConfig.emergencyAdminLoginEnabled,
            theme = resolvedTheme,
        )
    }

    // V0.4.2 Letterxpress postal-mail dispatch -- see LetterxpressPostalMailProvider KDoc for the
    // sandbox/live-mode default and the "wire format not verified" disclosure. Constructed once
    // here (not per-request) with its own env-var-derived defaults, same lifecycle as
    // documentStorageRoot.
    val postalMailProvider = LetterxpressPostalMailProvider()

    // V0.6.5 Price-Oracle fuer die Anker-Bindung, V0.6.6 "Gold- und Fiat-Anker" -- constructed once
    // here (owns the pooled HTTP client AND the in-memory quote cache, see PriceOracleOrchestrator
    // KDoc "Singleton lifecycle"), same lifecycle as postalMailProvider/documentStorageRoot above.
    // Gold sources are key-gated and simply absent when their LAPIS_ORACLE_* env vars are unset
    // (OracleSourceConfig KDoc) -- a BTC-anchored deployment needs no oracle configuration at all,
    // exactly as before this wave.
    val oracleSourceConfig = OracleSourceConfig.load()
    val priceOracleOrchestrator = PriceOracleOrchestrator(sources = defaultOracleSources(config = oracleSourceConfig))
    PriceOracleStartupCheck.logSourceInventory(priceOracleOrchestrator)
    PriceOracleStartupCheck.warnIfActiveAnchorUnderprovisioned(priceOracleOrchestrator)
    // V1.9.327: where "a snapshot from before V171" ends -- read once, after Flyway ran; a failure falls back to "no legacy snapshot".
    RawValuesCutoffHolder.current = FlywayRawValuesCutoff.load()

    // V0.7.1 Authentifizierung -- constructed once here (owns the per-instance in-memory failure
    // map, see LoginRateLimiter KDoc "Known scope-cut"), same lifecycle as the other singletons
    // above. cookieSecure is `true` (Secure cookie attribute set) unless explicitly opted out via
    // LAPIS_COOKIE_SECURE=false -- ONLY for local plaintext-HTTP dev, see registerAuthRoutes KDoc
    // "Cookie transport".
    val loginRateLimiter = LoginRateLimiter()
    // V1.9.389 (SEC-05): per-email token bucket and the bcrypt concurrency cap, same lifecycle as loginRateLimiter.
    val loginEmailThrottle = LoginEmailThrottle()
    val loginBcryptGate = BcryptGate()
    val cookieSecure = SecretEnv.get("LAPIS_COOKIE_SECURE")?.equals("false", ignoreCase = true) != true

    // V1.7.1b "Keycloak als externe Benutzerverwaltung -- Server-Kern" -- optional, DEFAULT OFF
    // (see KeycloakConfig KDoc). keycloakConfig itself is now loaded earlier, right after
    // clientDistRoot above (see that block's own comment for why) -- only the metadata/rate-limiter
    // construction stays here. keycloakStartRateLimiter is a SEPARATE, independent instance from
    // loginRateLimiter -- see registerKeycloakAuthRoutes KDoc "start" handler.
    // Review finding 1 fix: `recordFailure` is now only called from `/callback` on a genuine
    // rejection (never on every `/start` page load, see that handler's own comment) -- so the
    // budget below can go back to matching a real failed-attempt limiter's risk profile instead of
    // needing headroom for ordinary retraffic. Kept a bit higher than the plain password-login
    // limiter's default (5/15min) anyway, matching `mobileWebviewSessionFailureLimiter`'s reasoning:
    // a shared client IP (party office, carrier NAT/CGNAT) can plausibly produce several distinct
    // members' failed logins within the same 15-minute window.
    val keycloakMetadata = KeycloakOidcMetadata(config = keycloakConfig)
    val keycloakStartRateLimiter = LoginRateLimiter(maxFailures = 20, window = 15.minutes)
    // Security-audit fix (MAJOR 2b): a SEPARATE, independent instance from
    // keycloakStartRateLimiter -- see registerKeycloakAuthRoutes KDoc "startFloodLimiter". Counts
    // EVERY /start request (not just failures), same FederationInboxRateLimiter idiom the public
    // federation inbox already uses.
    val keycloakStartFloodLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.2.3 Echter SMTP-Versand -- EIN Transport für BEIDE Mailer (Passwort-Reset + FRIEND-
    // E-Mail-Verifizierung), siehe SmtpConfig KDoc. Ohne LAPIS_SMTP_*-Env-Vars fällt der
    // Transport auf NoOpMailTransport zurück (loggt, sendet nicht, blockiert den Start nicht) --
    // dieselbe graceful-degradation-Haltung wie OracleSourceConfig/LetterxpressPostalMailProvider.
    // SmtpStartupCheck.verifyAndLog wirft IllegalStateException bei einer unvollständigen
    // Konfiguration -- siehe dessen KDoc "Fail-fast or only loud".
    val mailProviderState = MailProviderConfig.load()
    MailStartupCheck.verifyAndLog(mailProviderState)
    val mailTransport: MailTransport = createMailTransport(state = mailProviderState)
    // V1.2.3 Design-Review -- the white-label sender identity every rendered mail needs (see
    // MailBranding KDoc). Configured (SMTP or SendGrid): derived from the operator's own LAPIS_SMTP_FROM_NAME/
    // LAPIS_SMTP_REPLY_TO (both providers share them). NotConfigured/Incomplete (Incomplete never reaches here --
    // MailStartupCheck.verifyAndLog above already threw): MailBranding.notConfigured() applies,
    // which NoOpMailTransport is the only consumer of (logs a subject line, sends nothing).
    val mailBranding =
        mailProviderState.sender?.let { MailBranding(fromDisplayName = it.fromDisplayName, replyTo = it.replyTo) }
            ?: MailBranding.notConfigured()
    // Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) -- exact mirror of the
    // SmtpConfig/SmtpStartupCheck wiring above: PspStartupCheck.verifyAndLog throws
    // IllegalStateException for an Incomplete configuration (fail-fast, same "opt-in via ANY
    // LAPIS_STRIPE_* variable" reasoning). checkoutClient stays null when pspConfigState is
    // NotConfigured/Incomplete -- PaymentGatewayService.requirePaymentGatewayUsable() rejects every
    // checkout-creation call before it would ever be needed in that state.
    val pspConfigState = PspConfig.load()
    PspStartupCheck.verifyAndLog(pspConfigState)
    val checkoutClient: PspCheckoutGateway? =
        when (pspConfigState) {
            is PspConfigState.Configured -> StripeCheckoutClient(pspConfig = pspConfigState.config)
            else -> null
        }
    // Welle V1.2.8b "PayPal-Anbindung" (GitHub Issue #6) -- exact mirror of the PspConfig/
    // PspStartupCheck pair above, for PayPal.
    val paypalConfigState = PaypalConfig.load()
    PaypalStartupCheck.verifyAndLog(paypalConfigState)
    val paypalOrdersClient: PaypalOrdersClient? =
        (paypalConfigState as? PaypalConfigState.Configured)?.let { PaypalOrdersClient(config = it.config) }
    // The shared gateway map every checkout-creation call site now depends on instead of a single
    // Stripe-only field -- ONE instance per configured provider, constructed once here and shared,
    // same "never per-request" discipline oracleHttpClient() establishes.
    val pspGateways: Map<PaymentProvider, PspCheckoutGateway> =
        listOfNotNull(checkoutClient, paypalOrdersClient).associateBy { it.provider }
    // Own instance, own tuning -- same discipline as dunningPreviewRateLimiter/sepaMandateWriteRateLimiter
    // below. Security audit finding (Welle V1.2.8, MINOR) -- tightened from a prior 120/min: that
    // budget was sized for genuine Stripe delivery bursts, but MISSING_SIGNATURE and failed-signature
    // deliveries (steps 5/6 below) are UNauthenticated and still write a `psp_webhook_event` row each
    // (see PspWebhookRoutes.kt class KDoc "Writes exactly one ... row for every branch from step 4
    // onward") -- so this limiter is the ONLY bound on that table's growth from unauthenticated
    // traffic, not merely a burst-smoothing knob. Stripe delivers from a small, well-known set of
    // source IPs (https://docs.stripe.com/ips#webhook-notifications), so 20/min/IP comfortably covers
    // genuine bursts (a checkout completing plus any immediately-following unrelated event) while
    // meaningfully bounding a single-IP flood; per-IP keying (see rateLimitKeyFor below) means it does
    // NOT bound a multi-IP flood -- see that file's own KDoc for the accepted-risk framing.
    val pspWebhookRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    // Welle V1.2.8b -- PayPal gets its OWN limiter instance rather than sharing pspWebhookRateLimiter:
    // this limiter bounds the OUTBOUND verify-webhook-signature API calls this server itself makes to
    // PayPal (see PaypalWebhookRoutes KDoc decision §1.1), not merely psp_webhook_event row growth --
    // PayPal delivers webhooks from a far wider, undocumented IP range than Stripe's small documented
    // set, so a 20/min/IP budget here bounds a single-IP flood the same way, without conflating the
    // two providers' very different delivery-network shapes under one counter.
    val paypalWebhookRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    // Security audit finding (Welle V1.2.8, MAJOR) -- createDonationCheckout/createContributionCheckout
    // both call out to Stripe's live API; unlike the SEPA/dunning writes above, this class had NO
    // limiter at all, so a single low-privilege member could loop createDonationCheckout and exhaust
    // Stripe's write quota for everyone. Same per-member "member:$memberId" keying and 10/min budget
    // as sepaMandateWriteRateLimiter -- checkout creation is a rare, deliberate action, not a
    // high-frequency read.
    val paymentCheckoutCreateRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Welle V1.9.81 -- hourly send budget + durable, encrypted outbox for system mails. The decision matrix (SMTP / budget /
    // LAPIS_SECRET_ENCRYPTION_KEY) lives in MailOutboxConfig.load; a combination that cannot work fails the startup.
    val mailBudgetConfig = MailBudgetConfig.load()
    val mailBudgetStore = MailBudgetStore((mailBudgetConfig as? MailBudgetConfig.Enabled))
    val mailOutboxSetup =
        MailOutboxConfig.load(
            mailConfigured = mailProviderState.isConfigured,
            budgetEnabled = mailBudgetConfig is MailBudgetConfig.Enabled,
        )
    val mailOutbox: MailOutbox? =
        mailOutboxSetup?.let { setup ->
            MailOutboxPersonalData.install(setup.lookupHasher)
            MailOutbox(
                secretBox = setup.secretBox,
                lookupHasher = setup.lookupHasher,
                budget = mailBudgetStore,
                transport = mailTransport,
            )
        }
    if (mailOutbox == null) {
        // No outbox: rows an earlier run left open can never be delivered -- close them (payload erased) so the data-subject paths
        // never see an open row.
        MailOutboxPersonalData.install(null)
        val orphaned = MailOutbox.closeOrphanedRows(DbClock.nowLocalDateTime())
        if (orphaned >
            0
        ) {
            applicationLogger.warn {
                "Closed $orphaned orphaned mail outbox row(s) as FAILED/OUTBOX_DISABLED (no durable queue configured)"
            }
        }
    }
    val mailDispatcher = MailDispatcher(transport = mailTransport, outbox = mailOutbox)
    mailOutbox?.start()
    // Bind mailDispatcher's dedicated CoroutineScope to Ktor's own lifecycle -- without this hook
    // the scope is never cancelled deliberately (see MailDispatcher KDoc "Lifecycle"), which lets
    // its worker coroutines and any in-flight/queued sends dangle past shutdown instead of being
    // torn down together with the rest of the application (see MailDispatcher.shutdown KDoc).
    // (V1.9.361: registered together with the bulk worker's shutdown below, so the SendGrid HTTP client is closed only AFTER both.)

    // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- author-facing review-decision
    // notifications (approve/reject/unpublish), fire-and-forget over mailDispatcher, same "smtp
    // NotConfigured -> skip and log, never enqueue" posture SmtpArticleReviewNotificationMailer's
    // own KDoc documents (Q3: kept plaintext+HTML, sender stays mailBranding.fromDisplayName).
    val tenderPayoutNotificationMailer: TenderPayoutNotificationMailer =
        SmtpTenderPayoutNotificationMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailConfigured = mailProviderState.isConfigured,
            brandTitle = resolvedBranding.title,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    val meetingInvitationReminderMailer: MeetingInvitationReminderMailer =
        SmtpMeetingInvitationReminderMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailConfigured = mailProviderState.isConfigured,
            brandTitle = resolvedBranding.title,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    val articleReviewNotificationMailer: ArticleReviewNotificationMailer =
        SmtpArticleReviewNotificationMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailConfigured = mailProviderState.isConfigured,
            brandTitle = resolvedBranding.title,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )

    // Welle V1.9.7 "SuperMailer" -- LAPIS_MAILING_DELIVERY (default "log"), fail-fast on an
    // unrecognized value (MailingDeliveryConfig.load) or on "smtp" without real SMTP configured
    // (mirrors the SmtpConfig/SmtpStartupCheck "opt-in but broken must never silently degrade"
    // posture above -- an operator who asked for real bulk mail delivery must never silently get
    // LOG-mode behaviour instead).
    val mailingDeliveryMode = MailingDeliveryConfig.load()
    if (mailingDeliveryMode == MailingDeliveryMode.SMTP && !mailProviderState.isConfigured) {
        throw IllegalStateException(
            "${MailingDeliveryConfig.ENV_KEY}=smtp requires a configured mail provider " +
                "(LAPIS_SMTP_* or ${MailProviderConfig.ENV_PROVIDER}=sendgrid) -- none is set.",
        )
    }
    // Welle V1.9.15 -- HMAC key for click/open tracking tokens. Fail-fast in smtp mode without a
    // valid LAPIS_MAILING_TRACKING_KEY (MailingTrackingConfig); LOG mode falls back to an ephemeral key.
    val mailingTrackingToken = MailingTrackingToken(MailingTrackingConfig.loadKey(mode = mailingDeliveryMode))
    val mailingSendDelay = MailingDeliveryConfig.loadSendDelay()
    val mailingDeliveryWorker =
        MailingDeliveryWorker(
            transport = mailTransport,
            branding = mailBranding,
            mode = mailingDeliveryMode,
            trackingToken = mailingTrackingToken,
            baseUrl = mailBranding.publicBaseUrl.trimEnd('/'),
            sendDelay = mailingSendDelay,
            budget = mailBudgetStore,
            attachmentStorageRoot = documentStorageRoot,
        )
    // D2 (plan) -- close out anything an earlier process instance left mid-send BEFORE this
    // instance serves any request, see MailingDeliveryWorker.recoverInterrupted KDoc.
    mailingDeliveryWorker.recoverInterrupted()
    // V1.9.390 (REL-08): queued mail gets a bounded chance to leave on `docker stop` (phase 2), the transport is closed afterwards (phase 3).
    backgroundTasks.registerDrain(name = "MailDispatcher") { mailDispatcher.drain(DEFAULT_MAIL_DRAIN_LIMIT) }
    backgroundTasks.registerDrain(name = "MailingDeliveryWorker") { mailingDeliveryWorker.shutdown() }
    // V1.9.361 -- SendGridMailTransport owns an HTTP client; close it only after every sender above has stopped.
    backgroundTasks.afterStop(name = "mailTransport") { (mailTransport as? AutoCloseable)?.close() }

    // V0.7.2 Beitritts-/Registrierungs-Workflow -- constructed once here, same lifecycle as
    // loginRateLimiter above. passwordResetMailer delegates to mailDispatcher above -- a real
    // SMTP-backed send whenever LAPIS_SMTP_* is configured, an honest disclosed non-delivery stub
    // otherwise (see SmtpConfig/NoOpMailTransport KDoc).
    val registrationRateLimiter = LoginRateLimiter()
    val passwordResetRateLimiter = LoginRateLimiter()
    val passwordResetMailer: PasswordResetMailer =
        SmtpPasswordResetMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = { MailLanguageStore.loadOrDefault() })

    // V0.11.0 FRIEND self-registration -- constructed once here, same lifecycle as
    // registrationRateLimiter above. TWO SEPARATE limiter instances (failure-window +
    // hard-request-rate) on purpose: friend-signup spam must never exhaust the membership-
    // application budget (or vice versa) -- see RegistrationService constructor KDoc.
    // friendVerificationMailer uses the SAME mailDispatcher/mailTransport as passwordResetMailer
    // above (V1.2.3: one transport, two thin adapters) -- this parameter used to have a default
    // value and was never actually passed at the registerService(IRegistrationService::class)
    // call site below, silently keeping FRIEND verification mails on the No-Op stub even when a
    // real mailer existed elsewhere; the default is gone now, the compiler enforces the wiring.
    val friendRegistrationRateLimiter = LoginRateLimiter(maxFailures = 3, window = 60.minutes)
    val friendSignupIpRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 60.minutes)
    val friendEmailVerifyRateLimiter = LoginRateLimiter()
    val friendVerificationMailer: FriendVerificationMailer =
        SmtpFriendVerificationMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )

    // V1.9.118 -- "application approved / not approved" mail; same dispatcher. Without SMTP the no-op mailer reports MAIL_DISABLED.
    val membershipDecisionMailer: MembershipDecisionMailer =
        if (mailProviderState.isConfigured) {
            SmtpMembershipDecisionMailer(
                dispatcher = mailDispatcher,
                branding = mailBranding,
                mailLanguage = { MailLanguageStore.loadOrDefault() },
            )
        } else {
            NoOpMembershipDecisionMailer
        }

    // Welle V1.9.56 "E-Mail-Änderung absichern" -- `MemberService.updateMemberCoreData` no longer changes an address (the
    // address is the login identity, see EmailChangeService KDoc). The FRIEND verification mail that used to be re-sent
    // from there is now re-sent after an owner's own change (path A), guarded by the SAME two limiters as before:
    // the TARGET-side cap (per-FRIEND anti-spam, tight) and a SEPARATE, more generous ACTOR-side cap -- see the
    // Security fixes of 2026-08-27 in CHANGELOG for why a shared cap under both keys silenced legitimate callers.
    val emailChangeFriendMailTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 60.minutes)
    val emailChangeFriendMailActorRateLimiter = FederationInboxRateLimiter(maxRequests = 100, window = 60.minutes)
    // Welle V1.9.56 -- singletons (MemberEmailChangeService is rebuilt per RPC call, a per-call limiter would limit nothing):
    // at most 3 proposals per target and 20 per initiator in 24 hours, 5 wrong password attempts per member / per link in
    // 15 minutes (the per-link count additionally never decays: the fifth wrong password burns the proposal), 20 link requests per IP and hour.
    val emailChangeProposalTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 24.hours)
    val emailChangeProposalActorRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 24.hours)
    val emailChangePasswordAttemptRateLimiter = LoginRateLimiter()
    val emailChangeLinkIpRateLimiter = LoginRateLimiter(maxFailures = 20, window = 60.minutes)
    val emailChangeMailer =
        SmtpEmailChangeMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = { MailLanguageStore.loadOrDefault() })
    val emailChangeService =
        EmailChangeService(
            mailProviderState = mailProviderState,
            keycloakEnabled = keycloakConfig.enabled,
            mailer = emailChangeMailer,
            friendVerificationMailer = friendVerificationMailer,
            proposalTargetRateLimiter = emailChangeProposalTargetRateLimiter,
            proposalActorRateLimiter = emailChangeProposalActorRateLimiter,
            passwordAttemptRateLimiter = emailChangePasswordAttemptRateLimiter,
            friendMailTargetRateLimiter = emailChangeFriendMailTargetRateLimiter,
            friendMailActorRateLimiter = emailChangeFriendMailActorRateLimiter,
        )

    // Welle V1.9.57 "Admin-Peer-Schutz" -- singletons (the RPC facades are rebuilt per call, a per-call limiter would limit nothing):
    // at most 10 new four-eyes requests per requester and hour, 3 per target in 24 hours, 20 objection-link requests per IP and
    // hour, and 5 attempts at the current password per member and 15 minutes in AuthService.changePassword.
    val peerNotificationMailer =
        SmtpPeerNotificationMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    // V1.9.388 -- notices around administrator access to private data (DSGVO export of a third party, backup export/restore, step-up lock-out).
    val privateDataAccessMailer =
        SmtpPrivateDataAccessMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    val dsgvoExportRateLimits = DsgvoExportRateLimits()
    val privilegedActionActorRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 60.minutes)
    val privilegedActionTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 24.hours)
    val privilegedActionLinkIpRateLimiter = LoginRateLimiter(maxFailures = 20, window = 60.minutes)
    val changePasswordRateLimiter = LoginRateLimiter(maxFailures = 5, window = 15.minutes)
    val privilegedActionService =
        PrivilegedActionService(
            mailProviderState = mailProviderState,
            mailer = peerNotificationMailer,
            actorRateLimiter = privilegedActionActorRateLimiter,
            targetRateLimiter = privilegedActionTargetRateLimiter,
        )

    // Welle V1.4.9 "Admin-Passwort-Reset" -- TARGET-side cap for sendPasswordResetMailToMember's
    // reset-link mail (Weg 2) ONLY -- see MemberService constructor KDoc
    // "adminPasswordMailTargetRateLimiter" for the full rationale, including why it is no longer
    // shared with Weg 1's security notice (that pool is adminPasswordNotificationTargetRateLimiter
    // below). Deliberately tighter than the actor-side cap below.
    val adminPasswordMailTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 60.minutes)

    // Welle V1.4.9 -- SEPARATE actor-side cap for sendPasswordResetMailToMember (Weg 2) ONLY,
    // deliberately more generous -- see MemberService constructor KDoc
    // "adminPasswordMailActorRateLimiter" for why, including the security-fix follow-up (round 2)
    // that stopped Weg 1's security notice from consulting this same pool.
    val adminPasswordMailActorRateLimiter = FederationInboxRateLimiter(maxRequests = 50, window = 60.minutes)

    // Security fix (Welle V1.4.9 review round, MINOR) -- DEDICATED target-side pool for Weg 1's
    // password-free security notice, no longer sharing adminPasswordMailTargetRateLimiter's budget
    // with Weg 2's reset-link mail -- see MemberService constructor KDoc
    // "adminPasswordNotificationTargetRateLimiter" for the full rationale. Same cap as the pool it
    // was split from (3/60min); a SEPARATE instance is the actual fix, not a different number. Since
    // the round-2 follow-up above, this is the ONLY rate-limit check the security notice performs --
    // there is deliberately no actor-side counterpart anymore.
    val adminPasswordNotificationTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 60.minutes)

    // Welle V1.4.9 -- SAME mailDispatcher/mailBranding as passwordResetMailer/friendVerificationMailer above.
    val adminPasswordResetNotificationMailer: AdminPasswordResetNotificationMailer =
        SmtpAdminPasswordResetNotificationMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = {
            MailLanguageStore.loadOrDefault()
        })

    // V1.7.2 security-audit fix -- member-facing notice on every manual Keycloak link/unlink, see
    // KeycloakLinkNotificationMailer KDoc. SAME mailDispatcher/mailBranding as above.
    val keycloakLinkNotificationMailer: KeycloakLinkNotificationMailer =
        SmtpKeycloakLinkNotificationMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = {
            MailLanguageStore.loadOrDefault()
        })
    // Welle V1.9.73 -- Keycloak just-in-time provisioning + opt-in profile sync. Both are null while their option is off, so
    // the default behaviour is exactly the one before this wave. The notifier only mails when SMTP is configured.
    val keycloakProvisioningNotifier =
        KeycloakProvisioningNotifier(
            mailer =
                SmtpKeycloakProvisioningMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = {
                    MailLanguageStore.loadOrDefault()
                }),
            mailProviderState = mailProviderState,
        )
    val keycloakMemberProvisioner: KeycloakMemberProvisioner? =
        if (keycloakConfig.isOperational && keycloakConfig.autoProvision) {
            KeycloakMemberProvisioner(
                config = keycloakConfig,
                notifier = keycloakProvisioningNotifier,
                externalIdConfig = externalMemberIdConfig,
            )
        } else {
            null
        }
    // V1.9.307 -- the external member id claim sync; null while no claim is configured or Keycloak is not operational.
    val keycloakExternalIdSync: KeycloakExternalIdSync? =
        if (keycloakConfig.isOperational && externalMemberIdConfig.enabled && externalMemberIdConfig.claim != null) {
            KeycloakExternalIdSync(config = externalMemberIdConfig)
        } else {
            null
        }
    val keycloakProfileSync: KeycloakProfileSync? =
        if (keycloakConfig.isOperational &&
            keycloakConfig.syncProfile
        ) {
            KeycloakProfileSync(notifier = keycloakProvisioningNotifier)
        } else {
            null
        }

    // V0.8.1 Federation-Grundgerüst -- this server's own ActivityPub Actor keypair must exist from
    // first boot onward (unconditional, not LAPIS_SEED_DEMO_DATA-gated, see
    // FederationActorKeyProvisioner KDoc), and the two in-memory inbox guards are constructed once
    // here (same singleton lifecycle as loginRateLimiter/priceOracleOrchestrator above).
    FederationActorKeyProvisioner.ensureProvisioned(FederationConfig.actorUri)
    FederationConfig.warnIfNotPubliclyReachable()
    val federationInboxRateLimiter = FederationInboxRateLimiter()
    // V1.4.20 client-version hint: an idle tab polls about once per 5 minutes; every re-focus may add one
    // request per tab and minute. 120/min per IP therefore carries a NAT'd office with many idle tabs,
    // but not ~120 tabs actively switched at once -- that only yields 429s, which the client treats as
    // a failed check (backoff, no toast).
    val clientVersionRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    val federationReplayGuard = FederationReplayGuard()

    // V0.8.2 OIDC-Gastzugang-Federation -- this server's own OIDC JWS signing keypair must exist
    // from first boot onward too (unconditional, same reasoning as FederationActorKeyProvisioner
    // above, but a SEPARATE keypair for a SEPARATE cryptographic purpose). The DCR registration
    // endpoint reuses loginRateLimiter's own class (LoginRateLimiter) as a generic per-IP throttle,
    // not because it is a login-failure guard -- see registerOidcRoutes' "/register" handler KDoc.
    OidcSigningKeyProvisioner.ensureProvisioned()
    val oidcRegistrationRateLimiter = LoginRateLimiter()

    // V0.8.3 Trust-Anchor-Governance -- this server's own Trust-Anchor signing key must exist from
    // first boot onward too (unconditional, same reasoning as FederationActorKeyProvisioner/
    // OidcSigningKeyProvisioner above, but a THIRD, separate keypair for a THIRD, separate
    // cryptographic purpose). Provisioning the key does NOT itself activate the Trust Anchor role
    // -- see registerTrustAnchorRoutes KDoc "opt-in via non-empty pool".
    TrustAnchorSigningKeyProvisioner.ensureProvisioned()

    // V1.0 Videokonferenzen (Kleinsitzung), Wave 1 -- constructed once here (owns the pooled HTTP
    // client, same singleton lifecycle as postalMailProvider/priceOracleOrchestrator above).
    // Constructed unconditionally, even when ConferenceConfig.enabled is false (blank
    // livekitApiUrl/apiKey/apiSecret) -- it is simply never invoked in that case, because
    // ConferenceService's own requireConferenceEnabled gate short-circuits every LiveKit-touching
    // RPC method first (see that class's own KDoc). This keeps registerService wiring unconditional,
    // no null-checks scattered through initRpc, matching how every other optional-integration
    // provider in this block (postalMailProvider) is also always constructed regardless of whether
    // its own credentials are configured.
    val conferenceConfig = ConferenceConfig.load()
    // V1.9.389 (SEC-07): headers of the SPA shell; the full CSP is report-only unless LAPIS_CSP_ENFORCE=true.
    val shellSecurityPolicy: ShellSecurityPolicy by lazy {
        ShellCsp.build(
            livekitUrl = conferenceConfig.livekitUrl,
            scriptHashes = clientShell.inlineScriptHashes,
            enforceFull = SecretEnv.get("LAPIS_CSP_ENFORCE")?.equals("true", ignoreCase = true) == true,
        )
    }
    val liveKitAdminClient: LiveKitAdminClient =
        HttpLiveKitAdminClient(
            apiUrl = conferenceConfig.livekitApiUrl,
            apiKey = conferenceConfig.apiKey,
            apiSecret = conferenceConfig.apiSecret,
        )
    val conferenceRoomRateLimiter = LoginRateLimiter()
    // V1.5.2 -- own, deliberately GENEROUS budget for the header-authenticated WebView bridge, shared
    // with neither the login limiter nor conferenceRoomRateLimiter. Failures-only, IP-keyed, and NEVER
    // reset by a successful call (see MobileWebviewSessionRoutes.kt KDoc "Rate limiting").
    val mobileWebviewSessionFailureLimiter = LoginRateLimiter(maxFailures = 30, window = 15.minutes)
    val mobileWebviewSessionRequestLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // Audit-round-1 fix (Wave 1): createRoom's own throttle above does NOT cover
    // joinRoom/leaveRoom/listActiveRooms/getRoom/listParticipants -- each of those funnels into a
    // per-member REQUEST-rate limiter instead (never a failure-counting one, see ConferenceService
    // KDoc "Request-rate throttling beyond createRoom"), reusing FederationInboxRateLimiter's own
    // generic checkAndRecord(key) sliding window, same singleton lifecycle as conferenceRoomRateLimiter
    // above.
    val conferenceJoinRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceLeaveRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceListRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- getGuestJoinInfo's own budget,
    // NOT shared with conferenceListRateLimiter (it makes no outbound LiveKit call, see
    // ConferenceService KDoc "Request-rate throttling beyond createRoom").
    val conferenceGuestInfoRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 5 security-audit fix -- setRoomGuestAccess's own, much STRICTER
    // budget (fans out to up to conferenceConfig.maxParticipants outbound LiveKit calls plus an
    // audit write per invocation, see ConferenceService's own DEFAULT_GUEST_ACCESS_RATE_MAX KDoc).
    // Constructed here, NOT left to ConferenceService's own constructor default -- a default-argument
    // instance is minted fresh on EVERY ConferenceService(...) call (one per RPC request, see this
    // block's own file header), which would silently defeat throttling exactly like the other four
    // limiters above already document.
    val conferenceGuestAccessRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // V1.9.24 "Abstimmen im Konferenzraum" -- getRoomVotingState's OWN budget (5-s client polling +
    // throttled vote nudges; see ConferenceService's DEFAULT_ROOM_VOTING_STATE_RATE_MAX KDoc). Module
    // singleton for the same per-request-service-construction reason as every limiter above.
    val roomVotingStateRateLimiter = FederationInboxRateLimiter(maxRequests = 90, window = 1.minutes)

    // V1.9.108 "Moderation kann Mikrofone stummschalten" -- module-scoped singletons, NOT left to a service default: Kilua builds the
    // service per RPC call, so a default limiter/state would be fresh and empty on every call and silently defeat the throttling and the
    // per-person releases of a locked room. Budgets: muteAll fans out to up to max_participants LiveKit calls (1 per room per 10 s);
    // a single mute 20/min per moderator; "Bitten" 1 per room+person per 30 s; the room policy 1 per room per 5 s; the dialog's count
    // preview 30/min per moderator.
    val conferenceAudioGrantState = ConferenceAudioGrantState()
    // V1.9.282 -- the one guest per room a moderator allowed to share the screen (in memory, bound to the participant sid), and the
    // limiters of the two moderation RPCs (30/min per moderator+room, 6/min per guest, 60/min for reading the state).
    val eventGuestScreenShareGrants = EventGuestScreenShareGrants()
    val guestScreenShareRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val guestScreenShareTargetRateLimiter = FederationInboxRateLimiter(maxRequests = 6, window = 1.minutes)
    val guestScreenShareReadRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    val conferenceMuteAllRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 10.seconds)
    val conferenceMuteOneRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val conferenceRequestUnmuteRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 30.seconds)
    val conferencePolicyRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 5.seconds)
    val conferenceBroadcastViewRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)
    // V1.9.262 -- org default of the broadcast view: bulk count 10/min, bulk apply 3/min per admin (module singletons, see OrganizationSettingsService).
    val broadcastViewDefaultCountRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val broadcastViewDefaultApplyRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 1.minutes)
    val conferenceJoinLeaveSoundsRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)
    val conferenceReactionsRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)
    val conferencePauseRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val conferenceMutePreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.9.127 "Reaktionen und Handzeichen" -- the raised-hand queue is a process-wide singleton for the same reason as
    // conferenceAudioGrantState (Kilua builds the service per RPC call). Budgets: raise/lower 10/min per person+room, reading the queue
    // 30/min per person, a moderator lowering one hand 30/min per room, lowering all hands 6/min per room.
    val conferenceHandQueueState = ConferenceHandQueueState()
    // V1.9.281 -- account-less event guests raise/lower their own hand through EventGuestHands (same state, same room lock; stateless token, no RPC).
    val eventGuestHands =
        if (conferenceConfig.enabled) {
            EventGuestHands(
                config = conferenceConfig,
                liveKit = liveKitAdminClient,
                state = conferenceHandQueueState,
            )
        } else {
            null
        }
    val conferenceHandOwnRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val conferenceHandReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceHandLowerOneRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceHandLowerAllRateLimiter = FederationInboxRateLimiter(maxRequests = 6, window = 1.minutes)

    // V1.9.133 display-only conference timer -- in memory, a process-wide singleton for the same reason as the hand queue. Budgets:
    // control calls 20/min per room, reading the timer 30/min per person.
    val conferenceTimerState = ConferenceTimerState()
    val conferenceTimerControlRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val conferenceTimerReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.304 room polls: one process-wide limiter per kind of call (per account), shared by every per-call service instance.
    val roomPollWriteLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val roomPollAnswerLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val roomPollStateLimiter = FederationInboxRateLimiter(maxRequests = RoomPollRules.STATE_READS_PER_MINUTE, window = 1.minutes)
    val roomPollVersionLimiter = FederationInboxRateLimiter(maxRequests = RoomPollRules.VERSION_READS_PER_MINUTE, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- same "constructed here, NOT left to the
    // service's own constructor default" reasoning as conferenceGuestAccessRateLimiter above (the
    // registerService factory lambda below constructs a brand-new ConferenceBreakoutService on
    // EVERY RPC call, so relying on constructor defaults would silently give every request a fresh,
    // empty-state limiter). Budgets/window values match ConferenceBreakoutService's own
    // DEFAULT_CREATE_RATE_MAX/DEFAULT_ASSIGN_RATE_MAX/DEFAULT_RECALL_RATE_MAX/DEFAULT_TOKEN_RATE_MAX.
    val conferenceBreakoutCreateRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val conferenceBreakoutAssignRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val conferenceBreakoutRecallRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val conferenceBreakoutTokenRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 7 "Whiteboard" -- module-scoped singleton, NOT left to
    // ConferenceWhiteboardService's/ConferenceService's own constructor defaults: registerService's
    // factory lambda constructs a fresh service per RPC call, so a default-argument instance would
    // silently mean every commitStroke lands in its own throwaway, empty map -- see
    // ConferenceService's own `whiteboardState` KDoc and ConferenceWhiteboardService's constructor.
    // Threaded into BOTH ConferenceService (endRoom/reconcileRoomIfDue teardown) and
    // ConferenceWhiteboardService (the actual read/write surface) below -- same shared instance.
    val conferenceWhiteboardState = ConferenceWhiteboardState()
    val conferenceWhiteboardReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceWhiteboardCommitRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    val conferenceWhiteboardClearRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val conferenceWhiteboardSaveRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 8 "Geteilte Notizen" -- same module-scoped-singleton reasoning as
    // conferenceWhiteboardState immediately above (registerService's factory lambda constructs a
    // fresh service per RPC call, so a default-argument instance would silently mean every
    // commitBlockEdit lands in its own throwaway, empty map). Threaded into BOTH ConferenceService
    // (endRoom/reconcileRoomIfDue teardown) and ConferenceNotesService (the actual read/write
    // surface) below -- same shared instance.
    val conferenceNotesState = ConferenceNotesState()
    val conferenceNotesReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceNotesCreateRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val conferenceNotesEditRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    val conferenceNotesDeleteRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val conferenceNotesSaveRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // Welle V1.9.4 "private Hintergrundbild-Uploads für Videokonferenzen" -- 10 uploads/hour/member
    // (deliberately narrower window than most limiters here, matching the plan's own choice), plus
    // a server-wide cap on CONCURRENT image decodes (decompression-bomb / CPU-DoS defense-in-depth,
    // independent of the rate limiter -- see ConferenceBackgroundImageProcessor KDoc).
    val conferenceBackgroundUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 60.minutes)
    val conferenceBackgroundDecodeSemaphore = Semaphore(permits = 2)

    // Welle V1.9.61 "Begegnungsraum" -- module-scoped singletons, NOT left to EncounterSpaceService's constructor: registerService's
    // factory lambda constructs a fresh service per RPC call, so any limiter or moderation state created per construction would be
    // empty on every request (the EncounterSpaceService constructor therefore has no defaults for them). The in-memory moderation state
    // (blocked / silenced people of a running session) is shared with the EncounterSpacePoller started further below.
    val encounterModerationState = EncounterModerationState()
    // V1.9.95: the in-memory blessing throttle (room id -> last instant, nothing else); shared with the poller.
    val encounterBlessingState = EncounterBlessingState()
    // V1.9.96: the bell throttle (same shape, deliberately separate from the blessing).
    val encounterBellState = EncounterBellState()
    // V1.9.138: the temporary floor of an encounter session (memory only, never persisted); shared with the poller and the enforcer.
    val encounterFloorState = EncounterFloorState()
    // V1.9.79: the in-memory seat plan of the running sessions (never persisted, see EncounterSeatState); shared with the poller.
    val encounterSeatState = EncounterSeatState()
    // V1.9.166: the in-memory grid map positions (never persisted, see EncounterMapState); shared with the poller and the broadcaster.
    val encounterMapState = EncounterMapState()
    // V1.9.80: the in-memory table plan (who sits at which table, which LiveKit room carries which table); shared with the poller and the reconciler.
    val encounterTableState = EncounterTableState()
    // V1.9.362: proximity audio ("Hoeren in der Naehe") -- instance switch (default OFF), memory-only state, planner, coordinator. Nothing is persisted.
    val encounterProximityConfig = EncounterProximityConfig.load()
    val encounterProximityState = EncounterProximityState()
    // V1.9.365: instance switch of the voluntary video bubble at tables (default OFF, only the exact value true switches it on).
    val encounterVideoBubbleConfig = EncounterVideoBubbleConfig.load()
    // V1.9.366: knocking at occupied tables. Memory-only state, four anonymous counters and the throttles (no instance switch: the room option
    // alone decides, it protects privacy and carries no media). A singleton, never per request.
    val encounterKnockState = EncounterKnockState()
    val encounterKnockStats = EncounterKnockStats()
    val encounterKnockRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 2.seconds)
    val encounterKnockStateRateLimiter = FederationInboxRateLimiter(maxRequests = 4, window = 1.seconds)
    // V1.9.363: aggregated counters (numbers only, memory only) and the announcer that tells the clients about the state.
    val encounterProximityStats = EncounterProximityStats()
    val encounterProximityCoordinator =
        EncounterProximityCoordinator(
            liveKit = liveKitAdminClient,
            mapState = encounterMapState,
            tableState = encounterTableState,
            moderationState = encounterModerationState,
            proximityState = encounterProximityState,
            planner = EncounterProximityPlanner(monoMs = { System.nanoTime() / 1_000_000L }),
            liveKitEnabled = conferenceConfig.enabled,
            instanceEnabled = encounterProximityConfig.enabled,
            stats = encounterProximityStats,
            announcer = EncounterProximityAnnouncer(liveKit = liveKitAdminClient, mapState = encounterMapState),
        )
    val encounterProximityTokenRateLimiter = FederationInboxRateLimiter(maxRequests = 6, window = 1.minutes)

    // Welle V1.9.76 -- the anonymous entry notice for office holders: ONE notifier (its in-memory state must outlive a request) with its
    // own flush ticker. mailDispatcher is defined far above; with SMTP unconfigured the mailer is disabled and the notifier does no work.
    val encounterEntryNotifier =
        EncounterEntryNotifier(
            state = EncounterEntryNoticeState(),
            mailer =
                SmtpEncounterEntryNoticeMailer(
                    dispatcher = mailDispatcher,
                    branding = mailBranding,
                    mailConfigured = mailProviderState.isConfigured,
                    mailLanguage = { MailLanguageStore.loadOrDefault() },
                ),
        )
    encounterEntryNotifier.start()
    // V1.9.125 "Mitfahrten" -- ONE set of long-lived collaborators (rate-limit windows, invitee tokens, mail notifier): a request-scoped
    // service instance must not own state that has to outlive the request.
    val carpoolDeps =
        CarpoolDeps(
            notifier =
                CarpoolNotifier(
                    SmtpCarpoolNoticeMailer(
                        dispatcher = mailDispatcher,
                        branding = mailBranding,
                        mailConfigured = mailProviderState.isConfigured,
                        mailLanguage = { MailLanguageStore.loadOrDefault() },
                    ),
                ),
        )
    backgroundTasks.register(encounterEntryNotifier.managed)
    val encounterListRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    val encounterEnterRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val encounterLeaveRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val encounterOpenCloseRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val encounterModerationRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val encounterConfigRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // V1.9.79: at most one seat change per second and member (a distinct limiter: selectSeat maps a throttle to ServiceBusyException).
    val encounterSeatRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 1.seconds)
    // V1.9.80: sitting down / leaving a table: 1 per 2 s. A rotation makes everybody at the table ask for a new token at once: 20 per minute.
    val encounterTableRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)
    val encounterTableTokenRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    // V1.9.138: floor grant/extend/end -- 30 per minute AND at most one per second per caller; the floor state read has its own budget.
    val encounterFloorRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val encounterFloorBurstRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 1.seconds)
    val encounterFloorStateRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.166: grid map -- entering / reading the snapshot: 1 per 2 s; steps: an outer flood brake of 600 per minute (the pace limit itself is the token bucket in the state).
    val encounterMapEnterRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)
    val encounterMapMoveRateLimiter = FederationInboxRateLimiter(maxRequests = 600, window = 1.minutes)
    val encounterMapSnapshotRateLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 2.seconds)

    // V1.0 Videokonferenzen (Kleinsitzung), Wave 2 "Aufzeichnung" -- ConferenceRecordingConfig.load()
    // is pure string parsing (no I/O, see that class's own KDoc), so it is safe to call
    // unconditionally here regardless of whether LAPIS_RECORDING_ENABLED is set, same posture
    // conferenceConfig above already establishes. The ffmpeg availability probe, by contrast, IS
    // real I/O (spawns a process) -- run exactly ONCE here at startup (never per-RPC-call, see
    // ConferenceRecordingConfig.probeFfmpegAvailable KDoc) and its result is threaded into every
    // ConferenceRecordingService construction below via the constructor's ffmpegAvailable
    // parameter, not re-probed per request. Degrades honestly (WARN-logged, ffmpegAvailable=false)
    // rather than crashing server startup -- a deployment may legitimately want conferencing
    // without recording.
    val conferenceRecordingConfig = ConferenceRecordingConfig.load()
    val ffmpegAvailable = ConferenceRecordingConfig.probeFfmpegAvailable(conferenceRecordingConfig.ffmpegPath)

    // V1.0 Wave 2 "Aufzeichnung", poller/composition/storage step -- RecordingPoller is the ONLY
    // thing that ever calls a LiveKitEgressClient Twirp method or runs ffmpeg (see that class's own
    // KDoc "Mechanism"). Constructed unconditionally (same "cheap to construct, gated on use"
    // posture as liveKitAdminClient above) but `.start()` is only called when
    // conferenceRecordingConfig.enabled holds -- a deployment with recording disabled must never
    // spawn the poll loop at all, not even one that immediately no-ops every tick.
    val liveKitEgressClient: LiveKitEgressClient =
        HttpLiveKitEgressClient(
            apiUrl = conferenceConfig.livekitApiUrl,
            apiKey = conferenceConfig.apiKey,
            apiSecret = conferenceConfig.apiSecret,
        )
    // A/V-sync fix (2026-09-27): ffprobe measures each raw track file's real media duration (diagnostic) and, since V1.9.109, the
    // stretches in which a track carries data (the layout of the recording follows them) and the finished file (verification). Lives
    // in the same Debian `ffmpeg` package as the composer's binary (Dockerfile), derived from the same path unless LAPIS_FFPROBE_PATH
    // says otherwise.
    val recordingMediaProber: RecordingMediaProber = FfprobeMediaProber(ffprobePath = conferenceRecordingConfig.ffprobePath)
    val recordingComposer: RecordingComposer =
        FfmpegSegmentedComposer(
            ffmpegPath = conferenceRecordingConfig.ffmpegPath,
            timeoutMinutes = conferenceRecordingConfig.composeTimeoutMinutes,
            prober = recordingMediaProber,
        )
    val recordingRetryRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val recordingRecomputeRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val recordingPoller =
        RecordingPoller(
            liveKitAdminClient = liveKitAdminClient,
            liveKitEgressClient = liveKitEgressClient,
            recordingConfig = conferenceRecordingConfig,
            documentStorageRoot = documentStorageRoot,
            composer = recordingComposer,
            prober = recordingMediaProber,
            // V1.9.110: finds the camera-off stretches (black pictures) of per-person files; only used in the opt-in participant mode.
            blankDetector = FfmpegBlankVideoDetector(ffmpegPath = conferenceRecordingConfig.ffmpegPath),
            // V1.9.115: loudness of the microphones for the speaker timeline (only used for recordings with the "speaker large" view).
            speechAnalyzer =
                FfmpegSpeechActivityAnalyzer(
                    ffmpegPath = conferenceRecordingConfig.ffmpegPath,
                    timeoutSeconds = (conferenceRecordingConfig.composeTimeoutMinutes * 60L).coerceIn(60L, 1800L),
                ),
        )
    if (conferenceRecordingConfig.enabled) {
        // V1.9.110: the mode (track/participant) is the one setting an operator must be able to read off the log (staging runbook);
        // the config holds no secret (see ConferenceRecordingConfig.toString).
        applicationLogger.info { "Conference recording enabled: $conferenceRecordingConfig" }
        recordingPoller.start()
        backgroundTasks.register(recordingPoller.managed)
    }

    // V1.9.143 "Kanzel-Aufzeichnung" -- the engine of the optional recording of the pulpit of an encounter room (module singleton: its in-memory state
    // must not be recreated per request). It is the only caller of startParticipantFileEgress besides RecordingPoller, with its own egress
    // subdirectory (`pulpit/`). The clock is started whenever LiveKit is configured, even with the recording service off, so that a leftover
    // banner is cleared after a restart; with the recording service off it only does that.
    PulpitRecordingDocuments.useStorageRoot(documentStorageRoot)
    val pulpitRecordingState = PulpitRecordingState()
    val pulpitRecordingCoordinator =
        PulpitRecordingCoordinator(
            liveKitAdminClient = liveKitAdminClient,
            liveKitEgressClient = liveKitEgressClient,
            recordingConfig = conferenceRecordingConfig,
            liveKitEnabled = conferenceConfig.enabled,
            state = pulpitRecordingState,
            floorState = encounterFloorState,
            documentStorageRoot = documentStorageRoot,
            prober = recordingMediaProber,
        )
    pulpitRecordingCoordinator.start()
    backgroundTasks.register(pulpitRecordingCoordinator.managed)
    val pulpitRecordingControlRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val pulpitRecordingReadRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // V1.0 Videokonferenzen (Kleinsitzung), Wave 3 "Externes Streaming" -- ConferenceStreamingConfig
    // .load() is pure string parsing (same "safe to call unconditionally" posture
    // conferenceConfig/conferenceRecordingConfig above already establish) EXCEPT it fail-fasts
    // (IllegalStateException) if LAPIS_STREAMING_ENABLED=true but LAPIS_SECRET_ENCRYPTION_KEY is
    // missing/invalid -- see that class's own KDoc "Fail-fast on the encryption key". StreamPoller
    // is the ONLY thing that ever calls a LiveKitEgressClient Twirp method for STREAMING (mirrors
    // RecordingPoller's own "sole caller" posture for recording) -- constructed unconditionally,
    // `.start()` gated on conferenceStreamingConfig.enabled, same reasoning as recordingPoller above.
    val conferenceStreamingConfig = ConferenceStreamingConfig.load()
    // V1.9.255 pause picture and music of the live stream. The supervisor owns the ffmpeg feed processes; it has NO LiveKit client (nothing from
    // the room can reach the feed). Switched off by LAPIS_STREAM_PAUSE_FEED_ENABLED=false (default on), and automatically when streaming or ffmpeg
    // is missing. It is wired BEFORE the poller and the coordinator, which read PauseFeeds.current at construction.
    val pauseMediaStore =
        PauseMediaStore(
            root = File(SecretEnv.get("LAPIS_PAUSE_MEDIA_STORAGE_ROOT") ?: documentStorageRoot.resolve("conference-pause-media").path),
            feedsRunning = { PauseFeeds.current.anyRunning() },
        )
    val pauseFeedTlsArgs = PauseFeedSupervisor.tlsVerifyArgsIfAvailable()
    val pauseFeedEnabled =
        conferenceStreamingConfig.enabled &&
            ffmpegAvailable &&
            SecretEnv.get("LAPIS_STREAM_PAUSE_FEED_ENABLED")?.trim()?.lowercase() != "false"
    val pauseFeedSupervisor =
        PauseFeedSupervisor(
            launcher = FfmpegPauseFeedLauncher(ffmpegPath = conferenceRecordingConfig.ffmpegPath),
            media = pauseMediaStore,
            targetPolicy = PauseFeedTargetPolicy(allowRtmps = pauseFeedTlsArgs.isNotEmpty()),
            dataSource = DbPauseFeedDataSource(conferenceStreamingConfig),
            enabled = pauseFeedEnabled,
            tlsVerifyArgs = pauseFeedTlsArgs,
            onStateChanged = { roomId ->
                // Wakes every client of the room to re-read the stream DTO (the banner line follows the feed state). Best effort.
                val roomName =
                    transaction {
                        ConferenceRoomTable.selectAll().where { ConferenceRoomTable.id eq roomId }.singleOrNull()?.get(
                            ConferenceRoomTable.livekitRoomName,
                        )
                    }
                if (roomName != null) {
                    try {
                        liveKitAdminClient.sendData(
                            room = roomName,
                            topic = CONFERENCE_MODERATION_TOPIC,
                            payload = ConferenceModerationPackets.capturePause(true),
                        )
                    } catch (e: LiveKitAdminException) {
                        applicationLogger.warn { "pause feed: the room notice could not be sent" }
                    }
                }
                EventCaptureLiveBroadcaster.notifyRoomChanged(roomId)
            },
            onFeedEnded = { pauseMediaStore.sweep() },
            scope = pollerScope("PauseFeedSupervisor"),
        )
    PauseFeeds.current = pauseFeedSupervisor
    monitor.subscribe(ApplicationStopping) { pauseFeedSupervisor.shutdown() }
    Runtime.getRuntime().addShutdownHook(Thread { pauseFeedSupervisor.shutdown() })
    if (!pauseFeedEnabled) {
        applicationLogger.info { "pause feed: off (streaming, ffmpeg or LAPIS_STREAM_PAUSE_FEED_ENABLED)" }
    }
    val pauseMusicProcessor =
        PauseMusicProcessor(
            runner = FfmpegProcessRunner(conferenceRecordingConfig.ffmpegPath),
            prober = FfprobeAudioProber(conferenceRecordingConfig.ffprobePath),
        )
    val streamPoller = StreamPoller(liveKitEgressClient = liveKitEgressClient, streamingConfig = conferenceStreamingConfig)
    // V1.9.254 pause mode: one process-wide coordinator (its rate limiter must not be recreated per RPC call). It wakes the recording poller so the
    // egresses stop at once; no new RPC service is registered (the registration order stays untouched).
    val conferenceRoomPauseCoordinator =
        ConferenceRoomPauseCoordinator(
            liveKitAdminClient = liveKitAdminClient,
            liveKitEgressClient = liveKitEgressClient,
            streamingConfig = conferenceStreamingConfig,
            rateLimiter = conferencePauseRateLimiter,
            requestRecordingTick = { recordingPoller.requestTick() },
        )
    if (conferenceStreamingConfig.enabled) {
        streamPoller.start()
        backgroundTasks.register(streamPoller.managed)
    }

    // V1.2.2 SEPA-Lastschriftmandate -- SepaConfig.load() is pure string parsing (same
    // "safe to call unconditionally" posture as conferenceConfig/conferenceStreamingConfig above)
    // and deliberately does NOT fail-fast on a missing LAPIS_SECRET_ENCRYPTION_KEY -- see that
    // class's own KDoc "Fail-fast posture deliberately DIFFERENT". SepaBatchPoller is constructed
    // unconditionally, `.start()` gated on sepaConfig.pollerEnabled, same reasoning as
    // recordingPoller/streamPoller above.
    val sepaConfig = SepaConfig.load()
    val sepaBatchPoller = SepaBatchPoller(sepaConfig = sepaConfig)
    if (sepaConfig.pollerEnabled) {
        sepaBatchPoller.start()
        backgroundTasks.register(sepaBatchPoller.managed)
    }

    // Welle "Price-Oracle-Preishistorie" -- persists an hourly snapshot per anchor. Deliberately
    // reuses the priceOracleOrchestrator SINGLETON constructed above (see PriceOracleSnapshotPoller
    // KDoc "MUST be the application's singleton instance") -- a poller-owned second orchestrator
    // would have its own cache/replay-floor state and DOUBLE the real network fan-out frequency
    // against the gold/fiat sources' free-tier quotas.
    val priceOracleSnapshotConfig = PriceOracleSnapshotConfig.load()
    val priceOracleSnapshotPoller =
        PriceOracleSnapshotPoller(orchestrator = priceOracleOrchestrator, config = priceOracleSnapshotConfig)
    if (priceOracleSnapshotConfig.enabled) {
        priceOracleSnapshotPoller.start()
    }
    backgroundTasks.register(priceOracleSnapshotPoller.managed)

    // Security Round 1 (2026-08-20, MINOR-4) -- shared, module-scoped instance for
    // SepaService.grantMandate/revokeMandate; see that class' own "Rate limiting" KDoc for why a
    // constructor-default instance would be non-functional in production.
    val sepaMandateWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Welle V1.4.5.1 "Kontoauszugs-Import (CSV/MT940)" -- reuses the SAME LAPIS_SECRET_ENCRYPTION_KEY
    // as sepaConfig (see BankStatementMatcher KDoc "R2 IBAN"); `null` (never a plaintext fallback)
    // when that key is unconfigured, exactly the same posture SepaService/ConferenceStreamingService
    // already establish for their own SecretBox instances.
    val bankStatementSecretBox: SecretBox? = sepaConfig.secretEncryptionKey?.let { SecretBox(it) }
    val bankStatementUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Welle V1.4.14 Wave 2 "FinTS/HBCI-Live-Kontoabruf" -- FinTsConfig.load() is pure string
    // parsing (same "safe to call unconditionally" posture as dunningConfig/sepaConfig above).
    // Hbci4jFinTsClient is constructed unconditionally (implements BOTH FinTsStatementFetcher and
    // FinTsSetupClient), `.start()` gated on finTsConfig.pollerEnabled, same reasoning as
    // dunningPoller/sepaBatchPoller above. Reuses the SAME bankStatementSecretBox instance as
    // BankStatementService/BankAccountService -- see FinTsPoller KDoc "secretBox == null -> No-op".
    // The setup client is wired ONLY into BankAccountService, the fetcher ONLY into finTsPoller --
    // Kays "the poller cannot even type a TAN" is true at the wiring level too, not only the type
    // level (see FinTsClient.kt KDoc "why TWO interfaces").
    val finTsConfig = FinTsConfig.load()
    val finTsClient = Hbci4jFinTsClient(config = finTsConfig)
    val finTsReauthMailer =
        SmtpFinTsReauthNotificationMailer(dispatcher = mailDispatcher, branding = mailBranding, mailLanguage = {
            MailLanguageStore.loadOrDefault()
        })
    val finTsPoller =
        FinTsPoller(
            config = finTsConfig,
            fetcher = finTsClient,
            importService = BankStatementImportService(secretBox = bankStatementSecretBox),
            secretBox = bankStatementSecretBox,
            reauthMailer = finTsReauthMailer,
        )
    if (finTsConfig.pollerEnabled) {
        finTsPoller.start()
    }
    backgroundTasks.register(finTsPoller.managed)
    // Review fix (MINOR): unlike sweepExpiredHandles' best-effort call on every begin/submitTan
    // entry, an ADMIN who opens the TAN modal and then simply abandons it (closes the tab, no
    // cancelFinTsSetup call) previously left the plaintext-credential-holding handle/worker thread
    // alive until some UNRELATED FinTS RPC happened to arrive later -- possibly never. This periodic
    // sweeper closes that gap independently of finTsConfig.pollerEnabled -- it is not part of the
    // read-only statement poller, it guards the ADMIN-facing setup dialog's own in-memory state, so
    // it always runs, same posture contributionReliefRedactionPoller.start() below establishes for
    // an always-on background job with no feature flag of its own.
    finTsClient.startHandleSweeper()
    monitor.subscribe(ApplicationStopping) { finTsClient.stopHandleSweeper() }

    // Welle V1.4.11 "Reisekostenabrechnung" -- Security-Audit fix (2026-09-12, MAJOR "kein Byte-
    // Kontingent und kein Rate-Limit"): keyed by member (see TravelExpenseReceiptRoutes), so 30/min
    // is a generous per-MEMBER budget -- a report may legitimately need up to
    // TravelExpenseAmountRules.MAX_RECEIPTS_PER_REPORT (50) receipts across a bulk-upload session,
    // while still bounding a single member's sustained flood to a small multiple of every other
    // write-capable upload route's own 10/min budget in this file.
    val travelExpenseReceiptUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.232: upload budget of the mailing-message attachment route (per member).
    val mailingAttachmentUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.233: upload and download budgets of the direct-message attachment routes (per member).
    val directMessageAttachmentUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val directMessageAttachmentDownloadRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    val motionAttachmentUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val motionAttachmentDownloadRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    // V1.9.377: upload/delete and download budgets of the agenda-item attachment routes (per member).
    val agendaAttachmentUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)
    val agendaAttachmentDownloadRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    // V1.9.199: ONE shared budget for the travel-expense contact-hint Markdown preview (the RPC service is created per call).
    val travelContactHintPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.202: budget of ITenderService.previewTenderDescription, one shared instance (the service is created per call).
    val tenderDescriptionPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // Welle V1.9.123 -- ONE limiter shared by both SEPA-credit-transfer routes (generating a payment file is a rare, deliberate action).
    val travelExpenseSepaExportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val travelExpenseSepaExport = TravelExpenseSepaExport(sepaConfig.secretEncryptionKey)

    // V1.2.7 Automatisiertes Mahnwesen -- DunningConfig.load() is pure string parsing, same
    // deliberately-non-fail-fast posture as SepaConfig (see that class' own KDoc): the feature is
    // DB-flag-gated (organization_settings.dunning_enabled), not env-var-gated. DunningPoller is
    // constructed unconditionally, `.start()` gated on dunningConfig.pollerEnabled, same reasoning
    // as sepaBatchPoller/recordingPoller/streamPoller above. Reuses the SAME postalMailProvider
    // instance as PostalMailService (documentStorageRoot already constructed above) -- see
    // DunningPoller class KDoc "Phase B".
    val dunningConfig = DunningConfig.load()
    val dunningPoller =
        DunningPoller(
            dunningConfig = dunningConfig,
            documentStorageRoot = documentStorageRoot,
            postalMailProvider = postalMailProvider,
        )
    if (dunningConfig.pollerEnabled) {
        dunningPoller.start()
    }
    backgroundTasks.register(dunningPoller.managed)
    // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" -- structurally independent poller, same
    // "constructed unconditionally, .start() gated on pollerEnabled" pattern as dunningPoller
    // above. See ReceivableDunningService KDoc for why this is NOT the same poller/domain.
    val receivableDunningConfig = ReceivableDunningConfig.load()
    val receivableDunningPoller = ReceivableDunningPoller(config = receivableDunningConfig)
    if (receivableDunningConfig.pollerEnabled) {
        receivableDunningPoller.start()
    }
    backgroundTasks.register(receivableDunningPoller.managed)
    // V1.9.372 -- meeting series: constructed unconditionally, `.start()` gated on LAPIS_MEETING_SERIES_POLLER_ENABLED (enable on exactly ONE
    // instance); the DB switch organization_settings.meeting_series_enabled is the second gate.
    val meetingSeriesRateLimiter = FederationInboxRateLimiter(maxRequests = EventSeriesLimits.WRITE_RATE_PER_MINUTE, window = 1.minutes)
    val meetingInvitationRateLimiter = FederationInboxRateLimiter(maxRequests = EventSeriesLimits.WRITE_RATE_PER_MINUTE, window = 1.minutes)
    // V1.9.378: writing methods of the invitation consent, 30 per hour and actor (DoS / audit flood).
    val invitationConsentRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes)
    val meetingSeriesConfig = MeetingSeriesConfig.load()
    // V1.9.376 -- phase E dispatches through the SAME dispatcher class the RPC service uses (own instance, same clock/base-url/language sources);
    // the mail itself is only ever sent by MeetingInvitationMailWorker.
    val automaticInvitationDispatcher =
        MeetingInvitationDispatcher(
            clock = { DbClock.nowLocalDateTime() },
            publicBaseUrl = { FederationConfig.publicBaseUrl },
            language = { MailLanguageStore.loadOrDefault() },
        )
    val meetingSeriesPoller =
        MeetingSeriesPoller(
            config = meetingSeriesConfig,
            mailer = meetingInvitationReminderMailer,
            automaticInvitation = {
                meetingId,
                today,
                ->
                automaticInvitationDispatcher.dispatchAutomatic(meetingId = meetingId, today = today)
            },
        )
    if (meetingSeriesConfig.pollerEnabled) {
        meetingSeriesPoller.start()
    }
    backgroundTasks.register(meetingSeriesPoller.managed)
    // V1.9.374 -- invitation mail worker: constructed unconditionally, `.start()` gated on LAPIS_MEETING_INVITATION_WORKER_ENABLED (enable on exactly
    // ONE instance); the DB switch organization_settings.meeting_invitation_mail_enabled (ADMIN + statute acknowledgement) is the second gate.
    val meetingInvitationMailConfig = MeetingInvitationMailConfig.load()
    val meetingInvitationMailWorker =
        MeetingInvitationMailWorker(
            config = meetingInvitationMailConfig,
            sender =
                if (mailProviderState.isConfigured && mailDispatcher.hasDurableOutbox) {
                    MailDispatcherInvitationSender(mailDispatcher)
                } else {
                    NoMailConfiguredInvitationSender
                },
        )
    if (meetingInvitationMailConfig.workerEnabled) {
        meetingInvitationMailWorker.start()
    }
    backgroundTasks.register(meetingInvitationMailWorker.managed)
    val dunningIssueRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // Security review LOW finding -- `POST /api/dunning/contributions/{id}/preview.pdf` had no rate
    // limit at all (see registerDunningRoutes' own `previewRateLimiter` KDoc). Own instance, same
    // budget shape as dunningIssueRateLimiter, because the RPC service and this raw Ktor route are
    // wired independently here.
    val dunningPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Welle V1.4.10 "Beitragsvergünstigungen" -- immer aktiv (kein Feature-Flag, keine externen
    // Secrets), siehe ContributionReliefRedactionPoller KDoc.
    // V1.9.400 -- collective receipt runs: issues what a person started; woken by signal(), otherwise once a minute (resumes after a restart).
    val collectiveReceiptRunWorker = CollectiveReceiptRunWorker(documentStorageRoot = documentStorageRoot)
    collectiveReceiptRunWorker.start()
    backgroundTasks.register(collectiveReceiptRunWorker.managed)
    val collectiveReceiptMailer: CollectiveReceiptMailer =
        SmtpCollectiveReceiptMailer(
            dispatcher = mailDispatcher,
            branding = mailBranding,
            mailConfigured = mailProviderState.isConfigured,
            brandTitle = resolvedBranding.title,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    val collectiveReceiptRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val cashAuditRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val cashAuditChainRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // Auditor reads (paging, detail clicks) get their own, wider budget; the CSV export loads a whole year and gets a narrow one.
    val cashAuditReadRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    val cashAuditExportRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes)
    val cashAuditChainProgress = CashAuditChainProgress()
    val contributionReliefRedactionPoller = ContributionReliefRedactionPoller()
    contributionReliefRedactionPoller.start()
    backgroundTasks.register(contributionReliefRedactionPoller.managed)

    // Welle V1.8.2b (MINOR-3) -- immer aktiv, unabhängig von mcpConfig (siehe
    // PostDraftRetentionPoller KDoc): bestehende Entwürfe müssen auch dann aufgeräumt werden, wenn
    // MCP nachträglich abgeschaltet wird.
    val postDraftRetentionPoller = PostDraftRetentionPoller()
    postDraftRetentionPoller.start()
    backgroundTasks.register(postDraftRetentionPoller.managed)

    // Welle V1.9.12 "Mitfahrzentrale" -- immer aktiv, gleiches Muster wie postDraftRetentionPoller:
    // ein Feed-Eintrag verschwindet schon vorher aus CarpoolService.listPostings, dieser Poller
    // räumt erst CarpoolRetention.RETENTION_DAYS_AFTER_DEPARTURE Tage später endgültig auf.
    val carpoolRetentionPoller = CarpoolRetentionPoller(intervalHours = CarpoolRetentionConfig.load())
    carpoolRetentionPoller.start()
    backgroundTasks.register(carpoolRetentionPoller.managed)
    // V1.9.297 bulletin board: marks passed notices EXPIRED and deletes closed ones 30 days after they closed (pictures after the commit).
    // The read path never relies on this (it filters on expires_at itself).
    val noticeRetentionPoller = NoticeRetentionPoller(storage = attachedImageStorage)
    noticeRetentionPoller.start()
    backgroundTasks.register(noticeRetentionPoller.managed)
    // V1.9.380 group chats: purges groups that have been dissolved for 30 days. Always on (a deletion duty), independent of the instance switch.
    val groupChatRetentionPoller = GroupChatRetentionPoller()
    groupChatRetentionPoller.start()
    backgroundTasks.register(groupChatRetentionPoller.managed)
    // V1.9.320 Fiat auctions: deletes the sealed payment details of finished/abandoned auctions (CLOSED_NO_SALE at once, COMPLETED +30 days, an
    // award that never completes +180 days). The read path also purges lazily, this poller only guarantees it for auctions nobody opens again.
    val auctionPaymentDetailsRetentionPoller = AuctionPaymentDetailsRetentionPoller()
    auctionPaymentDetailsRetentionPoller.start()
    backgroundTasks.register(auctionPaymentDetailsRetentionPoller.managed)
    // V1.9.144 member finder: hourly housekeeping (expiry, detaching, deletion, once-a-day band evaluation); idle while the instance switch is off.
    val memberFinderPoller = MemberFinderPoller()
    memberFinderPoller.start()
    backgroundTasks.register(memberFinderPoller.managed)
    // One limiter for the whole process (the service is constructed per request).
    val memberFinderRateLimiter = MemberFinderRateLimiter()
    // V1.9.224 dashboard: one cache pair and one limiter per method for the whole process (the service is constructed per request).
    val dashboardCaches = DashboardCaches()
    val dashboardSignalsRateLimiter = FederationInboxRateLimiter(maxRequests = DASHBOARD_RATE_MAX, window = 1.minutes)
    val dashboardNavCountsRateLimiter = FederationInboxRateLimiter(maxRequests = DASHBOARD_RATE_MAX, window = 1.minutes)

    // Welle V1.9.56 -- always on: expires overdue address changes, applies confirmed path B0/C changes once their 72 hour
    // warning period elapsed, purges old resolved rows. Idempotent (status guard under the member lock).
    val emailChangePoller = EmailChangePoller(service = emailChangeService)
    emailChangePoller.start()
    backgroundTasks.register(emailChangePoller.managed)

    // Welle V1.9.57 -- always on: expires overdue four-eyes requests, purges old resolved rows. Idempotent (open-status guard
    // under the member and account locks); the service also finishes a lapsed request lazily, so nothing depends on this timer.
    val privilegedActionPoller = PrivilegedActionPoller(service = privilegedActionService)
    privilegedActionPoller.start()
    backgroundTasks.register(privilegedActionPoller.managed)

    // Welle V1.9.61 "Begegnungsraum" -- the data-protection safety net of the encounter spaces (deletes orphaned presence rows, closes
    // forgotten sessions). Runs once right now (also clears leftovers of a crash), then every 60 s. Always started: its LiveKit part is
    // skipped when conferencing is not configured, the database cleanup is not.
    val encounterSpacePoller =
        EncounterSpacePoller(
            liveKitAdminClient = liveKitAdminClient,
            moderationState = encounterModerationState,
            blessingState = encounterBlessingState,
            bellState = encounterBellState,
            seatState = encounterSeatState,
            mapState = encounterMapState,
            tableState = encounterTableState,
            floorState = encounterFloorState,
            entryNotifier = encounterEntryNotifier,
            liveKitEnabled = conferenceConfig.enabled,
            proximityCoordinator = encounterProximityCoordinator,
            knockState = encounterKnockState,
            knockStats = encounterKnockStats,
        )
    encounterSpacePoller.start()
    backgroundTasks.register(encounterSpacePoller.managed)
    // V1.9.166 -- delivers the grid map packets (members only, through sendDataTo) and re-checks who may still stand on the map.
    val encounterMapBroadcaster =
        EncounterMapBroadcaster(
            liveKit = liveKitAdminClient,
            state = encounterMapState,
            liveKitEnabled = conferenceConfig.enabled,
        )
    encounterMapBroadcaster.start()
    backgroundTasks.register(encounterMapBroadcaster.managed)
    // V1.9.362 -- subscription control of the proximity audio rooms (only started when the instance switch is on).
    encounterProximityCoordinator.start()
    backgroundTasks.register(encounterProximityCoordinator.managed)
    // V1.9.138 -- the clock of the temporary floor: lets it lapse, retries a failed revoke, re-applies it after a LiveKit reconnect.
    val encounterFloorEnforcer =
        EncounterFloorEnforcer(
            liveKit = liveKitAdminClient,
            floorState = encounterFloorState,
            liveKitEnabled = conferenceConfig.enabled,
        )
    encounterFloorEnforcer.start()
    backgroundTasks.register(encounterFloorEnforcer.managed)
    // V1.9.80 -- defence in depth for the table audio rooms: deletes orphaned table rooms and rotates a table with an unexpected listener.
    val encounterTableReconciler =
        EncounterTableReconciler(
            liveKitAdminClient = liveKitAdminClient,
            tableState = encounterTableState,
            liveKitEnabled = conferenceConfig.enabled,
            moderationState = encounterModerationState,
        )
    encounterTableReconciler.start()
    backgroundTasks.register(encounterTableReconciler.managed)
    // V1.9.108 -- makes the lock of a conference room real even if LiveKit does not enforce a permission taken away from a published
    // track, and closes the stale-token reconnect gap (see ConferenceAudioPolicyReconciler KDoc).
    val conferenceAudioPolicyReconciler =
        ConferenceAudioPolicyReconciler(
            liveKitAdminClient = liveKitAdminClient,
            grants = conferenceAudioGrantState,
            screenShareGrants = eventGuestScreenShareGrants,
            liveKitEnabled = conferenceConfig.enabled,
        )
    conferenceAudioPolicyReconciler.start()
    backgroundTasks.register(conferenceAudioPolicyReconciler.managed)
    // V1.9.282 -- an event guest shares the screen only while a moderator allowed exactly this session (see EventGuestScreenShareReconciler KDoc).
    val eventGuestScreenShareReconciler =
        EventGuestScreenShareReconciler(
            liveKitAdminClient = liveKitAdminClient,
            grants = conferenceAudioGrantState,
            screenShareGrants = eventGuestScreenShareGrants,
            liveKitEnabled = conferenceConfig.enabled,
        )
    eventGuestScreenShareReconciler.start()
    backgroundTasks.register(eventGuestScreenShareReconciler.managed)
    // V1.9.127 -- drops raised hands of people who left the room (20 s grace) and tells newly arrived people the queue (see KDoc).
    val conferenceHandQueueReconciler =
        ConferenceHandQueueReconciler(
            liveKitAdminClient = liveKitAdminClient,
            state = conferenceHandQueueState,
            liveKitEnabled = conferenceConfig.enabled,
        )
    conferenceHandQueueReconciler.start()
    backgroundTasks.register(conferenceHandQueueReconciler.managed)
    // V1.9.133 -- tells people who arrive while a timer is running/paused/expired the current state (see KDoc).
    val conferenceTimerReconciler =
        ConferenceTimerReconciler(
            liveKitAdminClient = liveKitAdminClient,
            state = conferenceTimerState,
            liveKitEnabled = conferenceConfig.enabled,
        )
    conferenceTimerReconciler.start()
    backgroundTasks.register(conferenceTimerReconciler.managed)

    // Welle V1.9.15 -- erases raw mailing open/click events after MailingHtmlPolicy.RETENTION_DAYS.
    // V1.9.233 -- hourly: pending (never sent) direct-message uploads are gone after about 25 h at the latest.
    val directMessageAttachmentPendingPoller = DirectMessageAttachmentPendingPoller(storageRoot = documentStorageRoot)
    directMessageAttachmentPendingPoller.start()
    backgroundTasks.register(directMessageAttachmentPendingPoller.managed)
    val motionAttachmentPendingPoller = MotionAttachmentPendingPoller(storageRoot = documentStorageRoot)
    motionAttachmentPendingPoller.start()
    backgroundTasks.register(motionAttachmentPendingPoller.managed)
    val mailingTrackingRetentionPoller = MailingTrackingRetentionPoller(attachmentStorageRoot = documentStorageRoot)
    mailingTrackingRetentionPoller.start()
    backgroundTasks.register(mailingTrackingRetentionPoller.managed)

    // Welle V1.9.15 -- public tracking endpoints: click budget per IP, and a higher pixel budget
    // because image proxies (Gmail, Apple Mail Privacy Protection) bundle many recipients behind few IPs.
    val mailingClickRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes, maxTrackedKeys = 50_000)
    val mailingPixelRateLimiter = FederationInboxRateLimiter(maxRequests = 600, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.4.5.2 "DATEV-Format-Export" -- own instance, same budget shape as
    // dunningPreviewRateLimiter/dunningIssueRateLimiter, because the raw Ktor download route and
    // the RPC preview service are wired independently here (the RPC preview itself carries no rate
    // limit of its own, same posture as every other read-only ACCOUNTING_READ_ROLES statement
    // method -- only the byte-serializing file route, which does real per-request CSV rendering
    // work, is limited).
    val datevExportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // V1.9.204 -- own budget for the event registration CSV export (names, guest addresses, messages).
    val eventRegistrationExportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // V1.9.401 -- member import and export. In memory and per process: a restart resets the counts.
    val memberImportAnalyseRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 60.minutes)
    val memberImportCheckRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 60.minutes)
    val memberImportApplyRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 60.minutes)
    val memberExportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 60.minutes)
    val memberExportAddressRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 24.hours)

    // Welle V1.4.5.3 "lexoffice-Live-Anbindung" -- deliberately NOT fail-fast (see
    // AccountingExportConfig KDoc). accountingExportSecretBox is `null` whenever
    // LAPIS_SECRET_ENCRYPTION_KEY is unset/invalid -- AccountingExportService/AccountingExportPoller
    // both treat a `null` box as "provider token storage unusable" rather than crashing, same
    // posture SepaService/WebhookService already establish for their own SecretBox instances.
    val accountingExportConfig = AccountingExportConfig.load()
    AccountingExportStartupCheck.verifyAndLog(accountingExportConfig)
    val accountingExportSecretBox: SecretBox? = accountingExportConfig.secretEncryptionKey?.let { SecretBox(it) }
    val lexofficeRateLimiter = LexofficeRateLimiter()
    val lexofficeApiClient = LexofficeApiClient(rateLimiter = lexofficeRateLimiter)
    // Welle V1.4.5.4 "sevDesk-Live-Anbindung" -- je ein modulweit geteilter Rate-Limiter PRO
    // Anbieter -- die Limits sind kontobezogen und unabhaengig voneinander, ein gemeinsamer
    // Limiter wuerde beide unnoetig gegeneinander bremsen.
    val sevDeskRateLimiter = SevDeskRateLimiter()
    val sevDeskApiClient = SevDeskApiClient(rateLimiter = sevDeskRateLimiter)
    val accountingExportAdapters: Map<AccountingExportProvider, AccountingExportProviderAdapter> =
        mapOf(
            AccountingExportProvider.LEXOFFICE to LexofficeAdapter(lexofficeApiClient),
            AccountingExportProvider.SEVDESK to SevDeskAdapter(sevDeskApiClient),
        )
    val accountingExportPoller =
        AccountingExportPoller(
            config = accountingExportConfig,
            secretBox = accountingExportSecretBox,
            adaptersByProvider = accountingExportAdapters,
        )
    accountingExportPoller.start()
    backgroundTasks.register(accountingExportPoller.managed)
    // D2-shaped: the synchronous testConnection/listCategories RPC path gets its own, tighter
    // budget, separate from a future write-mutation budget -- same split
    // webhookTestRateLimiter/webhookConfigureRateLimiter already establish.
    val accountingExportTestRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes)
    val accountingExportStartRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // Security review Runde 3, Befund 5 (Fund 2026-09-07): previewExport was the only expensive
    // AccountingExportService method with NO budget of its own -- it runs the full
    // buildJournalExportRequest (up to MAX_TOTAL_POSTINGS = 200,000 posting rows,
    // JournalExportSource.kt) plus one extra LedgerAccountTable roundtrip per unmapped account. A
    // looping/misbehaving TREASURER/ADMIN client could otherwise hold the DB connection pool under
    // sustained load with no throttle at all. Slightly looser than accountingExportStartRateLimiter
    // (previewExport is the read-only, repeatedly-called-while-adjusting-a-date-range half of the
    // same UI flow that leads up to a single startExport click).
    val accountingExportPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)

    // Welle V1.3.2 "Webhooks" (ausgehend) -- WebhookConfig.load() fail-fasts on its own if
    // LAPIS_WEBHOOKS_ENABLED=true but LAPIS_SECRET_ENCRYPTION_KEY is missing/malformed (see that
    // class' own KDoc "S8"), same posture as ConferenceStreamingConfig above. webhookSecretBox is
    // `null` whenever no key is configured -- WebhookService/WebhookDeliveryPoller both treat a
    // `null` box as "webhooks unusable" rather than crashing (see WebhookService KDoc
    // "requireSecretBox").
    // Welle V1.4.1a "Öffentliche Website-Integration" -- EmbedConfig.load() fail-fasts on its own
    // (analog WebhookConfig.load, siehe EmbedConfig KDoc) if LAPIS_EMBED_ENABLED=true with an
    // unusable allowlist. Referenced unconditionally (also when disabled) so a packaging mistake
    // in the two embed .js resources (see EmbedAssets.kt KDoc) surfaces at STARTUP.
    val embedConfig = EmbedConfig.load()
    // V1.9.217 -- share buttons on the public detail pages (LAPIS_SHARE_NETWORKS); read once, never throws.
    val shareConfig = ShareConfig.load(baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'))
    // Force eager classloading/resource-packaging validation NOW, at startup -- also when
    // embedConfig.enabled is false. EmbedAssets.loadResource throws via checkNotNull if either
    // .js resource is missing from the built JAR (see EmbedAssets KDoc "Loaded eagerly").
    check(EmbedAssets.widgetJsTemplate.isNotEmpty() && EmbedAssets.loginPopupJs.isNotEmpty()) {
        "EmbedAssets: an embed .js resource loaded empty -- packaging error."
    }
    // V1.9.379: push notifications. Without operator configuration nothing is created: no poller, the trigger does nothing and
    // /app/sw.js answers 404. A partial or wrong configuration stops the start.
    val pushSecretBox: SecretBox? = PushConfig.secretBox()
    val pushConfig: PushConfig? = PushConfig.load(secretBoxAvailable = pushSecretBox != null)
    val pushRegisterRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val groupChatRateLimiter = GroupChatRateLimiter()
    // V1.9.396: the member's own notification switches.
    val notificationSettingsRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.382: the live signal. One in-process hub per application; the trigger is reset on stop so tests never see a stale hub.
    val messagingEventHub = MessagingEventHub()
    MessagingEventTrigger.hub = messagingEventHub
    // V1.9.392 (PERF-13): one sweep per heartbeat revalidates the sessions of ALL open streams in one query.
    val messagingStreamRevalidator = MessagingStreamRevalidator(hub = messagingEventHub)
    messagingStreamRevalidator.start()
    backgroundTasks.register(messagingStreamRevalidator.managed)
    monitor.subscribe(ApplicationStopping) {
        MessagingEventTrigger.hub = null
        messagingEventHub.closeAll()
    }
    PushTrigger.sink = null
    if (pushConfig != null && pushSecretBox != null) {
        val pushHttp = KtorPushHttp()
        val vapid = pushConfig.vapid
        val subject = pushConfig.subject
        val pushOutboxPoller =
            PushOutboxPoller(
                secretBox = pushSecretBox,
                webPush = if (vapid != null && subject != null) WebPushSender(vapid = vapid, subject = subject, http = pushHttp) else null,
                fcm = pushConfig.fcm?.let { FcmSender(account = it, http = pushHttp) },
            )
        pushOutboxPoller.start()
        PushTrigger.sink = pushOutboxPoller
        backgroundTasks.register(pushOutboxPoller.managed)
        monitor.subscribe(ApplicationStopping) { PushTrigger.sink = null }
    }
    val webhookConfig = WebhookConfig.load()
    val webhookSecretBox: SecretBox? = webhookConfig.secretEncryptionKey?.let { SecretBox(it) }
    WebhookEventPublisher.install(webhookConfig)
    val webhookDeactivationNotifier =
        WebhookDeactivationNotifier(
            mailDispatcher = mailDispatcher,
            branding = mailBranding,
            mailLanguage = { MailLanguageStore.loadOrDefault() },
        )
    val webhookDeliveryPoller =
        WebhookDeliveryPoller(
            config = webhookConfig,
            secretBox = webhookSecretBox ?: SecretBox(ByteArray(SecretBox.KEY_SIZE_BYTES)),
            deactivationNotifier = webhookDeactivationNotifier,
        )
    // `.start()` itself is a no-op unless webhookConfig.enabled (see that method's own KDoc) -- the
    // placeholder all-zero key above is never actually used to seal/open anything in that case
    // (WebhookConfig.load already fail-fasts before enabled can be true with a null key).
    webhookDeliveryPoller.start()
    backgroundTasks.register(webhookDeliveryPoller.managed)
    // V1.9.244 "Partnerserver P1": the hourly refresh of the partner caches (no-op while no partner exists), the flood guard of the public feed
    // route (per client, 30/min) and the probe budget of the admin form (per admin, 10/min). Module-scoped, never a constructor default.
    val partnerFeedPoller = PartnerFeedPoller()
    partnerFeedPoller.start()
    backgroundTasks.register(partnerFeedPoller.managed)
    // V1.9.314 W4: pulls the carpool teaser feed of the direct partners that share with this server (instance switch off = housekeeping only).
    CarpoolPullCounters.markStarted(ServerClock.now())
    val carpoolPullPoller = CarpoolPullPoller()
    carpoolPullPoller.start()
    backgroundTasks.register(carpoolPullPoller.managed)
    val partnerFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val partnerProbeRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // V1.9.312 Mitfahrzentrale-Foederation W2: the signed teaser feed. Per IP BEFORE the signature check, per partner and globally only AFTER the
    // approval (CarpoolTeaserFeedLimits). Its own replay guard (own capacity, no interference with the inbox). The pseudonymous teaser ids need
    // LAPIS_SECRET_ENCRYPTION_KEY (the same box as the bank statements); without it the feed refuses every request.
    val carpoolFeedIpRateLimiter =
        FederationInboxRateLimiter(
            maxRequests = CarpoolTeaserFeedLimits.IP_PER_MINUTE,
            window = 1.minutes,
            maxTrackedKeys = CarpoolTeaserFeedLimits.IP_MAX_TRACKED_KEYS,
        )
    val carpoolFeedPartnerRateLimiter =
        FederationInboxRateLimiter(maxRequests = CarpoolTeaserFeedLimits.PARTNER_PER_HOUR, window = 60.minutes)
    val carpoolFeedGlobalRateLimiter =
        FederationInboxRateLimiter(maxRequests = CarpoolTeaserFeedLimits.GLOBAL_PER_HOUR, window = 60.minutes)
    val carpoolFeedReplayGuard = FederationReplayGuard()
    val carpoolFeedCounters = CarpoolTeaserFeedCounters()
    val carpoolTeaserIds: CarpoolTeaserIds? = bankStatementSecretBox?.let { CarpoolTeaserIds(it) }
    // V1.9.313: the withdrawal paths without constructor injection (GDPR erasure, poller, RPC services) derive the hint ids with the SAME instance.
    CarpoolWithdrawalKey.configure(carpoolTeaserIds)
    if (carpoolTeaserIds == null) {
        applicationLogger.warn { "LAPIS_SECRET_ENCRYPTION_KEY is not configured: the carpool teaser feed refuses every request" }
    }
    // V1.9.322 (Fiat wave c, step c2): the signed auction teaser feed. The same structure as the carpool feed, its own budgets, replay guard,
    // counters and id key purpose. Default off (instance switch, partner switch); without the key it refuses every request.
    val auctionFeedIpRateLimiter =
        FederationInboxRateLimiter(
            maxRequests = AuctionTeaserFeedLimits.IP_PER_MINUTE,
            window = 1.minutes,
            maxTrackedKeys = AuctionTeaserFeedLimits.IP_MAX_TRACKED_KEYS,
        )
    val auctionFeedPartnerRateLimiter =
        FederationInboxRateLimiter(maxRequests = AuctionTeaserFeedLimits.PARTNER_PER_HOUR, window = 60.minutes)
    val auctionFeedGlobalRateLimiter =
        FederationInboxRateLimiter(maxRequests = AuctionTeaserFeedLimits.GLOBAL_PER_HOUR, window = 60.minutes)
    val auctionFeedReplayGuard = FederationReplayGuard()
    val auctionFeedCounters = AuctionTeaserFeedCounters()
    val auctionTeaserIds: AuctionTeaserIds? = bankStatementSecretBox?.let { AuctionTeaserIds(it) }
    AuctionFederationKey.configure(auctionTeaserIds)
    if (auctionTeaserIds == null) {
        applicationLogger.warn { "LAPIS_SECRET_ENCRYPTION_KEY is not configured: the auction teaser feed refuses every request" }
    }
    // The landing route of a hint link: one budget per member, module-scoped (never a constructor default, registerService builds a service per call).
    val auctionHintResolveRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val activismRateLimiter = ActivismRateLimiter()
    val webhookConfigureRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val webhookSecretRotateRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // D2 -- deliberately its own, tighter budget: a synchronous diagnostic call must not share the
    // configuration-mutation budget.
    val webhookTestRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes)
    val webhookDeliveryLogRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // Welle V1.4.2 "Interessenten-/Sympathisanten-CRM" -- module-scoped, NEVER a constructor
    // default (same reasoning as every other limiter in this block: registerService's factory
    // lambda constructs a fresh CrmService per RPC call). Member-keyed (authenticated BOARD/ADMIN
    // path, never IP-keyed). recordInteraction gets a more generous budget than contact writes --
    // logging a call/meeting is expected to happen far more often than creating/editing a contact.
    val crmContactWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    val crmInteractionWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)

    // Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung". eventWriteRateLimiter
    // gates every authenticated IEventService write (create/update/publish/cancel/registerSelf/
    // cancelOwnRegistration/sweepEvent), member-keyed. The three PUBLIC route limiters are IP-keyed,
    // large maxTrackedKeys (unauthenticated surface, same posture as the embed-donation limiters):
    // eventRegistrationAttemptRateLimiter is the generous flood/DoS gate checked BEFORE the form
    // body is even read; eventRegistrationRateLimiter is the strict per-real-attempt budget
    // EventRegistrationSubmission itself is NOT gated by (checked by the route handler immediately
    // before the DB/Stripe work); eventPageRateLimiter is the soft limiter for the read-only GET
    // routes (detail page, the four return pages). Welle V1.4.3.3 -- all three of these now serve
    // TWO callers (registerEventPublicRoutes' own form route AND registerEmbedRoutes' embed
    // widget, see EmbedRoutes.kt's own call site) -- the shared budget is deliberate, so the
    // embed widget cannot be used to double a real registrant's hourly cap.
    val eventWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    // V1.9.204 -- at most 30 "registration with message" notices per event and hour (module-scoped, shared by the member RPC and the public form).
    val eventMessageNotifier =
        EventRegistrationMessageNotifier(
            mailDispatcher = mailDispatcher,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            perEventLimiter =
                FederationInboxRateLimiter(
                    maxRequests = EventRegistrationMessageNotifier.LIMIT,
                    window = 60.minutes,
                ),
        )
    val eventRegistrationAttemptRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes, maxTrackedKeys = 50_000)
    val eventRegistrationRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 60.minutes, maxTrackedKeys = 50_000)
    // V1.9.259 -- ONE process-wide instance: bounds the notice mails (member / duplicate) the public guest form can trigger.
    val eventNoticeMailLimiter = EventNoticeMailLimiter()
    val eventPageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.4.3.2 "Veranstaltungen: Ticketing/QR-Codes" -- a door check-in can produce hundreds of
    // scans in a few minutes, distinct from eventWriteRateLimiter's 60/min (tuned for ordinary
    // event-management clicks). Same rationale for the public-surface ones as
    // eventRegistrationAttemptRateLimiter/eventRegistrationRateLimiter: a soft page-read budget
    // ([eventTicketPageRateLimiter]) and a stricter one for failed code lookups only
    // ([eventTicketCodeFailureLimiter]) -- keyed by IP, so `LoginRateLimiter`'s
    // failures-only-count shape fits it, not FederationInboxRateLimiter's every-request shape.
    val eventCheckInRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes)
    // Dritte Folgewelle "Wiederkehrende Veranstaltungen" -- higher budget than
    // eventWriteRateLimiter: previewSeries is called on every keystroke/selection change in the
    // admin UI's recurrence editor (client-debounced to 400ms, never trusted to enforce that
    // server-side). See EventSeriesLimits.PREVIEW_RATE_PER_MINUTE.
    val eventSeriesPreviewRateLimiter =
        FederationInboxRateLimiter(
            maxRequests = network.lapis.cloud.server.events.series.EventSeriesLimits.PREVIEW_RATE_PER_MINUTE,
            window = 1.minutes,
        )
    // Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" -- module-scoped singletons (EventService is built per RPC call, so a
    // per-construction limiter would be empty on every request). The conference states are the SAME instances the conference services
    // use, so closing an event room clears the real whiteboard / notes / released-microphone state.
    // V1.9.236 -- one process-wide cache of who is connected to which room (registerService builds a service per call, a per-call cache would never hit).
    val conferenceConnectedMembers: ConferenceConnectedMembers = CachedConferenceConnectedMembers(liveKit = liveKitAdminClient)
    val eventOnline =
        EventOnlineServices.create(
            config = conferenceConfig,
            liveKitAdminClient = liveKitAdminClient,
            whiteboardState = conferenceWhiteboardState,
            notesState = conferenceNotesState,
            audioGrantState = conferenceAudioGrantState,
            memberJoinRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes),
            adminRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes),
        )
    // The account-less join: 10/min per IP (IPv6 reduced to its /64) and 200/hour per event, before anything is read; the state read 60/min per IP.
    val eventGuestJoinIpRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes, maxTrackedKeys = 50_000)
    val eventGuestJoinEventRateLimiter = FederationInboxRateLimiter(maxRequests = 200, window = 1.hours, maxTrackedKeys = 50_000)
    val eventGuestStateRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.9.113 -- ends the video conferences of events once their window is over (also those a moderator ended early). Only
    // started when conferencing is configured; one sweep right now (clears leftovers of a crash), then every 60 s.
    eventOnline.provisioner?.let { provisioner ->
        val eventConferencePoller = EventConferencePoller(provisioner = provisioner)
        eventConferencePoller.start()
        backgroundTasks.register(eventConferencePoller.managed)
        // Welle V1.9.156 -- the banner of event rooms (recording / streaming on or off), sent by the server only. Installed so the recording service
        // can nudge it right after a start; the sweep catches everything the pollers change. A no-op for rooms of events that are not released.
        // V1.9.280: the consent gate at the start of a recording / stream needs the same boundary (who is in the room, pending guest tokens, the
        // guest-key secret); the broadcaster additionally asks the people who have not acknowledged and counts for the moderators.
        EventCaptureConsentGate.install(
            EventCaptureConsentGate.Context(
                liveKit = liveKitAdminClient,
                join = eventOnline.join,
                guestKeySecret = conferenceConfig.apiSecret,
            ),
        )
        val eventCaptureBroadcaster =
            EventCaptureLiveBroadcaster(
                liveKit = liveKitAdminClient,
                join = eventOnline.join,
                guestKeySecret = conferenceConfig.apiSecret,
            )
        EventCaptureLiveBroadcaster.install(eventCaptureBroadcaster)
        eventCaptureBroadcaster.start()
        eventCaptureBroadcaster.startConsentPass()
        backgroundTasks.register(eventCaptureBroadcaster.managed)
        monitor.subscribe(ApplicationStopping) {
            EventCaptureLiveBroadcaster.install(null)
            EventCaptureConsentGate.install(null)
        }
    }
    val eventTicketPageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val eventTicketCodeFailureLimiter = LoginRateLimiter(maxFailures = 20, window = 15.minutes)
    // Welle V1.4.1c "iCal-Feed für öffentliche Veranstaltungen" -- soft per-IP budget for
    // GET /veranstaltung.ics, generous enough for normal calendar-client polling intervals.
    val eventIcsFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle "Veranstaltungs-Titelbild" (Event Cover Image) -- write side is member-keyed (same
    // posture eventWriteRateLimiter establishes), read side is per-IP with a bounded key count
    // (same posture eventPageRateLimiter/eventIcsFeedRateLimiter establish for anonymous public
    // read paths).
    val eventCoverWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 10.minutes)
    val eventCoverReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.9.19 "Mitglieder-Foto" -- member-keyed write-side budgets, a member-keyed budget for the
    // private preview and a per-IP (bounded key count) budget for the anonymous public delivery route.
    val memberPhotoUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 60.minutes)
    val memberPhotoVisibilityRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes)
    val memberPhotoModerationRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 60.minutes)
    val memberPhotoOwnReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes)
    val memberPhotoPublicReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.9.20 "Öffentliche Seiten" -- own budgets, never shared with another route family:
    // the member's own short introduction (write/visibility), BOARD/ADMIN moderation, the BOARD/ADMIN
    // crest upload (per actor) and the public crest delivery (per IP, before any DB access).
    val memberPublicProfileWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes)
    val memberPublicProfileModerationRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 60.minutes)
    val chapterCrestUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 60.minutes)
    val chapterCrestPublicReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)

    // V1.9.222 "Bildergalerie" -- own budgets: 30 uploads per member and hour, 120 RPC writes and 600 RPC reads per member and hour,
    // and
    // the
    // (authenticated, per member; per IP when anonymous) delivery budget. Never shared with another route family.
    val attachedImageUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes)
    val attachedImageWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 60.minutes)
    // V1.9.225 party report: 60 writes per member and minute (RPC) -- one limiter for save and hint.
    val partgReportWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    // V1.9.226 LupaBB sync: the process wide state (key, preview store, credential rate limiter). The same key as the other sealed secrets;
    // without LAPIS_SECRET_ENCRYPTION_KEY the sync cannot store credentials and therefore cannot run.
    val lupaBbSyncRuntime = LupaBbSyncRuntime(secretBox = bankStatementSecretBox)
    LupaBbSuppression.configure(bankStatementSecretBox)
    // V1.9.225 party report Excel import: 10 previews/applies per minute and client address.
    val partgReportImportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val partgImportPreviewStore = PartgImportPreviewStore()
    // V1.9.256 party report export (PDF/XLSX): 10 per member and minute, two renderings at a time.
    // V1.9.269: the plausibility hints read every table of the report -- their own limiter, not the export's.
    val partgReportFindingsRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val partgReportExportRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val partgReportExportConcurrency = Semaphore(permits = 2)
    // V1.9.291 party report R6: keeping a version 10 per member and minute (it builds the whole report), reading the version list / comparing 60.
    val partgReportFreezeRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val partgReportVersionReadRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    // V1.9.310 party report R6b: the auditor's read access (no account). The limits, the code mail and the daily retention (sessions, addresses).
    val partgReviewerRateLimits = PartgReviewerRateLimits()
    val partgReviewerAccess =
        PartgReviewerAccess(
            sendCode = { email, code ->
                val mail =
                    MailTemplates.partgReviewerCode(
                        code = code,
                        branding = mailBranding,
                        language = MailLanguage.instance { MailLanguageStore.loadOrDefault() },
                    )
                mailDispatcher.enqueue(
                    to = email,
                    subject = mail.subject,
                    plainTextBody = mail.plainText,
                    htmlBody = mail.html,
                    purpose = PARTG_REVIEWER_CODE_PURPOSE,
                    logRecipient = false,
                )
            },
        )
    val partgReviewerRetentionPoller = PartgReviewerRetentionPoller()
    partgReviewerRetentionPoller.start()
    backgroundTasks.register(partgReviewerRetentionPoller.managed)
    val attachedImageListRateLimiter = FederationInboxRateLimiter(maxRequests = 600, window = 60.minutes)
    val attachedImageReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)

    // V1.9.223 -- the author's daily budget for pictures attached to social posts (in memory, resets on restart).
    val attachedImageSocialDailyLimiter =
        FederationInboxRateLimiter(maxRequests = GalleryRules.SOCIAL_POST_IMAGES_PER_AUTHOR_PER_DAY, window = 24.hours)

    // V1.9.129 "Video-Overlays" -- ADMIN upload budget per actor, and the (authenticated, per member) delivery budget.
    val videoOverlayUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 60.minutes)
    val videoOverlayReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)
    // V1.9.255 pause picture / music: ADMIN upload budget per actor (a music transcode is real work) and the preview budget.
    val pauseMediaUploadRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 10.minutes)
    val pauseMediaReadRateLimiter = FederationInboxRateLimiter(maxRequests = 120, window = 1.minutes)
    // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- same posture as the event-cover
    // pair above (member-keyed write, bounded per-IP read), plus a member-keyed preview budget
    // and an IP-keyed page-read budget for the public /aktuelles/{slug} surface.
    val articlePreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // V1.9.196: ADMIN-only live preview of an agreement text (60,000 characters at most); member-keyed, same budget as the article preview.
    val agreementTextPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    // Security fix (post-V1.4.36 review, DoS finding): saveDraft was reachable by every active
    // member with no rate limit at all -- see ArticleService.saveDraft KDoc. Creates get a
    // generous-but-bounded budget (mirrors eventCoverWriteRateLimiter's 20/10min posture for
    // similarly rare write actions); updates get a much larger one because the editor auto-saves on
    // a 2s debounce while a member is actively typing.
    val articleDraftCreateRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 10.minutes)
    val articleDraftUpdateRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    val articleCoverWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 10.minutes)
    val articleCoverReadRateLimiter = FederationInboxRateLimiter(maxRequests = 240, window = 1.minutes, maxTrackedKeys = 50_000)
    val articlePageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.4.3.7 "Helfer-/Schichtplanung für Veranstaltungen" -- gates ONLY
    // IEventVolunteerService's two self-service methods (signUpSelf/cancelOwnSignup), member-keyed
    // -- same rate-limiting posture eventWriteRateLimiter establishes for
    // registerSelf/cancelOwnRegistration above. The BOARD/ADMIN shift-management methods are
    // deliberately NOT rate-limited (mirrors EventRoomService/CateringService, neither of which
    // rate-limits their own equally BOARD/ADMIN-only management methods).
    val eventVolunteerWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // V1.0 Videokonferenzen, Wave 9 "Stream-Pause bei geheimen Abstimmungen" (D6) -- constructed here,
    // NOT left to ElectionService's/SystemicConsensusService's own constructor defaults (there ARE
    // none -- see those classes' own `streamGuard` KDoc): reuses the SAME liveKitEgressClient/
    // conferenceStreamingConfig instances StreamPoller above already uses, no new LiveKit credentials
    // or config surface. StreamPoller itself needs no separate wiring for its own
    // reconcileOrphanedBallotPause path (folded into handlePaused, see that class's own KDoc) --
    // SecretBallotStreamLock is a plain, stateless `object`, and restartEgressForStream already
    // receives liveKitEgressClient as an explicit parameter at every call site, streamPoller's own
    // constructor param above included.
    // Security-audit MAJOR-4 -- resumeRateLimiter is safe as a constructor default here (see
    // DefaultSecretBallotStreamGuard's own KDoc "Resume algorithm": this guard, unlike
    // ConferenceStreamingService, is constructed exactly once) but threaded through explicitly
    // anyway, same consistency/tunability reasoning conferenceMeetingBindRateLimiter below already
    // follows. PAUSE (quiesceStreamsForMeeting) is deliberately never rate-limited.
    val secretBallotResumeRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 5.minutes)
    val secretBallotStreamGuard: SecretBallotStreamGuard =
        DefaultSecretBallotStreamGuard(
            liveKitEgressClient = liveKitEgressClient,
            streamingConfig = conferenceStreamingConfig,
            resumeRateLimiter = secretBallotResumeRateLimiter,
        )

    // V1.9.396 -- closes decisions whose deadline has passed, and works off the notice ledger (mail and push). Both start unconditionally:
    // the notice switches are DB state (default off), and several instances are safe (row locks, claim).
    val decisionDeadlinePoller = DecisionDeadlinePoller(votingRightPolicy = votingRightPolicy, streamGuard = secretBallotStreamGuard)
    decisionDeadlinePoller.start()
    backgroundTasks.register(decisionDeadlinePoller.managed)
    val noticeDeliveryWorker =
        NoticeDeliveryWorker(
            sender =
                if (mailProviderState.isConfigured && mailDispatcher.hasDurableOutbox) {
                    MailDispatcherNoticeSender(mailDispatcher)
                } else {
                    NoMailNoticeSender
                },
            votingRightPolicy = votingRightPolicy,
            publicBaseUrl = { FederationConfig.publicBaseUrl },
            language = { MailLanguageStore.loadOrDefault() },
        )
    noticeDeliveryWorker.start()
    backgroundTasks.register(noticeDeliveryWorker.managed)

    // V1.0 Videokonferenzen, Wave 9 -- ConferenceService.setRoomMeeting's own budget, same
    // "constructed here, NOT left to the service's own constructor default" reasoning as
    // conferenceGuestAccessRateLimiter above.
    val conferenceMeetingBindRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Audit-round-2 fix (Wave 3): ConferenceStreamingService's constructor rate-limiter parameters
    // have default values ONLY so ConferenceStreamingServiceTest's test-route helper can omit them
    // (see that class's own KDoc "Constructor defaults exist for tests only"). Because Kilua RPC's
    // registerService factory lambda below constructs a brand-new ConferenceStreamingService on
    // EVERY RPC call, relying on those defaults here would silently give every request a fresh,
    // empty-state limiter -- rate limiting would never trigger. These four must be built once, as
    // module-scoped singletons, and threaded through explicitly, exactly like
    // conferenceRoomRateLimiter/conferenceJoinRateLimiter/conferenceLeaveRateLimiter/
    // conferenceListRateLimiter above already are for IConferenceService.
    val streamingDestinationRateLimiter = LoginRateLimiter()
    val streamingStartStreamRateLimiter = LoginRateLimiter()
    val streamingMutateRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val streamingReadRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)
    // V1.9.274: setBroadcastKey/setViewerUrl per member and stream -- ONE shared instance (a per-call default would be empty every time).
    val streamingBroadcastInputRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    // V1.9.275: reconnectStreamTarget per member and stream (5 per 10 minutes) -- ONE shared instance.
    val streamingReconnectRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 10.minutes)

    // V1.1.1 Soziales Netzwerk, Welle "Fundament & Post-Kern" -- SocialNetworkService.createPost's
    // own budget. Constructed here, NOT left to the service's own constructor default -- same
    // "registerService's factory lambda constructs a fresh service per RPC call" reasoning as
    // conferenceGuestAccessRateLimiter/every other module-scoped limiter above.
    val socialCreateRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Review-Fund S1 (2026-08-18): SocialNetworkService.listTimeline/getPost had NO rate limit at
    // all before this fix, unlike every other read path in this codebase -- same module-scoped,
    // never-a-constructor-default reasoning as socialCreateRateLimiter/streamingReadRateLimiter above.
    val socialReadRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // V1.1.2 Soziales Netzwerk, Welle "Kommentarbaum, Boosts, rekursive Gesamtgewichtung" --
    // boostPost's OWN budget (30/min), deliberately NOT shared with socialCreateRateLimiter (10/min)
    // -- a boost is a frequent, cheap gesture (one click, plausibly several times per session),
    // while createPost/createComment/hideOwnPost are rarer, more consequential creations. A shared
    // budget would either throttle legitimate boosting or effectively raise the post-spam ceiling to
    // accommodate it. Module-scoped, NEVER a constructor default -- same reasoning as
    // socialCreateRateLimiter/socialReadRateLimiter above (see SocialNetworkService
    // .requireBoostRateLimit KDoc).
    val socialBoostRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.1.3 Soziales Netzwerk "Öffentlicher SEO-Lesepfad" -- die ERSTEN IP-gekeyten Limiter dieses
    // Codebase für einen Pfad, der ohne jedes Konto erreichbar ist (Federation-Inbox ist der einzige
    // Präzedenzfall, aber die verlangt eine gültige HTTP-Signatur). Modul-scoped, NIEMALS
    // Konstruktor-Default -- dieselbe Begründung wie bei socialCreateRateLimiter/socialReadRateLimiter
    // oben. maxTrackedKeys deutlich über dem Klassen-Default (10 000): der Schlüsselraum ist hier
    // NICHT durch die Mitgliederzahl begrenzt, sondern durch das Internet -- siehe
    // FederationInboxRateLimiter KDoc "Bounded-eviction hardening" für die zugehörige Härtung.
    //
    // Security-Audit-Fund S-2 (2026-08-18): war ursprünglich 120/min -- DOPPELT so großzügig wie der
    // AUTHENTIFIZIERTE socialReadRateLimiter (60/min) oben, obwohl SocialReadPipeline.SocialReadCaps
    // .PUBLIC's eigene KDoc verlangt, dass der kontenlose Pfad der STRENGSTE Konsument dieser Pipeline
    // sein muss (kein LTR-Einsatz, keine Mitgliedschaft, keine Zurechenbarkeit -- ein Aufrufer hier
    // "bezahlt" für nichts). Auf 30/min gesenkt, deutlich unter den authentifizierten 60/min. Ein
    // gemeinsamer Limiter für sowohl `/s` (Timeline, durch die feste Seitengröße 20 ohnehin billig)
    // als auch `/s/{id}` (potenziell teurer Thread-Render) ist für diese Runde bewusst ausreichend --
    // beide Endpunkte profitieren zusätzlich und unabhängig von den S-1-Härtungen (Byte-Budget +
    // gesenktes `threadMaxNodes`), die die Kosten EINES einzelnen Requests deckeln, unabhängig davon,
    // wie oft er wiederholt wird.
    val socialPublicReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)

    // Eigener, deutlich strengerer Limiter: die Sitemap ist der teuerste öffentliche Endpunkt
    // (gruppierte Aggregat-Query über alle öffentlichen Wurzeln) und für einen Crawler genügt ein
    // Abruf pro Stunde.
    val socialPublicSitemapRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes, maxTrackedKeys = 50_000)

    // V1.1.5 Soziales Netzwerk "Moderation, DSA-Melde-Mechanismus, DSGVO-Content-Hard-Delete" --
    // vier neue, module-scoped Rate-Limiter, NIEMALS als Konstruktor-Default (Stolperfalle 15,
    // dieselbe Begründung wie jeder andere Limiter in diesem Block).
    //
    // BOARD/ADMIN-Moderationsaktionen (removePostForLegalReason/decideReport/decideContentErasure/
    // executeContentErasure) -- seltener, folgenreicher als ein gewöhnlicher Post, 20/min.
    val socialModerationRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)

    // reportPost (authentifizierter RPC-Pfad, jeder Aufrufer) -- 5/Stunde, deckt eine
    // Missbrauchsspitze, ohne einen legitimen wiederholten Melder auszubremsen.
    val socialReportRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 60.minutes)

    // POST /s/{id}/report (öffentlicher, kontenloser Melde-Weg) -- EIGENER, deutlich strengerer
    // IP-gekeyter Limiter als der Lese-Pfad (socialPublicReadRateLimiter), analog zu
    // socialPublicSitemapRateLimiter's Verhältnis zu socialPublicReadRateLimiter.
    val socialPublicReportRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 60.minutes, maxTrackedKeys = 50_000)

    // V1.3.0 "Öffentliche Transparenz-Startseite" -- GET /transparenz. Same IP-keyed,
    // account-less-caller reasoning as socialPublicReadRateLimiter above (30/min, maxTrackedKeys
    // bounded the same way), a SEPARATE limiter/bucket rather than reusing that one so a burst
    // against one public route family never eats into the other's budget.
    val publicTransparencyRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.4.6 "Öffentliche Startseite" -- GET /. EIGENER, GRÖSSERER Limiter als
    // publicTransparencyRateLimiter (60/min statt 30/min): die Root-Seite trägt strukturell mehr
    // legitimen Verkehr pro IP (NAT, Firmennetze, Social-Media-Vorschau-Scraper) als eine
    // Detailseite -- ein Burst gegen /transparenz darf trotzdem nicht in dieses Budget einzahlen,
    // deshalb ein eigener Bucket, nicht eine gemeinsame Erhöhung von publicTransparencyRateLimiter.
    val publicLandingRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)

    // V1.4.7 "Rechtstexte" -- GET /impressum, GET /datenschutz. Own budget, never that of /, /s or
    // /transparenz -- a burst against one public route family must not eat into another's.
    val legalPageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.9.11 "Öffentliche Icon-Navigation" -- ONE process-lifetime, 30-second-TTL nav-
    // availability provider shared by EVERY public-chrome route family below (registerSocialPublicRoutes,
    // registerPublicTransparencyRoutes, registerPublicLandingRoutes, registerLegalRoutes, and the two
    // new overview routes) -- see PublicNavAvailabilityProvider KDoc for why ONE shared instance,
    // rather than one per route family.
    val publicNavAvailability = PublicNavAvailabilityProvider()
    // GET /aktuelles, GET /veranstaltungen -- own budgets, same "never eat into another public route
    // family's budget" reasoning as every limiter above.
    val publicArticlesOverviewRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val publicEventsOverviewRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.9.20 -- GET /vorstand, /politiker, /landesverbaende, one budget each.
    val publicBoardOverviewRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val publicPoliticiansOverviewRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val publicChaptersOverviewRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle "Digitaler Mitgliedsausweis (PDF)" -- drei eigene Budgets, nie geteilt:
    // [memberCardIssueRateLimiter] gilt fuer POST /api/members/{id}/card.pdf und ist bewusst KNAPP
    // (pro betroffenem Mitglied, nicht pro Aufrufer): jeder erfolgreiche Aufruf rotiert einen
    // Bearer-Code und entwertet den vorherigen Ausweis -- ein versehentlich wiederholter Download
    // ist ein Bedienfehler, ein hundertfacher ist ein Angriff auf die Ausweisgueltigkeit eines
    // Mitglieds. [memberCardPublicPageRateLimiter]/[memberCardCodeFailureLimiter] sind das
    // bekannte Paar der oeffentlichen Ticket-Routen (weiches Seitenbudget je IP + strenger
    // Fehlversuchs-Riegel), hier fuer GET /ausweis -- siehe registerMemberCardPublicRoutes KDoc.
    val memberCardIssueRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 60.minutes)

    // V1.9.35: shared singleton for IMemberService.getMemberAddressForAdministration (30 reads / 60 min / actor).
    val memberAddressAdminReadRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 60.minutes)
    val memberCardPublicPageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val memberCardCodeFailureLimiter = LoginRateLimiter(maxFailures = 20, window = 15.minutes)

    // V1.6.1 KI-Fundament + Pilot Satzungs-Q&A -- optional AI assistance, DEFAULT OFF (see AiConfig
    // KDoc). Same "never fail-fast" posture as brandConfig above: a missing or broken LAPIS_AI_*
    // configuration only means "feature off", it never stops this server. Everything below is a
    // module-scoped singleton (registerService's factory lambda builds a fresh service per RPC call,
    // so a limiter/client constructed inside it would be empty/unpooled on every request). When the
    // feature is not operational NO provider client is constructed and IAiAssistantService is served by
    // DisabledAiAssistantService (every call answers AiFeatureDisabledException, never a 500).
    AiStartupCheck.log(aiConfig)
    val aiLlmClient = AiProviderFactory.create(aiConfig)
    val aiRetriever = KnowledgeRetrievers.forCurrentDatabase()
    val aiRateLimiter =
        AiQuestionRateLimiter(
            perMemberPerHour = aiConfig.questionsPerMemberPerHour,
            perServerPerDay = aiConfig.questionsPerServerPerDay,
        )
    val aiAuditSink = DbAiCallAuditRecorder()
    val aiIndexer = KnowledgeIndexer(storageRoot = documentStorageRoot)
    if (aiConfig.isOperational) PostgresFullTextIndexInitializer.ensureIndexes()

    // Welle V1.9.342 "Uebersetzung oeffentlicher Inhalte" (T1: core only) -- DEFAULT OFF, own LAPIS_TRANSLATE_* profile (see TranslateConfig
    // KDoc), never fail-fast. The service is ALWAYS built (it answers DISABLED while off); T2 (V1.9.343): only the embed events feed calls it.
    TranslateStartupCheck.log(translateConfig)
    val translationLlm = translateConfig.providerProfileOrNull()?.let(AiProviderFactory::create)
    val translationService = TranslationService(config = translateConfig, llm = translationLlm)
    val translationIpRateLimiter = TranslationIpRateLimiter(perMinute = translateConfig.requestsPerIpPerMinute)
    monitor.subscribe(ApplicationStopping) { translationService.close() }
    // V1.9.322 c3: pulls the auction teaser feed of the direct partners that share with this server (instance switch or auction module off =
    // housekeeping only). The ONLY place that builds and starts this poller (pinned by AuctionFederationTripwireTest).
    AuctionPullCounters.markStarted(ServerClock.now())
    val auctionPullPoller = AuctionPullPoller(translation = translationService)
    auctionPullPoller.start()
    backgroundTasks.register(auctionPullPoller.managed)
    // V1.9.347 (T6): the carpool service gets the translation service (same rate-limit windows and tokens as `carpoolDeps`).
    val carpoolDepsWithTranslation = carpoolDeps.withTranslation(translationService)
    // V1.9.348 (T5b): one limiter for the whole process (the auction service is constructed per request).
    val auctionTranslationRateLimiter = AuctionTranslationRateLimiter()

    // Welle V1.8.1 "MCP-Server für Mitglieder-Agenten (Fundament, lesend)" -- optional MCP resource
    // server, DEFAULT OFF (see McpConfig KDoc). Same "never fail-fast" posture as aiConfig above.
    // mcpToolDispatcher reuses the SAME aiRetriever singleton constructed above for search_statute
    // (full-text retrieval only, no LLM call -- see McpLayerBoundary KDoc R5) -- constructing a
    // second retriever instance here would just duplicate the same stateless object.
    McpStartupCheck.log(config = mcpConfig)
    val mcpToolCallRateLimiter =
        McpToolCallRateLimiter(
            perTokenPerMinute = mcpConfig.toolCallsPerTokenPerMinute,
            perMemberPerHour = mcpConfig.toolCallsPerMemberPerHour,
            perServerPerDay = mcpConfig.toolCallsPerServerPerDay,
            // Welle V1.8.2 -- per-write-tool quota, additive on top of the three global windows
            // above (see McpToolCallRateLimiter KDoc "Welle V1.8.2 amendment").
            writeQuotas =
                mapOf(
                    "register_for_event" to
                        McpToolCallRateLimiter.WriteQuota(
                            perTokenPerHour = mcpConfig.eventRegistrationPerTokenPerHour,
                            perMemberPerDay = mcpConfig.eventRegistrationPerMemberPerDay,
                            perServerPerDay = mcpConfig.eventRegistrationPerServerPerDay,
                        ),
                    "create_post_draft" to
                        McpToolCallRateLimiter.WriteQuota(
                            perTokenPerHour = mcpConfig.postDraftPerTokenPerHour,
                            perMemberPerDay = mcpConfig.postDraftPerMemberPerDay,
                            perServerPerDay = mcpConfig.postDraftPerServerPerDay,
                        ),
                    // Welle V1.9.100 -- article drafts, editorial members only (checked at call time).
                    "create_article_draft" to
                        McpToolCallRateLimiter.WriteQuota(
                            perTokenPerHour = mcpConfig.articleDraftPerTokenPerHour,
                            perMemberPerDay = mcpConfig.articleDraftPerMemberPerDay,
                            perServerPerDay = mcpConfig.articleDraftPerServerPerDay,
                        ),
                ),
        )
    // Welle V1.8.2 -- a SECOND EventRegistrationSubmission instance, same constructor arguments as
    // the one EventService builds internally for the member-RPC path (pspGateways/baseUrl/
    // mailDispatcher are already module-scoped singletons above, see EventService's own
    // registerService(...) call site) -- the class itself is stateless-ish (holds only these three
    // references), so a second instance is correct and cheap, not a duplicated dependency graph.
    val mcpEventRegistrationSubmission =
        EventRegistrationSubmission(
            checkoutGateways = pspGateways,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            mailDispatcher = mailDispatcher,
        )
    val mcpToolDispatcher =
        McpToolDispatcher(
            rateLimiter = mcpToolCallRateLimiter,
            toolTimeoutMs = mcpConfig.toolTimeoutMs,
            maxResponseBytes = mcpConfig.maxResponseBytes,
            retriever = aiRetriever,
            registrationSubmission = mcpEventRegistrationSubmission,
            writeEnabled = mcpConfig.isWriteOperational,
        )
    // Same "module-scoped, never a constructor default" reasoning as every other limiter in this
    // block -- guards McpAccessService.setMcpAccessAllowed against a toggle-storm DoS. The switch's
    // OFF direction can never itself be rejected by this limiter (the kill switch always wins), but
    // every toggle in either direction still counts toward the window, so a fast ON/OFF/ON/OFF...
    // burst still runs into the ON-side block, capping how often access can be re-granted.
    val mcpAccessSwitchRateLimiter = LoginRateLimiter(maxFailures = 20, window = 15.minutes)

    // Welle V1.4.1a "Öffentliche Website-Integration" -- vier neue, module-scoped Rate-Limiter,
    // NIEMALS als Konstruktor-Default (Stolperfalle 8, dieselbe Begründung wie jeder andere
    // Limiter in diesem Block). Alle vier sind internet-offen/unauthentifiziert -> maxTrackedKeys
    // = 50_000, gleiche Begründung wie socialPublicReadRateLimiter oben -- AUCH der ADMIN-Status
    // (Review-Fund V1.4.1a: der Handler keyt per Client-IP und prüft VOR resolveCurrentMember, ist
    // also entgegen einer früheren Kommentar-Fassung hier NICHT member-gekeyt, sondern genauso
    // unauthentifiziert erreichbar wie die anderen drei -- derselbe Schlüsselraum-Deckel gilt).
    val embedAssetRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val embedLoginPageRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes, maxTrackedKeys = 50_000)
    val embedSessionRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)
    val embedAdminStatusRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.4.33 "Veranstaltungsliste als Embed-Widget" -- read-only, public-by-design (see
    // registerEmbedEventsFeedRoutes' own KDoc), 60/min consistent with the OTHER read/no-write embed
    // endpoints above (embedAssetRateLimiter/embedSessionRateLimiter), not the strict 5-30/hour
    // budgets reserved for money/write paths below.
    // V1.9.82 -- per-member budgets for the event import (10 previews / 5 commits per minute).
    val eventImportPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes, maxTrackedKeys = 1_000)
    val eventImportCommitRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes, maxTrackedKeys = 1_000)
    // V1.9.105: same budgets for the article import.
    val articleImportPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes, maxTrackedKeys = 1_000)
    val articleImportCommitRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes, maxTrackedKeys = 1_000)
    // V1.9.106: image ZIP of the article import (preview is the CPU-heavy one: it decodes every image).
    val articleImportImagesPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 3, window = 1.minutes, maxTrackedKeys = 1_000)
    val articleImportImagesCommitRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes, maxTrackedKeys = 1_000)
    // V1.9.106: bulk approval of imported articles (approveArticle itself has no rate limit; this is deliberately its own budget).
    val articleBulkApproveRateLimiter = FederationInboxRateLimiter(maxRequests = 5, window = 1.minutes, maxTrackedKeys = 1_000)
    val embedEventsFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // V1.9.82 -- the archive feed's own budget (paging the archive must not use up the main feed's 60/min).
    val embedEventsPastFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- same posture as embedEventsFeedRateLimiter above.
    val embedArticlesFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    // Welle V1.9.20 -- ONE shared budget for the three read-only profile feeds (board/politicians/chapters).
    // V1.9.315 -- GET /api/embed/v1/join, ONE shared instance (never one per request).
    val embedJoinRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)
    val embedProfilesFeedRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)

    // Welle V1.4.1b "Öffentliche Website-Integration -- anonymer Spenden-Pfad" -- der schärfste
    // Limiter dieser Codebase. Der EINZIGE unauthentifizierte Endpunkt, der auf Zuruf eines Fremden
    // einen echten Stripe-API-Aufruf und zwei DB-INSERTs auslöst. embedDonationPageRateLimiter
    // (die beiden Rückkehr-Seiten UND der OPTIONS-Preflight des Checkout-Endpunkts, siehe
    // EmbedDonationRoutes.kt) ist bewusst ein SEPARATER, deutlich großzügigerer Limiter, damit ein
    // Browser-Preflight nicht das 3/Stunde-Checkout-Budget verbrennt.
    //
    // Fix (Review MAJOR #4, 2026-09): embedDonationCheckoutRateLimiter wird NICHT mehr vom
    // Route-Handler selbst geprüft, sondern von AnonymousDonationCheckout.create, unmittelbar VOR
    // dem echten Stripe-Aufruf -- ein Honeypot-Treffer, ein nicht nutzbares Gateway, ein Betrag
    // außerhalb des Rahmens oder ein §25-PROHIBITED-Verdikt kosten dieses knappe 3/Stunde-Kontingent
    // dadurch nicht mehr. embedDonationCheckoutAttemptRateLimiter ist der NEUE, davon unabhängige
    // frühe Zulassungs-Filter (weiterhin im Route-Handler, vor dem JSON-Decode) -- eine reine
    // Flut-/DoS-Bremse, deutlich großzügiger, damit ein paar clientseitige Fehlversuche (Tippfehler
    // im Betrag, ein abgebrochener Stripe-Checkout) niemals das knappe echte Budget verbrauchen.
    val embedDonationCheckoutRateLimiter =
        FederationInboxRateLimiter(maxRequests = 3, window = 1.hours, maxTrackedKeys = 50_000)
    val embedDonationCheckoutAttemptRateLimiter =
        FederationInboxRateLimiter(maxRequests = 20, window = 1.hours, maxTrackedKeys = 50_000)
    val embedDonationPageRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes, maxTrackedKeys = 50_000)

    // V1.3.0 -- IDsgvoService.grantPublicRankingConsent, an AUTHENTICATED, member-keyed write path
    // (see DsgvoService's own requireWithinRate-style guard) -- 10/min, same budget
    // sepaMandateWriteRateLimiter/dunningIssueRateLimiter already use for a comparable
    // low-frequency member self-service write.
    val publicRankingConsentWriteRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)

    // Security-Fix (Review): .revokePublicRankingConsent gets its OWN, separate, more generous
    // limiter/bucket -- never publicRankingConsentWriteRateLimiter itself. Art. 7(3) DSGVO requires
    // withdrawing consent to be no harder than giving it; sharing one budget meant a member who
    // exhausted the GRANT budget (e.g. toggling the /dsgvo-rights switch) could have their very
    // next REVOKE rejected, leaving their name publicly visible for up to the window length. See
    // DsgvoService.consentRevokeRateLimiter KDoc.
    val publicRankingConsentRevokeRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)

    // V1.3.1 "API-Fundament, lesend" -- GET /api/v1/*. Pre-auth (IP-keyed, before the API-key hash
    // lookup) mirrors socialPublicReadRateLimiter/publicTransparencyRateLimiter's own
    // maxTrackedKeys=50_000 posture (unbounded-by-membership key space, see FederationInboxRateLimiter
    // KDoc "Bounded-eviction hardening"). Post-auth (per-API-key) is a SEPARATE, more generous budget
    // -- a legitimate authenticated integration must not share the anonymous-caller budget.
    val publicApiPreAuthRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000)
    val publicApiPostAuthRateLimiter = FederationInboxRateLimiter(maxRequests = 60, window = 1.minutes)

    // V1.3.1 -- IApiKeyService's three SEPARATE budgets, see ApiKeyService's own KDoc for why
    // issue/revoke/reissue never share an instance/cap.
    val apiKeyIssueRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
    val apiKeyRevokeRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes)
    val apiKeyReissueRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes)

    // Fix (2026-08-14): must be installed BEFORE anything that reads call.request.origin (every
    // plugin/route below, plus every IP-keyed rate limiter in AuthRoutes/RegistrationService/
    // FederationRoutes/OidcRoutes) -- XForwardedHeaders overrides ApplicationRequest.origin from
    // the X-Forwarded-For/-Proto/-Host headers a reverse proxy sets (verified live via tcpdump
    // against the actual VPS 4000 test deployment's Apache config: mod_proxy adds these
    // automatically, no explicit RequestHeader directive needed). Deliberately harmless when there
    // is no reverse proxy in front (local dev, `./gradlew run`): with no X-Forwarded-* headers
    // present, origin falls back to the same raw connection info it always had.
    //
    // Does NOT affect call.request.local, which every caller below explicitly avoids for exactly
    // this reason -- see e.g. AuthRoutes.kt's own ipKey computation.
    //
    // useLastProxy() is REQUIRED, not cosmetic -- the zero-config default (useFirstProxy(), see
    // XForwardedHeadersConfig) takes the FIRST comma-separated X-Forwarded-For entry. Verified live
    // (tcpdump again) that Apache's mod_proxy_http APPENDS to, rather than replaces, an
    // attacker-supplied X-Forwarded-For header: curling the public HTTPS endpoint with a
    // self-supplied "X-Forwarded-For: 6.6.6.6-SPOOFED" arrived at this process as
    // "X-Forwarded-For: 6.6.6.6-SPOOFED, <real client IP>". With the default config that spoofed
    // first value would have become origin.remoteHost -- letting any external client defeat every
    // IP-keyed rate limiter above by sending a fresh fake value per request, the exact opposite of
    // this fix's purpose. useLastProxy() takes the LAST entry instead -- the one Apache itself just
    // appended -- which is correct for and relies on this deployment's topology having exactly ONE
    // trusted hop (Apache, on the same machine) between the internet and this process; if a second
    // reverse proxy is ever added in front of Apache, this needs skipLastProxies(N) instead.
    //
    // V0.11.0 FRIEND-wave review (2026-08-16): PROD_HOST's reverse proxy has since migrated from Apache
    // to Caddy (see the vault's "Infrastruktur PdV" migration notes). Caddy's own `reverse_proxy`
    // directive has the SAME append-not-replace default behaviour for X-Forwarded-For described
    // above (it adds the immediate client's IP onto whatever header arrived, never strips/replaces
    // an attacker-supplied prefix), so useLastProxy()'s "exactly ONE trusted hop" reasoning should
    // still hold unmodified with Caddy in that hop instead of Apache. **This has NOT been
    // re-verified live against the actual Caddy config the way the original fix was tcpdump-
    // verified against Apache** -- do that (curl the public endpoint with a self-supplied
    // X-Forwarded-For, confirm Caddy appends rather than replaces) before relying on this for a new
    // security-sensitive rate limiter, and update this comment (and its Apache-specific wording
    // above) once confirmed.
    install(XForwardedHeaders) {
        useLastProxy()
    }
    install(LapisSecurityHeaders)
    // V1.9.389 (SEC-10): own line format -- the default logs the whole URI including query and token path segments.
    install(CallLogging) {
        logger = LoggerFactory.getLogger("network.lapis.cloud.server.AccessLog")
        format { call -> AccessLogFormat.line(call) }
        // V1.9.390 (REL-05): the container health probe would add a line every 30 seconds.
        filter { call -> call.request.path() != "/healthz" }
    }
    // V1.4.23, Audit-Befund N3 (teilweise): ein Konfigurations-Block, der KEINEN Encoder registriert, laesst
    // Ktors Defaults (gzip/deflate/identity samt Standard-Bedingungen) unangetastet -- der Plugin-Aufbau ruft
    // `default()` genau dann, wenn `encoders` leer ist (verifiziert im Bytecode von
    // `io.ktor.server.plugins.compression.CompressionKt`). Nur die zusaetzliche Ausschluss-Bedingung kommt
    // hinzu. `image/webp` ist bereits verlustbehaftet komprimiert: gzip darauf kostet CPU pro Anfrage und
    // bringt praktisch nichts -- relevant, weil die sechs Hintergrundbilder ueber `/assets` OHNE
    // Authentisierung erreichbar sind. Bewusst NICHT ausgeschlossen ist `application/wasm`: dort waere der
    // Tausch schlecht, weil die 9,4-MB-Datei gzip-komprimiert auf etwa ein Drittel schrumpft -- ohne
    // Kompression wuerde der Erstaufruf (besonders ueber Mobilfunk) dreimal so teuer. V1.9.394: die grossen
    // Client-Dateien (Bundle, Chunks, WASM) kommen aus dem Build vorkomprimiert (.br/.gz, siehe
    // `docs/architecture/client-delivery.adoc`); dieses Plugin bleibt der Rueckfall, wenn die Variante fehlt.
    install(Compression) { lapisDefaults() }
    // V0.7.3 Basis-Mehrseiten-UI: PartialContent (HTTP Range, for large JS/asset bundles) and
    // AutoHeadResponse (HEAD for the same GET routes) back the staticFiles() registration below --
    // both dependencies were already declared (see gradle/libs.versions.toml) but unused until now.
    install(PartialContent)
    install(AutoHeadResponse)
    install(StatusPages) {
        exception<UnauthenticatedException> { call, cause ->
            call.respondText(cause.message, status = HttpStatusCode.Unauthorized)
        }
        exception<ForbiddenException> { call, cause ->
            call.respondText(cause.message, status = HttpStatusCode.Forbidden)
        }
        installSqlExceptionHandler()
        // V1.9.395: non-RPC routes answer a restore in progress (or a busy database) with 503 instead of 500.
        exception<ServiceBusyException> { call, _ ->
            call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, "30")
            call.respondText("The server is busy, please retry shortly.", status = HttpStatusCode.ServiceUnavailable)
        }
    }

    // V1.9.55: must precede initRpc (see RpcErrorSanitizer KDoc).
    installRpcErrorSanitizer()
    // V1.9.392 (PERF-03/REL-04): request bodies run on a bounded IO dispatcher, not on the Netty call group. MUST stay directly after the
    // sanitizer, so that its DbFailureContext is inherited across the thread switch (see installRequestOffload KDoc).
    installRequestOffload()
    // V1.9.82: 413 before Kilua reads the body of the event-import route (size guard, see EventImportBodyLimit).
    installEventImportBodyLimit()
    // V1.9.105: same 413-before-Kilua guard for the article-import route.
    installArticleImportBodyLimit()
    // V1.9.106: the same, before authentication, for the two multipart image-ZIP routes of the article import.
    installArticleImportImagesBodyLimit()

    // initRpc installs its own ContentNegotiation (JSON) plugin internally, configured for the
    // RPC serializers module — installing another one ourselves would collide with it
    // (DuplicatePluginException).
    initRpc {
        registerService(IPingService::class) { PingService() }
        registerService(
            IMemberService::class,
        ) { call ->
            MemberService(
                call = call,
                passwordResetMailer = passwordResetMailer,
                adminPasswordResetNotificationMailer = adminPasswordResetNotificationMailer,
                mailProviderState = mailProviderState,
                adminPasswordMailTargetRateLimiter = adminPasswordMailTargetRateLimiter,
                adminPasswordMailActorRateLimiter = adminPasswordMailActorRateLimiter,
                adminPasswordNotificationTargetRateLimiter = adminPasswordNotificationTargetRateLimiter,
                memberCardIssueRateLimiter = memberCardIssueRateLimiter,
                memberAddressAdminReadRateLimiter = memberAddressAdminReadRateLimiter,
                peerNotificationMailer = peerNotificationMailer,
                externalMemberIdConfig = externalMemberIdConfig,
            )
        }
        // Welle V1.9.56 "E-Mail-Änderung absichern" -- the only way to change an existing member's login address.
        registerService(IMemberEmailChangeService::class) { call -> MemberEmailChangeService(call = call, domain = emailChangeService) }
        // Welle V1.9.57 "Admin-Peer-Schutz" -- the four-eyes lifecycle of the actions against another administrator.
        registerService(
            IPrivilegedActionService::class,
        ) { call -> PrivilegedActionRpcService(call = call, domain = privilegedActionService) }
        registerService(IContributionService::class) { call -> ContributionService(call) }
        registerService(IContributionReliefService::class) { call -> ContributionReliefService(call) }
        // Welle V1.4.11 -- reuses documentStorageRoot with a "travel-expenses/" storage-key
        // prefix, no new env var/volume (see TravelExpenseReceiptRoutes KDoc).
        registerService(
            ITravelExpenseService::class,
        ) { call ->
            TravelExpenseService(
                call = call,
                receiptStorageRoot = documentStorageRoot,
                secretEncryptionKey = sepaConfig.secretEncryptionKey,
                previewRateLimiter = travelContactHintPreviewRateLimiter,
            )
        }
        // Welle V1.9.4 -- reuses documentStorageRoot with a "conference-backgrounds/" storage-key
        // prefix, same convention as travel-expense receipts above.
        registerService(
            IConferenceBackgroundService::class,
        ) { call -> ConferenceBackgroundService(call = call, storageRoot = documentStorageRoot) }
        // Welle V1.9.19 "Mitglieder-Foto" -- RPC companion of the byte-carrying member-photo routes.
        registerService(IMemberPhotoService::class) { call ->
            MemberPhotoService(
                call = call,
                storage = memberPhotoStorage,
                visibilityRateLimiter = memberPhotoVisibilityRateLimiter,
                moderationRateLimiter = memberPhotoModerationRateLimiter,
                baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            )
        }
        // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale".
        registerService(IVolunteerAllowanceService::class) { call -> VolunteerAllowanceService(call) }
        registerService(IMemberFinancialHistoryService::class) { call -> MemberFinancialHistoryService(call) }
        registerService(
            IMemberAnniversaryService::class,
        ) { call -> MemberAnniversaryService(call = call, todayRateLimiter = memberAnniversaryTodayLimiter) }
        registerService(
            IBoardMemberMapService::class,
        ) { call ->
            BoardMemberMapService(
                call = call,
                basemap = memberMapBasemap,
                centroids = postalCodeCentroids,
                placeSearchIndex = placeSearchIndex,
            )
        }
        // Welle V1.9.59 "Mitgliederzahlen ueber Zeit" -- BOARD/ADMIN-only history of the member counts per status.
        registerService(IMemberStatisticsService::class) { call -> MemberStatisticsService(call = call) }
        registerService(IMemberHonorService::class) { call -> MemberHonorService(call = call) }
        registerService(IMemberFamilyService::class) { call -> MemberFamilyService(call = call) }
        registerService(IDocumentService::class) { call -> DocumentService(call = call, storageSpaceReader = documentStorageSpaceReader) }
        registerService(IMailingService::class) { call ->
            MailingService(
                call = call,
                deliveryWorker = mailingDeliveryWorker,
                deliveryMode = mailingDeliveryMode,
                branding = mailBranding,
                attachmentStorageRoot = documentStorageRoot,
                budget = mailBudgetStore,
                sendDelay = mailingSendDelay,
            )
        }
        // Welle V1.9.81 -- ADMIN-only health card of the mail pipeline.
        registerService(IMailDeliveryStatusService::class) { call ->
            MailDeliveryStatusService(call = call, budget = mailBudgetStore, outboxEnabled = mailOutbox != null)
        }
        // Welle V1.9.237 "Neue Nachricht" -- ONE limiter for the whole application (the services are built per call); resets on restart.
        val directMessageRateLimiter = DirectMessageRateLimiter()
        registerService(IDirectMessageService::class) { call -> DirectMessageService(call = call, rateLimiter = directMessageRateLimiter) }
        registerService(ICarpoolService::class) { call -> CarpoolService(call = call, deps = carpoolDepsWithTranslation) }
        // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)".
        registerService(IRegionalChapterService::class) { call ->
            RegionalChapterService(
                call = call,
                crestStorage = chapterCrestStorage,
                baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            )
        }
        // Welle V1.9.20 "Öffentliche Seiten" -- the member's own short introduction (Vorstand/Politiker pages).
        registerService(IMemberPublicProfileService::class) { call ->
            MemberPublicProfileService(
                call = call,
                writeRateLimiter = memberPublicProfileWriteRateLimiter,
                moderationRateLimiter = memberPublicProfileModerationRateLimiter,
            )
        }
        registerService(
            IDsgvoService::class,
        ) { call ->
            DsgvoService(
                call = call,
                consentRateLimiter = publicRankingConsentWriteRateLimiter,
                consentRevokeRateLimiter = publicRankingConsentRevokeRateLimiter,
            )
        }
        registerService(IGovernanceService::class) { call ->
            GovernanceService(
                call = call,
                eventOnline = eventOnline,
                connectedMembers = conferenceConnectedMembers,
                secretBallotStreamGuard = secretBallotStreamGuard,
                votingRightPolicy = votingRightPolicy,
                documentStorageRoot = documentStorageRoot,
            )
        }
        registerService(IElectionService::class) { call ->
            ElectionService(call = call, streamGuard = secretBallotStreamGuard, votingRightPolicy = votingRightPolicy)
        }
        registerService(IVotingProxyService::class) { call ->
            VotingProxyService(
                call = call,
                votingRightPolicy = votingRightPolicy,
                searchRateLimiter = directMessageRateLimiter,
            )
        }
        registerService(IWrittenResolutionService::class) { call ->
            WrittenResolutionService(call = call, votingRightPolicy = votingRightPolicy)
        }
        registerService(IPollService::class) { call -> PollService(call = call) }
        registerService(
            ISystemicConsensusService::class,
        ) { call ->
            SystemicConsensusService(call = call, streamGuard = secretBallotStreamGuard, votingRightPolicy = votingRightPolicy)
        }
        registerService(IAccountingService::class) { call -> AccountingService(call) }
        registerService(IFiscalYearCloseService::class) { call -> FiscalYearCloseService(call) }
        registerService(IAccountingExportService::class) { call ->
            AccountingExportService(
                call = call,
                secretBox = accountingExportSecretBox,
                adaptersByProvider = accountingExportAdapters,
                testRateLimiter = accountingExportTestRateLimiter,
                startExportRateLimiter = accountingExportStartRateLimiter,
                previewRateLimiter = accountingExportPreviewRateLimiter,
            )
        }
        registerService(IOrganizationSettingsService::class) { call ->
            OrganizationSettingsService(
                call = call,
                pulpitRecording = pulpitRecordingCoordinator,
                recordingInfrastructureAvailable = conferenceRecordingConfig.enabled && conferenceConfig.enabled,
                broadcastViewCountRateLimiter = broadcastViewDefaultCountRateLimiter,
                broadcastViewApplyRateLimiter = broadcastViewDefaultApplyRateLimiter,
                translationOperatorReady = translationService.isOperational,
                pushOperatorConfigured = pushConfig != null,
                noticeMailAvailable = mailProviderState.isConfigured && mailDispatcher.hasDurableOutbox,
            )
        }
        registerService(IOrganizationTimeZoneService::class) { call -> OrganizationTimeZoneService(call) }
        registerService(
            IPostalMailService::class,
        ) { call -> PostalMailService(call = call, storageRoot = documentStorageRoot, postalMailProvider = postalMailProvider) }
        registerService(IBoardMembershipService::class) { call -> BoardMembershipService(call) }
        registerService(IAuditLogService::class) { call -> AuditLogService(call) }
        registerService(IBackupService::class) { call -> BackupService(call) }
        registerService(IDsgvoComplianceService::class) { call -> DsgvoComplianceService(call) }
        registerService(ILtrLedgerService::class) { call -> LtrLedgerService(call = call) }
        registerService(ICrowdfundingService::class) { call -> CrowdfundingService(call = call) }
        registerService(IPeerTransferService::class) { call -> PeerTransferService(call = call) }
        registerService(
            IPriceOracleService::class,
        ) { call ->
            PriceOracleService(
                call = call,
                orchestrator = priceOracleOrchestrator,
                snapshotPollerEnabled = priceOracleSnapshotConfig.enabled,
            )
        }
        registerService(IPoliticianService::class) { call -> PoliticianService(call = call) }
        // V1.9.320: Fiat (EUR) auctions seal the seller's payment details with the same LAPIS_SECRET_ENCRYPTION_KEY as the SEPA/travel IBANs.
        registerService(
            IAuctionService::class,
        ) { call ->
            AuctionService(
                call = call,
                secretEncryptionKey = sepaConfig.secretEncryptionKey,
                hintResolveLimiter = auctionHintResolveRateLimiter,
                translation = translationService,
                translationLimiter = auctionTranslationRateLimiter,
            )
        }
        registerService(
            ISepaService::class,
        ) { call ->
            SepaService(
                call = call,
                sepaConfig = sepaConfig,
                documentStorageRoot = documentStorageRoot,
                mandateWriteRateLimiter = sepaMandateWriteRateLimiter,
            )
        }
        registerService(IPaymentGatewayService::class) { call ->
            PaymentGatewayService(
                call = call,
                pspConfigState = pspConfigState,
                paypalConfigState = paypalConfigState,
                gateways = pspGateways,
                checkoutCreateRateLimiter = paymentCheckoutCreateRateLimiter,
            )
        }
        registerService(
            IDunningService::class,
        ) { call ->
            DunningService(
                call = call,
                dunningConfig = dunningConfig,
                documentStorageRoot = documentStorageRoot,
                issueRateLimiter = dunningIssueRateLimiter,
            )
        }
        registerService(IVatService::class) { call -> VatService(call) }
        registerService(
            ISocialNetworkService::class,
        ) { call ->
            SocialNetworkService(
                call = call,
                createRateLimiter = socialCreateRateLimiter,
                readRateLimiter = socialReadRateLimiter,
                boostRateLimiter = socialBoostRateLimiter,
                moderationRateLimiter = socialModerationRateLimiter,
                reportRateLimiter = socialReportRateLimiter,
                attachedImageStorage = attachedImageStorage,
            )
        }
        registerService(IAuthService::class) { call ->
            AuthService(
                call = call,
                aiAssistantEnabled = aiConfig.isOperational,
                keycloakConfig = keycloakConfig,
                mcpEnabled = mcpConfig.isOperational,
                mcpWriteEnabled = mcpConfig.isWriteOperational,
                changePasswordRateLimiter = changePasswordRateLimiter,
                votingRightPolicy = votingRightPolicy,
            )
        }
        if (aiConfig.isOperational && aiLlmClient != null) {
            registerService(IAiAssistantService::class) { call ->
                AiAssistantService(
                    call = call,
                    config = aiConfig,
                    pipeline =
                        StatuteQaPipeline(
                            retriever = aiRetriever,
                            llmClient = aiLlmClient,
                            auditSink = aiAuditSink,
                            config = aiConfig,
                        ),
                    indexer = aiIndexer,
                    rateLimiter = aiRateLimiter,
                )
            }
        } else {
            // Not operational: answer every call with AiFeatureDisabledException instead of Kilua RPC's
            // unhandled 500 for an unregistered service -- see DisabledAiAssistantService KDoc.
            registerService(IAiAssistantService::class) { DisabledAiAssistantService() }
        }
        // Welle V1.8.1 -- IMcpAccessService is ALWAYS registered (unlike IAiAssistantService's own
        // conditional block above, this one has no "aiLlmClient != null" analogue to wait on) --
        // see DisabledMcpAccessService KDoc.
        if (mcpConfig.isOperational) {
            registerService(IMcpAccessService::class) { call ->
                McpAccessService(call = call, config = mcpConfig, writeRateLimiter = mcpAccessSwitchRateLimiter)
            }
        } else {
            registerService(IMcpAccessService::class) { DisabledMcpAccessService() }
        }
        registerService(
            IRegistrationService::class,
        ) { call ->
            RegistrationService(
                call = call,
                registrationRateLimiter = registrationRateLimiter,
                friendRegistrationRateLimiter = friendRegistrationRateLimiter,
                friendSignupIpRateLimiter = friendSignupIpRateLimiter,
                friendVerificationMailer = friendVerificationMailer,
                // Review finding 3 fix -- reuse the SAME KeycloakConfig singleton already loaded
                // above (avoids a second, redundant env-var parse; see RegistrationService
                // constructor KDoc "Keycloak mode").
                keycloakConfig = keycloakConfig,
                peerNotificationMailer = peerNotificationMailer,
                peerMailProviderState = mailProviderState,
                membershipDecisionMailer = membershipDecisionMailer,
            )
        }
        registerService(IFederationService::class) { call -> FederationService(call) }
        registerService(ITrustAnchorService::class) { call -> TrustAnchorService(call) }
        // V1.7.2 sub-wave 2a "Keycloak als externe Benutzerverwaltung -- UI (Server-Seite)" --
        // reuses the SAME KeycloakConfig singleton already loaded above (see IRegistrationService's
        // own registration a few lines up for the identical "avoid a second, redundant env-var
        // parse" reasoning).
        registerService(IKeycloakLinkService::class) { call ->
            KeycloakLinkService(call = call, keycloakConfig = keycloakConfig, notificationMailer = keycloakLinkNotificationMailer)
        }
        registerService(IConferenceService::class) { call ->
            ConferenceService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                createRoomRateLimiter = conferenceRoomRateLimiter,
                joinRoomRateLimiter = conferenceJoinRateLimiter,
                leaveRoomRateLimiter = conferenceLeaveRateLimiter,
                listRateLimiter = conferenceListRateLimiter,
                guestInfoRateLimiter = conferenceGuestInfoRateLimiter,
                guestAccessRateLimiter = conferenceGuestAccessRateLimiter,
                whiteboardState = conferenceWhiteboardState,
                notesState = conferenceNotesState,
                conferenceMeetingBindRateLimiter = conferenceMeetingBindRateLimiter,
                roomVotingStateRateLimiter = roomVotingStateRateLimiter,
                audioGrantState = conferenceAudioGrantState,
                votingRightPolicy = votingRightPolicy,
            )
        }
        registerService(IConferenceModerationService::class) { call ->
            ConferenceModerationService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                config = conferenceConfig,
                audioGrantState = conferenceAudioGrantState,
                muteAllRateLimiter = conferenceMuteAllRateLimiter,
                muteOneRateLimiter = conferenceMuteOneRateLimiter,
                requestUnmuteRateLimiter = conferenceRequestUnmuteRateLimiter,
                policyRateLimiter = conferencePolicyRateLimiter,
                broadcastViewRateLimiter = conferenceBroadcastViewRateLimiter,
                joinLeaveSoundsRateLimiter = conferenceJoinLeaveSoundsRateLimiter,
                reactionsRateLimiter = conferenceReactionsRateLimiter,
                pauseCoordinator = conferenceRoomPauseCoordinator,
                previewRateLimiter = conferenceMutePreviewRateLimiter,
                screenShareGrants = eventGuestScreenShareGrants,
                guestScreenShareRateLimiter = guestScreenShareRateLimiter,
                guestScreenShareTargetRateLimiter = guestScreenShareTargetRateLimiter,
                guestScreenShareReadRateLimiter = guestScreenShareReadRateLimiter,
            )
        }
        registerService(IConferenceHandService::class) { call ->
            ConferenceHandService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                config = conferenceConfig,
                state = conferenceHandQueueState,
                ownHandRateLimiter = conferenceHandOwnRateLimiter,
                readRateLimiter = conferenceHandReadRateLimiter,
                lowerOneRateLimiter = conferenceHandLowerOneRateLimiter,
                lowerAllRateLimiter = conferenceHandLowerAllRateLimiter,
            )
        }
        registerService(IVideoOverlayService::class) { call ->
            VideoOverlayService(call = call, storage = videoOverlayStorage, instanceLogo = videoOverlayInstanceLogo)
        }
        registerService(IEncounterSpaceService::class) { call ->
            EncounterSpaceService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                moderationState = encounterModerationState,
                blessingState = encounterBlessingState,
                bellState = encounterBellState,
                floorState = encounterFloorState,
                floorEnforcer = encounterFloorEnforcer,
                pulpitRecording = pulpitRecordingCoordinator,
                seatState = encounterSeatState,
                tableState = encounterTableState,
                entryNotifier = encounterEntryNotifier,
                listRateLimiter = encounterListRateLimiter,
                enterRateLimiter = encounterEnterRateLimiter,
                leaveRateLimiter = encounterLeaveRateLimiter,
                openCloseRateLimiter = encounterOpenCloseRateLimiter,
                moderationRateLimiter = encounterModerationRateLimiter,
                configRateLimiter = encounterConfigRateLimiter,
                seatRateLimiter = encounterSeatRateLimiter,
                tableRateLimiter = encounterTableRateLimiter,
                tableTokenRateLimiter = encounterTableTokenRateLimiter,
                floorRateLimiter = encounterFloorRateLimiter,
                floorBurstRateLimiter = encounterFloorBurstRateLimiter,
                floorStateRateLimiter = encounterFloorStateRateLimiter,
                mapState = encounterMapState,
                mapEnterRateLimiter = encounterMapEnterRateLimiter,
                mapMoveRateLimiter = encounterMapMoveRateLimiter,
                mapSnapshotRateLimiter = encounterMapSnapshotRateLimiter,
                proximityConfig = encounterProximityConfig,
                proximityRuntime = encounterProximityState,
                proximityCoordinator = encounterProximityCoordinator,
                proximityTokenRateLimiter = encounterProximityTokenRateLimiter,
                knockState = encounterKnockState,
                knockStats = encounterKnockStats,
                knockRateLimiter = encounterKnockRateLimiter,
                knockStateRateLimiter = encounterKnockStateRateLimiter,
                videoConfig = encounterVideoBubbleConfig,
                config = conferenceConfig,
            )
        }
        registerService(IConferenceBreakoutService::class) { call ->
            ConferenceBreakoutService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                config = conferenceConfig,
                createRateLimiter = conferenceBreakoutCreateRateLimiter,
                assignRateLimiter = conferenceBreakoutAssignRateLimiter,
                recallRateLimiter = conferenceBreakoutRecallRateLimiter,
                tokenRateLimiter = conferenceBreakoutTokenRateLimiter,
                audioGrantState = conferenceAudioGrantState,
            )
        }
        registerService(IConferenceRecordingService::class) { call ->
            ConferenceRecordingService(
                call = call,
                ffmpegAvailable = ffmpegAvailable,
                config = conferenceConfig,
                recordingConfig = conferenceRecordingConfig,
                // Wake the poller right after a recording row is committed -- see RecordingPoller
                // KDoc "requestTick" (ELB finding 2026-09-27: first seconds missing).
                onRecordingStarted = { recordingPoller.requestTick() },
                // V1.9.107: process-wide limiter (the service itself is constructed per call) and poller wake-up after a manual retry.
                retryCompositionRateLimiter = recordingRetryRateLimiter,
                onCompositionRetried = { recordingPoller.requestTick() },
                // V1.9.109: "Neu berechnen" -- process-wide limiter, the document store's volume for the disk check, poller wake-up.
                recomputeRateLimiter = recordingRecomputeRateLimiter,
                documentStorageRoot = documentStorageRoot,
                onRecomputeRequested = { recordingPoller.requestTick() },
            )
        }
        registerService(IConferenceWhiteboardService::class) { call ->
            ConferenceWhiteboardService(
                call = call,
                documentStorageRoot = documentStorageRoot,
                whiteboardState = conferenceWhiteboardState,
                config = conferenceConfig,
                readRateLimiter = conferenceWhiteboardReadRateLimiter,
                commitRateLimiter = conferenceWhiteboardCommitRateLimiter,
                clearRateLimiter = conferenceWhiteboardClearRateLimiter,
                saveRateLimiter = conferenceWhiteboardSaveRateLimiter,
            )
        }
        registerService(IConferenceNotesService::class) { call ->
            ConferenceNotesService(
                call = call,
                documentStorageRoot = documentStorageRoot,
                notesState = conferenceNotesState,
                config = conferenceConfig,
                readRateLimiter = conferenceNotesReadRateLimiter,
                createRateLimiter = conferenceNotesCreateRateLimiter,
                editRateLimiter = conferenceNotesEditRateLimiter,
                deleteRateLimiter = conferenceNotesDeleteRateLimiter,
                saveRateLimiter = conferenceNotesSaveRateLimiter,
            )
        }
        registerService(IConferenceStreamingService::class) { call ->
            ConferenceStreamingService(
                call = call,
                liveKitEgressClient = liveKitEgressClient,
                config = conferenceConfig,
                streamingConfig = conferenceStreamingConfig,
                destinationRateLimiter = streamingDestinationRateLimiter,
                startStreamRateLimiter = streamingStartStreamRateLimiter,
                mutateRateLimiter = streamingMutateRateLimiter,
                readRateLimiter = streamingReadRateLimiter,
                broadcastInputRateLimiter = streamingBroadcastInputRateLimiter,
                reconnectRateLimiter = streamingReconnectRateLimiter,
            )
        }
        // V1.3.1 "API-Fundament, lesend".
        registerService(IApiKeyService::class) { call ->
            ApiKeyService(
                call = call,
                issueRateLimiter = apiKeyIssueRateLimiter,
                revokeRateLimiter = apiKeyRevokeRateLimiter,
                reissueRateLimiter = apiKeyReissueRateLimiter,
            )
        }
        // Welle V1.3.2 "Webhooks" (ausgehend).
        registerService(IWebhookService::class) { call ->
            WebhookService(
                call = call,
                config = webhookConfig,
                secretBox = webhookSecretBox,
                configureRateLimiter = webhookConfigureRateLimiter,
                secretRotateRateLimiter = webhookSecretRotateRateLimiter,
                testRateLimiter = webhookTestRateLimiter,
                deliveryLogRateLimiter = webhookDeliveryLogRateLimiter,
            )
        }
        // Welle V1.4.2 "Interessenten-/Sympathisanten-CRM".
        registerService(ICrmService::class) { call ->
            CrmService(
                call = call,
                contactWriteRateLimiter = crmContactWriteRateLimiter,
                interactionWriteRateLimiter = crmInteractionWriteRateLimiter,
            )
        }
        // Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung".
        registerService(IEventService::class) { call ->
            EventService(
                call = call,
                checkoutGateways = pspGateways,
                baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
                mailDispatcher = mailDispatcher,
                writeRateLimiter = eventWriteRateLimiter,
                checkInRateLimiter = eventCheckInRateLimiter,
                seriesPreviewRateLimiter = eventSeriesPreviewRateLimiter,
                eventOnline = eventOnline,
                messageNotifier = eventMessageNotifier,
                translationOperatorReady = translationService.isOperational,
                deleteCoverFile = { eventCoverStorage.delete(it) },
            )
        }
        // Welle V1.4.5.1 "Kontoauszugs-Import (CSV/MT940)".
        registerService(IBankStatementService::class) { call ->
            BankStatementService(call = call, secretBox = bankStatementSecretBox)
        }
        // Welle V1.4.14 "Mehrere Bankkonten" + Wave 2 "FinTS/HBCI-Live-Kontoabruf". finTsClient
        // implements BOTH FinTsStatementFetcher (wired above into finTsPoller only) and
        // FinTsSetupClient (wired here into BankAccountService only) -- see Application.kt's own
        // finTsClient KDoc comment above.
        registerService(IBankAccountService::class) { call ->
            BankAccountService(call = call, finTsSetupClient = finTsClient, secretBox = bankStatementSecretBox)
        }
        // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung".
        registerService(IOpenItemService::class) { call -> OpenItemService(call) }
        registerService(IReceivableDunningService::class) { call -> ReceivableDunningService(call) }
        // Welle V1.4.3.4 "Raumverwaltung für Veranstaltungen".
        registerService(IEventRoomService::class) { call -> EventRoomService(call) }
        // Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import" -- BOARD/ADMIN import of past events.
        registerService(IEventImportService::class) { call ->
            EventImportService(
                call = call,
                previewRateLimiter = eventImportPreviewRateLimiter,
                commitRateLimiter = eventImportCommitRateLimiter,
            )
        }
        // Welle V1.4.3.5 "Catering-Management für Veranstaltungen".
        registerService(ICateringService::class) { call -> CateringService(call) }
        // Welle V1.4.3.7 "Helfer-/Schichtplanung für Veranstaltungen".
        registerService(IEventVolunteerService::class) { call ->
            EventVolunteerService(call = call, writeRateLimiter = eventVolunteerWriteRateLimiter)
        }
        // Welle V1.4.34/V1.4.36 "Nachrichten-/Artikel-Modul" -- was missing entirely before this
        // wave (see implementation plan §0 finding 1): the RPCs existed on the server but were
        // never reachable from a client.
        registerService(IArticleService::class) { call ->
            ArticleService(
                call = call,
                baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
                previewRateLimiter = articlePreviewRateLimiter,
                draftCreateRateLimiter = articleDraftCreateRateLimiter,
                draftUpdateRateLimiter = articleDraftUpdateRateLimiter,
                reviewNotifier = articleReviewNotificationMailer,
                coverStorage = articleCoverStorage,
            )
        }
        // Welle V1.9.105 "Artikel-Import" -- BOARD/ADMIN import of legacy articles.
        registerService(IArticleImportService::class) { call ->
            ArticleImportService(
                call = call,
                previewRateLimiter = articleImportPreviewRateLimiter,
                commitRateLimiter = articleImportCommitRateLimiter,
                bulkApproveRateLimiter = articleBulkApproveRateLimiter,
            )
        }
        // V1.9.133 display-only conference timer. Kilua numbers routes by declaration order, so a new service is ALWAYS appended at the end;
        // ConferenceTimerServiceEventGuardTripwireTest pins the tail order (timer, agreement texts, pulpit recording, then the member finder).
        registerService(IConferenceTimerService::class) { call ->
            ConferenceTimerService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                config = conferenceConfig,
                state = conferenceTimerState,
                controlRateLimiter = conferenceTimerControlRateLimiter,
                readRateLimiter = conferenceTimerReadRateLimiter,
            )
        }
        // V1.9.134 administration of the registration texts.
        registerService(IAgreementTextAdminService::class) { call ->
            AgreementTextAdminService(call = call, previewRateLimiter = agreementTextPreviewRateLimiter)
        }
        // V1.9.143 optional recording of the pulpit of an encounter room. Since V1.9.201 the tenders (after the member finder) are the LAST registerService.
        registerService(IPulpitRecordingService::class) { call ->
            PulpitRecordingService(
                call = call,
                coordinator = pulpitRecordingCoordinator,
                controlRateLimiter = pulpitRecordingControlRateLimiter,
                readRateLimiter = pulpitRecordingReadRateLimiter,
                recordingInfrastructureAvailable = conferenceRecordingConfig.enabled && conferenceConfig.enabled,
            )
        }
        // V1.9.144 optional member finder. Since V1.9.224 the dashboard at the very end is the LAST registerService, the image gallery
        // second to last, the online counts third to last, the tenders fourth to last (Kilua numbers routes by declaration order).
        registerService(IMemberFinderService::class) { call ->
            MemberFinderService(call = call, rateLimiter = memberFinderRateLimiter)
        }
        // V1.9.201 tenders. Since V1.9.224 fourth to last (Kilua numbers routes by declaration order).
        registerService(ITenderService::class) { call ->
            TenderService(
                call = call,
                previewRateLimiter = tenderDescriptionPreviewRateLimiter,
                votingRightPolicy = votingRightPolicy,
                payoutNotificationMailer = tenderPayoutNotificationMailer,
            )
        }
        // V1.9.215 online counts (admin dashboard tile). Third to last since V1.9.224 (the dashboard is the LAST registerService;
        // Kilua numbers routes by declaration order).
        registerService(IOnlineCountsService::class) { call ->
            OnlineCountsService(call = call)
        }
        // V1.9.222 image gallery. Second to last since V1.9.224 (the dashboard is the LAST registerService; Kilua numbers routes by
        // declaration order).
        registerService(IAttachedImageService::class) { call ->
            AttachedImageService(
                call = call,
                storage = attachedImageStorage,
                writeRateLimiter = attachedImageWriteRateLimiter,
                readRateLimiter = attachedImageListRateLimiter,
            )
        }
        // V1.9.224 dashboard signals and sidebar counters. Second to last since V1.9.225 (the party report is the LAST registerService;
        // Kilua numbers routes by declaration order). The conference switch and the MCP switch are process configuration, the others are read per call.
        registerService(IDashboardService::class) { call ->
            DashboardService(
                call = call,
                caches = dashboardCaches,
                signalsRateLimiter = dashboardSignalsRateLimiter,
                navCountsRateLimiter = dashboardNavCountsRateLimiter,
                conferenceEnabled = conferenceConfig.enabled,
                mcpEnabled = mcpConfig.isOperational,
                votingRightPolicy = votingRightPolicy,
            )
        }
        // V1.9.225 party report (PartG), R1. Registered before the LupaBB sync, the Protokoll draft, the Protokoll finalisation and the
        // partner servers (Kilua numbers routes by declaration order). New methods of the interface go to its end, never in between.
        registerService(IPartyReportService::class) { call ->
            PartyReportService(
                call = call,
                writeRateLimiter = partgReportWriteRateLimiter,
                findingsRateLimiter = partgReportFindingsRateLimiter,
                freezeRateLimiter = partgReportFreezeRateLimiter,
                versionReadRateLimiter = partgReportVersionReadRateLimiter,
                exportConcurrency = partgReportExportConcurrency,
            )
        }
        // V1.9.226 LupaBB member master-data sync (ADMIN, manual). Registered before the Protokoll draft, the Protokoll finalisation and the
        // partner servers (Kilua numbers routes by declaration order). New methods of the interface go to its end, never in between.
        registerService(ILupaBbSyncService::class) { call ->
            LupaBbSyncService(
                call = call,
                runtime = lupaBbSyncRuntime,
                peerNotifier = PeerNotifier(mailer = peerNotificationMailer, mailProviderState = mailProviderState),
            )
        }
        // V1.9.239 Protokoll draft of a Sitzung (Welle D1). Registered before the Protokoll finalisation and the partner servers (Kilua numbers
        // routes by declaration order). New methods of the interface go to its end, never in between.
        registerService(IProtocolDraftService::class) { call ->
            ProtocolDraftService(call = call, votingRightPolicy = votingRightPolicy)
        }
        // V1.9.240 Protokoll fertigstellen (Welle D2). Second to last since V1.9.244 (the partner servers are the LAST registerService). New
        // methods of the interface go to its end, never in between.
        registerService(IMeetingProtocolService::class) { call ->
            MeetingProtocolService(call = call, storageRoot = documentStorageRoot, votingRightPolicy = votingRightPolicy)
        }
        // V1.9.244 Partnerserver P1 (ADMIN). Second to last since V1.9.246 (the activism module is the LAST registerService). New methods of the
        // interface go to its end, never in between.
        registerService(IPartnerServerService::class) { call ->
            PartnerServerService(
                call = call,
                probeRateLimiter = partnerProbeRateLimiter,
                carpoolFeedCounters = carpoolFeedCounters,
                carpoolFeedKeyAvailable = carpoolTeaserIds != null,
                auctionFeedCounters = auctionFeedCounters,
                auctionFeedKeyAvailable = auctionTeaserIds != null,
                translation = translationService,
            )
        }
        // V1.9.246 Aktionen A1. Second to last since V1.9.297 (the bulletin board is the LAST registerService). New methods of the interface go
        // to its end, never in between.
        registerService(IActivismService::class) { call ->
            ActivismService(call = call, limiter = activismRateLimiter)
        }
        // V1.9.297 Schwarzes Brett. Second to last since V1.9.304 (the room polls are the LAST registerService). The direct-message limiter is the SAME instance as the
        // message service's (a reply shares its budget); the board's own limiter is one for the whole process. New methods of the interface go to
        // its end, never in between.
        val noticeBoardDeps = NoticeBoardDeps(limiter = NoticeBoardRateLimiter(), directMessageRateLimiter = directMessageRateLimiter)
        registerService(INoticeBoardService::class) { call ->
            NoticeBoardService(call = call, deps = noticeBoardDeps)
        }
        // V1.9.304 Raum-Umfragen (A). Second to last since V1.9.316 (the meeting recognition is the LAST registerService). New methods of the interface go to its end.
        registerService(IConferenceRoomPollService::class) { call ->
            ConferenceRoomPollService(
                call = call,
                liveKitAdminClient = liveKitAdminClient,
                config = conferenceConfig,
                ltrBalanceProvider = LedgerBackedLtrBalanceProvider(),
                writeLimiter = roomPollWriteLimiter,
                answerLimiter = roomPollAnswerLimiter,
                stateLimiter = roomPollStateLimiter,
                versionLimiter = roomPollVersionLimiter,
                publicBaseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            )
        }
        // V1.9.316 LTR-Anerkennung fuer Sitzungsteilnahme. THIS is the LAST registerService (after IConferenceRoomPollService). New methods of the
        // interface go to its end, never in between.
        registerService(IMeetingRewardService::class) { call ->
            MeetingRewardService(call = call)
        }
        // V1.9.372 Sitzungsreihen. THIS is the LAST registerService (after IMeetingRewardService). New methods of the interface go to its end,
        // never in between. ONE limiter for the whole process (every write of every caller draws from the per-member key).
        registerService(IMeetingSeriesService::class) { call ->
            MeetingSeriesService(
                call = call,
                rateLimiter = meetingSeriesRateLimiter,
                votingPolicy = { externalMemberIdConfig.votingPolicy() },
            )
        }
        // V1.9.374 Einladung per E-Mail. Second to last since V1.9.378 (the invitation consent follows). New methods of the interface go to its end,
        // never in between. Its own limiter: preview, dispatch and list draw from the per-member key.
        registerService(IMeetingInvitationMailService::class) { call ->
            MeetingInvitationMailService(
                call = call,
                rateLimiter = meetingInvitationRateLimiter,
                durableOutbox = { mailProviderState.isConfigured && mailDispatcher.hasDurableOutbox },
            )
        }
        // V1.9.378 Einwilligung in E-Mail-Einladungen. THIS is the LAST registerService (after IMeetingInvitationMailService). New methods of the
        // interface go to its end, never in between. Its limiter covers the writing methods, per actor.
        registerService(IInvitationConsentService::class) { call ->
            InvitationConsentService(
                call = call,
                rateLimiter = invitationConsentRateLimiter,
                mailProviderState = mailProviderState,
                peerNotifier = PeerNotifier(mailer = peerNotificationMailer, mailProviderState = mailProviderState),
            )
        }
        // V1.9.379: registered after all older services (Kilua-RPC route ids are positional); V1.9.380 appends the group chats after it.
        registerService(IPushService::class) { call ->
            PushService(call = call, config = pushConfig, secretBox = pushSecretBox, registerLimiter = pushRegisterRateLimiter)
        }
        // V1.9.380: registered LAST (Kilua-RPC route ids are positional); one limiter for the whole module (the service is built per call).
        registerService(IGroupChatService::class) { call -> GroupChatService(call = call, rateLimiter = groupChatRateLimiter) }
        // V1.9.396: registered LAST (Kilua-RPC route ids are positional); new methods go to the end of the interface.
        registerService(INotificationSettingsService::class) { call ->
            NotificationSettingsService(call = call, writeLimiter = notificationSettingsRateLimiter)
        }
        // V1.9.400: the two services below are registered LAST (Kilua-RPC route ids are positional); new methods go to their ends.
        registerService(ICashAuditService::class) { call ->
            CashAuditService(
                call = call,
                rateLimiter = cashAuditRateLimiter,
                readRateLimiter = cashAuditReadRateLimiter,
                chainRateLimiter = cashAuditChainRateLimiter,
                chainProgress = cashAuditChainProgress,
            )
        }
        registerService(IDonationReceiptService::class) { call ->
            DonationReceiptService(
                call = call,
                storageRoot = documentStorageRoot,
                postalMailProvider = postalMailProvider,
                mailer = collectiveReceiptMailer,
                rateLimiter = collectiveReceiptRateLimiter,
                worker = collectiveReceiptRunWorker,
            )
        }
    }

    routing {
        // V1.9.389 (SEC-04): FIRST in the block, so it covers every write route of this application including the Kilua-RPC ones.
        val sameOriginCanonical = parseCanonicalOrigin(FederationConfig.publicBaseUrl.trimEnd('/'))
        if (sameOriginCanonical == null) {
            applicationLogger.warn {
                "LAPIS_PUBLIC_BASE_URL is not a plain http(s) origin: the same-origin guard will refuse every protected write"
            }
        }
        install(SameOriginGuard) { canonicalOrigin = sameOriginCanonical }
        // V1.9.390 (REL-05): anonymous container health probe, outside every authenticate {} block.
        healthRoutes(healthCheck)
        // V0.7.3: was the placeholder `get("/") { respondText(Greeting.message()) }` -- relocated
        // rather than dropped, since ApplicationTest already exercised it as a basic
        // server-is-alive smoke check. Welle V1.4.6: "/" itself is no longer the SPA shell -- see
        // registerPublicLandingRoutes/get("/app") below for where the SPA and the landing page each
        // now live.
        get("/api/ping") {
            call.respondText(Greeting.message())
        }
        registerDocumentRoutes(documentStorageRoot)
        registerMeetingProtocolRoutes(documentStorageRoot)
        registerWrittenResolutionPdfRoutes(votingRightPolicy)
        // V1.9.244: the public event feed for partner servers (no login, rate limited, memoised, ETag).
        registerPartnerFeedRoutes(rateLimiter = partnerFeedRateLimiter)
        // V1.9.312: the signed carpool teaser feed for direct partners (default off, authenticated, refusals are one uniform answer).
        registerCarpoolTeaserFeedRoutes(
            ipRateLimiter = carpoolFeedIpRateLimiter,
            partnerRateLimiter = carpoolFeedPartnerRateLimiter,
            globalRateLimiter = carpoolFeedGlobalRateLimiter,
            replayGuard = carpoolFeedReplayGuard,
            teaserIds = carpoolTeaserIds,
            counters = carpoolFeedCounters,
        )
        // V1.9.322: the signed auction teaser feed (its own path, default off, authenticated, refusals are the same uniform answer).
        registerAuctionTeaserFeedRoutes(
            ipRateLimiter = auctionFeedIpRateLimiter,
            partnerRateLimiter = auctionFeedPartnerRateLimiter,
            globalRateLimiter = auctionFeedGlobalRateLimiter,
            replayGuard = auctionFeedReplayGuard,
            teaserIds = auctionTeaserIds,
            counters = auctionFeedCounters,
        )
        registerTravelExpenseReceiptRoutes(storageRoot = documentStorageRoot, rateLimiter = travelExpenseReceiptUploadRateLimiter)
        // V1.9.232: attachments on mailing messages; its own upload budget (per member), BOARD/ADMIN only.
        registerMailingAttachmentRoutes(
            storageRoot = documentStorageRoot,
            rateLimiter = mailingAttachmentUploadRateLimiter,
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.9.233: attachments on direct messages (pending upload -> sent with the message); active members only.
        registerDirectMessageAttachmentRoutes(
            storageRoot = documentStorageRoot,
            uploadLimiter = directMessageAttachmentUploadRateLimiter,
            downloadLimiter = directMessageAttachmentDownloadRateLimiter,
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.9.369: attachments on motions (pending upload -> submitted with the motion); active members only.
        registerMotionAttachmentRoutes(
            storageRoot = documentStorageRoot,
            uploadLimiter = motionAttachmentUploadRateLimiter,
            downloadLimiter = motionAttachmentDownloadRateLimiter,
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.9.377: attachments on agenda items; written by the recording office, read by every active member, frozen after the Sitzung.
        registerAgendaItemAttachmentRoutes(
            storageRoot = documentStorageRoot,
            uploadLimiter = agendaAttachmentUploadRateLimiter,
            downloadLimiter = agendaAttachmentDownloadRateLimiter,
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.9.198: report-level attachments; deliberately the SAME limiter instance (one upload budget).
        registerTravelExpenseAttachmentRoutes(storageRoot = documentStorageRoot, rateLimiter = travelExpenseReceiptUploadRateLimiter)
        // V1.9.199: organisation-wide documents; deliberately the SAME upload budget as receipts/attachments.
        registerTravelExpenseDocumentRoutes(storageRoot = documentStorageRoot, rateLimiter = travelExpenseReceiptUploadRateLimiter)
        // Welle V1.9.123 "SEPA-Ueberweisungsdatei" -- POST (commits + delivers the pain.001 file in one request, never stored).
        registerTravelExpenseSepaRoutes(
            export = travelExpenseSepaExport,
            rateLimiter = travelExpenseSepaExportRateLimiter,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // Welle V1.9.4 "private Hintergrundbild-Uploads für Videokonferenzen".
        registerConferenceBackgroundRoutes(
            storageRoot = documentStorageRoot,
            rateLimiter = conferenceBackgroundUploadRateLimiter,
            decodeSemaphore = conferenceBackgroundDecodeSemaphore,
        )
        // Welle "Digitaler Mitgliedsausweis (PDF)" -- POST (nicht GET), weil jeder Aufruf einen
        // frischen Ausweis-Code praegt und den vorherigen entwertet; siehe
        // registerMemberCardRoutes KDoc.
        registerMemberCardRoutes(
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            brandTitle = resolvedBranding.title,
            rateLimiter = memberCardIssueRateLimiter,
        )
        registerConferenceRecordingRoutes(documentStorageRoot)
        registerDsgvoRoutes(exportLimiter = dsgvoExportRateLimits, notifier = privateDataAccessMailer)
        registerCrmRoutes()
        registerMailmergeRoutes(documentStorageRoot)
        registerDonationReceiptRoutes(storageRoot = documentStorageRoot, exportRateLimiter = cashAuditExportRateLimiter)
        registerSepaRoutes(documentStorageRoot = documentStorageRoot, sepaConfig = sepaConfig)
        // Welle V1.4.5.1 "Kontoauszugs-Import (CSV/MT940)".
        registerBankStatementRoutes(secretBox = bankStatementSecretBox, rateLimiter = bankStatementUploadRateLimiter)
        // V1.9.225: party report template download and Excel import (preview + apply); previews live in memory only.
        registerPartgReportRoutes(previewStore = partgImportPreviewStore, rateLimiter = partgReportImportRateLimiter)
        // V1.9.256: the report draft as PDF / XLSX.
        registerPartgReportExportRoutes(rateLimiter = partgReportExportRateLimiter, concurrency = partgReportExportConcurrency)
        // V1.9.310 (R6b): the auditor's read access, below /api/pruefung (own cookie, no member session).
        registerPartgReviewerRoutes(limits = partgReviewerRateLimits, access = partgReviewerAccess, cookieSecure = cookieSecure)
        registerDunningRoutes(storageRoot = documentStorageRoot, previewRateLimiter = dunningPreviewRateLimiter)
        // Welle V1.4.5.2 "DATEV-Format-Export".
        registerDatevRoutes(exportRateLimiter = datevExportRateLimiter)
        // V1.9.401 -- member import (ADMIN) and member list export (every roster viewer, with the list's masking).
        registerMemberImportRoutes(
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            analyseRateLimiter = memberImportAnalyseRateLimiter,
            checkRateLimiter = memberImportCheckRateLimiter,
            applyRateLimiter = memberImportApplyRateLimiter,
        )
        registerMemberExportRoutes(
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            votingPolicy = votingRightPolicy,
            exportRateLimiter = memberExportRateLimiter,
            addressRateLimiter = memberExportAddressRateLimiter,
        )
        // V1.9.204 -- CSV export of an event's registrations (BOARD/ADMIN).
        registerEventRegistrationCsvRoutes(exportRateLimiter = eventRegistrationExportRateLimiter)
        registerBackupRoutes(
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
            notifier = privateDataAccessMailer,
            database = DatabaseConfig.connect(),
            documentStorageRoot = documentStorageRoot,
            assetRoots =
                BackupAssetRoots(
                    chapterCrests = chapterCrestStorageRoot,
                    eventCovers = eventCoverStorageRoot,
                    articleCovers = articleCoverStorageRoot,
                    videoOverlays = videoOverlayStorageRoot,
                    attachedImages = attachedImageStorage.canonicalRoot,
                ),
        )
        // V1.9.388 -- the password confirmation before a backup export / restore.
        registerStepUpRoutes(
            canonicalOrigin = FederationConfig.publicBaseUrl.trimEnd('/'),
            keycloakConfig = keycloakConfig,
            notifier = privateDataAccessMailer,
        )
        registerAuthRoutes(
            rateLimiter = loginRateLimiter,
            cookieSecure = cookieSecure,
            passwordResetRateLimiter = passwordResetRateLimiter,
            passwordResetMailer = passwordResetMailer,
            friendEmailVerifyRateLimiter = friendEmailVerifyRateLimiter,
            keycloakConfig = keycloakConfig,
            emailThrottle = loginEmailThrottle,
            bcryptGate = loginBcryptGate,
        )
        // Welle V1.9.56 -- the two unauthenticated link endpoints of the address-change lifecycle.
        registerEmailChangeRoutes(
            service = emailChangeService,
            ipRateLimiter = emailChangeLinkIpRateLimiter,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // Welle V1.9.57 -- the unauthenticated objection link of the four-eyes lifecycle (temporary password only).
        registerPrivilegedActionRoutes(
            service = privilegedActionService,
            ipRateLimiter = privilegedActionLinkIpRateLimiter,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.7.1b "Keycloak als externe Benutzerverwaltung -- Server-Kern".
        registerKeycloakAuthRoutes(
            config = keycloakConfig,
            metadata = keycloakMetadata,
            startRateLimiter = keycloakStartRateLimiter,
            startFloodLimiter = keycloakStartFloodLimiter,
            provisioner = keycloakMemberProvisioner,
            profileSync = keycloakProfileSync,
            externalIdSync = keycloakExternalIdSync,
            branding = resolvedBranding,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // V1.5.1 Mobile App -- thin REST wrapper around IConferenceService (see
        // MobileConferenceRoutes.kt KDoc) plus the WebView session-bridge endpoint (see
        // MobileWebviewSessionRoutes.kt KDoc). Same shared singletons as the IConferenceService
        // Kilua-RPC registration above -- no second, independent rate-limiter/state lifecycle.
        registerMobileConferenceRoutes(
            liveKitAdminClient = liveKitAdminClient,
            conferenceRoomRateLimiter = conferenceRoomRateLimiter,
            conferenceJoinRateLimiter = conferenceJoinRateLimiter,
            conferenceLeaveRateLimiter = conferenceLeaveRateLimiter,
            conferenceListRateLimiter = conferenceListRateLimiter,
            conferenceGuestInfoRateLimiter = conferenceGuestInfoRateLimiter,
            conferenceGuestAccessRateLimiter = conferenceGuestAccessRateLimiter,
            conferenceWhiteboardState = conferenceWhiteboardState,
            conferenceNotesState = conferenceNotesState,
            conferenceMeetingBindRateLimiter = conferenceMeetingBindRateLimiter,
            roomVotingStateRateLimiter = roomVotingStateRateLimiter,
            audioGrantState = conferenceAudioGrantState,
            config = conferenceConfig,
            votingRightPolicy = votingRightPolicy,
        )
        // Security mitigation 2026-09-19: the WebView session bridge is opt-in (default OFF) until it
        // is replaced by a single-use ticket -- see mobileWebviewBridgeEnabled KDoc.
        if (mobileWebviewBridgeEnabled()) {
            registerMobileWebviewSessionRoutes(
                cookieSecure = cookieSecure,
                failureLimiter = mobileWebviewSessionFailureLimiter,
                requestLimiter = mobileWebviewSessionRequestLimiter,
            )
        }
        registerFederationRoutes(inboxRateLimiter = federationInboxRateLimiter, replayGuard = federationReplayGuard)
        // Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) -- literal route
        // (/api/webhooks/stripe), registered before staticFiles below, same "literal beats
        // catch-all" reasoning as registerSocialPublicRoutes' own routes. Unauthenticated by design
        // -- see PspWebhookRoutes KDoc.
        registerPspWebhookRoutes(pspConfig = pspConfigState, rateLimiter = pspWebhookRateLimiter, mailDispatcher = mailDispatcher)
        // Welle V1.2.8b "PayPal-Anbindung" (GitHub Issue #6) -- literal route (/api/webhooks/paypal),
        // registered immediately after its Stripe sibling, same registration discipline.
        // Unauthenticated by design -- see PaypalWebhookRoutes KDoc.
        registerPaypalWebhookRoutes(
            paypalConfig = paypalConfigState,
            ordersClient = paypalOrdersClient,
            rateLimiter = paypalWebhookRateLimiter,
            mailDispatcher = mailDispatcher,
        )
        registerOidcRoutes(
            cookieSecure = cookieSecure,
            registrationRateLimiter = oidcRegistrationRateLimiter,
            mcpEnabled = mcpConfig.isOperational,
            mcpWriteEnabled = mcpConfig.isWriteOperational,
            branding = resolvedBranding,
        )
        // Welle V1.8.1 MCP-Server -- OFF by default: with mcpConfig.isOperational false the route
        // is never even REGISTERED (not merely gated inside a handler), so POST /mcp answers a
        // genuine Ktor-generated 404, never a handler-level refusal -- see McpDisabledEndpointTest.
        if (mcpConfig.isOperational) {
            registerMcpRoutes(config = mcpConfig, dispatcher = mcpToolDispatcher)
        }
        registerTrustAnchorRoutes()
        // V1.1.3 Soziales Netzwerk "Öffentlicher SEO-Lesepfad" -- literal routes (/s, /s/{id}, ...),
        // registered before staticFiles for the same "literal beats catch-all" reasoning documented
        // on that call below; no collision with any RPC service path or the SPA's own routes (see
        // registerSocialPublicRoutes KDoc).
        registerSocialPublicRoutes(
            readRateLimiter = socialPublicReadRateLimiter,
            sitemapRateLimiter = socialPublicSitemapRateLimiter,
            reportRateLimiter = socialPublicReportRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
            shareConfig = shareConfig,
        )
        // V1.3.0 "Öffentliche Transparenz-Startseite" -- literal route (/transparenz), same
        // "registered before staticFiles" reasoning as registerSocialPublicRoutes' own routes.
        registerPublicTransparencyRoutes(
            readRateLimiter = publicTransparencyRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
        )
        // Welle V1.4.6 "Öffentliche Startseite" -- literal route (GET /), same "registered before
        // staticFiles" reasoning as registerSocialPublicRoutes'/registerPublicTransparencyRoutes'
        // own routes. MUST be registered before the "/" -> "/app" move below (Ktor picks the first
        // matching literal registration) -- this line, not the get("/app") block, is what answers
        // GET / from now on.
        registerPublicLandingRoutes(
            readRateLimiter = publicLandingRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
            keycloakEnabled = keycloakConfig.enabled,
        )
        // V1.4.7 "Rechtstexte" -- literal routes (/impressum, /datenschutz), same "registered
        // before staticFiles" reasoning as registerSocialPublicRoutes' own routes.
        registerLegalRoutes(
            readRateLimiter = legalPageRateLimiter,
            branding = resolvedBranding,
            legal = legalConfig,
            aiAssistantEnabled = aiConfig.isOperational,
            keycloakEnabled = keycloakConfig.isOperational,
            mcpEnabled = mcpConfig.isOperational,
            navAvailability = publicNavAvailability,
            // V1.9.147: evaluated per request (the switch moves at runtime); never throws, "off" on error.
            memberFinderEnabled = { MemberFinderSettingsStore.currentValue().active() },
        )
        // Welle V1.9.11 "Öffentliche Icon-Navigation" -- literal routes (/aktuelles,
        // /veranstaltungen), same "registered before staticFiles" reasoning as
        // registerSocialPublicRoutes' own routes -- "literal schlägt catch-all".
        registerPublicArticlesOverviewRoutes(
            readRateLimiter = publicArticlesOverviewRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
        )
        registerPublicEventsOverviewRoutes(
            readRateLimiter = publicEventsOverviewRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
            translation = EmbedFeedTranslation(service = translationService, ipLimiter = translationIpRateLimiter),
        )
        // Welle V1.9.20 "Öffentliche Seiten" -- literal routes (/vorstand, /politiker, /landesverbaende),
        // same "registered before staticFiles" reasoning. Never cached (personal data under a revocable consent).
        registerPublicBoardOverviewRoutes(
            readRateLimiter = publicBoardOverviewRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
        )
        registerPublicPoliticiansOverviewRoutes(
            readRateLimiter = publicPoliticiansOverviewRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
        )
        registerPublicChaptersOverviewRoutes(
            readRateLimiter = publicChaptersOverviewRateLimiter,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
        )
        // V1.3.1 "API-Fundament, lesend" -- literal routes (/api/v1/*), same "registered before
        // staticFiles" reasoning as registerSocialPublicRoutes'/registerPublicTransparencyRoutes' own
        // routes.
        registerPublicApiRoutes(
            preAuthRateLimiter = publicApiPreAuthRateLimiter,
            postAuthRateLimiter = publicApiPostAuthRateLimiter,
        )
        // Welle "Digitaler Mitgliedsausweis (PDF)" -- literale Route (/ausweis), dieselbe
        // "literal schlaegt catch-all"-Begruendung wie registerLegalRoutes/registerEventPublicRoutes.
        registerMemberCardPublicRoutes(
            branding = resolvedBranding,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            pageRateLimiter = memberCardPublicPageRateLimiter,
            codeFailureLimiter = memberCardCodeFailureLimiter,
        )
        // Welle V1.9.15 "SuperMailer" -- literal routes (/m/c/*, /m/o/*), same reasoning.
        registerMailingTrackingRoutes(
            trackingToken = mailingTrackingToken,
            clickRateLimiter = mailingClickRateLimiter,
            pixelRateLimiter = mailingPixelRateLimiter,
            branding = resolvedBranding,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
        )
        // Welle V1.4.3.1 "Veranstaltungen" -- literal routes (/veranstaltung/*), same "registered
        // before staticFiles" reasoning as registerSocialPublicRoutes' own routes.
        registerEventPublicRoutes(
            checkoutGateways = pspGateways,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            mailDispatcher = mailDispatcher,
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
            embedConfig = embedConfig,
            pageRateLimiter = eventPageRateLimiter,
            attemptRateLimiter = eventRegistrationAttemptRateLimiter,
            registrationRateLimiter = eventRegistrationRateLimiter,
            ticketPageRateLimiter = eventTicketPageRateLimiter,
            ticketCodeFailureLimiter = eventTicketCodeFailureLimiter,
            icsFeedRateLimiter = eventIcsFeedRateLimiter,
            messageNotifier = eventMessageNotifier,
            shareConfig = shareConfig,
            noticeMailLimiter = eventNoticeMailLimiter,
            translation = EmbedFeedTranslation(service = translationService, ipLimiter = translationIpRateLimiter),
        )
        // Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" -- the two account-less literal routes (/api/events/{slug}/online-*).
        registerEventOnlineGuestRoutes(
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            eventOnline = eventOnline,
            ipRateLimiter = eventGuestJoinIpRateLimiter,
            eventRateLimiter = eventGuestJoinEventRateLimiter,
            stateRateLimiter = eventGuestStateRateLimiter,
            // V1.9.281 -- own raised hand of a guest: 30/min per IP, 20/min per verified identity.
            guestHands = eventGuestHands,
            handIpRateLimiter = FederationInboxRateLimiter(maxRequests = 30, window = 1.minutes, maxTrackedKeys = 50_000),
            handIdentityRateLimiter = FederationInboxRateLimiter(maxRequests = 20, window = 1.minutes, maxTrackedKeys = 50_000),
        )
        // Welle "Veranstaltungs-Titelbild" (Event Cover Image) -- registered as its own, always-on
        // literal route family (NOT inside registerEmbedRoutes, which early-returns to
        // "admin status only" when EmbedConfig.enabled is false -- see registerEventCoverRoutes
        // KDoc).
        registerEventCoverRoutes(
            storage = eventCoverStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            writeRateLimiter = eventCoverWriteRateLimiter,
            readRateLimiter = eventCoverReadRateLimiter,
        )
        // Welle V1.9.19 "Mitglieder-Foto" -- always-on (NOT inside registerEmbedRoutes, which returns
        // early when LAPIS_EMBED_ENABLED is false), registered before staticFiles. The public delivery
        // route is independent of LAPIS_EMBED_ENABLED; CORS grants still come from
        // LAPIS_EMBED_ALLOWED_ORIGINS.
        registerMemberPhotoRoutes(
            storage = memberPhotoStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            embedConfig = embedConfig,
            uploadRateLimiter = memberPhotoUploadRateLimiter,
            ownReadRateLimiter = memberPhotoOwnReadRateLimiter,
            publicReadRateLimiter = memberPhotoPublicReadRateLimiter,
        )
        // Welle V1.9.20 "Öffentliche Seiten" -- regional chapter crest upload + public delivery, always-on
        // (NOT inside registerEmbedRoutes), registered before staticFiles. No CORS: a crest is an <img> source.
        registerChapterCrestRoutes(
            storage = chapterCrestStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            uploadRateLimiter = chapterCrestUploadRateLimiter,
            publicReadRateLimiter = chapterCrestPublicReadRateLimiter,
        )
        // Welle V1.9.129 "Video-Overlays" -- ADMIN upload + authenticated same-origin delivery of the overlay library. Always on.
        registerVideoOverlayRoutes(
            storage = videoOverlayStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            uploadRateLimiter = videoOverlayUploadRateLimiter,
            readRateLimiter = videoOverlayReadRateLimiter,
        )
        // V1.9.255 -- ADMIN upload, removal and preview of the pause picture and pause music of the live stream. Always on.
        registerPauseMediaRoutes(
            store = pauseMediaStore,
            musicProcessor = pauseMusicProcessor,
            ffmpegAvailable = ffmpegAvailable,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            uploadRateLimiter = pauseMediaUploadRateLimiter,
            readRateLimiter = pauseMediaReadRateLimiter,
        )
        // Welle V1.9.222 "Bildergalerie" -- private upload + same-origin delivery of the gallery pictures. Always on; literal routes
        // under
        // /api/images.
        registerAttachedImageRoutes(
            storage = attachedImageStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            uploadRateLimiter = attachedImageUploadRateLimiter,
            readRateLimiter = attachedImageReadRateLimiter,
            socialDailyLimiter = attachedImageSocialDailyLimiter,
        )
        // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- literal routes (/aktuelles/*,
        // /api/articles/*), always-on (NOT gated behind LAPIS_EMBED_ENABLED -- see
        // registerArticlePublicRoutes KDoc), same "registered before staticFiles" reasoning as the
        // event routes above.
        registerArticlePublicRoutes(
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            branding = resolvedBranding,
            navAvailability = publicNavAvailability,
            embedConfig = embedConfig,
            coverStorage = articleCoverStorage,
            pageRateLimiter = articlePageRateLimiter,
            coverReadRateLimiter = articleCoverReadRateLimiter,
            shareConfig = shareConfig,
        )
        registerArticleCoverRoutes(
            storage = articleCoverStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            writeRateLimiter = articleCoverWriteRateLimiter,
            readRateLimiter = articleCoverReadRateLimiter,
        )
        // Welle V1.9.106 -- multipart image ZIP of the article import (BOARD/ADMIN, own body-size guard installed above).
        registerArticleImportImageRoutes(
            storage = articleCoverStorage,
            baseUrl = FederationConfig.publicBaseUrl.trimEnd('/'),
            previewRateLimiter = articleImportImagesPreviewRateLimiter,
            commitRateLimiter = articleImportImagesCommitRateLimiter,
        )
        // Welle V1.4.1a "Öffentliche Website-Integration" -- literale Routen (/embed/v1/*,
        // /api/embed/v1/*), dieselbe "literal schlägt catch-all"-Begründung wie bei
        // registerSocialPublicRoutes. Bei LAPIS_EMBED_ENABLED != true registriert der Aufruf NUR
        // den ADMIN-Statusendpunkt (GET /api/embed/v1/admin/status, weiterhin ADMIN-gated) -- jeder
        // ANDERE Pfad unter /embed/ bzw. /api/embed/ läuft dann in staticFiles' 404 (siehe
        // registerEmbedRoutes KDoc).
        registerEmbedRoutes(
            config = embedConfig,
            assetRateLimiter = embedAssetRateLimiter,
            loginPageRateLimiter = embedLoginPageRateLimiter,
            sessionRateLimiter = embedSessionRateLimiter,
            adminStatusRateLimiter = embedAdminStatusRateLimiter,
            pspConfigState = pspConfigState,
            checkoutGateways = pspGateways,
            donationCheckoutRateLimiter = embedDonationCheckoutRateLimiter,
            donationCheckoutAttemptRateLimiter = embedDonationCheckoutAttemptRateLimiter,
            donationPageRateLimiter = embedDonationPageRateLimiter,
            mailDispatcher = mailDispatcher,
            eventRegistrationAttemptRateLimiter = eventRegistrationAttemptRateLimiter,
            eventRegistrationRateLimiter = eventRegistrationRateLimiter,
            eventPageRateLimiter = eventPageRateLimiter,
            eventNoticeMailLimiter = eventNoticeMailLimiter,
            eventsFeedRateLimiter = embedEventsFeedRateLimiter,
            eventsPastFeedRateLimiter = embedEventsPastFeedRateLimiter,
            articlesFeedRateLimiter = embedArticlesFeedRateLimiter,
            profilesFeedRateLimiter = embedProfilesFeedRateLimiter,
            brandTitle = resolvedBranding.title,
            keycloakEnabled = keycloakConfig.enabled,
            joinRateLimiter = embedJoinRateLimiter,
            eventsFeedTranslation = EmbedFeedTranslation(service = translationService, ipLimiter = translationIpRateLimiter),
        )
        getAllServiceManagers().forEach { applyRoutes(it) }
        // V1.2.5 White-Label-Branding -- literal routes, registered before staticFiles below for
        // the same "literal beats catch-all" reasoning as registerSocialPublicRoutes' own routes.
        // "/app" and "/index.html" replace staticFiles' own handling of the SPA shell so the
        // branding-injected index.html (clientShell above) is served instead of the raw file on
        // disk -- every OTHER asset (favicons, fonts, ...) still falls through to staticFiles
        // unchanged (main.bundle.js and the chunks have their own routes since V1.9.394).
        //
        // Welle V1.4.6 "Öffentliche Startseite": "/" itself is no longer the SPA shell -- it is now
        // registerPublicLandingRoutes' server-rendered landing page (registered above, before this
        // block). The SPA moved to "/app". "/app/" (trailing slash) MUST 308-redirect to "/app"
        // rather than fall through to staticFiles' index-file lookup: index.html references
        // "main.bundle.js" with a RELATIVE src, which resolves correctly to "/main.bundle.js" only
        // when the document's own path has no trailing segment after "/app" -- under "/app/" it
        // would resolve to the nonexistent "/app/main.bundle.js" (a blank page, no console error).
        // No `IgnoreTrailingSlash` plugin is installed anywhere in this application, so "/app" and
        // "/app/" are two distinct route registrations, never automatically unified.
        get("/app") { serveIndexHtml(call = call, shell = clientShell, policy = shellSecurityPolicy) }
        // V1.9.379: before get("/app/"); 404 while push is not configured.
        registerPushServiceWorkerRoute(enabled = pushConfig?.webPushConfigured == true)
        registerMessagingEventRoutes(hub = messagingEventHub, revalidator = messagingStreamRevalidator)
        get("/app/") { call.respondPublicCanonicalRedirect(canonicalUrl = "${FederationConfig.publicBaseUrl.trimEnd('/')}/app") }
        get("/index.html") { serveIndexHtml(call = call, shell = clientShell, policy = shellSecurityPolicy) }
        // V1.9.310 (R6b): the auditor's page. The SPA shell, entered by its own app (the link carries a token in the FRAGMENT, which the browser never
        // sends). "no-referrer" so nothing leaves the page; "/pruefung/" 308s to "/pruefung" like "/app/" (the bundle URL is relative).
        get("/pruefung") {
            call.response.header("Referrer-Policy", "no-referrer")
            serveIndexHtml(call = call, shell = clientShell, policy = shellSecurityPolicy)
        }
        get("/pruefung/") { call.respondPublicCanonicalRedirect(canonicalUrl = "${FederationConfig.publicBaseUrl.trimEnd('/')}/pruefung") }
        registerBrandingLogoRoutes(branding = resolvedBranding)
        // V1.4.20 client-version hint -- literal route, wins over the staticFiles catch-all below.
        registerClientVersionRoutes(rateLimiter = clientVersionRateLimiter, buildIdProvider = { clientShell.buildId })
        // V1.4.23 Videokonferenz-Hintergrundeffekte -- WASM/Modell/Hintergrundbilder mit Cache-Control, siehe
        // `registerClientAssetRoutes` KDoc (ohne sie laedt jeder Kamera-Toggle 19 MB neu).
        // V1.9.216: /theme.css + /theme-fonts/{file} -- literal routes, registered before the staticFiles catch-all below.
        registerThemeRoutes(theme = resolvedTheme)
        registerClientAssetRoutes(clientDistRoot = clientDistRoot)
        // V1.9.396: web app manifest, literal route before the staticFiles catch-all.
        registerManifestRoute(name = resolvedBranding.title)
        // V1.9.394: /main.bundle.js and /chunks/ with caching and precompressed variants; literal routes beat the catch-all.
        registerClientBundleRoutes(clientDistRoot = clientDistRoot, buildIdProvider = { clientShell.buildId })
        registerMemberMapRoutes(basemap = memberMapBasemap)
        // Registered last: literal routes above (/api/..., RPC service paths) always win over this
        // catch-all in Ktor's routing trie regardless of registration order, but keeping it last
        // documents the intent -- this is the fallback for everything not already handled above.
        staticFiles("/", clientDistRoot) {
            // V1.9.394: precompressed siblings are only ever sent as the encoding of their original, never under their own name.
            exclude { it.extension == "br" || it.extension == "gz" }
        }
    }
}

/**
 * The `Compression` configuration of this application, shared with the route tests so both stay identical. A block that
 * registers no encoder keeps Ktor's defaults (gzip/deflate/identity); only exclusions are added.
 */
internal fun CompressionConfig.lapisDefaults() {
    excludeContentType(ContentType.Image.WEBP)
    // Welle V1.9.4: the conference-background image/thumbnail routes always serve an already
    // JPEG-compressed body (ConferenceBackgroundImageProcessor re-encodes every upload to
    // JPEG) -- gzip on top costs CPU per request for no size benefit, same reasoning as the
    // WEBP exclusion above. This is a small, global change that also affects
    // TravelExpenseReceiptRoutes' own JPEG/PNG receipt downloads, which is harmless (the same
    // "already compressed" argument applies there too).
    excludeContentType(ContentType.Image.JPEG)
    // V1.9.216: theme fonts are WOFF2, already compressed (the route also calls suppressCompression()).
    excludeContentType(WOFF2_CONTENT_TYPE)
    // V1.9.382: the live-signal stream must reach the browser frame by frame, never buffered or gzipped (the route also calls suppressCompression()).
    excludeContentType(ContentType.Text.EventStream)
    // Welle V1.9.5 "Vorstands-Karte": the PMTiles basemap route (registerMemberMapRoutes) calls
    // `call.suppressCompression()` itself, on every response, before this route needed a
    // global exclusion here -- see that function's own KDoc for why a 206 partial-content
    // response must never be gzip-wrapped (it would corrupt PMTiles' internal byte-offset
    // directory) and for the bytecode-verified proof that `suppressCompression()` exists in
    // `ktor-server-core-jvm` and is honored by this plugin.
}

/**
 * V1.2.5 White-Label-Branding -- serves the branding-injected `index.html` (see
 * [BrandingHtml.inject]), or 404 when no client build is present, exactly matching `staticFiles`'
 * own prior behavior for "/" in that case (see `ApplicationTest` "root route 404s when no client
 * build is present" -- that test must stay green after this route replaces `staticFiles` for "/").
 *
 * Welle V1.4.6: also serves `GET /app` now (the SPA moved off "/", see the class KDoc above and
 * `registerPublicLandingRoutes`) -- same function, same 404-on-no-build behavior, new call site.
 */
private suspend fun serveIndexHtml(
    call: ApplicationCall,
    shell: ClientShell,
    policy: ShellSecurityPolicy,
) {
    // V1.9.315: the shell is built once per process, the switch "Mitglied werden" changes at runtime -- pick the matching variant per
    // request (one primary-key read, a DB failure means "on"; the server gate stays strict).
    val indexHtml = shell.indexHtmlFor(membershipApplicationEnabled = MembershipApplicationStore.currentValueForDisplay())
    if (indexHtml == null) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    // V1.4.20: `no-cache` (revalidate every time, NOT `no-store`) -- without any Cache-Control a
    // browser caches the shell heuristically; a reload triggered by the "new version" hint could
    // then be answered with the OLD shell from cache and the hint would return forever.
    call.response.header(HttpHeaders.CacheControl, "no-cache")
    // V1.9.389 (SEC-07): the always-safe directives are enforced; the full policy is report-only until LAPIS_CSP_ENFORCE=true.
    call.applyShellSecurityHeaders(policy)
    // Explicit charset -- `staticFiles` derives Content-Type/charset from the file extension
    // automatically; this manual handler must set it itself or a default-encoding mismatch could
    // corrupt the umlauts already present in index.html (stolperfalle 8.5).
    call.respondText(text = indexHtml, contentType = ContentType.parse("text/html; charset=utf-8"))
}

/**
 * V1.2.5 / V1.9.265 -- the branding logo routes: `GET /api/branding/logo` (the legacy logo, else the light signet of the fallback chain) and
 * `GET /api/branding/logo/{variant}` (one of the four variants, matched against the closed [LogoVariant] enum -- no path component of
 * the request is ever used to read a file). MUST be registered before the `staticFiles` catch-all; every handler answers itself
 * (404 with an empty body for anything but an exact slug of a usable variant), so nothing can fall through to `staticFiles`.
 */
internal fun io.ktor.server.routing.Route.registerBrandingLogoRoutes(branding: ResolvedBranding) {
    get("/api/branding/logo") { serveBrandingLogoFile(call = call, file = branding.legacyRouteFile()) }
    get("/api/branding/logo/{variant}") {
        val variant = LogoVariant.fromSlug(call.parameters["variant"])
        serveBrandingLogoFile(call = call, file = variant?.let { branding.variants[it] })
    }
}

/**
 * V1.2.5 White-Label-Branding -- streams the operator-supplied logo file (never buffers it into
 * memory), exactly the [LocalFileContent] pattern `network.lapis.cloud.server.routes
 * .registerDocumentRoutes` already establishes. 404 (empty body) whenever there is no [file]
 * (BrandingStartupCheck already ruled out anything not safely servable) or its extension somehow falls outside
 * the fixed allowlist [brandingLogoContentType] (defense-in-depth belt-and-braces -- the paths are operator-only
 * configuration, never request input). V1.9.265: serves both `/api/branding/logo` and `/api/branding/logo/{variant}`.
 */
private suspend fun serveBrandingLogoFile(
    call: ApplicationCall,
    file: ResolvedLogoFile?,
) {
    val contentType = file?.let { brandingLogoContentType(it.extension) }
    if (file == null || contentType == null) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
    // Ktor's HttpHeaders has no XContentTypeOptions constant -- same literal-string convention
    // `SocialPublicRoutes.kt`'s own `applyPublicPageHeaders` already uses for this exact header.
    call.response.header("X-Content-Type-Options", "nosniff")
    call.respond(LocalFileContent(File(file.path), contentType))
}

/**
 * V1.9.55: non-RPC routes never echo driver/ORM text. A timeout-class failure is a 503 with
 * Retry-After (PSP webhook senders then redeliver); everything else a generic 500.
 */
internal fun io.ktor.server.plugins.statuspages.StatusPagesConfig.installSqlExceptionHandler() {
    exception<java.sql.SQLException> { call, cause ->
        if (cause.dbFailureKind() != null) {
            call.response.headers.append(io.ktor.http.HttpHeaders.RetryAfter, "5")
            call.respondText("The server is busy, please retry shortly.", status = HttpStatusCode.ServiceUnavailable)
        } else {
            call.respondText("Internal server error.", status = HttpStatusCode.InternalServerError)
        }
    }
}
