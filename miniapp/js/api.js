// Клиент сервера. Вход — заголовок X-Telegram-Init-Data; изменения идут с Idempotency-Key.
import { initData, isMock } from './telegram.js';
import { learnServerTime } from './util.js';
import { mockRequest } from './mock.js';

export class ApiError extends Error {
  constructor(status, code, detail, network = false) {
    super(detail || code);
    this.status = status; this.code = code; this.detail = detail; this.network = network;
  }
}

const RETRY_STATUS = new Set([502, 503, 504]);
const RETRIES = 3;

async function once(method, path, body, key) {
  if (isMock()) return mockRequest(method, path, body, key);
  const headers = { 'X-Telegram-Init-Data': initData() };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  let res;
  try {
    res = await fetch(`/v1/parent${path}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), credentials: 'omit' });
  } catch {
    throw new ApiError(0, 'network', 'Нет связи с сервером.', true);
  }
  let data = null;
  try { data = await res.json(); } catch { /* пустой или не JSON */ }
  if (!res.ok) throw new ApiError(res.status, (data && data.error) || 'error', (data && data.detail) || 'Ошибка сервера.');
  if (data && data.server_time) learnServerTime(data.server_time);
  return data;
}

/** Запрос с повтором при сбое сети или 502/503/504. Ключ идемпотентности тот же: повтор не создаст вторую меру. */
export async function request(method, path, body, key) {
  let last;
  for (let attempt = 0; attempt < (key ? RETRIES : 1); attempt += 1) {
    try { return await once(method, path, body, key); } catch (e) {
      last = e;
      const retryable = e instanceof ApiError && (e.network || RETRY_STATUS.has(e.status));
      if (!retryable) throw e;
      await new Promise((r) => setTimeout(r, isMock() ? 20 : 400 * (attempt + 1)));
    }
  }
  throw last;
}

export const api = {
  me: () => request('GET', '/me'),
  devices: () => request('GET', '/devices/overview'),
  measures: (deviceId) => request('GET', `/measures?device_id=${encodeURIComponent(deviceId)}`),
  signals: (deviceId) => request('GET', `/signals?device_id=${encodeURIComponent(deviceId)}&limit=15`),
  redFlags: (deviceId) => request('GET', `/red-flags?device_id=${encodeURIComponent(deviceId)}&limit=10`),
  createMeasure: (body, key) => request('POST', '/measures', body, key),
  revokeMeasure: (id, reason, key) => request('POST', `/measures/${encodeURIComponent(id)}/revoke`, { reason }, key),
  installQr: () => request('GET', '/install-qr'),
  deviceState: (deviceId) => request('GET', `/devices/${encodeURIComponent(deviceId)}/state`),
  day: (deviceId, date) => request('GET', `/devices/${encodeURIComponent(deviceId)}/day${date ? `?date=${encodeURIComponent(date)}` : ''}`),
  setCollect: (patch, key) => request('POST', '/family/collect', patch, key),
  setNight: (start, end, key) => request('POST', '/family/night', { start, end }, key),
  revokeDevice: (id, reason, key) => request('POST', `/devices/${encodeURIComponent(id)}/revoke`, { reason }, key),
  enrollCode: (teenId, key) => request('POST', '/devices/enroll-codes', { teen_id: teenId }, key),
  setShowReasons: (value, key) => request('POST', '/family/settings', { show_reasons_to_teen: value }, key),
  setRedFlags: (enabled, key) => request('POST', '/family/red-flags', { enabled }, key),
  setLocation: (intervalMin, key) => request('POST', '/family/location', { interval_min: intervalMin }, key),
  protection: () => request('GET', '/family/protection'),
  setAccessCode: (code, key) => request('POST', '/family/access-code', { code }, key),
  removeAccessCode: (key) => request('POST', '/family/access-code/remove', {}, key),
  setFrpAccounts: (ids, key) => request('POST', '/family/frp-accounts', { account_ids: ids }, key),
  clearFrpAccounts: (key) => request('POST', '/family/frp-accounts/clear', {}, key),
  frpGoogleLink: () => request('POST', '/family/frp-google-link', {}),
  principles: (includeInactive = false) => request('GET', `/principles?include_inactive=${includeInactive ? 'true' : 'false'}`),
  addPrinciple: (text, key) => request('POST', '/principles', { text }, key),
  updatePrinciple: (id, patch, key) => request('POST', `/principles/${encodeURIComponent(id)}`, patch, key),
  precedents: () => request('GET', '/precedents?limit=20'),
  deletePrecedent: (id, key) => request('POST', `/precedents/${encodeURIComponent(id)}/delete`, {}, key),
  advice: (id) => request('GET', `/advice/${encodeURIComponent(id)}`),
  dayGoal: (deviceId) => request('GET', `/devices/${encodeURIComponent(deviceId)}/day-goal`),
  setDayGoal: (deviceId, body, key) => request('POST', `/devices/${encodeURIComponent(deviceId)}/day-goal`, body, key),
  clearDayGoal: (deviceId, body, key) => request('POST', `/devices/${encodeURIComponent(deviceId)}/day-goal/clear`, body, key),
  markDayGoal: (deviceId, body, key) => request('POST', `/devices/${encodeURIComponent(deviceId)}/day-goal/mark`, body, key),
  decideGoalClaim: (id, accept, key) => request('POST', `/day-goal/claims/${encodeURIComponent(id)}/decide`, { accept }, key),
  uiEvents: (events) => request('POST', '/ui-events', { events }),
};
