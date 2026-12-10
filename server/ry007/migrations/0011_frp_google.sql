-- ADR-014: защита от сброса через вход Google. Одноразовые билеты входа (в БД только хеш билета) и скрытая почта аккаунта для экрана.
CREATE TABLE frp_google_ticket(
  id_hash TEXT PRIMARY KEY,                  -- SHA-256 билета; сам билет только в ссылке у родителя
  family_id TEXT NOT NULL REFERENCES family(id),
  parent_id TEXT NOT NULL REFERENCES parent(id),
  nonce TEXT NOT NULL,
  browser_hash TEXT,                         -- SHA-256 метки первого браузера, открывшего ссылку
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  used_at TEXT
);
CREATE INDEX frp_google_ticket_parent ON frp_google_ticket(parent_id, created_at);

ALTER TABLE family_frp_account ADD COLUMN email_masked TEXT;   -- «и***@gmail.com» для экрана родителя; полный адрес не храним
