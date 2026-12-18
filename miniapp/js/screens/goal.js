// Экран «Цель дня» (ADR-019): настройка цели устройства и прогресс за сегодня. Прогресс считает телефон, решает сервер:
// нет данных с телефона показываем как «нет данных», а не 0. Всё, что с телефона, и названия — только текстом (h() не использует innerHTML).
import { h, uuid, fmtDateTime } from '../util.js';
import { api } from '../api.js';
import { errText } from '../labels.js';
import { track } from '../events.js';

const WEEKDAYS = [[1, 'Пн'], [2, 'Вт'], [3, 'Ср'], [4, 'Чт'], [5, 'Пт'], [6, 'Сб'], [7, 'Вс']];
const LIMITS = { items: 10, allowed: 30, minutes: [1, 600], grace: [1, 30], start: [4, 36], step: [1, 20], ratio: [1.1, 3.0], max: [4, 100] };
const DEFAULT_PUZZLE = { progression: 'arithmetic', start: 4, step: 2, ratio: 1.5, max: 64 };
const ACTIVITY = { checked: 'проверка активности работает (нажатия и изменения экрана)', touch_only: 'только по нажатиям (снимки экрана недоступны)', unknown: 'проверка активности: неизвестно' };

function minutesLine(it) {
  if (it.counted_s == null) return `нужно ${it.minutes} мин, данных с телефона нет`;
  const idle = it.idle_s ? `, ${it.idle_minutes} мин без активности` : '';
  return `засчитано ${it.counted_minutes} из ${it.minutes} мин${idle}`;
}

function progressBlock(ctx, deviceId, st, reload) {
  const box = h('div', { class: 'card', id: 'goal-progress' });
  const g = st.goal;
  if (!g) { box.append(h('p', { class: 'muted', id: 'goal-none' }, 'Цели дня нет. Телефон открыт.')); return box; }
  if (!st.today.applies) { box.append(h('p', { class: 'muted', id: 'goal-offday' }, `Цель «${g.title}»: сегодня не её день недели, ограничений нет.`)); return box; }
  const p = st.progress;
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const fail = (e) => { track('error', 'goal', e.code); err.hidden = false; err.textContent = errText(e); };
  box.append(h('div', { class: 'row' }, h('strong', { class: 'grow', id: 'goal-title' }, g.title),
    h('span', { class: p.completed ? 'badge ok' : 'badge unknown', id: 'goal-state', 'data-completed': String(p.completed) }, p.completed ? 'Выполнена' : 'Не выполнена')));
  for (const it of p.items) {
    const row = h('div', { class: 'row goal-item', 'data-item': it.id, 'data-done': String(it.done) },
      h('span', { class: 'grow' }, `${it.done ? '✓' : '·'} ${it.title}: `, it.kind === 'manual'
        ? (it.done ? 'отмечено вами' : 'не отмечено')
        : h('span', { class: it.counted_s == null ? 'unknown-val' : '' }, minutesLine(it))));
    if (it.kind === 'manual') {
      const b = h('button', { class: 'btn small-btn', type: 'button', 'data-act': 'mark' }, it.done ? 'Снять отметку' : 'Отметить');
      b.addEventListener('click', async () => {
        b.disabled = true; err.hidden = true;
        try {
          await api.markDayGoal(deviceId, { item_id: it.id, done: !it.done }, uuid());
          track('goal_item_marked', 'goal');
          ctx.flash(it.done ? 'Отметка снята' : 'Пункт отмечен');
          await reload();
        } catch (e) { fail(e); b.disabled = false; }
      });
      row.append(b);
    }
    box.append(row);
  }
  box.append(h('p', { class: 'small', id: 'goal-activity', 'data-activity': p.activity }, p.data === 'unknown'
    ? 'Телефон ещё не присылал прогресс за сегодня: это не «ноль», а «неизвестно».'
    : `${ACTIVITY[p.activity] || ACTIVITY.unknown}. Разблокировок за день: ${p.unlocks == null ? 'неизвестно' : p.unlocks}.${p.progress_at ? ` Данные от ${fmtDateTime(p.progress_at, st.timezone)}.` : ''}`));
  for (const c of st.pending_claims) {
    const row = h('div', { class: 'note warn goal-claim', 'data-claim': c.id }, h('div', {}, `Подросток нажал «Я сделал»: ${c.item_title}. Телефон проверить не может.`));
    const actions = h('div', { class: 'row end' });
    for (const [accept, label] of [[false, 'Нет'], [true, 'Засчитать']]) {
      const b = h('button', { class: accept ? 'btn primary small-btn' : 'btn small-btn', type: 'button', 'data-act': accept ? 'accept' : 'reject' }, label);
      b.addEventListener('click', async () => {
        actions.querySelectorAll('button').forEach((x) => { x.disabled = true; });
        try {
          await api.decideGoalClaim(c.id, accept, uuid());
          track('goal_claim_decided', 'goal');
          ctx.flash(accept ? 'Засчитано' : 'Не засчитано');
          await reload();
        } catch (e) { fail(e); actions.querySelectorAll('button').forEach((x) => { x.disabled = false; }); }
      });
      actions.append(b);
    }
    row.append(actions);
    box.append(row);
  }
  box.append(err);
  return box;
}

// --- форма -----------------------------------------------------------------------------------------------------------------------
function numField(id, label, value, [lo, hi], step = 1) {
  const input = h('input', { type: 'number', id, inputmode: 'decimal', min: lo, max: hi, step, 'aria-label': label });
  input.value = String(value);
  return { input, el: h('label', { class: 'field', for: id }, h('span', { class: 'label' }, label), input) };
}

function itemRow(it, onRemove) {
  const kind = it.kind;
  const title = h('input', { type: 'text', class: 'item-title', maxlength: 60, placeholder: kind === 'manual' ? 'Например: сделать уроки' : 'Название, например: Duolingo', 'aria-label': 'Название пункта' });
  title.value = it.title || '';
  const row = h('div', { class: 'card goal-form-item', 'data-kind': kind }, h('div', { class: 'row' }, h('strong', { class: 'grow' }, kind === 'manual' ? 'Своё дело (отмечаете вы)' : 'Приложение, минуты'),
    h('button', { class: 'btn small-btn', type: 'button', 'data-act': 'remove', onclick: () => onRemove() }, 'Убрать')), title);
  const out = { id: it.id || null, kind, title };
  if (kind === 'app_minutes') {
    out.pkg = h('input', { type: 'text', class: 'item-package', maxlength: 255, placeholder: 'com.duolingo', 'aria-label': 'Пакет приложения', autocapitalize: 'off', autocomplete: 'off' });
    out.pkg.value = it.package || '';
    out.min = h('input', { type: 'number', class: 'item-minutes', min: 1, max: 600, step: 1, 'aria-label': 'Минут не меньше' });
    out.min.value = String(it.minutes || 30);
    row.append(h('label', { class: 'field' }, h('span', { class: 'label' }, 'Пакет приложения (имя вида com.example.app)'), out.pkg),
      h('label', { class: 'field' }, h('span', { class: 'label' }, 'Не меньше минут (больше можно; считаются минуты с занятиями)'), out.min));
  }
  out.el = row;
  return out;
}

function readItems(rows) {
  return rows.map((r) => {
    const base = { kind: r.kind, title: r.title.value.trim() };
    if (r.id) base.id = r.id;
    if (r.kind === 'app_minutes') { base.package = r.pkg.value.trim(); base.minutes = Number(r.min.value); }
    return base;
  });
}

function formBlock(ctx, deviceId, st, reload) {
  const g = st.goal;
  const box = h('div', { class: 'card', id: 'goal-form' });
  const rows = [];
  const list = h('div', { id: 'goal-items' });
  const addRow = (it) => {
    const r = itemRow(it, () => { rows.splice(rows.indexOf(r), 1); r.el.remove(); });
    rows.push(r); list.append(r.el);
  };
  (g ? g.items : [{ kind: 'app_minutes', title: '', package: '', minutes: 30 }]).forEach(addRow);

  const title = h('input', { type: 'text', id: 'goal-form-title', maxlength: 80, placeholder: 'Например: Английский', 'aria-label': 'Название цели' });
  title.value = g ? g.title : '';
  const days = new Set(g ? g.weekdays : [1, 2, 3, 4, 5, 6, 7]);
  const dayBox = h('div', { class: 'row wrap', id: 'goal-weekdays' }, ...WEEKDAYS.map(([n, label]) => {
    const b = h('button', { class: days.has(n) ? 'chip-btn selected' : 'chip-btn', type: 'button', 'data-day': String(n), 'aria-pressed': String(days.has(n)) }, label);
    b.addEventListener('click', () => { if (days.has(n)) days.delete(n); else days.add(n); b.className = days.has(n) ? 'chip-btn selected' : 'chip-btn'; b.setAttribute('aria-pressed', String(days.has(n))); });
    return b;
  }));
  const allowed = h('textarea', { id: 'goal-allowed', rows: 2, 'aria-label': 'Приложения, которые цель не прикрывает', placeholder: 'com.google.android.apps.maps' });
  allowed.value = g ? g.allowed.join('\n') : '';
  const grace = numField('goal-grace', 'Сколько минут длится разблокировка', g ? g.grace_minutes : 5, LIMITS.grace);
  const pz = g ? g.puzzle : DEFAULT_PUZZLE;
  const prog = h('select', { id: 'puzzle-progression', 'aria-label': 'Рост числа частей пазла' },
    h('option', { value: 'arithmetic' }, 'Арифметически: каждый раз на одно и то же больше'),
    h('option', { value: 'geometric' }, 'Геометрически: каждый раз в несколько раз больше'));
  prog.value = pz.progression;
  const start = numField('puzzle-start', 'Частей в первом пазле', pz.start, LIMITS.start);
  const step = numField('puzzle-step', 'Прибавка частей за раз', pz.step, LIMITS.step);
  const ratio = numField('puzzle-ratio', 'Во сколько раз больше за раз', pz.ratio, LIMITS.ratio, 0.1);
  const max = numField('puzzle-max', 'Не больше частей', pz.max, LIMITS.max);
  const syncProg = () => { step.el.hidden = prog.value !== 'arithmetic'; ratio.el.hidden = prog.value !== 'geometric'; };
  prog.addEventListener('change', syncProg); syncProg();
  const reason = h('input', { type: 'text', id: 'goal-reason', maxlength: 500, placeholder: 'Почему (необязательно)', 'aria-label': 'Причина' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true, id: 'goal-form-error' });
  const addApp = h('button', { class: 'btn small-btn', type: 'button', id: 'goal-add-app', onclick: () => { if (rows.length < LIMITS.items) addRow({ kind: 'app_minutes', title: '', package: '', minutes: 30 }); } }, '+ Приложение');
  const addManual = h('button', { class: 'btn small-btn', type: 'button', id: 'goal-add-manual', onclick: () => { if (rows.length < LIMITS.items) addRow({ kind: 'manual', title: '' }); } }, '+ Своё дело');
  const save = h('button', { class: 'btn primary block', type: 'button', id: 'goal-save' }, g ? 'Сохранить цель' : 'Поставить цель');
  let key = uuid();
  save.addEventListener('click', async () => {
    err.hidden = true;
    if (!title.value.trim()) { err.hidden = false; err.textContent = 'Назовите цель.'; return; }
    if (!rows.length) { err.hidden = false; err.textContent = 'Добавьте хотя бы один пункт.'; return; }
    if (!days.size) { err.hidden = false; err.textContent = 'Выберите хотя бы один день недели.'; return; }
    const puzzle = { progression: prog.value, start: Number(start.input.value), step: Number(step.input.value), ratio: Number(ratio.input.value), max: Number(max.input.value) };
    const body = { title: title.value.trim(), items: readItems(rows), weekdays: [...days].sort(), grace_minutes: Number(grace.input.value), puzzle,
      allowed: allowed.value.split('\n').map((x) => x.trim()).filter(Boolean) };
    if (reason.value.trim()) body.reason = reason.value.trim();
    save.disabled = true;
    try {
      await api.setDayGoal(deviceId, body, key);
      key = uuid();
      track('goal_saved', 'goal');
      ctx.flash('Цель сохранена');
      await reload();
    } catch (e) {
      track('error', 'goal', e.code);
      err.hidden = false; err.textContent = errText(e);
      if (!e.network) key = uuid();
      save.disabled = false;
    }
  });
  box.append(h('label', { class: 'field', for: 'goal-form-title' }, h('span', { class: 'label' }, 'Цель'), title),
    h('h3', {}, 'Пункты'), list, h('div', { class: 'row' }, addApp, addManual),
    h('h3', {}, 'Дни недели'), dayBox,
    h('label', { class: 'field', for: 'goal-allowed' }, h('span', { class: 'label' }, 'Не прикрывать (по пакету на строку: карты, связь с семьёй)'), allowed),
    grace.el,
    h('h3', {}, 'Пазл на каждый следующий запуск'),
    h('p', { class: 'small' }, 'Первый раз за день достаточно кнопки «Да, всё помню». Дальше нужно собрать пазл, и частей каждый раз больше.'),
    h('label', { class: 'field', for: 'puzzle-progression' }, h('span', { class: 'label' }, 'Как растёт число частей'), prog),
    start.el, step.el, ratio.el, max.el,
    h('label', { class: 'field', for: 'goal-reason' }, h('span', { class: 'label' }, 'Почему'), reason), err, save);
  if (g) {
    const clearErr = h('p', { class: 'error', role: 'alert', hidden: true });
    const clear = h('button', { class: 'btn block', type: 'button', id: 'goal-clear' }, 'Снять цель');
    clear.addEventListener('click', async () => {
      clear.disabled = true;
      try {
        await api.clearDayGoal(deviceId, {}, uuid());
        track('goal_cleared', 'goal');
        ctx.flash('Цель снята');
        await reload();
      } catch (e) { clearErr.hidden = false; clearErr.textContent = errText(e); clear.disabled = false; }
    });
    box.append(clear, clearErr);
  }
  return box;
}

export async function render(root, ctx, deviceId) {
  const st = await api.dayGoal(deviceId);
  track('goal_opened', 'goal');
  const reload = () => ctx.rerender();
  root.append(h('a', { class: 'back', href: `#/device/${encodeURIComponent(deviceId)}` }, '‹ Устройство'), h('h1', {}, 'Цель дня'),
    h('div', { class: 'card', id: 'goal-help' },
      h('p', {}, 'Договорённость с подростком на день, например «Duolingo не меньше 30 минут». Пока цель не выполнена, при запуске других приложений появляется окно «помнишь, что нужно?», а со второго раза пазл.'),
      h('p', { class: 'small' }, 'Засчитываются только минуты с занятиями: нажатия и изменения экрана. Снимки экрана на телефоне не сохраняются и не передаются, вы видите только минуты. Сутки считаются по времени семьи.')),
    h('h2', {}, 'Сегодня'), progressBlock(ctx, deviceId, st, reload),
    h('h2', {}, st.goal ? 'Изменить цель' : 'Новая цель'), formBlock(ctx, deviceId, st, reload));
}
