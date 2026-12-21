DELETE FROM stream_events
WHERE ctid IN (
    SELECT ctid FROM (
        SELECT ctid, ROW_NUMBER() OVER (PARTITION BY timepoint ORDER BY created_date ASC, stream_event_id ASC) AS rn
        FROM stream_events
    ) dupes
    WHERE rn > 1
);

DROP INDEX IF EXISTS stream_events_timepoint_idx;
CREATE UNIQUE INDEX IF NOT EXISTS stream_events_timepoint_idx ON stream_events (timepoint);
