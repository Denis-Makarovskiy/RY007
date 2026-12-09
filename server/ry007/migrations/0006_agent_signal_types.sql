-- Агент (S1B1): новые типы сигналов appeal (оспаривание меры) и agent_event (события работы агента для петли обратной связи).
-- CHECK в SQLite не меняется, поэтому пересоздаём signal и red_flag (red_flag ссылается на signal).
CREATE TABLE signal_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  type TEXT NOT NULL CHECK(type IN ('app_usage', 'app_installed', 'location', 'device_state', 'tamper_attempt', 'red_flag', 'appeal', 'agent_event')),
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  payload_json TEXT NOT NULL
);
INSERT INTO signal_new SELECT id, family_id, device_id, type, phone_occurred_at, received_at, payload_json FROM signal;
CREATE TABLE red_flag_new(
  id TEXT PRIMARY KEY,
  signal_id TEXT NOT NULL REFERENCES signal_new(id),
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  topic TEXT NOT NULL CHECK(topic IN ('suicide_selfharm', 'drugs', 'alcohol', 'obsession', 'bullying', 'adult_stranger', 'other')),
  severity INTEGER NOT NULL CHECK(severity BETWEEN 1 AND 3),
  untrusted_app TEXT NOT NULL,
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  untrusted_fragment TEXT NOT NULL
);
INSERT INTO red_flag_new SELECT id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, untrusted_fragment FROM red_flag;
DROP TABLE red_flag;
DROP TABLE signal;
ALTER TABLE signal_new RENAME TO signal;
ALTER TABLE red_flag_new RENAME TO red_flag;
CREATE INDEX signal_family_idx ON signal(family_id, received_at);
CREATE INDEX signal_device_idx ON signal(device_id, type, received_at);
CREATE INDEX red_flag_family_idx ON red_flag(family_id, received_at);
