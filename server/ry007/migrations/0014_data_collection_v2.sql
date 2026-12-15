-- ADR-017: сбор данных с телефона, версия 2. Новые типы сигналов (сеансы, экран, жизненный цикл, сеть, звонки, SMS, счётчики
-- уведомлений), id события для отсечения дублей, выключатели сбора и ночное окно семьи, кэш суточных итогов.
-- CHECK в SQLite не меняется, поэтому пересоздаём signal; red_flag ссылается на signal, её тоже пересоздаём (данные сохраняются).
CREATE TABLE signal_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  type TEXT NOT NULL CHECK(type IN ('app_usage', 'app_installed', 'location', 'device_state', 'tamper_attempt', 'red_flag', 'appeal', 'agent_event',
                                    'app_session', 'screen', 'lifecycle', 'net_usage', 'call', 'sms', 'msg_count')),
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  event_id TEXT                              -- UUID события со слов телефона; повтор того же id отбрасывается (старый агент: NULL)
);
INSERT INTO signal_new(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json)
  SELECT id, family_id, device_id, type, phone_occurred_at, received_at, payload_json FROM signal ORDER BY rowid;
CREATE TABLE red_flag_keep AS SELECT * FROM red_flag;
DROP TABLE red_flag;
DROP TABLE signal;
ALTER TABLE signal_new RENAME TO signal;
CREATE TABLE red_flag(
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
  conversation_ref TEXT
);
INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, untrusted_fragment, conversation_ref)
  SELECT id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, untrusted_fragment, conversation_ref
  FROM red_flag_keep ORDER BY rowid;
DROP TABLE red_flag_keep;
CREATE INDEX signal_family_idx ON signal(family_id, received_at);
CREATE INDEX signal_device_idx ON signal(device_id, type, received_at);
CREATE UNIQUE INDEX signal_event_uidx ON signal(device_id, event_id) WHERE event_id IS NOT NULL;
CREATE INDEX red_flag_family_idx ON red_flag(family_id, received_at);
CREATE INDEX red_flag_device_idx ON red_flag(device_id, received_at);

-- Выключатели сбора у семьи (по умолчанию включено) и ночное окно (локальное время семьи, «ЧЧ:ММ»; может переходить через полночь).
ALTER TABLE family ADD COLUMN collect_domains INTEGER NOT NULL DEFAULT 1 CHECK(collect_domains IN (0, 1));
ALTER TABLE family ADD COLUMN collect_comms INTEGER NOT NULL DEFAULT 1 CHECK(collect_comms IN (0, 1));
ALTER TABLE family ADD COLUMN night_start TEXT NOT NULL DEFAULT '23:00';
ALTER TABLE family ADD COLUMN night_end TEXT NOT NULL DEFAULT '07:00';
-- Когда последний раз убирали подробные события старше 30 суток (ленивая уборка при приёме, не чаще раза в сутки на семью).
ALTER TABLE family ADD COLUMN detail_cleanup_at TEXT;

-- Кэш итогов прошедших дней (день в часовом поясе семьи, `YYYY-MM-DD`). Сбрасывается, когда приходят поздние события или меняются настройки.
CREATE TABLE day_summary(
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  date TEXT NOT NULL,
  json TEXT NOT NULL,
  computed_at TEXT NOT NULL,
  PRIMARY KEY(device_id, date)
);
CREATE INDEX day_summary_family_idx ON day_summary(family_id);
