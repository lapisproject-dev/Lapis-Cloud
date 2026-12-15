-- V1.9.377: file attachments on agenda items. Purely additive; V192 and every earlier migration are untouched.
-- No ON DELETE CASCADE (repo convention, see V188): a cascade could not delete the files on disk either, so every deletion runs in
-- code -- rows first, files only AFTER the commit (GovernanceService.removeAgendaItem is the only path that removes an agenda item).
--   * storage_key: always server-generated ('agenda/{agendaItemId}/{attachmentId}.bin'); the file name is display metadata only.
--   * name_key: NFC + lowercase of the sanitized display name (duplicate check among the files of one agenda item, done under the
--     meeting row lock, hence no UNIQUE (agenda_item_id, name_key)).
--   * text_charset: only for txt/csv ('UTF-8' | 'windows-1252'), NULL otherwise.
CREATE TABLE IF NOT EXISTS agenda_item_attachment (
    id                UUID         NOT NULL PRIMARY KEY,
    agenda_item_id    UUID         NOT NULL REFERENCES agenda_item (id),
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

CREATE UNIQUE INDEX IF NOT EXISTS uq_agatt_storage_key ON agenda_item_attachment (storage_key);
-- Serves the listing AND the duplicate-name check.
CREATE INDEX IF NOT EXISTS idx_agatt_item ON agenda_item_attachment (agenda_item_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_agatt_uploader ON agenda_item_attachment (uploader_id, created_at);

-- MIME allowlist DB-side too (identical to chk_mota_mime); no image/svg+xml, no text/html (XSS vectors).
ALTER TABLE agenda_item_attachment DROP CONSTRAINT IF EXISTS chk_agatt_mime;
ALTER TABLE agenda_item_attachment ADD CONSTRAINT chk_agatt_mime
    CHECK (mime_type IN (
        'application/pdf', 'image/png', 'image/jpeg', 'image/gif', 'image/webp',
        'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        'application/vnd.openxmlformats-officedocument.presentationml.presentation',
        'application/vnd.oasis.opendocument.text',
        'application/vnd.oasis.opendocument.spreadsheet',
        'application/vnd.oasis.opendocument.presentation',
        'text/plain', 'text/csv'));

ALTER TABLE agenda_item_attachment DROP CONSTRAINT IF EXISTS chk_agatt_size;
ALTER TABLE agenda_item_attachment ADD CONSTRAINT chk_agatt_size
    CHECK (size_bytes > 0 AND size_bytes <= 10485760);

ALTER TABLE agenda_item_attachment DROP CONSTRAINT IF EXISTS chk_agatt_charset;
ALTER TABLE agenda_item_attachment ADD CONSTRAINT chk_agatt_charset
    CHECK (text_charset IS NULL OR text_charset IN ('UTF-8', 'windows-1252'));
