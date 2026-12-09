CREATE TABLE measure(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  target_kind TEXT NOT NULL CHECK(target_kind IN ('app', 'site', 'device')),
  target TEXT NOT NULL,                       -- недоверенные данные: пакет или домен
  kind TEXT NOT NULL CHECK(kind IN ('warn', 'pause_before_launch', 'app_slowdown', 'block_app', 'block_site', 'block_device')),
  params_json TEXT NOT NULL,
  reason TEXT NOT NULL CHECK(length(reason) > 0),
  principle_ref TEXT,
  created_by TEXT NOT NULL CHECK(created_by IN ('parent', 'ai')),
  created_by_id TEXT,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('active', 'expired', 'revoked')),
  revoked_by TEXT,
  revoked_at TEXT
);
CREATE INDEX measure_device_idx ON measure(device_id, status, expires_at);
CREATE INDEX measure_family_idx ON measure(family_id, status, expires_at);
