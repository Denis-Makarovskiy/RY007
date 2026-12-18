-- ADR-019: цель дня. Таблицы цели, отметок ручных пунктов за день семьи и заявок «Я сделал»; новые типы сигналов
-- (goal_progress, goal_unlock, goal_gate, goal_claim, goal_completed) и виды уведомлений (goal_done, goal_claim).

-- Одна действующая цель на устройство. Снятая цель остаётся строкой с active=0 (по ней читаются прошлые дни в отчёте).
CREATE TABLE day_goal(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  title TEXT NOT NULL CHECK(length(title) BETWEEN 1 AND 80),
  items_json TEXT NOT NULL,                 -- пункты: app_minutes {id, kind, title, package, minutes} | manual {id, kind, title}
  weekdays_json TEXT NOT NULL,              -- дни недели ISO 1..7 (понедельник = 1)
  allowed_json TEXT NOT NULL,               -- пакеты, которые цель не прикрывает
  grace_minutes INTEGER NOT NULL CHECK(grace_minutes BETWEEN 1 AND 30),
  puzzle_json TEXT NOT NULL,                -- {progression, start, step, ratio, max}
  active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0, 1)),
  created_by_parent_id TEXT NOT NULL REFERENCES parent(id),
  created_at TEXT NOT NULL,
  updated_by_parent_id TEXT REFERENCES parent(id),
  updated_at TEXT NOT NULL,
  cleared_by_parent_id TEXT REFERENCES parent(id),
  cleared_at TEXT
);
CREATE UNIQUE INDEX day_goal_device_active_idx ON day_goal(device_id) WHERE active = 1;
CREATE INDEX day_goal_family_idx ON day_goal(family_id, active);

-- Отметка ручного пункта за один день семьи (`day` — календарная дата в часовом поясе семьи). Ставит только родитель.
CREATE TABLE day_goal_mark(
  goal_id TEXT NOT NULL REFERENCES day_goal(id),
  day TEXT NOT NULL,
  item_id TEXT NOT NULL,
  done INTEGER NOT NULL CHECK(done IN (0, 1)),
  marked_by_parent_id TEXT NOT NULL REFERENCES parent(id),
  channel TEXT CHECK(channel IS NULL OR channel IN ('http', 'bot', 'mcp')),
  marked_at TEXT NOT NULL,
  PRIMARY KEY(goal_id, day, item_id)
);

-- «Я сделал» от подростка по ручному пункту; решает родитель (кнопки «Засчитать» / «Нет»). Идентификаторы сверены с целью на приёме.
CREATE TABLE day_goal_claim(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  goal_id TEXT NOT NULL REFERENCES day_goal(id),
  day TEXT NOT NULL,
  item_id TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending', 'accepted', 'rejected', 'expired')),
  created_at TEXT NOT NULL,
  decided_at TEXT,
  decided_by_parent_id TEXT REFERENCES parent(id),
  decided_channel TEXT CHECK(decided_channel IS NULL OR decided_channel IN ('http', 'bot', 'mcp'))
);
CREATE UNIQUE INDEX day_goal_claim_pending_idx ON day_goal_claim(goal_id, day, item_id) WHERE status = 'pending';
CREATE INDEX day_goal_claim_family_idx ON day_goal_claim(family_id, status, created_at);

-- CHECK в SQLite не меняется, поэтому пересоздаём signal и red_flag (red_flag ссылается на signal), как в 0014.
CREATE TABLE signal_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  type TEXT NOT NULL CHECK(type IN ('app_usage', 'app_installed', 'location', 'device_state', 'tamper_attempt', 'red_flag', 'appeal', 'agent_event',
                                    'app_session', 'screen', 'lifecycle', 'net_usage', 'call', 'sms', 'msg_count',
                                    'goal_progress', 'goal_unlock', 'goal_gate', 'goal_claim', 'goal_completed')),
  phone_occurred_at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  event_id TEXT
);
INSERT INTO signal_new(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id)
  SELECT id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id FROM signal ORDER BY rowid;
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

-- Очередь уведомлений: новые виды goal_done («цель выполнена») и goal_claim («просит засчитать пункт», с кнопками).
CREATE TABLE notification_outbox_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  kind TEXT NOT NULL CHECK(kind IN ('red_flag_urgent', 'tamper', 'red_flag_item', 'digest', 'appeal', 'advice', 'goal_done', 'goal_claim')),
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
