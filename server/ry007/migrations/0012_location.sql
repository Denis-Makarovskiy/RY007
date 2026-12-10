-- ADR-015: период геолокации у семьи, минуты. 0 — выключено, иначе 5..1440. По умолчанию 30: телефон шлёт точку раз в полчаса.
ALTER TABLE family ADD COLUMN location_interval_min INTEGER NOT NULL DEFAULT 30
  CHECK(location_interval_min = 0 OR location_interval_min BETWEEN 5 AND 1440);
