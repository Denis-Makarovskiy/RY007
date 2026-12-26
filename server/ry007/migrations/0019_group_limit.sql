-- ry007:foreign_keys=off
-- ADR-023: новый вид меры group_limit (общий дневной лимит на развлечения) и новые типы сигналов group_limit_progress и
-- group_limit_redirect. CHECK в SQLite не меняется на месте, поэтому measure, signal и red_flag пересоздаются (как в 0018 и
-- 0016); строки копируются без изменений, раннер до COMMIT проверяет PRAGMA foreign_key_check.
CREATE TABLE measure_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  target_kind TEXT NOT NULL CHECK(target_kind IN ('app', 'site', 'device')),
  target TEXT NOT NULL,                       -- недоверенные данные: пакет или домен
  kind TEXT NOT NULL CHECK(kind IN ('warn', 'pause_before_launch', 'app_slowdown', 'device_slowdown', 'block_app', 'block_site', 'block_device', 'group_limit')),
  params_json TEXT NOT NULL,
  reason TEXT NOT NULL CHECK(length(reason) > 0),
  principle_ref TEXT,
  created_by TEXT NOT NULL CHECK(created_by IN ('parent', 'ai')),
  created_by_id TEXT,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('active', 'expired', 'revoked')),
  revoked_by TEXT,
  revoked_at TEXT,
  principle_id TEXT REFERENCES principle(id),
  advice_id TEXT REFERENCES advice(id)
);
INSERT INTO measure_new(id, family_id, device_id, target_kind, target, kind, params_json, reason, principle_ref, created_by,
  created_by_id, created_at, expires_at, status, revoked_by, revoked_at, principle_id, advice_id)
  SELECT id, family_id, device_id, target_kind, target, kind, params_json, reason, principle_ref, created_by,
  created_by_id, created_at, expires_at, status, revoked_by, revoked_at, principle_id, advice_id FROM measure;
DROP TABLE measure;
ALTER TABLE measure_new RENAME TO measure;
CREATE INDEX measure_device_idx ON measure(device_id, status, expires_at);
CREATE INDEX measure_family_idx ON measure(family_id, status, expires_at);

-- CHECK в SQLite не меняется, поэтому пересоздаём signal и red_flag (red_flag ссылается на signal) (как в 0016).
CREATE TABLE signal_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  type TEXT NOT NULL CHECK(type IN ('app_usage', 'app_installed', 'location', 'device_state', 'tamper_attempt', 'red_flag', 'appeal', 'agent_event',
                                    'app_session', 'screen', 'lifecycle', 'net_usage', 'call', 'sms', 'msg_count',
                                    'goal_progress', 'goal_unlock', 'goal_gate', 'goal_claim', 'goal_completed',
                                    'group_limit_progress', 'group_limit_redirect')),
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
