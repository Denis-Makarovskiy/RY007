-- S1D: согласие подростка с условиями доходит до сервера; уведомление родителю об оспаривании меры.
-- Время принятия пишет сервер (clock). Время телефона хранится только для справки.
ALTER TABLE device ADD COLUMN terms_version INTEGER;
ALTER TABLE device ADD COLUMN terms_accepted_at TEXT;
ALTER TABLE device ADD COLUMN terms_phone_accepted_at TEXT;

-- CHECK в SQLite не меняется, поэтому пересоздаём notification_outbox (новый вид: appeal).
CREATE TABLE notification_outbox_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  kind TEXT NOT NULL CHECK(kind IN ('red_flag_urgent', 'tamper', 'red_flag_item', 'digest', 'appeal')),
  status TEXT NOT NULL CHECK(status IN ('pending', 'held', 'merged', 'sending', 'sent', 'dead')),
  dedup_key TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  next_attempt_at TEXT NOT NULL,
  created_at TEXT NOT NULL,
  claimed_at TEXT,
  sent_at TEXT,
  UNIQUE(parent_id, dedup_key)
);
INSERT INTO notification_outbox_new SELECT id, family_id, parent_id, kind, status, dedup_key, payload_json, attempts,
  last_error, next_attempt_at, created_at, claimed_at, sent_at FROM notification_outbox;
DROP TABLE notification_outbox;
ALTER TABLE notification_outbox_new RENAME TO notification_outbox;
CREATE INDEX notification_outbox_due_idx ON notification_outbox(status, next_attempt_at);
