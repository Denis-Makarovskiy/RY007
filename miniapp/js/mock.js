// Мок-режим (только localhost и ?mock=1): данные из mock/*.json, изменения живут в памяти страницы.
// Все имена, пакеты и тексты выдуманы. ?mock_net_fail=1 — первый POST /measures обрывается сетью (проверка повтора с тем же ключом).
import { params } from './telegram.js';
import { tzOffsetMs, localDateStr, addDays, serverNow } from './util.js';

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
  const names = ['me', 'devices', 'measures', 'signals', 'red_flags', 'device_state', 'principles', 'precedents', 'advice', 'day_full', 'day_complete', 'day_partial', 'day_empty'];
  const parts = await Promise.all(names.map((n) => fetch(`mock/${n}.json`).then((r) => r.json())));
  state = Object.fromEntries(names.map((n, i) => [n, parts[i]]));
  state.ui = [];
  if (params.get('mock_principles_full') === '1') {   // 20 активных: проверка предупреждения о пределе
    while (state.principles.principles.filter((x) => x.active).length < state.principles.max_active) {
      const n = state.principles.principles.length + 1;
      state.principles.principles.push({ id: `pr-${n}`, text: `Выдуманный принцип номер ${n}`, active: true, created_at: '2026-12-03T08:00:00Z', updated_at: '2026-12-03T08:00:00Z' });
    }
  }
  return state;
}

// --- суточный отчёт (ADR-017 п. 7). Времена в фикстурах: «@ЧЧ:ММ», «@-1 ЧЧ:ММ», «@+1 ЧЧ:ММ» — местные для выбранной даты. ---
function localToIso(dateStr, dayShift, hh, mm, tz) {
  const [y, m, d] = addDays(dateStr, dayShift).split('-').map(Number);
  const guess = Date.UTC(y, m - 1, d, hh, mm, 0);
  return new Date(guess - tzOffsetMs(tz, new Date(guess))).toISOString().replace(/\.\d+Z$/, 'Z');
}
function resolveTimes(v, dateStr, tz) {
  if (typeof v === 'string') {
    const m = /^@(?:([+-]\d) )?(\d\d):(\d\d)$/.exec(v);
    return m ? localToIso(dateStr, m[1] ? +m[1] : 0, +m[2], +m[3], tz) : v;
  }
  if (Array.isArray(v)) return v.map((x) => resolveTimes(x, dateStr, tz));
  if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, resolveTimes(x, dateStr, tz)]));
  return v;
}
function mockDay(s, deviceId, dateParam) {
  const tz = s.me.family.timezone;
  const today = localDateStr(tz, serverNow());
  const date = dateParam || today;
  if (date > today) throw err(422, 'validation_error', 'Эта дата ещё не наступила.');
  if (date < addDays(today, -31)) throw err(422, 'validation_error', 'Отчёт доступен за последние 31 суток.');
  const offset = Math.round((Date.parse(today) - Date.parse(date)) / 86400000);
  // d-1: сегодня полный день с паузами, вчера неполный, позавчера «нет данных», дальше полный без пауз. Остальные телефоны: нет данных.
  const kind = deviceId !== 'd-1' ? 'empty' : offset === 0 ? 'full' : offset === 1 ? 'partial' : offset === 2 ? 'empty' : 'complete';
  const day = resolveTimes(structuredClone(s[`day_${kind}`]), date, tz);
  const now = serverNow().getTime();
  for (const sg of day.night.segments) {
    const a = Date.parse(sg.start); const b = Date.parse(sg.end);
    sg.status = b <= now ? 'done' : a <= now ? 'ongoing' : 'pending';
    if (sg.status === 'pending') Object.assign(sg, { seconds: null, unlocks: null, sessions: [], silent_minutes: null });
  }
  const fam = s.me.family;
  if (fam.collect_domains === false) { day.net = null; if (!day.coverage.reasons.includes('collect_off:domains')) day.coverage.reasons.push('collect_off:domains'); }
  if (fam.collect_comms === false) {
    for (const k of ['calls', 'sms']) day.comms[k] = { ...day.comms[k], status: 'off', total: null };
    day.comms.messengers = null;
    if (!day.coverage.reasons.includes('collect_off:comms')) day.coverage.reasons.push('collect_off:comms');
  }
  if (day.coverage.reasons.length) day.coverage.status = 'partial';
  const ds = localToIso(date, 0, 0, 0, tz); const de = localToIso(date, 1, 0, 0, tz);
  return { device_id: deviceId, date, timezone: tz, day_start: ds, day_end: de, day_complete: Date.parse(de) <= now, generated_at: new Date(now).toISOString().replace(/\.\d+Z$/, 'Z'), ...day };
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
  const daym = route.match(/^\/devices\/([^/]+)\/day$/);
  if (method === 'GET' && daym) {
    const d = s.devices.devices.find((x) => x.device_id === daym[1]);
    if (!d) throw err(404, 'not_found', 'Устройство не найдено.');
    return mockDay(s, d.device_id, q.get('date'));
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
  if (method === 'GET' && route === '/principles') {
    const all = q.get('include_inactive') === 'true';
    return { principles: structuredClone(s.principles.principles.filter((x) => all || x.active)), max_active: s.principles.max_active };
  }
  if (method === 'GET' && route === '/precedents') return { precedents: structuredClone(s.precedents.precedents.slice(0, +q.get('limit') || 20)) };
  const advm = route.match(/^\/advice\/([^/]+)$/);
  if (method === 'GET' && advm) {
    const a = s.advice[advm[1]];
    if (!a) throw err(404, 'not_found', 'Предложение не найдено.');
    return structuredClone(a);
  }
  if (method === 'GET' && route === '/measures') return { measures: byDevice(s.measures.measures.filter((m) => m.status === 'active')), server_time: iso };
  if (method === 'GET' && route === '/signals') return { signals: byDevice(s.signals.signals).slice(0, +q.get('limit') || 50) };
  if (method === 'GET' && route === '/red-flags') return { red_flags: byDevice(s.red_flags.red_flags).slice(0, +q.get('limit') || 50) };

  if (method === 'POST') {
    if (key && seen.has(key)) return structuredClone(seen.get(key));
    let out;
    const activeCount = () => s.principles.principles.filter((x) => x.active).length;
    const prm = route.match(/^\/principles\/([^/]+)$/);
    const pcm = route.match(/^\/precedents\/([^/]+)\/delete$/);
    if (route === '/principles') {
      const t = typeof body.text === 'string' ? body.text.trim() : '';
      if (!t || t.length > 500) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      if (activeCount() >= s.principles.max_active) throw err(409, 'limit_reached', 'Достигнут предел активных принципов.');
      const pr = { id: `pr-${s.principles.principles.length + 1}`, text: t, active: true, created_at: iso, updated_at: iso };
      s.principles.principles.push(pr);
      out = pr;
    } else if (prm) {
      const pr = s.principles.principles.find((x) => x.id === prm[1]);
      if (!pr) throw err(404, 'not_found', 'Принцип не найден.');
      if (body.text !== undefined) {
        const t = String(body.text).trim();
        if (!t || t.length > 500) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
        pr.text = t;
      }
      if (body.active !== undefined) {
        if (body.active && !pr.active && activeCount() >= s.principles.max_active) throw err(409, 'limit_reached', 'Достигнут предел активных принципов.');
        pr.active = !!body.active;
      }
      pr.updated_at = iso;
      out = structuredClone(pr);
    } else if (pcm) {
      const i = s.precedents.precedents.findIndex((x) => x.id === pcm[1]);
      if (i < 0) throw err(404, 'not_found', 'Прецедент не найден.');
      s.precedents.precedents.splice(i, 1);
      out = { deleted: pcm[1] };
    } else if (route === '/measures') {
      if (body.advice_id) {
        const a = s.advice[body.advice_id];
        if (!a) throw err(404, 'not_found', 'Предложение не найдено.');
        if (a.status === 'expired') throw err(409, 'advice_expired', 'Срок ответа на предложение истёк.');
        if (a.status !== 'pending' || params.get('mock_advice_race') === '1') throw err(409, 'advice_already_decided', 'По предложению уже есть решение.');
      }
      if (body.principle_id && !s.principles.principles.some((x) => x.id === body.principle_id && x.active)) throw err(422, 'no_principle', 'Принцип не найден или выключен.');
      if (netFailLeft > 0) { netFailLeft -= 1; const e = new Error('net'); e.network = true; throw e; }
      if (!body.reason || !body.reason.trim()) throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      const exp = Date.parse(body.expires_at);
      if (!(exp > now.getTime())) throw err(422, 'validation_error', 'Срок меры должен быть в будущем.');
      const m = { id: `m-${s.measures.measures.length + 1}`, device_id: body.device_id, target_kind: body.target_kind, target: body.target,
        kind: body.kind, params: body.params, reason: body.reason.trim(), principle_ref: null, principle_id: body.principle_id || null, advice_id: body.advice_id || null, created_by: 'parent',
        created_at: iso, expires_at: body.expires_at, status: 'active', revoked_by: null, revoked_at: null };
      s.measures.measures.push(m);
      if (body.advice_id) {
        s.advice[body.advice_id].status = 'changed';
        const pr = s.principles.principles.find((x) => x.id === body.principle_id);
        s.precedents.precedents.unshift({ id: `pc-${s.precedents.precedents.length + 10}`, advice_id: body.advice_id, measure_id: m.id, device_id: m.device_id,
          principle_id: body.principle_id || null, principle_text: pr ? pr.text : null, untrusted_situation: 'Ситуация из совета (мок).', decision: 'changed',
          measure_kind: m.kind, target_kind: m.target_kind, target: m.target, parent_reason: null, outcome: 'unknown', created_at: iso });
      }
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
    } else if (route === '/family/collect') {
      if (typeof body.domains !== 'boolean' && typeof body.comms !== 'boolean') throw err(422, 'validation_error', 'Запрос не прошёл проверку.');
      if (typeof body.domains === 'boolean') s.me.family.collect_domains = body.domains;
      if (typeof body.comms === 'boolean') s.me.family.collect_comms = body.comms;
      out = { collect_domains: s.me.family.collect_domains, collect_comms: s.me.family.collect_comms };
    } else if (route === '/family/night') {
      const ok = (v) => /^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(v || '');
      if (!ok(body.start) || !ok(body.end) || body.start === body.end) throw err(422, 'validation_error', 'Ночь: время «ЧЧ:ММ», начало и конец не совпадают.');
      s.me.family.night_start = body.start; s.me.family.night_end = body.end;
      out = { night_start: body.start, night_end: body.end };
    } else if (route === '/ui-events') {
      s.ui.push(...body.events);
      return { accepted: body.events.length };
    } else throw err(404, 'not_found', 'Неизвестный путь мока.');
    if (key) seen.set(key, structuredClone(out));
    return structuredClone(out);
  }
  throw err(404, 'not_found', 'Неизвестный путь мока.');
}
