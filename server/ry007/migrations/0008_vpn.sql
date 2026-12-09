-- VPN RY007 (ADR-008): точки входа общего сервера в Казахстане, клиентские данные устройств, список раздельной маршрутизации.
-- Значения точек входа и список маршрутов попадают сюда только через `python -m ry007.vpn_admin ... --stdin`
-- (поток по SSH), не из git и не из переменных окружения. Секреты наружу выходят только в подписанной конфигурации
-- устройству и в потоке `export-clients` на сервер VPN.
CREATE TABLE vpn_endpoint(
  id TEXT PRIMARY KEY,
  tag TEXT NOT NULL UNIQUE CHECK(length(tag) BETWEEN 1 AND 32),
  address TEXT NOT NULL,
  port INTEGER NOT NULL CHECK(port BETWEEN 1 AND 65535),
  sni TEXT NOT NULL,
  public_key TEXT NOT NULL,
  short_id TEXT NOT NULL,
  fingerprint TEXT NOT NULL DEFAULT 'chrome',
  position INTEGER NOT NULL DEFAULT 0,
  active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0, 1)),
  created_at TEXT NOT NULL
);

-- Один клиент Xray на устройство. Метка с префиксом ry007- отделяет наши клиенты от клиентов других продуктов на общем сервере.
CREATE TABLE vpn_client(
  device_id TEXT PRIMARY KEY REFERENCES device(id),
  user_uuid TEXT NOT NULL UNIQUE,
  label TEXT NOT NULL UNIQUE CHECK(label LIKE 'ry007-%'),
  created_at TEXT NOT NULL,
  revoked_at TEXT
);

CREATE TABLE vpn_routes(
  id INTEGER PRIMARY KEY CHECK(id = 1),
  version INTEGER NOT NULL,
  split_mode TEXT NOT NULL CHECK(split_mode IN ('off', 'list')),
  vpn_suffixes_json TEXT NOT NULL,
  vpn_cidrs_json TEXT NOT NULL,
  direct_suffixes_json TEXT NOT NULL,
  dns_json TEXT NOT NULL DEFAULT '[]',   -- DNS-серверы туннеля (IP), задаются администратором из потока
  updated_at TEXT NOT NULL
);
