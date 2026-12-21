-- VPN RY007 (ADR-020): свой клиентский UUID устройства на отдельной точке входа (точки другого оператора выдают другой UUID).
-- Нет строки — точка использует общий UUID туннеля из vpn_client. Значение попадает сюда только через
-- `python -m ry007.vpn_admin client-endpoint-set` из потока stdin; в журнал аудита и вывод не пишется.
-- Тег точки без внешнего ключа: список точек заменяется целиком (endpoint-import), строка с неизвестным тегом игнорируется.
CREATE TABLE vpn_endpoint_client(
  device_id TEXT NOT NULL REFERENCES device(id),
  endpoint_tag TEXT NOT NULL CHECK(length(endpoint_tag) BETWEEN 1 AND 32),
  user_uuid TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY(device_id, endpoint_tag)
);
