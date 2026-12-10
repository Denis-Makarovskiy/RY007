// Мок-режим (только localhost и ?mock=1): данные из mock/*.json, изменения живут в памяти страницы.
// Все имена, пакеты и тексты выдуманы. ?mock_net_fail=1 — первый POST /measures обрывается сетью (проверка повтора с тем же ключом).
import { params } from './telegram.js';

let state = null;
const seen = new Map();   // Idempotency-Key -> ответ
export const log = [];    // журнал запросов для тестов: window.__mockLog
window.__mockLog = log;
const QR_OFF = params.get('mock_qr') === 'none';
const TINY_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';
let netFailLeft = params.get('mock_net_fail') === '1' ? 1 : 0;

async function load() {
  if (state) return state;
  const names = ['me', 'devices', 'measures', 'signals', 'red_flags', 'device_state'];
  const parts = await Promise.all(names.map((n) => fetch(`mock/${n}.json`).then((r) => r.json())));
  state = Object.fromEntries(names.map((n, i) => [n, parts[i]]));
  state.ui = [];
  return state;
}

function err(status, code, detail) {
  const e = new Error(detail);
  e.mockError = { status, code, detail };
  return e;
}

export async function mockRequest(method, path, body, key) {
  const { ApiError } = await import('./api.js');
  try {
    return await handle(method, path, body, key);
  } catch (e) {
    if (e.mockError) throw new ApiError(e.mockError.status, e.mockError.code, e.mockError.detail);
    if (e.network) throw new ApiError(0, 'network', 'Нет связи с сервером.', true);
    throw e;
  }
}

async function handle(method, path, body, key) {
  const s = await load();
  const [route, query = ''] = path.split('?');
  const q = new URLSearchParams(query);
  log.push({ method, route, key: key || null, body: body || null });
  const now = new Date();
  const iso = now.toISOString().replace(/\.\d+Z$/, 'Z');
  const byDevice = (list) => (q.get('device_id') ? list.filter((x) => x.device_id === q.get('device_id')) : list);

  if (method === 'GET' && route === '/me') return structuredClone(s.me);
  if (method === 'GET' && route === '/devices/overview') {
    return { devices: s.devices.devices.map((d) => ({ ...d, active_measures: s.measures.measures.filter((m) => m.device_id === d.device_id && m.status === 'active').length })), server_time: iso };
  }
  if (method === 'GET' && route === '/install-qr') {
    return QR_OFF ? { ready: false, reason: 'no_apk_url', png_data_url: null } : { ready: true, reason: null, png_data_url: TINY_PNG };
  }
  const stm = route.match(/^\/devices\/([^/]+)\/state$/);
  if (method === 'GET' && stm) {
    const d = s.devices.devices.find((x) => x.device_id === stm[1]);
    if (!d) throw err(404, 'not_found', 'Устройство не найдено.');
    return { device_id: d.device_id, status: d.status, reason: d.reason, ...structuredClone(s.device_state[d.device_id]), server_time: iso };
  }
  if (method === 'GET' && route === '/measures') return { measures: byDevice(s.measures.measures.filter((m) => m.status === 'active')), server_time: iso };
  if (method === 'GET' && route === '/signals') return { signals: byDevice(s.signals.signals).slice(0, +q.get('limit') || 50) };
  if (method === 'GET' && route === '/red-flags') return { red_flags: byDevice(s.red_flags.red_flags).slice(0, +q.get('limit') || 50) };

  if (method === 'POST') {
    if (key && seen.has(key)) return structuredClone(seen.get(key));
    let out;
    if (route === '/measures') {
      if (netFailLeft > 0) { netFailLeft -= 1; const e = new Error('net'); e.network = true; throw e; }
      if (!body.reason || !body.reason.trim()) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      const exp = Date.parse(body.expires_at);
      if (!(exp > now.getTime())) throw err(422, 'validation_error', 'Срок меры должен быть в будущем.');
      const m = { id: `m-${s.measures.measures.length + 1}`, device_id: body.device_id, target_kind: body.target_kind, target: body.target,
        kind: body.kind, params: body.params, reason: body.reason.trim(), principle_ref: null, created_by: 'parent',
        created_at: iso, expires_at: body.expires_at, status: 'active', revoked_by: null, revoked_at: null };
      s.measures.measures.push(m);
      out = m;
    } else if (/^\/measures\/[^/]+\/revoke$/.test(route)) {
      const m = s.measures.measures.find((x) => x.id === route.split('/')[2]);
      if (!m) throw err(404, 'not_found', 'Мера не найдена.');
      m.status = 'revoked';
      out = { id: m.id, status: 'revoked' };
    } else if (/^\/devices\/[^/]+\/revoke$/.test(route)) {
      const d = s.devices.devices.find((x) => x.device_id === route.split('/')[2]);
      if (!d) throw err(404, 'not_found', 'Устройство не найдено.');
      if (d.status === 'revoked') throw err(409, 'conflict', 'Устройство уже отозвано.');
      d.status = 'revoked';
      out = { device_id: d.device_id, status: 'revoked', revoked_at: iso, vpn_client_revoked: false };
    } else if (route === '/devices/enroll-codes') {
      out = { code_id: `c-${seen.size + 1}`, code: 'K7M2Q-9XPR4', expires_at: new Date(now.getTime() + 900000).toISOString().replace(/\.\d+Z$/, 'Z') };
    } else if (route === '/family/settings') {
      s.me.family.show_reasons_to_teen = !!body.show_reasons_to_teen;
      out = { show_reasons_to_teen: s.me.family.show_reasons_to_teen };
    } else if (route === '/ui-events') {
      s.ui.push(...body.events);
      return { accepted: body.events.length };
    } else throw err(404, 'not_found', 'Неизвестный путь мока.');
    if (key) seen.set(key, structuredClone(out));
    return structuredClone(out);
  }
  throw err(404, 'not_found', 'Неизвестный путь мока.');
}
