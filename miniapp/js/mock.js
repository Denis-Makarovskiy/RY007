// Мок-режим (только localhost и ?mock=1): данные из mock/*.json, изменения живут в памяти страницы.
// Все имена, пакеты и тексты выдуманы. ?mock_net_fail=1 — первый POST /measures обрывается сетью (проверка повтора с тем же ключом).
import { params } from './telegram.js';

let state = null;
const seen = new Map();   // Idempotency-Key -> ответ
export const log = [];    // журнал запросов для тестов: window.__mockLog
window.__mockLog = log;
const QR_OFF = params.get('mock_qr') === 'none';
const TINY_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';
const APPLIED = params.get('mock_phone_applied') === '1';   // телефон d-1 уже применил код
const GOOGLE = params.get('mock_google') === '1';   // ADR-014: на сервере настроен вход Google
const mockProt = { codeSet: false, codeUpdated: null, frp: [], emails: {} };
function phoneAccess(deviceId) {
  const reported = deviceId === 'd-1' ? (APPLIED && mockProt.everSet ? 'set' : 'none') : null;   // остальные телефоны не сообщали
  let status = 'unknown';
  if (reported) status = mockProt.codeSet ? (reported === 'set' ? 'applied' : 'pending') : (reported === 'none' ? 'none' : 'pending_removal');
  return { server_set: mockProt.codeSet, reported, status };
}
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
    const st = structuredClone(s.device_state[d.device_id]);
    st.phone.access_code = phoneAccess(d.device_id);
    st.phone.frp = d.device_id === 'd-1' ? 'on' : null;
    // ADR-013: выключено семьёй — off; у телефона без данных блока нет («неизвестно»)
    if (s.me.family.red_flags_enabled === false) st.phone.red_flags = { status: 'off', missing: [] };
    else if (!st.phone.red_flags) st.phone.red_flags = { status: 'unknown', missing: [] };
    // ADR-015: период семьи 0 — off; у телефона без точек блок unknown, а не «работает»
    const li = s.me.family.location_interval_min == null ? 30 : s.me.family.location_interval_min;
    if (li === 0) st.phone.location = { status: 'off', interval_min: 0, last: null, reason: null };
    else if (!st.phone.location) st.phone.location = { status: 'unknown', interval_min: li, last: null, reason: 'no_point' };
    else st.phone.location.interval_min = li;
    return { device_id: d.device_id, status: d.status, reason: d.reason, ...st, server_time: iso };
  }
  if (method === 'GET' && route === '/family/protection') {
    return { access_code: { set: mockProt.codeSet, updated_at: mockProt.codeUpdated },
      frp: { accounts: mockProt.frp.map((i) => mockProt.emails[i] || `…${i.slice(-4)}`), count: mockProt.frp.length, max: 5, server_extra: 0,
        active_total: mockProt.frp.length, google_login: GOOGLE } };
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
    } else if (route === '/family/red-flags') {
      if (typeof body.enabled !== 'boolean') throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      s.me.family.red_flags_enabled = body.enabled;
      out = { red_flags_enabled: body.enabled };
    } else if (route === '/family/location') {
      const v = body.interval_min;
      if (!Number.isInteger(v) || !(v === 0 || (v >= 5 && v <= 1440))) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      s.me.family.location_interval_min = v;
      out = { location_interval_min: v };
    } else if (route === '/family/access-code') {
      if (!/^[0-9]{4,8}$/.test(body.code || '')) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      mockProt.codeSet = true; mockProt.everSet = true; mockProt.codeUpdated = iso;
      out = { set: true, updated_at: iso };   // кода в ответе нет
    } else if (route === '/family/access-code/remove') {
      mockProt.codeSet = false; mockProt.codeUpdated = null;
      out = { set: false, updated_at: null };
    } else if (route === '/family/frp-accounts') {
      if (!Array.isArray(body.account_ids) || !body.account_ids.length || body.account_ids.length > 5 || !body.account_ids.every((i) => /^[0-9]{5,30}$/.test(i))) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      mockProt.frp = [...new Set(body.account_ids)];
      out = { count: mockProt.frp.length };
    } else if (route === '/family/frp-google-link') {
      if (!GOOGLE) throw err(503, 'unavailable', 'Вход через Google пока не настроен на сервере. Можно ввести ID вручную.');
      // мок: «родитель вошёл в браузере» сразу, аккаунт добавлен как после входа Google
      const id = '300000000000000013';
      if (!mockProt.frp.includes(id)) { mockProt.frp.push(id); mockProt.emails[id] = 'd***@gmail.com'; }
      return { url: 'https://example.invalid/v1/public/frp/google/start?ticket=mock', expires_at: iso };
    } else if (route === '/family/frp-accounts/clear') {
      mockProt.frp = [];
      out = { count: 0 };
    } else if (route === '/ui-events') {
      s.ui.push(...body.events);
      return { accepted: body.events.length };
    } else throw err(404, 'not_found', 'Неизвестный путь мока.');
    if (key) seen.set(key, structuredClone(out));
    return structuredClone(out);
  }
  throw err(404, 'not_found', 'Неизвестный путь мока.');
}
