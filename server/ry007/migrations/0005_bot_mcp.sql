-- S1C1: бот, MCP, исходящие уведомления.

-- Через какой вход сделано действие (http | bot | mcp); пусто — внутренний вызов.
ALTER TABLE audit_log ADD COLUMN channel TEXT;

-- Разговор с ботом: что бот ждёт от родителя следующим сообщением (например, имя подростка).
CREATE TABLE bot_state(
  telegram_user_id INTEGER PRIMARY KEY,
  state TEXT NOT NULL,
  data_json TEXT NOT NULL,
  expires_at TEXT NOT NULL
);

-- Уже обработанные изменяющие апдейты Telegram (повторная доставка не выполняется второй раз).
CREATE TABLE bot_update(
  update_id INTEGER PRIMARY KEY,
  received_at TEXT NOT NULL
);

-- Токены доступа родителя для MCP. В БД только хеш.
CREATE TABLE mcp_token(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  token_hash TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL,
  last_used_at TEXT,
  revoked_at TEXT
);
CREATE INDEX mcp_token_parent_idx ON mcp_token(parent_id);

-- Очередь исходящих уведомлений родителю. Приём сигналов только кладёт сюда строку; отправка отдельно.
CREATE TABLE notification_outbox(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  kind TEXT NOT NULL CHECK(kind IN ('red_flag_urgent', 'tamper', 'red_flag_item', 'digest')),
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
CREATE INDEX notification_outbox_due_idx ON notification_outbox(status, next_attempt_at);
