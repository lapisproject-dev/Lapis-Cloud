-- V1.9.356 -- additional single dates of an event series (RFC 5545 RDATE) and an index for cover reference counting.
-- Idempotent. No personal data: only a series id and a wall-clock time (event_series.timezone), TIMESTAMP like every column of this schema.
CREATE TABLE IF NOT EXISTS event_series_extra_date (
    series_id   UUID      NOT NULL,
    local_start TIMESTAMP NOT NULL,
    created_at  TIMESTAMP NOT NULL,
    PRIMARY KEY (series_id, local_start)
);

ALTER TABLE event_series_extra_date DROP CONSTRAINT IF EXISTS fk_event_series_extra_date_series;
ALTER TABLE event_series_extra_date ADD CONSTRAINT fk_event_series_extra_date_series
    FOREIGN KEY (series_id) REFERENCES event_series (id) ON DELETE CASCADE;

CREATE INDEX IF NOT EXISTS idx_event_cover_image_id ON event (cover_image_id);
