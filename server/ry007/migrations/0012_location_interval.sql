-- Геолокация по политике: как часто телефон шлёт местоположение, минут (0 — выключено). Раньше интервал приходил только из QR привязки.
ALTER TABLE family ADD COLUMN location_interval_min INTEGER NOT NULL DEFAULT 0 CHECK(location_interval_min IN (0, 15, 30, 60));
