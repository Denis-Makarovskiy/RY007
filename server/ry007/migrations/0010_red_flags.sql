-- ADR-013: красные флажки этапа 2. Новые темы (шантаж, деньги, незнакомый контакт, новая группа), ссылка на беседу (хеш, не имя),
-- переключатель семьи. CHECK в SQLite не меняется, поэтому red_flag пересоздаётся (на неё никто не ссылается).
CREATE TABLE red_flag_new(
  id TEXT PRIMARY KEY,
  signal_id TEXT NOT NULL REFERENCES signal(id),
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  topic TEXT NOT NULL CHECK(topic IN ('suicide_selfharm', 'drugs', 'alcohol', 'obsession', 'bullying', 'adult_stranger', 'other',
                                      'blackmail', 'money_request', 'unknown_contact', 'new_group')),
  severity INTEGER NOT NULL CHECK(severity BETWEEN 1 AND 3),
  untrusted_app TEXT NOT NULL,
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  untrusted_fragment TEXT NOT NULL,
  conversation_ref TEXT                      -- короткий хеш беседы с телефона (для группировки), имён собеседников тут нет
);
INSERT INTO red_flag_new(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, untrusted_fragment)
  SELECT id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, untrusted_fragment FROM red_flag;
DROP TABLE red_flag;
ALTER TABLE red_flag_new RENAME TO red_flag;
CREATE INDEX red_flag_family_idx ON red_flag(family_id, received_at);
CREATE INDEX red_flag_device_idx ON red_flag(device_id, received_at);

-- Распознавание красных флажков включено у семьи (по умолчанию да, после согласия подростка с условиями).
ALTER TABLE family ADD COLUMN red_flags_enabled INTEGER NOT NULL DEFAULT 1 CHECK(red_flags_enabled IN (0, 1));
