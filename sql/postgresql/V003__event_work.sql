-- Keep the source event until its transactional projections have finished.
CREATE TABLE pulse_event_work (
    event_row_id bigint PRIMARY KEY REFERENCES pulse_events(id),
    attempts integer NOT NULL DEFAULT 0,
    due_ms bigint NOT NULL DEFAULT 0
);
CREATE INDEX pulse_event_work_due ON pulse_event_work (due_ms, event_row_id);
