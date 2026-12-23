-- Notification log (DECISIONS #92). event_id is the primary key: one notification per event, even when
-- the broker delivers the event twice (at-least-once) or a replay sends it again.
CREATE TABLE notifications (
    event_id    UUID        PRIMARY KEY,
    order_id    UUID        NOT NULL,
    kind        TEXT        NOT NULL,
    message     TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX notifications_by_order ON notifications (order_id, created_at);
