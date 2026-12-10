-- ADR-012: код доступа к приложению RY007 на телефоне подростка (хранится только солёный PBKDF2-хеш, самого кода нет нигде)
-- и числовые ID Google-аккаунтов защиты от сброса, заданные семьёй в Mini App (ADR-010, дополняют RY007_FRP_ACCOUNT_IDS).
CREATE TABLE family_access_code(
  family_id TEXT PRIMARY KEY REFERENCES family(id),
  alg TEXT NOT NULL CHECK(alg = 'pbkdf2-sha256'),
  iterations INTEGER NOT NULL CHECK(iterations >= 100000),
  salt TEXT NOT NULL,
  hash TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  updated_by TEXT NOT NULL REFERENCES parent(id)
);

CREATE TABLE family_frp_account(
  family_id TEXT NOT NULL REFERENCES family(id),
  account_id TEXT NOT NULL CHECK(length(account_id) BETWEEN 5 AND 30),
  position INTEGER NOT NULL,
  created_at TEXT NOT NULL,
  created_by TEXT NOT NULL REFERENCES parent(id),
  PRIMARY KEY(family_id, account_id)
);
