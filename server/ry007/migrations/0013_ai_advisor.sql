-- ADR-016: этап 2, ИИ-помощник советует. Принципы семьи, предложения ИИ, прецеденты, роль токена MCP, вид уведомления advice.

-- Принципы семьи: родитель пишет обычным текстом. Удаления нет, только active=0.
CREATE TABLE principle(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  text TEXT NOT NULL CHECK(length(text) BETWEEN 1 AND 500),
  active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0, 1)),
  created_by_parent_id TEXT NOT NULL REFERENCES parent(id),
  created_at TEXT NOT NULL,
  updated_by_parent_id TEXT REFERENCES parent(id),
  updated_at TEXT
);
CREATE INDEX principle_family_idx ON principle(family_id, active, created_at);

-- Предложение ИИ родителю. Текст situation, why, consequences написал ИИ: это мнение, а не факт.
CREATE TABLE advice(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  token_id TEXT NOT NULL REFERENCES mcp_token(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  principle_id TEXT NOT NULL REFERENCES principle(id),
  principle_text TEXT NOT NULL,               -- снимок текста принципа на момент предложения
  situation TEXT NOT NULL CHECK(length(situation) BETWEEN 1 AND 600),
  why TEXT NOT NULL CHECK(length(why) BETWEEN 1 AND 300),
  consequences TEXT NOT NULL CHECK(length(consequences) BETWEEN 1 AND 300),
  kind TEXT NOT NULL CHECK(kind IN ('warn', 'pause_before_launch', 'app_slowdown', 'block_app', 'block_site', 'block_device')),
  target_kind TEXT NOT NULL CHECK(target_kind IN ('app', 'site', 'device')),
  target TEXT NOT NULL,
  params_json TEXT NOT NULL,
  duration_minutes INTEGER NOT NULL CHECK(duration_minutes >= 1),
  reason TEXT NOT NULL CHECK(length(reason) BETWEEN 1 AND 500),
  evidence_json TEXT NOT NULL,
  precedent_ids_json TEXT NOT NULL,
  client_ref TEXT NOT NULL,
  skipped_soft INTEGER NOT NULL DEFAULT 0 CHECK(skipped_soft IN (0, 1)),
  status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending', 'accepted', 'rejected', 'changed', 'expired')),
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  decided_at TEXT,
  decided_by_parent_id TEXT REFERENCES parent(id),
  decided_channel TEXT CHECK(decided_channel IS NULL OR decided_channel IN ('http', 'bot', 'mcp')),
  parent_reason TEXT,
  measure_id TEXT REFERENCES measure(id),
  UNIQUE(family_id, client_ref)
);
-- одно открытое предложение на цель устройства
CREATE UNIQUE INDEX advice_open_target_idx ON advice(device_id, target_kind, target) WHERE status = 'pending';
CREATE INDEX advice_device_idx ON advice(device_id, created_at);
CREATE INDEX advice_family_idx ON advice(family_id, status, created_at);

-- Прецеденты семьи: ответ родителя на предложение. situation — текст ИИ (для MCP это untrusted_situation).
CREATE TABLE precedent(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  advice_id TEXT NOT NULL REFERENCES advice(id),
  measure_id TEXT REFERENCES measure(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  principle_id TEXT NOT NULL REFERENCES principle(id),
  principle_text TEXT NOT NULL,
  situation TEXT NOT NULL,
  decision TEXT NOT NULL CHECK(decision IN ('accepted', 'rejected', 'changed')),
  measure_kind TEXT NOT NULL,
  target_kind TEXT NOT NULL,
  target TEXT NOT NULL,
  parent_reason TEXT,
  outcome TEXT NOT NULL DEFAULT 'unknown',
  created_at TEXT NOT NULL
);
CREATE INDEX precedent_family_idx ON precedent(family_id, created_at);
CREATE INDEX precedent_principle_idx ON precedent(family_id, principle_id, created_at);
CREATE UNIQUE INDEX precedent_advice_idx ON precedent(advice_id);

-- Меры: откуда взялась (принцип, предложение). Старое текстовое principle_ref не трогаем.
ALTER TABLE measure ADD COLUMN principle_id TEXT REFERENCES principle(id);
ALTER TABLE measure ADD COLUMN advice_id TEXT REFERENCES advice(id);

-- Роль токена MCP: parent (все права, как раньше) | advisor (только чтение и advice_create).
ALTER TABLE mcp_token ADD COLUMN role TEXT NOT NULL DEFAULT 'parent' CHECK(role IN ('parent', 'advisor'));

-- CHECK в SQLite не меняется, поэтому пересоздаём notification_outbox (новый вид: advice).
CREATE TABLE notification_outbox_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  kind TEXT NOT NULL CHECK(kind IN ('red_flag_urgent', 'tamper', 'red_flag_item', 'digest', 'appeal', 'advice')),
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
