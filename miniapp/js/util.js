// Мелкие помощники. Весь текст попадает в страницу только как текстовые узлы (textContent): innerHTML не используется.

/** Создаёт элемент. Строки в детях становятся текстом, а не разметкой. */
export function h(tag, attrs, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === false || v == null) continue;
    if (k === 'class') el.className = v;
    else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
    else if (k === 'text') el.textContent = v;
    else el.setAttribute(k, v === true ? '' : String(v));
  }
  for (const c of children.flat()) {
    if (c == null || c === false) continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return el;
}

export function clear(el) { while (el.firstChild) el.removeChild(el.firstChild); }

export function uuid() {
  if (crypto.randomUUID) return crypto.randomUUID();
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40; b[8] = (b[8] & 0x3f) | 0x80;
  const x = [...b].map((n) => n.toString(16).padStart(2, '0')).join('');
  return `${x.slice(0, 8)}-${x.slice(8, 12)}-${x.slice(12, 16)}-${x.slice(16, 20)}-${x.slice(20)}`;
}

// --- время: «сейчас» берём по часам сервера (поправка из ответов), показываем в часовом поясе семьи -----------------------
let serverOffsetMs = 0;
export function learnServerTime(iso) {
  const t = Date.parse(iso);
  if (!Number.isNaN(t)) serverOffsetMs = t - Date.now();
}
export function serverNow() { return new Date(Date.now() + serverOffsetMs); }

export function fmtDateTime(iso, tz) {
  if (!iso) return '—';
  try {
    return new Intl.DateTimeFormat('ru-RU', { timeZone: tz || undefined, day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })
      .format(new Date(iso));
  } catch { return String(iso); }
}

export function fmtAge(seconds) {
  if (seconds == null) return '';
  if (seconds < 60) return 'меньше минуты назад';
  const m = Math.floor(seconds / 60);
  if (m < 60) return `${m} мин назад`;
  const hh = Math.floor(m / 60);
  if (hh < 48) return `${hh} ч назад`;
  return `${Math.floor(hh / 24)} дн назад`;
}

export function fmtDuration(ms) {
  const min = Math.round(ms / 60000);
  if (min < 60) return `${min} мин`;
  const hh = Math.round(min / 60);
  if (hh < 48) return `${hh} ч`;
  return `${Math.round(hh / 24)} дн`;
}

function tzOffsetMs(tz, date) {
  const p = Object.fromEntries(new Intl.DateTimeFormat('en-US', {
    timeZone: tz, hourCycle: 'h23', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
  }).formatToParts(date).map((x) => [x.type, x.value]));
  const asUtc = Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour, +p.minute, +p.second);
  return asUtc - Math.floor(date.getTime() / 1000) * 1000;
}

/** Ближайшие 07:00 по часовому поясу семьи (RY007-ASSUMPTION: «до утра» = 07:00). */
export function nextMorning(tz, now) {
  const zone = tz || 'UTC';
  const parts = Object.fromEntries(new Intl.DateTimeFormat('en-US', { timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit' })
    .formatToParts(now).map((x) => [x.type, x.value]));
  for (let add = 0; add < 3; add += 1) {
    const guess = Date.UTC(+parts.year, +parts.month - 1, +parts.day + add, 7, 0, 0);
    const real = new Date(guess - tzOffsetMs(zone, new Date(guess)));
    if (real.getTime() - now.getTime() > 60000) return real;
  }
  return new Date(now.getTime() + 8 * 3600000);
}

export { tzOffsetMs };

// --- день, байты, время суток (для экрана «День») ----------------------------------------------------------------------
/** Время суток «ЧЧ:ММ» в часовом поясе tz. */
export function fmtHM(iso, tz) {
  if (!iso) return '—';
  try {
    return new Intl.DateTimeFormat('ru-RU', { timeZone: tz || undefined, hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).format(new Date(iso));
  } catch { return String(iso); }
}

/** Календарная дата «ГГГГ-ММ-ДД» момента `date` в часовом поясе tz. */
export function localDateStr(tz, date) {
  const p = Object.fromEntries(new Intl.DateTimeFormat('en-US', { timeZone: tz || 'UTC', year: 'numeric', month: '2-digit', day: '2-digit' })
    .formatToParts(date).map((x) => [x.type, x.value]));
  return `${p.year}-${p.month}-${p.day}`;
}

/** Сдвиг календарной даты «ГГГГ-ММ-ДД» на n суток (без часовых поясов). */
export function addDays(dateStr, n) {
  const [y, m, d] = dateStr.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, d + n)).toISOString().slice(0, 10);
}

export function fmtDateLong(dateStr) {
  const [y, m, d] = dateStr.split('-').map(Number);
  return new Intl.DateTimeFormat('ru-RU', { timeZone: 'UTC', weekday: 'short', day: 'numeric', month: 'long' }).format(new Date(Date.UTC(y, m - 1, d)));
}

/** Секунды как «2 ч 05 мин», «12 мин», «меньше минуты». null — «нет данных», не 0. */
export function fmtSeconds(s) {
  if (s == null) return 'нет данных';
  const min = Math.round(s / 60);
  if (min < 1) return s > 0 ? 'меньше минуты' : '0 мин';
  if (min < 60) return `${min} мин`;
  const hh = Math.floor(min / 60);
  const mm = min % 60;
  return mm ? `${hh} ч ${String(mm).padStart(2, '0')} мин` : `${hh} ч`;
}

/** Байты: КБ, МБ, ГБ (по 1024). null — «нет данных». */
export function fmtBytes(b) {
  if (b == null) return 'нет данных';
  const f = (v) => v.toLocaleString('ru-RU', { maximumFractionDigits: 1 });
  if (b < 1024) return `${b} Б`;
  if (b < 1024 * 1024) return `${f(b / 1024)} КБ`;
  if (b < 1024 ** 3) return `${f(b / 1024 ** 2)} МБ`;
  return `${f(b / 1024 ** 3)} ГБ`;
}
