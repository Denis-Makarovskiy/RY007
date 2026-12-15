// Экран «День» (ADR-017 п. 7): суточный отчёт устройства. Все времена приходят в UTC, показываем в часовом поясе из ответа.
// Нет данных (null / unknown) показываем как «нет данных», никогда как 0. Всё, что пришло с телефона (untrusted_*), только текстом.
import { h, fmtHM, fmtSeconds, fmtBytes, fmtDateLong, localDateStr, addDays, serverNow } from '../util.js';
import { api } from '../api.js';
import { track } from '../events.js';
import { errText, coverageReasonText, silenceReasonText, DIRECTIONS, SMS_DIRECTIONS, commsStatusText } from '../labels.js';

const HOUR = 3600000;
const MAX_BACK = 31;
let internalNav = false;   // переход внутри «Дня» (стрелки): событие day_opened не нужно

const NO_DATA = 'нет данных';

function kv(label, value, id) {
  const unknown = value === NO_DATA;
  return h('div', { class: 'kv', 'data-kv': id }, h('span', {}, label), h('span', { class: unknown ? 'unknown-val' : '' }, value));
}

function appName(a) { return a.untrusted_app_label || a.untrusted_package || 'без названия'; }

/** Цвет приложения по месту в списке «топ»: приложения вне топа серые. Цвета заданы классами, не инлайн-стилями. */
function colorMap(rep) {
  const m = new Map();
  ((rep.totals && rep.totals.by_app) || []).forEach((a, i) => m.set(a.untrusted_package, `c${i % 8}`));
  return m;
}

function dateNav(ctx, deviceId, rep) {
  const tz = rep.timezone || ctx.me.family.timezone;
  const today = localDateStr(tz, serverNow());
  const yesterday = addDays(today, -1);
  const oldest = addDays(today, -MAX_BACK);
  const href = (d) => `#/device/${encodeURIComponent(deviceId)}/day${d === today ? '' : `/${d}`}`;
  const go = (code) => () => { internalNav = true; track('day_date_changed', 'day', code); };
  const arrow = (id, label, d, code, ok) => (ok
    ? h('a', { class: 'btn small-btn', id, href: href(d), 'aria-label': label, onclick: go(code) }, id === 'day-prev' ? '‹' : '›')
    : h('span', { class: 'btn small-btn', id, 'aria-label': label, 'aria-disabled': 'true', disabled: true }, id === 'day-prev' ? '‹' : '›'));
  return h('div', { class: 'day-nav' },
    h('div', { class: 'row' },
      arrow('day-prev', 'Предыдущий день', addDays(rep.date, -1), 'prev', rep.date > oldest),
      h('strong', { class: 'grow center', id: 'day-date', 'data-date': rep.date }, fmtDateLong(rep.date)),
      arrow('day-next', 'Следующий день', addDays(rep.date, 1), 'next', rep.date < today)),
    h('div', { class: 'row' },
      h('a', { class: rep.date === today ? 'chip-btn selected grow' : 'chip-btn grow', id: 'day-today', href: href(today), onclick: go('today') }, 'Сегодня'),
      h('a', { class: rep.date === yesterday ? 'chip-btn selected grow' : 'chip-btn grow', id: 'day-yesterday', href: href(yesterday), onclick: go('yesterday') }, 'Вчера')));
}

function coverageBlock(rep) {
  const cov = rep.coverage || { status: 'partial', reasons: [] };
  const box = h('div', { id: 'day-coverage', 'data-status': cov.status });
  if (cov.status === 'complete') return box;   // всё хорошо: ничего не показываем
  box.append(h('div', { class: 'note warn' },
    h('strong', {}, 'Данные за день неполные'),
    h('ul', { class: 'reasons' }, ...cov.reasons.map((r) => h('li', { 'data-reason': r }, coverageReasonText(r))))));
  return box;
}

function totalsBlock(rep, tz) {
  const t = rep.totals || {};
  const box = h('div', { class: 'card', id: 'day-totals' });
  box.append(
    kv('Экранное время (без системных приложений)', t.screen_time_s == null ? NO_DATA : fmtSeconds(t.screen_time_s), 'screen_time'),
    kv('Системные приложения отдельно', t.system_s == null ? NO_DATA : fmtSeconds(t.system_s), 'system'),
    kv('Разблокировки', t.unlocks == null ? NO_DATA : String(t.unlocks), 'unlocks'),
    kv('Первая активность', t.first_activity ? fmtHM(t.first_activity, tz) : NO_DATA, 'first'),
    kv('Последняя активность', t.last_activity ? fmtHM(t.last_activity, tz) : NO_DATA, 'last'));
  if (t.screen_time_s == null) box.append(h('p', { class: 'small' }, 'Нет данных не значит «0»: телефон не прислал сеансы приложений за этот день.'));
  return box;
}

// --- таймлайн по часам ---------------------------------------------------------------------------------------------------
function place(el, a, b, r0) {
  const left = ((a - r0) / HOUR) * 100;
  const width = Math.max(((b - a) / HOUR) * 100, 0.8);
  el.style.left = `${Math.min(Math.max(left, 0), 99.2)}%`;
  el.style.width = `${Math.min(width, 100 - Math.max(left, 0))}%`;
  return el;
}

function timelineBlock(rep, tz) {
  const ds = Date.parse(rep.day_start); const de = Date.parse(rep.day_end);
  const n = Math.max(1, Math.round((de - ds) / HOUR));
  const colors = colorMap(rep);
  const nightWin = (rep.night && rep.night.segments ? rep.night.segments : []).map((s) => [Date.parse(s.start), Date.parse(s.end)]);
  const hourLabel = (i) => Number(new Intl.DateTimeFormat('en-GB', { timeZone: tz, hour: '2-digit', hourCycle: 'h23' }).format(new Date(ds + i * HOUR)));
  const rows = [];
  for (let i = 0; i < n; i += 1) {
    const mid = ds + i * HOUR + HOUR / 2;
    const night = nightWin.some(([a, b]) => mid >= a && mid < b);
    const lanes = { marks: h('div', { class: 'lane marks' }), sess: h('div', { class: 'lane sess' }), sil: h('div', { class: 'lane sil' }) };
    const row = h('div', { class: night ? 'hr night' : 'hr', 'data-hour': String(hourLabel(i)), 'data-night': night ? '1' : '0' },
      h('span', { class: 'hr-label' }, String(hourLabel(i)).padStart(2, '0')),
      h('div', { class: 'hr-track' }, lanes.marks, lanes.sess, lanes.sil));
    rows.push({ r0: ds + i * HOUR, lanes, row });
  }
  const rowsFor = (a, b) => {
    const from = Math.max(Math.floor((a - ds) / HOUR), 0);
    const to = Math.min(Math.floor((Math.max(b, a + 1) - 1 - ds) / HOUR), n - 1);
    const out = [];
    for (let i = from; i <= to; i += 1) out.push(rows[i]);
    return out;
  };
  const MARK = { unlock: ['▲', 'разблокировка'], call: ['☎', 'звонок'], sms: ['✉', 'SMS'] };
  for (const it of rep.timeline || []) {
    const a = Date.parse(it.at);
    if (it.kind === 'session' || it.kind === 'silence') {
      const b = Date.parse(it.end);
      for (const r of rowsFor(a, b)) {
        const lo = Math.max(a, r.r0); const hi = Math.min(b, r.r0 + HOUR);
        if (it.kind === 'session') {
          const cls = it.system ? 'seg sys' : `seg ${colors.get(it.untrusted_package) || 'other'}`;
          const seg = h('div', { class: cls, 'data-kind': 'session', 'data-pkg': it.untrusted_package || '', title: `${appName(it)} ${fmtHM(it.at, tz)}–${fmtHM(it.end, tz)}` });
          r.lanes.sess.append(place(seg, lo, hi, r.r0));
        } else {
          const seg = h('div', { class: 'seg silence', 'data-kind': 'silence', 'data-reason': it.reason, title: `Телефон молчал: ${silenceReasonText(it.reason)}` });
          r.lanes.sil.append(place(seg, lo, hi, r.r0));
        }
      }
    } else {
      const kind = it.kind === 'screen' ? (it.screen === 'unlock' ? 'unlock' : null) : (it.kind === 'call' || it.kind === 'sms' ? it.kind : null);
      if (!kind) continue;
      const i = Math.floor((a - ds) / HOUR);
      if (i < 0 || i >= n) continue;
      const [glyph, name] = MARK[kind];
      const mark = h('span', { class: `mark ${kind}`, 'data-kind': kind, title: `${name} ${fmtHM(it.at, tz)}` }, glyph);
      mark.style.left = `${((a - rows[i].r0) / HOUR) * 100}%`;
      rows[i].lanes.marks.append(mark);
    }
  }
  const box = h('div', { class: 'card', id: 'day-timeline' });
  box.append(h('div', { class: 'hours' }, ...rows.map((r) => r.row)));
  // легенда: подписаны топ-приложения (цвет), остальное отдельно
  const top = ((rep.totals && rep.totals.by_app) || []).slice(0, 5);
  box.append(h('div', { class: 'legend', id: 'day-legend' },
    ...top.map((a) => h('span', { class: 'lg', 'data-pkg': a.untrusted_package }, h('i', { class: `sw ${colors.get(a.untrusted_package)}` }), appName(a))),
    h('span', { class: 'lg' }, h('i', { class: 'sw sys' }), 'системные'),
    h('span', { class: 'lg' }, h('i', { class: 'sw other' }), 'прочие'),
    h('span', { class: 'lg' }, h('i', { class: 'sw silence' }), 'телефон молчал'),
    h('span', { class: 'lg' }, '▲ разблокировка'), h('span', { class: 'lg' }, '☎ звонок'), h('span', { class: 'lg' }, '✉ SMS'),
    h('span', { class: 'lg' }, h('i', { class: 'sw nightsw' }), 'ночное окно')));
  return box;
}

function silenceList(rep, tz) {
  const items = (rep.timeline || []).filter((x) => x.kind === 'silence');
  const box = h('div', { id: 'day-silence' });
  if (!items.length) return box;
  box.append(h('h3', {}, 'Паузы связи'));
  const ul = h('ul', { class: 'plain' });
  for (const s of items) {
    const when = s.open ? `с ${fmtHM(s.at, tz)}, идёт` : `${fmtHM(s.at, tz)}–${fmtHM(s.end, tz)}`;
    ul.append(h('li', { 'data-reason': s.reason }, `${when}, ${s.minutes} мин: ${silenceReasonText(s.reason)}`));
  }
  box.append(ul, h('p', { class: 'small' }, 'Что происходило на телефоне в это время, неизвестно.'));
  return box;
}

// --- ночь ---------------------------------------------------------------------------------------------------------------
const NIGHT_TITLE = { started_yesterday: 'Ночь, начавшаяся вчера', starts_today: 'Ночь, начинающаяся сегодня', within_day: 'Ночное окно' };

function nightBlock(rep, tz) {
  const n = rep.night;
  const box = h('div', { id: 'day-night' });
  if (!n) return box;
  box.append(h('p', { class: 'small' }, `Ночное окно семьи: ${n.window.start}–${n.window.end}.`));
  let summary;
  if (n.active === true) summary = 'Ночью телефоном пользовались.';
  else if (n.active === false) summary = 'Ночью телефон не использовался (по тем данным, что пришли).';
  else summary = 'Ночью: нет данных.';
  box.append(h('p', { id: 'night-summary', 'data-active': String(n.active) }, summary));
  for (const s of n.segments) {
    const card = h('div', { class: 'card night-seg', 'data-seg': s.kind, 'data-status': s.status });
    const st = s.status === 'pending' ? 'ещё не наступила' : s.status === 'ongoing' ? 'идёт, данные до текущего момента' : '';
    card.append(h('div', { class: 'row' }, h('strong', { class: 'grow' }, NIGHT_TITLE[s.kind] || 'Ночь'), h('span', { class: 'small' }, `${fmtHM(s.start, tz)}–${fmtHM(s.end, tz)}`)));
    if (st) card.append(h('div', { class: 'small' }, st));
    if (s.status !== 'pending') {
      card.append(
        kv('Экран включён', s.seconds == null ? NO_DATA : fmtSeconds(s.seconds), 'night_seconds'),
        kv('Разблокировки', s.unlocks == null ? NO_DATA : String(s.unlocks), 'night_unlocks'),
        kv('Телефон молчал', s.silent_minutes == null ? NO_DATA : `${s.silent_minutes} мин`, 'night_silent'));
      if (s.sessions && s.sessions.length) {
        const ul = h('ul', { class: 'plain', 'data-night-apps': s.kind });
        for (const x of s.sessions) ul.append(h('li', {}, `${fmtHM(x.started_at, tz)} ${appName(x)}: ${fmtSeconds(x.seconds)}`));
        card.append(ul);
      }
    }
    box.append(card);
  }
  return box;
}

// --- топ приложений ------------------------------------------------------------------------------------------------------
function topAppsBlock(rep) {
  const by = rep.totals && rep.totals.by_app;
  const box = h('div', { class: 'card', id: 'day-apps' });
  if (by == null) { box.append(h('p', { class: 'muted', 'data-empty': '' }, 'Приложения: нет данных.')); return box; }
  if (!by.length) { box.append(h('p', { class: 'muted', 'data-empty': '' }, 'Приложениями не пользовались (системные не считаются).')); return box; }
  const colors = colorMap(rep);
  const max = Math.max(...by.map((a) => a.seconds), 1);
  for (const a of by) {
    const bar = h('div', { class: `bar ${colors.get(a.untrusted_package)}` });
    bar.style.width = `${Math.max((a.seconds / max) * 100, 2)}%`;
    box.append(h('div', { class: 'app-row', 'data-pkg': a.untrusted_package },
      h('div', { class: 'row' }, h('span', { class: 'grow' }, appName(a)), h('span', { class: 'small' }, `${fmtSeconds(a.seconds)} · сеансов: ${a.sessions}`)), bar));
  }
  return box;
}

// --- сеть ---------------------------------------------------------------------------------------------------------------
function netBlock(rep, ctx) {
  const box = h('div', { class: 'card', id: 'day-net' });
  const net = rep.net;
  if (net == null) {
    const off = ctx.me.family.collect_domains === false || (rep.coverage.reasons || []).includes('collect_off:domains');
    box.append(h('p', { class: 'muted', 'data-net': off ? 'off' : 'none' }, off ? 'Сбор выключен вами.' : 'Нет данных.'));
    return box;
  }
  const labels = new Map(((rep.totals && rep.totals.by_app) || []).map((a) => [a.untrusted_package, appName(a)]));
  box.append(kv('Отправлено', fmtBytes(net.total_up), 'net_up'), kv('Получено', fmtBytes(net.total_down), 'net_down'), h('h3', {}, 'Приложения'));
  const apps = h('ul', { class: 'plain', 'data-net-apps': '' });
  for (const a of net.apps) apps.append(h('li', {}, `${labels.get(a.untrusted_package) || a.untrusted_package}: ${fmtBytes(a.bytes)}`));
  box.append(apps, h('h3', {}, 'Сайты и домены'));
  const doms = h('ul', { class: 'plain', 'data-net-domains': '' });
  for (const d of net.domains) doms.append(h('li', {}, `${d.untrusted_domain}: ${fmtBytes(d.bytes)}`));
  box.append(doms);
  return box;
}

// --- связь --------------------------------------------------------------------------------------------------------------
function commsBlock(rep, tz, ctx) {
  const c = rep.comms || {};
  const box = h('div', { class: 'card', id: 'day-comms' });
  const names = new Map(((rep.totals && rep.totals.by_app) || []).map((a) => [a.untrusted_package, appName(a)]));
  const kind = (st, id, label, lines) => {
    if (st.status !== 'ok' || st.total == null) box.append(kv(label, st.status === 'ok' ? NO_DATA : commsStatusText(st.status), id));
    else box.append(kv(label, st.total === 0 ? 'не было' : lines, id));
  };
  const calls = c.calls || { status: 'unknown' }; const sms = c.sms || { status: 'unknown' };
  kind(calls, 'calls', 'Звонки', [`всего ${calls.total}`, calls.in ? `входящих ${calls.in}` : '', calls.out ? `исходящих ${calls.out}` : '',
    calls.missed ? `пропущенных ${calls.missed}` : '', calls.rejected ? `отклонённых ${calls.rejected}` : '', calls.seconds ? `разговор ${fmtSeconds(calls.seconds)}` : ''].filter(Boolean).join(', '));
  kind(sms, 'sms', 'SMS', [`всего ${sms.total}`, sms.in ? `входящих ${sms.in}` : '', sms.out ? `исходящих ${sms.out}` : ''].filter(Boolean).join(', '));
  const unk = c.unknown_contacts || [];
  if (unk.length) {
    box.append(h('h3', {}, 'Незнакомые номера'));
    const ul = h('ul', { class: 'plain', 'data-unknown-contacts': '' });
    for (const u of unk) {
      const dir = (u.kind === 'call' ? DIRECTIONS : SMS_DIRECTIONS)[u.direction] || '';
      ul.append(h('li', {}, `${fmtHM(u.at, tz)} ${u.kind === 'call' ? 'звонок' : 'SMS'}${dir ? `, ${dir}` : ''}: ${u.number_masked || 'номер скрыт'}${u.untrusted_contact_name ? ` (${u.untrusted_contact_name})` : ''}`));
    }
    box.append(ul);
  }
  box.append(h('h3', {}, 'Мессенджеры'));
  const off = ctx.me.family.collect_comms === false || calls.status === 'off';
  if (c.messengers == null) box.append(h('p', { class: 'muted', 'data-messengers': off ? 'off' : 'none' }, off ? 'Выключено вами.' : 'Нет данных.'));
  else {
    const ul = h('ul', { class: 'plain', 'data-messengers': 'list' });
    for (const m of c.messengers) ul.append(h('li', {}, `${names.get(m.untrusted_package) || m.untrusted_package}: входящих ${m.incoming}, бесед ${m.conversations}, от незнакомых ${m.unknown_senders}`));
    box.append(ul, h('p', { class: 'small' }, 'Только счётчики. Текста переписки на сервере нет.'));
  }
  return box;
}

export async function render(root, ctx, deviceId, date) {
  const fromInside = internalNav;
  internalNav = false;
  let rep;
  try {
    rep = await api.day(deviceId, date);
  } catch (e) {
    track('error', 'day', e.code);
    root.append(h('a', { class: 'back', href: `#/device/${encodeURIComponent(deviceId)}` }, '‹ Устройство'), h('h1', {}, 'День'),
      h('p', { class: 'error', role: 'alert', 'data-day-error': '' }, errText(e)),
      h('a', { class: 'btn block', id: 'day-today', href: `#/device/${encodeURIComponent(deviceId)}/day` }, 'Сегодня'));
    return;
  }
  if (!fromInside) track('day_opened', 'day');
  const tz = rep.timezone || ctx.me.family.timezone;
  root.append(h('a', { class: 'back', href: `#/device/${encodeURIComponent(deviceId)}` }, '‹ Устройство'),
    h('h1', {}, 'День'),
    h('div', { class: 'small' }, `Время по поясу семьи: ${tz}.`),
    dateNav(ctx, deviceId, rep),
    coverageBlock(rep));
  if (!rep.day_complete) root.append(h('p', { class: 'small', id: 'day-incomplete' }, 'День ещё идёт: данные до текущего момента.'));

  const empty = (rep.coverage.reasons || []).includes('no_data') && !(rep.timeline || []).length;
  root.append(h('h2', {}, 'Итоги'), totalsBlock(rep, tz));
  root.append(h('h2', {}, 'По часам'));
  if (empty) root.append(h('p', { class: 'note warn', id: 'day-empty' }, 'Нет данных за этот день. Это не значит, что телефоном не пользовались.'));
  else root.append(timelineBlock(rep, tz), silenceList(rep, tz));
  root.append(h('h2', {}, 'Ночь'), nightBlock(rep, tz));
  root.append(h('h2', {}, 'Приложения'), topAppsBlock(rep));
  root.append(h('h2', {}, 'Сеть'), netBlock(rep, ctx));
  root.append(h('h2', {}, 'Связь'), commsBlock(rep, tz, ctx));
}
