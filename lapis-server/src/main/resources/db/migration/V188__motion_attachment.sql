-- V1.9.369: file attachments on motions. Purely additive; V187 and every earlier migration are untouched.
-- motion_id NULL = a PENDING upload: owned by uploader_id, assigned to a motion when the uploader submits it
-- (submitMotionWithAttachments) and purged by MotionAttachmentPendingPoller after 24 h if it never was.
-- No ON DELETE CASCADE (repo convention, see CommunicationPersonalData): a cascade could not delete the files on disk either, so every
-- deletion runs in code -- rows and files first, the motion never (motions are not deleted).
--   * storage_key: always server-generated ('motion/{uploaderId}/{attachmentId}.bin'), fixed at upload time (the motion id is not known
--     yet and nothing is renamed on submit); the file name is display metadata only.
--   * name_key: NFC + lowercase of the sanitized display name (duplicate check among the pending files of one uploader).
--   * text_charset: only for txt/csv ('UTF-8' | 'windows-1252'), NULL otherwise.
CREATE TABLE IF NOT EXISTS motion_attachment (
    id                UUID         NOT NULL PRIMARY KEY,
    motion_id         UUID         NULL REFERENCES motion (id),
    uploader_id       UUID         NOT NULL REFERENCES member (id),
    storage_key       VARCHAR(200) NOT NULL,
    original_filename VARCHAR(120) NOT NULL,
    name_key          VARCHAR(120) NOT NULL,
    mime_type         VARCHAR(100) NOT NULL,
    text_charset      VARCHAR(16)  NULL,
    size_bytes        BIGINT       NOT NULL,
    sha256            VARCHAR(64)  NOT NULL,
    created_at        TIMESTAMP    NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mota_storage_key ON motion_attachment (storage_key);
CREATE INDEX IF NOT EXISTS idx_mota_motion ON motion_attachment (motion_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_mota_uploader ON motion_attachment (uploader_id, motion_id);
CREATE INDEX IF NOT EXISTS idx_mota_created ON motion_attachment (created_at);

-- MIME allowlist DB-side too (identical to chk_dma_mime); no image/svg+xml, no text/html (XSS vectors).
ALTER TABLE motion_attachment DROP CONSTRAINT IF EXISTS chk_mota_mime;
ALTER TABLE motion_attachment ADD CONSTRAINT chk_mota_mime
    CHECK (mime_type IN (
        'application/pdf', 'image/png', 'image/jpeg', 'image/gif', 'image/webp',
        'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        'application/vnd.openxmlformats-officedocument.presentationml.presentation',
        'application/vnd.oasis.opendocument.text',
        'application/vnd.oasis.opendocument.spreadsheet',
        'application/vnd.oasis.opendocument.presentation',
        'text/plain', 'text/csv'));

ALTER TABLE motion_attachment DROP CONSTRAINT IF EXISTS chk_mota_size;
ALTER TABLE motion_attachment ADD CONSTRAINT chk_mota_size
    CHECK (size_bytes > 0 AND size_bytes <= 10485760);

ALTER TABLE motion_attachment DROP CONSTRAINT IF EXISTS chk_mota_charset;
ALTER TABLE motion_attachment ADD CONSTRAINT chk_mota_charset
    CHECK (text_charset IS NULL OR text_charset IN ('UTF-8', 'windows-1252'));
