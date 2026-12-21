-- ry007:foreign_keys=off
-- ADR-021: новый вид меры device_slowdown (замедление всего интернета телефона, с суточным окном).
-- CHECK(kind) в SQLite не меняется на месте, поэтому таблица пересоздаётся. На measure ссылаются advice, precedent и
-- принципы/предложения через advice_id/principle_id. Раннер выполняет файл с выключенными внешними ключами (первая строка) и
-- до COMMIT проверяет PRAGMA foreign_key_check; строки копируются без изменений.
CREATE TABLE measure_new(
  id TEXT PRIMARY KEY,
  family_id TEXT NOT NULL REFERENCES family(id),
  device_id TEXT NOT NULL REFERENCES device(id),
  target_kind TEXT NOT NULL CHECK(target_kind IN ('app', 'site', 'device')),
  target TEXT NOT NULL,                       -- недоверенные данные: пакет или домен
  kind TEXT NOT NULL CHECK(kind IN ('warn', 'pause_before_launch', 'app_slowdown', 'device_slowdown', 'block_app', 'block_site', 'block_device')),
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
