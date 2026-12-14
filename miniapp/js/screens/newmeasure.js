import { h, uuid, serverNow, nextMorning, fmtDateTime, fmtDuration } from '../util.js';
import { api } from '../api.js';
import { KINDS, SLOWDOWN_MODES, kindTitle, paramsText, errText, ADVICE_ERRORS, ADVICE_STATUS_TEXT } from '../labels.js';
import { track } from '../events.js';

const DURATIONS = [
  { id: '30m', label: '30 минут', ms: 30 * 60000 },
  { id: '1h', label: '1 час', ms: 3600000 },
  { id: '2h', label: '2 часа', ms: 7200000 },
  { id: 'morning', label: 'До утра' },
  { id: '1d', label: '1 день', ms: 86400000 },
  { id: '7d', label: '7 дней', ms: 7 * 86400000 },
  { id: 'custom', label: 'Свой срок' },
];
const UNITS = { m: ['минут', 60000], h: ['часов', 3600000], d: ['дней', 86400000] };
const MAX_DAYS = 30;   // как на сервере по умолчанию; точное значение проверит сервер

function fresh(deviceId) {
  return { deviceId, kind: 'app_slowdown', target: '', mode: 'windows', windowSeconds: 30, period: 5, kbps: 64, delayMs: 3000,
    waitSeconds: 10, reason: '', dur: '1h', customValue: 1, customUnit: 'h', attemptKey: null, dirty: false, submitted: false,
    principleId: '', adviceId: null, skippedSoft: false };
}
let draft = null;
export function getDraft() { return draft; }
export function abandonedScreenOf(deviceId) { return draft && draft.deviceId === deviceId && draft.dirty && !draft.submitted; }
export function dropDraft() { draft = null; }

const ADVICE_NOTE = 'Черновик из совета помощника. Проверьте каждое поле и поправьте при необходимости: меру ставите вы.';
const SKIPPED_NOTE = 'Пропущены мягкие шаги: помощник предлагает блок, хотя за последнюю неделю для этой цели не было ни предупреждения, ни паузы, ни замедления. Подумайте, не начать ли с более мягкой меры.';

function adviceBanners(d) {
  if (!d.adviceId) return [];
  return [h('div', { class: 'note', id: 'advice-banner' }, ADVICE_NOTE),
    d.skippedSoft && h('div', { class: 'note warn', id: 'advice-skipped', role: 'status' }, SKIPPED_NOTE)];
}

/** Срок из совета (минуты) -> «свой срок» формы. Вне пределов формы оставляем срок по умолчанию: сервер всё равно проверит. */
function applyDuration(d, minutes) {
  const m = Number(minutes);
  if (!Number.isFinite(m) || m <= 0 || m > MAX_DAYS * 1440) return;
  d.dur = 'custom';
  if (m % 1440 === 0) { d.customValue = m / 1440; d.customUnit = 'd'; } else if (m % 60 === 0) { d.customValue = m / 60; d.customUnit = 'h'; } else { d.customValue = m; d.customUnit = 'm'; }
}

/** Вход по ссылке из бота (?advice=<id>): грузим черновик и заполняем форму. Возвращает id устройства или null (тогда на экране сообщение). */
export async function openAdvice(root, ctx, adviceId) {
  const stop = (text, cls = 'note warn') => {
    root.append(h('h1', {}, 'Совет помощника'), h('div', { class: 'card', id: 'advice-closed' }, h('p', { class: cls === 'error' ? 'error' : cls, role: 'status' }, text)),
      h('a', { class: 'btn block', href: '#/' }, 'К устройствам'));
    return null;
  };
  let a;
  try { a = await api.advice(adviceId); } catch (e) {
    track('error', 'new_measure', e.code);
    if (e.status === 404) return stop(ADVICE_ERRORS.not_found);
    throw e;
  }
  track('advice_draft_opened', 'new_measure', a.status);
  if (a.status !== 'pending') return stop(ADVICE_STATUS_TEXT[a.status] || 'По этому совету уже принято решение.');
  const d = fresh(a.device_id);
  d.kind = a.kind; d.target = a.target || '';
  const p = a.params || {};
  if (a.kind === 'pause_before_launch' && p.wait_seconds) d.waitSeconds = p.wait_seconds;
  if (a.kind === 'app_slowdown') {
    d.mode = p.mode || d.mode;
    if (p.window_seconds) d.windowSeconds = p.window_seconds;
    if (p.period_minutes) d.period = p.period_minutes;
    if (p.kbps) d.kbps = p.kbps;
    if (p.delay_ms) d.delayMs = p.delay_ms;
  }
  d.reason = a.reason || '';
  applyDuration(d, a.duration_minutes);
  d.principleId = a.principle_id || '';
  d.adviceId = a.id; d.skippedSoft = !!a.skipped_soft;
  draft = d;
  return a.device_id;
}

function expiresAt(d, tz) {
  const now = serverNow();
  if (d.dur === 'morning') return nextMorning(tz, now);
  if (d.dur === 'custom') {
    const v = Number(d.customValue);
    if (!Number.isFinite(v) || v <= 0) return null;
    const ms = v * UNITS[d.customUnit][1];
    if (ms > MAX_DAYS * 86400000) return null;
    return new Date(now.getTime() + ms);
  }
  return new Date(now.getTime() + DURATIONS.find((x) => x.id === d.dur).ms);
}

function normalizeTarget(kind, raw) {
  let t = raw.trim();
  if (kind === 'block_site') t = t.toLowerCase().replace(/^[a-z]+:\/\//, '').replace(/^www\./, '').split(/[/?#]/)[0];
  return t;
}

function paramsOf(d) {
  if (d.kind === 'pause_before_launch') return { wait_seconds: Number(d.waitSeconds) };
  if (d.kind !== 'app_slowdown') return {};
  if (d.mode === 'windows') return { mode: 'windows', window_seconds: Number(d.windowSeconds), period_minutes: Number(d.period) };
  if (d.mode === 'bandwidth') return { mode: 'bandwidth', kbps: Number(d.kbps) };
  return { mode: 'latency', delay_ms: Number(d.delayMs) };
}

/** Проверка формы: текст ошибки или null. Причина обязательна (ТЗ). */
function validate(d, tz) {
  const kind = KINDS.find((k) => k.id === d.kind);
  if (kind.target !== 'device' && !normalizeTarget(d.kind, d.target)) return { field: 'target', code: 'target_empty', text: kind.target === 'site' ? 'Укажите сайт, например example.com.' : 'Укажите приложение (имя пакета), например com.example.app.' };
  if (!d.reason.trim()) return { field: 'reason', code: 'reason_empty', text: 'Напишите причину. Она нужна вам для истории и подростку, если показ причин включён.' };
  if (!expiresAt(d, tz)) return { field: 'dur', code: 'duration_invalid', text: `Укажите срок: больше нуля и не больше ${MAX_DAYS} дней.` };
  if (d.kind === 'app_slowdown' && d.mode === 'windows' && Number(d.windowSeconds) >= Number(d.period) * 60) return { field: 'mode', code: 'window_too_long', text: 'Окно связи должно быть короче периода.' };
  return null;
}

function bodyOf(d, tz) {
  const kind = KINDS.find((k) => k.id === d.kind);
  return {
    device_id: d.deviceId, target_kind: kind.target, target: kind.target === 'device' ? '' : normalizeTarget(d.kind, d.target),
    kind: d.kind, params: paramsOf(d), reason: d.reason.trim(), expires_at: expiresAt(d, tz).toISOString().replace(/\.\d+Z$/, 'Z'),
    ...(d.principleId ? { principle_id: d.principleId } : {}), ...(d.adviceId ? { advice_id: d.adviceId } : {}),
  };
}

function field(label, control, hint) {
  return h('label', { class: 'field' }, h('span', { class: 'label' }, label), control, hint && h('span', { class: 'small' }, hint));
}

export async function renderForm(root, ctx, deviceId) {
  if (!draft || draft.deviceId !== deviceId || draft.submitted) draft = fresh(deviceId);
  const d = draft;
  d.attemptKey = null;   // форма изменилась или открыта заново: новая попытка получит новый ключ
  const tz = ctx.me.family.timezone;
  const { devices } = await api.devices();
  const dev = devices.find((x) => x.device_id === deviceId);
  if (!dev) { root.append(h('p', { class: 'error' }, 'Устройство не найдено.')); return; }

  // Принципы: необязательный выбор. Не загрузились — поле не показываем, меру можно поставить и так.
  let principles = null;
  try { principles = (await api.principles()).principles; } catch (e) { track('error', 'new_measure', e.code); }
  if (principles && d.principleId && !principles.some((p) => p.id === d.principleId)) d.principleId = '';   // принцип выключен: не отправляем

  const errBox = h('p', { class: 'error', role: 'alert', id: 'form-error', hidden: true });
  const touch = () => { d.dirty = true; };
  const extra = h('div', { class: 'extra' });
  const hintBox = h('p', { class: 'small', id: 'kind-hint' });
  const targetWrap = h('div', {});
  const untilBox = h('p', { class: 'small', id: 'until-preview' });

  const kindsEl = h('div', { class: 'kinds', role: 'radiogroup', 'aria-label': 'Вид меры' });
  const redrawKinds = () => {
    kindsEl.replaceChildren(...KINDS.map((k) => h('button', {
      type: 'button', class: `kind${d.kind === k.id ? ' selected' : ''}`, role: 'radio', 'aria-checked': String(d.kind === k.id), 'data-kind': k.id,
      onclick: () => { d.kind = k.id; touch(); redrawKinds(); redrawTarget(); redrawExtra(); },
    }, k.title)));
    hintBox.textContent = KINDS.find((k) => k.id === d.kind).hint;
  };
  const redrawTarget = () => {
    const k = KINDS.find((x) => x.id === d.kind);
    targetWrap.replaceChildren();
    if (k.target === 'device') { targetWrap.append(h('p', { class: 'small' }, 'Мера действует на весь телефон, цель не нужна.')); return; }
    const input = h('input', { type: 'text', id: 'target', name: 'target', autocomplete: 'off', autocapitalize: 'none', spellcheck: 'false',
      placeholder: k.target === 'site' ? 'example.com' : 'com.example.app', value: d.target,
      oninput: (e) => { d.target = e.target.value; touch(); } });
    targetWrap.append(field(k.target === 'site' ? 'Сайт (домен)' : 'Приложение (имя пакета)', input,
      k.target === 'app' ? 'Имя пакета можно посмотреть в списке приложений на устройстве.' : null));
  };
  const num = (key, label, min, max, unit) => field(label, h('input', { type: 'number', inputmode: 'numeric', min, max, value: d[key], id: key,
    oninput: (e) => { d[key] = e.target.value; touch(); } }), unit);
  const redrawExtra = () => {
    extra.replaceChildren();
    if (d.kind === 'pause_before_launch') extra.append(num('waitSeconds', 'Сколько секунд ждать', 1, 120, 'секунд, от 1 до 120'));
    if (d.kind === 'app_slowdown') {
      extra.append(h('div', { class: 'modes', role: 'radiogroup', 'aria-label': 'Режим замедления' }, ...SLOWDOWN_MODES.map((m) => h('button', {
        type: 'button', class: `chip-btn${d.mode === m.id ? ' selected' : ''}`, role: 'radio', 'aria-checked': String(d.mode === m.id), 'data-mode': m.id,
        onclick: () => { d.mode = m.id; touch(); redrawExtra(); } }, m.title))));
      extra.append(h('p', { class: 'small' }, SLOWDOWN_MODES.find((m) => m.id === d.mode).hint));
      if (d.mode === 'windows') {
        extra.append(num('windowSeconds', 'Окно связи, секунд', 5, 120, 'сколько секунд сеть работает'));
        const sel = h('select', { id: 'period', onchange: (e) => { d.period = Number(e.target.value); touch(); } },
          ...[...new Set([2, 3, 5, Number(d.period)])].sort((x, y) => x - y).map((p) => h('option', { value: p, selected: Number(d.period) === p }, `раз в ${p} мин`)));
        extra.append(field('Как часто', sel));
      }
      if (d.mode === 'bandwidth') extra.append(num('kbps', 'Скорость, кбит/с', 8, 2048, 'от 8 до 2048'));
      if (d.mode === 'latency') extra.append(num('delayMs', 'Задержка, мс', 100, 10000, 'от 100 до 10000 (3000 = 3 секунды)'));
    }
  };

  const reason = h('textarea', { id: 'reason', name: 'reason', rows: 3, maxlength: 500, placeholder: 'Например: ночью листает ленту вместо сна',
    oninput: (e) => { d.reason = e.target.value; touch(); } });
  reason.value = d.reason;

  const durEl = h('div', { class: 'chips', role: 'radiogroup', 'aria-label': 'Срок' });
  const customEl = h('div', { class: 'custom row' });
  const redrawDur = () => {
    durEl.replaceChildren(...DURATIONS.map((x) => h('button', { type: 'button', class: `chip-btn${d.dur === x.id ? ' selected' : ''}`, role: 'radio',
      'aria-checked': String(d.dur === x.id), 'data-dur': x.id, onclick: () => { d.dur = x.id; touch(); redrawDur(); } }, x.label)));
    customEl.replaceChildren();
    if (d.dur === 'custom') {
      customEl.append(
        h('input', { type: 'number', min: 1, inputmode: 'numeric', id: 'custom-value', value: d.customValue, oninput: (e) => { d.customValue = e.target.value; touch(); showUntil(); } }),
        h('select', { id: 'custom-unit', onchange: (e) => { d.customUnit = e.target.value; touch(); showUntil(); } },
          ...Object.entries(UNITS).map(([k, [name]]) => h('option', { value: k, selected: d.customUnit === k }, name))));
    }
    showUntil();
  };
  const showUntil = () => {
    const until = expiresAt(d, tz);
    untilBox.textContent = until ? `Мера закончится: ${fmtDateTime(until.toISOString(), tz)}. Потом снимется сама.` : '';
  };

  root.append(
    h('a', { class: 'back', href: `#/device/${encodeURIComponent(deviceId)}` }, '‹ Назад'),
    h('h1', {}, 'Новая мера'),
    h('p', { class: 'muted' }, `${dev.teen_name} · ${dev.label}`),
    ...adviceBanners(d),
    h('h2', {}, 'Что сделать'), kindsEl, hintBox,
    targetWrap, extra,
    h('h2', {}, 'Почему'),
    field('Причина (обязательно)', reason),
    principles && field('Принцип семьи (необязательно)', h('select', { id: 'principle', name: 'principle', onchange: (e) => { d.principleId = e.target.value; touch(); } },
      h('option', { value: '', selected: !d.principleId }, 'Без принципа'),
      ...principles.map((p) => h('option', { value: p.id, selected: d.principleId === p.id }, p.text.length > 80 ? `${p.text.slice(0, 80)}…` : p.text))),
      principles.length ? 'К какому вашему правилу относится мера. Подросток этого не видит.' : 'Активных принципов нет. Их можно добавить в «Настройках».'),
    h('h2', {}, 'На какой срок'), durEl, customEl, untilBox,
    errBox,
    h('button', { class: 'btn primary block', type: 'button', id: 'next', onclick: () => {
      const bad = validate(d, tz);
      if (bad) {
        errBox.hidden = false; errBox.textContent = bad.text;
        track('error', 'new_measure', bad.code);
        const el = document.getElementById(bad.field); if (el) el.focus();
        return;
      }
      errBox.hidden = true;
      location.hash = `#/device/${encodeURIComponent(deviceId)}/confirm`;
    } }, 'Дальше'));
  redrawKinds(); redrawTarget(); redrawExtra(); redrawDur();
}

export async function renderConfirm(root, ctx, deviceId) {
  const tz = ctx.me.family.timezone;
  if (!draft || draft.deviceId !== deviceId || validate(draft, tz)) { location.hash = `#/device/${encodeURIComponent(deviceId)}/new`; return; }
  const d = draft;
  const { devices } = await api.devices();
  const dev = devices.find((x) => x.device_id === deviceId);
  const body = bodyOf(d, tz);
  let principleText = null;
  if (d.principleId) {
    try { const pr = (await api.principles()).principles.find((x) => x.id === d.principleId); principleText = pr ? pr.text : null; } catch (e) { track('error', 'confirm', e.code); }
    if (principleText == null) principleText = 'не удалось загрузить текст';
  }
  const until = new Date(body.expires_at);
  const kind = KINDS.find((k) => k.id === d.kind);
  const what = [kindTitle(d.kind), body.target, paramsText(d.kind, body.params)].filter(Boolean).join(' · ');
  const errBox = h('p', { class: 'error', role: 'alert', id: 'submit-error', hidden: true });
  const submit = h('button', { class: 'btn primary block', type: 'button', id: 'submit' }, 'Поставить меру');
  const back = h('a', { class: 'btn block', href: `#/device/${encodeURIComponent(deviceId)}/new` }, 'Назад, изменить');
  if (!d.attemptKey) d.attemptKey = uuid();   // один ключ на попытку отправки; повтор при сбое сети идёт с ним же

  submit.addEventListener('click', async () => {
    submit.disabled = true; submit.textContent = 'Отправляем…'; errBox.hidden = true;
    try {
      await api.createMeasure(body, d.attemptKey);
      d.submitted = true;
      track('measure_created', 'confirm');
      if (d.adviceId) track('advice_draft_sent', 'confirm');
      ctx.flash('Мера поставлена');
      dropDraft();
      location.hash = `#/device/${encodeURIComponent(deviceId)}`;
    } catch (e) {
      track('error', 'confirm', e.code);
      errBox.hidden = false;
      const advErr = d.adviceId && ADVICE_ERRORS[e.code];
      errBox.textContent = advErr || errText(e);
      submit.disabled = false; submit.textContent = e.network ? 'Повторить отправку' : 'Поставить меру';
      // Сеть оборвалась: ответ мог не дойти, ключ оставляем (повтор безопасен). Сервер ответил отказом: нужен новый ключ.
      if (!e.network && e.status < 500) d.attemptKey = uuid();
      // Совет закрыт: повторная отправка с ним бессмысленна (и могла бы задвоить меру). Форма остаётся, кнопка выключена.
      if (advErr) { submit.disabled = true; submit.textContent = 'Совет закрыт'; }
    }
  });

  root.append(
    h('a', { class: 'back', href: `#/device/${encodeURIComponent(deviceId)}/new` }, '‹ Изменить'),
    h('h1', {}, 'Проверьте и подтвердите'),
    h('dl', { class: 'summary' },
      h('dt', {}, 'Кому'), h('dd', { id: 'sum-who' }, `${dev ? dev.teen_name : ''} (${dev ? dev.label : ''})`),
      h('dt', {}, 'Что'), h('dd', { id: 'sum-what' }, what),
      h('dt', {}, 'На сколько'), h('dd', { id: 'sum-until' }, `до ${fmtDateTime(body.expires_at, tz)} (${fmtDuration(until.getTime() - serverNow().getTime())})`),
      h('dt', {}, 'Почему'), h('dd', { id: 'sum-why' }, body.reason),
      principleText != null && h('dt', {}, 'Принцип'), principleText != null && h('dd', { id: 'sum-principle' }, principleText)),
    ...adviceBanners(d),
    h('p', { class: 'small' }, ctx.me.family.show_reasons_to_teen ? 'Подросток увидит причину. Это можно выключить в настройках.' : 'Причина подростку не показывается (настройка выключена).'),
    errBox, submit, back);
  void kind;
}
