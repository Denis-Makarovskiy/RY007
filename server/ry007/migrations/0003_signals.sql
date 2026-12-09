CREATE TABLE signal(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  type TEXT NOT NULL CHECK(type IN ('app_usage', 'app_installed', 'location', 'device_state', 'tamper_attempt', 'red_flag')),
  phone_occurred_at TEXT NOT NULL,            -- время со слов телефона; порядок решает received_at
  received_at TEXT NOT NULL,
  payload_json TEXT NOT NULL                  -- текстовые поля с телефона только с префиксом untrusted_
);
CREATE INDEX signal_family_idx ON signal(family_id, received_at);
CREATE INDEX signal_device_idx ON signal(device_id, type, received_at);

CREATE TABLE red_flag(
  id TEXT PRIMARY KEY,
  signal_id TEXT NOT NULL REFERENCES signal(id),
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  topic TEXT NOT NULL CHECK(topic IN ('suicide_selfharm', 'drugs', 'alcohol', 'obsession', 'bullying', 'adult_stranger', 'other')),
  severity INTEGER NOT NULL CHECK(severity BETWEEN 1 AND 3),
  untrusted_app TEXT NOT NULL,
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  untrusted_fragment TEXT NOT NULL
);
CREATE INDEX red_flag_family_idx ON red_flag(family_id, received_at);
