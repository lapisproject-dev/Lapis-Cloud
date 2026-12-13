package network.lapis.cloud.client

import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AttachmentRules
import org.w3c.files.File

/*
 * V1.9.369: the state of a list of pending attachments, shared by the direct-message composer (V1.9.233) and the motion form. UI-free, so
 * a DOM test can drive it. File names are untrusted text: they only reach the DOM through the `untrusted*` helpers or
 * `sanitizeUntrustedI18nText`, never a toast, a URL or a console.
 */

/** The state of one chosen file. [Failed] carries the fixed German reason (a refusal CODE already turned into text). */
internal sealed interface PendingDraftState {
    data object Uploading : PendingDraftState

    data class Uploaded(
        val id: String,
    ) : PendingDraftState

    data class Failed(
        val reason: String,
    ) : PendingDraftState
}

internal class PendingAttachmentDraft(
    val localKey: Int,
    val fileLabel: String,
    val sizeBytes: Long,
    var state: PendingDraftState,
) {
    val mimeType: String get() = AttachmentRules.ALLOWED[AttachmentRules.extensionOf(fileLabel)] ?: "application/octet-stream"
}

/** One pending upload the server knows (what a rebuilt list needs to show it again). */
internal data class PendingAttachmentInfo(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
)

/** The HTTP surface of ONE pending-attachment list (already bound to its context: partner, motion form ...). */
internal interface PendingAttachmentHttp {
    suspend fun upload(file: File): MailingUploadOutcome

    /** The caller's own pending uploads of this context, or `null` if they could not be read. */
    suspend fun listPending(): List<PendingAttachmentInfo>?

    /** Deletes a pending upload. Returns `null` on success, otherwise the fixed error code (empty == no usable answer). */
    suspend fun delete(attachmentId: String): String?
}

/**
 * V1.9.369 -- the UI-free state of a list of PENDING attachments (extracted from the direct-message composer, which it keeps serving as
 * [DmComposerAttachments]; motions use it directly). Uploads are pending on the server until the owner is sent/submitted. [context]
 * only picks the wording of the count refusal.
 */
internal open class PendingAttachmentList(
    private val http: PendingAttachmentHttp,
    private val context: AttachmentContext = AttachmentContext.MESSAGE,
) {
    private var nextKey = 0
    private val items = mutableListOf<PendingAttachmentDraft>()

    /** Called after every change; the view that is currently bound re-renders. A rebuilt form simply replaces it. */
    var onChange: () -> Unit = {}

    val drafts: List<PendingAttachmentDraft> get() = items.toList()
    val isUploading: Boolean get() = items.any { it.state is PendingDraftState.Uploading }
    val hasFailed: Boolean get() = items.any { it.state is PendingDraftState.Failed }

    /** `true` while a send must wait: a file is still uploading, or a failed one is still listed. */
    val blocksSend: Boolean get() = isUploading || hasFailed

    /** `true` while a send is in flight: the list is frozen (no new file, no removal) so the send and the list cannot diverge. */
    var sending: Boolean = false
        private set

    /** Freezes or releases the list around a send; the view re-renders. */
    fun setSending(value: Boolean) {
        if (sending == value) return
        sending = value
        onChange()
    }

    /** The ids of the uploaded files, in the order they were chosen. */
    val readyIds: List<String> get() = items.mapNotNull { (it.state as? PendingDraftState.Uploaded)?.id }

    /** After a successful send: the server has the files [sentIds] now; only those leave the list (anything else was not sent). */
    fun clearAfterSend(sentIds: Collection<String>) {
        items.removeAll { draft -> (draft.state as? PendingDraftState.Uploaded)?.id?.let { it in sentIds } == true }
        onChange()
    }

    /**
     * Brings the list in line with the server's pending uploads of this list: pending files the list does not know (a reload, another
     * tab) appear as uploaded, uploaded drafts the server no longer has (expired, sent elsewhere) disappear. Skipped while a file uploads
     * or a send runs (their outcome is not on the server yet), and when the server cannot be read.
     */
    fun syncWithServer() {
        AppScope.launch {
            val onServer = http.listPending() ?: return@launch
            if (isUploading || sending) return@launch
            val known = items.mapNotNull { (it.state as? PendingDraftState.Uploaded)?.id }.toSet()
            val serverIds = onServer.map { it.id }.toSet()
            items.removeAll { (it.state as? PendingDraftState.Uploaded)?.id.let { id -> id != null && id !in serverIds } }
            onServer.filter { it.id !in known }.forEach { file ->
                items += PendingAttachmentDraft(nextKey++, file.fileName, file.sizeBytes, PendingDraftState.Uploaded(file.id))
            }
            onChange()
        }
    }

    /** Pre-checks and uploads [files] one after another. Fires and forgets in the app scope (the view may be closed meanwhile). */
    fun addFiles(files: List<File>) {
        if (files.isEmpty() || sending) return
        // All chosen files appear in the list at once (pre-checked against the earlier ones); the uploads then run one after another.
        val queued = mutableListOf<Pair<PendingAttachmentDraft, File>>()
        for (file in files) {
            val draft =
                PendingAttachmentDraft(
                    localKey = nextKey++,
                    fileLabel = file.name,
                    sizeBytes = file.size.toLong(),
                    state = PendingDraftState.Uploading,
                )
            val counted = items.filter { it.state !is PendingDraftState.Failed }.map { Pair(it.fileLabel, it.sizeBytes) }
            val problem = attachmentPrecheck(name = file.name, sizeBytes = file.size.toLong(), existing = counted, context = context)
            items += draft
            if (problem != null) draft.state = PendingDraftState.Failed(problem) else queued += draft to file
        }
        onChange()
        if (queued.isEmpty()) return
        AppScope.launch {
            for ((draft, file) in queued) {
                draft.state =
                    when (val outcome = http.upload(file)) {
                        is MailingUploadOutcome.Created ->
                            if (outcome.id.isEmpty()) {
                                PendingDraftState.Failed(attachmentRefusalText("", file.name, context))
                            } else {
                                PendingDraftState.Uploaded(outcome.id)
                            }
                        is MailingUploadOutcome.Refused -> PendingDraftState.Failed(attachmentRefusalText(outcome.code, file.name, context))
                    }
                onChange()
            }
        }
    }

    /** Removes [draft]; an uploaded one is deleted on the server (it is still pending there). A running upload cannot be removed. */
    fun remove(draft: PendingAttachmentDraft) {
        val state = draft.state
        if (state is PendingDraftState.Uploading || sending) return
        items.remove(draft)
        onChange()
        if (state is PendingDraftState.Uploaded) {
            AppScope.launch {
                val code = http.delete(state.id)
                if (code != null && code != "NOT_FOUND") notifyError(attachmentRefusalText(code, "", context))
            }
        }
    }
}
