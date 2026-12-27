package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.ConferenceBroadcastView
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.domain.OrganizationSettingsInput
import network.lapis.cloud.shared.domain.TenderBidVisibility

/**
 * The issuing association's own letterhead/bank/Gemeinnuetzigkeit settings (V0.4.1 Serienbrief/
 * PDF engine) -- see [OrganizationSettingsDto] KDoc for the full field rationale and the
 * exactly-one-row convention. Read is available to the treasury/board tier that also reads
 * [IAccountingService] ([network.lapis.cloud.shared.domain.AccountRole.TREASURER]/
 * [network.lapis.cloud.shared.domain.AccountRole.BOARD]/
 * [network.lapis.cloud.shared.domain.AccountRole.ADMIN]); write is ADMIN-only, since letterhead/
 * bank/tax-exemption data is org-wide configuration, not routine treasury business.
 */
@RpcService
interface IOrganizationSettingsService {
    /** Role: TREASURER/BOARD/ADMIN. Always returns the single seeded row. */
    suspend fun getOrganizationSettings(): OrganizationSettingsDto

    /** Role: ADMIN. Replaces every field of the single seeded row wholesale. */
    suspend fun updateOrganizationSettings(input: OrganizationSettingsInput): OrganizationSettingsDto

    /**
     * V1.9.124. Role: ADMIN only. Sets the instance default of the optional noise suppression in video conferences (a person's own
     * remembered choice still wins). A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateNoiseSuppressionDefault(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.129. Role: ADMIN only. Switches on or off whether members may lay logos, their name and a frame over their own camera image
     * ("Video-Overlays"). A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateVideoOverlaysOffered(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.143. Role: ADMIN only. Switches the optional recording of the pulpit in the encounter space on or off. Switching ON requires
     * [acknowledgedNoticeVersion] to equal [network.lapis.cloud.shared.domain.PULPIT_RECORDING_NOTICE_VERSION] (the admin has read the
     * operator notice and checked the legal admissibility for the country of the instance), else
     * [PulpitRecordingNoticeOutdatedException]. Switching OFF stops every running pulpit recording. A change writes one audit entry.
     */
    suspend fun updatePulpitRecordingEnabled(
        enabled: Boolean,
        acknowledgedNoticeVersion: String?,
    ): OrganizationSettingsDto

    /** V1.9.143. Role: ADMIN only. Whether the person at the pulpit has to confirm a recording start. Only while the instance switch is on. */
    suspend fun updatePulpitRecordingRequireConfirmation(required: Boolean): OrganizationSettingsDto

    /**
     * V1.9.144. Role: ADMIN only. Switches the optional member finder on or off. Switching ON requires [acknowledgedNoticeVersion] to equal
     * [network.lapis.cloud.shared.domain.MEMBER_FINDER_NOTICE_VERSION] (the admin has read the operator notice and checked the legal
     * admissibility -- party membership is a special category of data), else [MemberFinderNoticeOutdatedException]. Switching OFF deletes every
     * request, block and band and ends every consent. A change writes one audit entry (no count, no member).
     */
    suspend fun updateMemberFinderEnabled(
        enabled: Boolean,
        acknowledgedNoticeVersion: String?,
    ): OrganizationSettingsDto

    /**
     * V1.9.156. Role: ADMIN only. Switches "recording and live streaming in event rooms" on or off. Switching ON requires
     * [acknowledgedNoticeVersion] to equal [network.lapis.cloud.shared.domain.EVENT_CAPTURE_NOTICE_VERSION]
     * ([network.lapis.cloud.shared.rpc.EventCaptureOperatorNoticeOutdatedException]), a PUBLISHED `EVENT_REC` text
     * ([network.lapis.cloud.shared.rpc.EventCaptureTextMissingException]) and no active released event room
     * ([network.lapis.cloud.shared.rpc.EventCaptureChangeLockedException]). Switching OFF is refused while any event room records or streams
     * ([network.lapis.cloud.shared.rpc.EventCaptureBusyException]); it never stops anything remotely.
     */
    suspend fun updateEventCaptureEnabled(
        enabled: Boolean,
        acknowledgedNoticeVersion: String?,
    ): OrganizationSettingsDto

    /**
     * V1.9.201. Role: ADMIN only. Sets the bid visibility that a new tender is pre-filled with. A change writes one audit entry (the value
     * before and after, no personal data); setting the value it already has writes nothing. The generic `updateOrganizationSettings` never
     * touches the column. A published tender keeps its own visibility.
     */
    suspend fun updateTenderDefaultVisibility(visibility: TenderBidVisibility): OrganizationSettingsDto

    /**
     * V1.9.262. Role: ADMIN only. Sets the organisation default view (RASTER | SPEAKER) for recordings and the stream dialog pre-fill of NEW
     * rooms. Existing rooms keep their own value. A change writes one audit entry; the same value writes nothing.
     */
    suspend fun setConferenceBroadcastViewDefault(view: ConferenceBroadcastView): OrganizationSettingsDto

    /**
     * V1.9.262. Role: ADMIN only. Read-only: number of rooms that are not ended, not an encounter session room, and whose view differs from
     * the stored organisation default.
     */
    suspend fun countRoomsDifferingFromBroadcastViewDefault(): Int

    /**
     * V1.9.262. Role: ADMIN only. Sets every such room to the STORED organisation default (the client passes no value). Returns the number of
     * rooms changed. 0 writes nothing and no audit entry (idempotent); > 0 writes exactly one ORGANIZATION_SETTINGS/UPDATE entry with value and
     * count. Running recordings keep the view frozen at their start; applies from the next recording / stream start.
     */
    suspend fun applyBroadcastViewDefaultToExistingRooms(): Int

    /**
     * V1.9.315. Role: ADMIN only. Switches the online membership application ("Mitglied werden") on or off. When off, the server refuses
     * every self-service path that creates an application ([network.lapis.cloud.shared.rpc.MembershipApplicationClosedException]); friend
     * and guest registration and the admin/board paths are untouched, applications already received stay unchanged. A change writes one
     * audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateMembershipApplicationEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.332. Role: ADMIN only. Sets the language of the instance's single-language mails (today: the receipt to a tender winner and the
     * notice to the board about a failed payout). [language] must be exactly one of de, en, es, fr, it, nl, pl, ru, otherwise
     * [ConflictException]. A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateMailLanguage(language: String): OrganizationSettingsDto

    /**
     * V1.9.344. Role: ADMIN only. Switches the just-in-time translation of public event texts on or off for the whole organisation (default off).
     * Off: no text leaves the server, stored translations are kept but not delivered. A change writes one audit entry; setting the value it
     * already has writes nothing. Switching on is allowed even if the operator has no translation service yet (nothing is sent then).
     */
    suspend fun updateTranslationEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.347. Role: ADMIN only. Switches the translation of the free text (`notes`) of carpool trips on or off (default off). It takes effect only
     * together with [updateTranslationEnabled] (both must be on). Off: no note leaves the server, stored translations are kept but not delivered. A
     * change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateCarpoolTranslationEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.348 (T5b). Role: ADMIN only. Switches the translation of auction titles and descriptions on or off (default off). It takes effect only
     * together with [updateTranslationEnabled] (both must be on). Off: no text leaves the server, stored translations are kept but not delivered.
     * A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateAuctionTranslationEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.357. Role: ADMIN only. Sets or clears (`null`) the organisation's country, a public self-declaration sent to partner servers.
     * [code] must be exactly an upper-case code of the selectable list, otherwise [ConflictException]. A change writes one audit entry.
     */
    suspend fun updateOrganizationCountryCode(code: String?): OrganizationSettingsDto

    /**
     * V1.9.372. Role: ADMIN only. Switches the meeting series (Sitzungsreihen) of this instance on or off (default off). While off, no series can
     * be created or changed and the planner does nothing. A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateMeetingSeriesEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.379. Role: ADMIN only. Switches the push notifications of this instance on or off (default off). Switching on without an operator
     * configuration is refused with a [ConflictException]. A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updatePushEnabled(enabled: Boolean): OrganizationSettingsDto

    /**
     * V1.9.380. Role: ADMIN only. Switches the group chats of this instance on or off (default off). While off every group chat call is refused;
     * the data stays. A change writes one audit entry; setting the value it already has writes nothing.
     */
    suspend fun updateGroupChatEnabled(enabled: Boolean): OrganizationSettingsDto

    /** V1.9.396 -- ADMIN only. Switching on needs a configured mail provider with a durable outbox. Appended (Kilua indices). */
    suspend fun updateDecisionNoticesEnabled(enabled: Boolean): OrganizationSettingsDto

    /** V1.9.396 -- ADMIN only, same rules as [updateDecisionNoticesEnabled]. */
    suspend fun updateAppointmentRemindersEnabled(enabled: Boolean): OrganizationSettingsDto

    /** V1.9.400 -- ADMIN only. Switches the annual collective donation receipts on or off (default off). Appended (Kilua indices). */
    suspend fun updateCollectiveReceiptsEnabled(enabled: Boolean): OrganizationSettingsDto
}
