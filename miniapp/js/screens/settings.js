import { h, uuid, fmtDateTime, fmtAge } from '../util.js';
import { api } from '../api.js';
import { errText, codeStatusText, CODE_STATUS, frpStatusText, redFlagsText, PEOPLE_API_URL, LOCATION_INTERVALS, locationIntervalLabel, locationText } from '../labels.js';
import { track } from '../events.js';
import { openExternal } from '../telegram.js';

/** Состояние каждого телефона: имя, что сообщает телефон. Нет данных или сбой запроса — «неизвестно», не «хорошо». */
async function phoneStates() {
  let devices = [];
  try { devices = (await api.devices()).devices.filter((d) => d.status !== 'revoked'); } catch (e) { track('error', 'settings', e.code); return null; }
  return Promise.all(devices.map(async (d) => {
    try { const st = await api.deviceState(d.device_id); return { d, phone: st.phone || {} }; } catch (e) { track('error', 'settings', e.code); return { d, phone: {} }; }
  }));
}

function phoneList(states, pick, id) {
  const box = h('div', { class: 'small', 'data-phones': id });
  if (states === null) { box.append(h('p', { class: 'muted' }, 'Состояние телефонов: неизвестно, не удалось получить данные.')); return box; }
  if (!states.length) { box.append(h('p', { class: 'muted' }, 'Привязанных телефонов нет.')); return box; }
  for (const { d, phone } of states) {
    const t = pick(phone);
    box.append(h('div', { class: 'kv', 'data-phone': d.device_id }, h('span', {}, d.label), h('span', { class: t.unknown ? 'unknown-val' : '' }, t.text)));
  }
  return box;
}

function accessCodeCard(ctx, prot, states, reload) {
  const card = h('div', { class: 'card', id: 'access-code-card' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const body = h('div', {});
  const isSet = !!prot.access_code.set;
  const showError = (m) => { err.hidden = false; err.textContent = m; };

  const showMain = () => {
    err.hidden = true;
    const row = h('div', {}, h('button', { class: 'btn block', type: 'button', id: 'ac-open', onclick: showForm }, isSet ? 'Сменить код' : 'Задать код'));
    if (isSet) row.append(h('button', { class: 'btn danger block', type: 'button', id: 'ac-remove', onclick: askRemove }, 'Убрать код'));
    body.replaceChildren(row);
  };
  const showForm = () => {
    const c1 = h('input', { id: 'ac-code', type: 'password', inputmode: 'numeric', autocomplete: 'off', maxlength: '8', placeholder: '4-8 цифр' });
    const c2 = h('input', { id: 'ac-code2', type: 'password', inputmode: 'numeric', autocomplete: 'off', maxlength: '8', placeholder: 'Ещё раз' });
    const save = h('button', { class: 'btn primary block', type: 'button', id: 'ac-save' }, 'Сохранить код');
    const key = uuid();
    save.addEventListener('click', async () => {
      err.hidden = true;
      const a = c1.value.trim(); const b = c2.value.trim();
      if (!/^[0-9]{4,8}$/.test(a)) { showError('Код: от 4 до 8 цифр.'); return; }
      if (a !== b) { showError('Коды не совпадают. Введите один и тот же код дважды.'); return; }
      save.disabled = true;
      try {
        await api.setAccessCode(a, key);
        c1.value = ''; c2.value = '';
        track('access_code_set', 'settings');
        ctx.flash('Код сохранён. На телефоне он начнёт действовать при ближайшей связи.');
        await reload();
      } catch (e) {
        track('error', 'settings', e.code);
        showError(errText(e)); save.disabled = false;
      }
    });
    body.replaceChildren(
      h('label', { class: 'field' }, h('span', { class: 'label' }, 'Новый код'), c1),
      h('label', { class: 'field' }, h('span', { class: 'label' }, 'Повторите код'), c2),
      save, h('button', { class: 'btn block', type: 'button', id: 'ac-cancel', onclick: () => { track('form_abandoned', 'settings'); showMain(); } }, 'Отмена'));
    c1.focus();
  };
  const askRemove = () => {
    const key = uuid();
    const go = h('button', { class: 'btn danger block', type: 'button', id: 'ac-remove-go' }, 'Да, убрать код');
    go.addEventListener('click', async () => {
      go.disabled = true; err.hidden = true;
      try {
        await api.removeAccessCode(key);
        track('access_code_removed', 'settings');
        ctx.flash('Код убран. Приложение на телефоне будет открываться без кода после ближайшей связи.');
        await reload();
      } catch (e) {
        track('error', 'settings', e.code);
        showError(errText(e)); go.disabled = false;
      }
    });
    body.replaceChildren(h('p', {}, 'Убрать код? Подросток сможет открывать приложение RY007 без кода.'), go,
      h('button', { class: 'btn block', type: 'button', id: 'ac-remove-cancel', onclick: showMain }, 'Отмена'));
  };
  showMain();
  card.append(
    h('strong', {}, 'Код доступа к приложению RY007'),
    h('p', { class: 'small' }, 'Приложение RY007 на телефоне подростка откроется только с этим кодом, включая условия и кнопку «Оспорить». Экраны, которые система показывает сама (пауза перед запуском, блок телефона), работают без кода: так меры действуют всегда. Кнопки в них, которые ведут в приложение («Подробнее», «Оспорить»), просят код. Когда подросток видит условия и может оспорить, решаете вы: код вы можете сменить или убрать в любой момент.'),
    h('div', { class: 'kv', 'data-kv': 'ac-server' }, h('span', {}, 'Сейчас'),
      h('span', {}, isSet ? `задан (${fmtDateTime(prot.access_code.updated_at, ctx.me.family.timezone)})` : 'не задан')),
    h('h3', {}, 'На телефонах'),
    phoneList(states, (ph) => { const st = (ph.access_code && ph.access_code.status) || 'unknown'; return { text: codeStatusText(st), unknown: st === 'unknown' || !CODE_STATUS[st] }; }, 'access-code'),
    err, body,
    h('p', { class: 'small' }, 'Код нигде не показывается и не хранится в открытом виде. Если забыли, задайте новый. После 5 неверных вводов телефон ждёт 30 секунд, потом всё дольше, а вам придёт сообщение в бот.'));
  return card;
}

function frpCard(ctx, prot, states, reload) {
  const card = h('div', { class: 'card', id: 'frp-card' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const body = h('div', {});
  const frp = prot.frp;
  const showError = (m) => { err.hidden = false; err.textContent = m; };
  const parse = (text) => text.split(/[\s,;]+/).map((x) => x.trim()).filter(Boolean);

  // ADR-014: «Привязать аккаунт» — сервер сам узнаёт ID аккаунта Google. Ссылка одноразовая, открывается во внешнем браузере
  // (Google не пускает вход во встроенный браузер Telegram). Возвращаться и что-то нажимать не нужно: экран сам ждёт привязки.
  let watch = null;
  const stopWatch = () => { if (watch) { clearInterval(watch.timer); document.removeEventListener('visibilitychange', watch.check); watch = null; } };
  const startWatch = (before) => {
    stopWatch();
    const deadline = Date.now() + 10 * 60 * 1000;
    const check = async () => {
      if (!watch) return;
      if (Date.now() > deadline || !document.getElementById('frp-card')) { stopWatch(); return; }
      try {
        const p = await api.protection();
        if (watch && p.frp.count > before) { stopWatch(); ctx.flash('Аккаунт привязан. Телефон включит защиту при ближайшей связи.'); await reload(); }
      } catch { /* сеть: проверим в следующий раз */ }
    };
    watch = { timer: setInterval(check, 3000), check };
    document.addEventListener('visibilitychange', check);
  };
  const google = async (btn) => {
    err.hidden = true; btn.disabled = true;
    try {
      const { url } = await api.frpGoogleLink();
      track('frp_google_opened', 'settings');
      openExternal(url);
      body.replaceChildren(
        h('p', { id: 'frp-google-wait' }, 'Выберите свой аккаунт в списке Google (не аккаунт подростка). Больше ничего делать не нужно: здесь всё обновится само.'),
        h('button', { class: 'btn block', type: 'button', id: 'frp-google-back', onclick: () => { stopWatch(); showMain(); } }, 'Отмена'));
      startWatch(frp.count);
    } catch (e) {
      track('error', 'settings', e.code);
      showError(errText(e)); btn.disabled = false;
    }
  };
  const showMain = () => {
    err.hidden = true;
    const row = h('div', {});
    if (frp.google_login) {
      const g = h('button', { class: 'btn primary block', type: 'button', id: 'frp-google' }, frp.count ? 'Привязать ещё аккаунт' : 'Привязать аккаунт');
      g.addEventListener('click', () => google(g));
      row.append(g, h('details', { id: 'frp-manual' }, h('summary', {}, 'Ввести ID вручную'),
        h('button', { class: 'btn block', type: 'button', id: 'frp-open', onclick: showForm }, frp.count ? 'Заменить список ID' : 'Задать ID')));
    } else {
      row.append(h('button', { class: 'btn block', type: 'button', id: 'frp-open', onclick: showForm }, frp.count ? 'Изменить ID' : 'Задать ID'));
    }
    if (frp.count) row.append(h('button', { class: 'btn danger block', type: 'button', id: 'frp-clear', onclick: askClear }, frp.google_login ? 'Убрать все аккаунты' : 'Убрать ID'));
    body.replaceChildren(row);
  };
  const showForm = () => {
    const input = h('textarea', { id: 'frp-ids', rows: '3', autocomplete: 'off', placeholder: 'Например: 100000000000000001' });
    const save = h('button', { class: 'btn primary block', type: 'button', id: 'frp-save' }, 'Сохранить');
    const key = uuid();
    save.addEventListener('click', async () => {
      err.hidden = true;
      const ids = [...new Set(parse(input.value))];
      if (!ids.length) { showError('Введите хотя бы один числовой ID.'); return; }
      if (ids.some((i) => !/^[0-9]{5,30}$/.test(i))) { showError('ID Google-аккаунта состоит только из цифр (от 5 до 30 знаков). E-mail не подходит.'); return; }
      if (ids.length > 5) { showError('Не больше 5 аккаунтов.'); return; }
      save.disabled = true;
      try {
        await api.setFrpAccounts(ids, key);
        track('frp_accounts_set', 'settings');
        ctx.flash('ID сохранены. Телефон применит защиту при ближайшей связи.');
        await reload();
      } catch (e) {
        track('error', 'settings', e.code);
        showError(errText(e)); save.disabled = false;
      }
    });
    body.replaceChildren(
      h('label', { class: 'field' }, h('span', { class: 'label' }, 'Числовые ID через запятую или с новой строки (до 5). Новый список заменит прежний.'), input),
      save, h('button', { class: 'btn block', type: 'button', id: 'frp-cancel', onclick: () => { track('form_abandoned', 'settings'); showMain(); } }, 'Отмена'));
    input.focus();
  };
  const askClear = () => {
    const key = uuid();
    const go = h('button', { class: 'btn danger block', type: 'button', id: 'frp-clear-go' }, 'Да, убрать ID');
    go.addEventListener('click', async () => {
      go.disabled = true; err.hidden = true;
      try {
        await api.clearFrpAccounts(key);
        track('frp_accounts_cleared', 'settings');
        ctx.flash('ID убраны. Защита, которую телефон уже включил, сама не снимется.');
        await reload();
      } catch (e) {
        track('error', 'settings', e.code);
        showError(errText(e)); go.disabled = false;
      }
    });
    body.replaceChildren(h('p', {}, 'Убрать ID из настроек семьи? Защита, которую телефон уже включил, сама не снимается; новые телефоны её не получат.'), go,
      h('button', { class: 'btn block', type: 'button', id: 'frp-clear-cancel', onclick: showMain }, 'Отмена'));
  };
  showMain();
  const current = frp.count ? `${frp.count} (${frp.accounts.join(', ')})` : 'не заданы';
  card.append(
    h('strong', {}, 'Защита от сброса'),
    h('p', { class: 'small' }, frp.google_login
      ? 'После сброса телефона через recovery он попросит войти в один из ваших Google-аккаунтов. Нажмите «Привязать аккаунт» и выберите свой аккаунт Google (не аккаунт подростка). Больше ничего вводить не нужно.'
      : 'После сброса телефона через recovery он попросит войти в один из выделенных Google-аккаунтов. Нужны числовые ID этих аккаунтов (не e-mail); аккаунт должен быть вашим, не подростка.'),
    frp.google_login ? '' : h('details', { id: 'frp-help' }, h('summary', {}, 'Как найти числовой ID'),
      h('p', { class: 'small' }, 'Откройте страницу People API и нажмите «Try this API». Укажите resourceName: people/me и personFields: names, войдите в нужный аккаунт. В ответе найдите resourceName вида people/123456789012345678901: число после «people/» и есть ID.'),
      h('a', { href: PEOPLE_API_URL, target: '_blank', rel: 'noopener noreferrer', id: 'frp-link' }, 'Открыть People API: people.get')),
    h('div', { class: 'kv', 'data-kv': 'frp-server' }, h('span', {}, 'Аккаунты семьи'), h('span', {}, current)),
    frp.server_extra > 0 ? h('p', { class: 'small', 'data-frp-extra': '' }, `Ещё ${frp.server_extra} из общей настройки сервера: они тоже действуют. Всего аккаунтов в защите: ${frp.active_total}.`) : '',
    h('h3', {}, 'На телефонах'),
    phoneList(states, (ph) => ({ text: frpStatusText(ph.frp), unknown: !ph.frp || ph.frp === 'unknown' }), 'frp'),
    err, body,
    h('p', { class: 'small' }, 'Аккаунты показываются скрыто и не попадают в журналы. Если аккаунт был задан ID вручную, видны последние 4 цифры.'));
  return card;
}

/** Красные флажки в переписке (ADR-013): включатель семьи и состояние на каждом телефоне. Неизвестное остаётся «неизвестно». */
function redFlagsCard(ctx, states, reload) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const input = h('input', { type: 'checkbox', role: 'switch', id: 'red-flags', class: 'switch' });
  input.checked = ctx.me.family.red_flags_enabled !== false;
  input.addEventListener('change', async () => {
    const want = input.checked;
    input.disabled = true; err.hidden = true;
    try {
      const r = await api.setRedFlags(want, uuid());
      ctx.me.family.red_flags_enabled = r.red_flags_enabled;
      track(want ? 'red_flags_enabled' : 'red_flags_disabled', 'settings');
      ctx.flash(want ? 'Распознавание включено. Телефон узнает при ближайшей связи.' : 'Распознавание выключено. Телефон узнает при ближайшей связи.');
      await reload();
    } catch (e) {
      input.checked = !want;
      track('error', 'settings', e.code);
      err.hidden = false; err.textContent = errText(e);
      input.disabled = false;
    }
  });
  return h('div', { class: 'card', id: 'red-flags-card' },
    h('label', { class: 'row', for: 'red-flags' },
      h('span', { class: 'grow' }, h('strong', {}, 'Красные флажки в переписке'),
        h('span', { class: 'small block-text' }, 'Телефон сам замечает опасные темы (самоповреждение, наркотики, шантаж, давление взрослых, травля и другие) и новых людей: пишет не из контактов или добавили в группу. Вы получаете тему, приложение, время и короткий фрагмент сразу. Вся переписка остаётся на телефоне. Подросток согласился с этим при первом запуске. По умолчанию включено.')),
      input), err,
    h('p', { class: 'small' }, 'Нужны доступ к уведомлениям и служба специальных возможностей на телефоне: их включает человек в настройках, молча это сделать нельзя. Если их нет, ниже будет «работает не полностью»; если данных нет, «неизвестно».'),
    h('h3', {}, 'На телефонах'),
    phoneList(states, (ph) => ({ text: redFlagsText(ph.red_flags), unknown: !ph.red_flags || ph.red_flags.status === 'unknown' || ph.red_flags.status === 'partial' }), 'red-flags'));
}

/** Местоположение (ADR-015): период, 0 — выключено; состояние на каждом телефоне. Неизвестное остаётся «неизвестно». */
function locationCard(ctx, states, reload) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const cur = ctx.me.family.location_interval_min == null ? 30 : ctx.me.family.location_interval_min;
  const opts = LOCATION_INTERVALS.map((o) => o.v);
  if (!opts.includes(cur)) opts.push(cur);   // значение, заданное не здесь (например, через Claude): показываем как есть
  const select = h('select', { id: 'location-interval', class: 'select' },
    ...opts.map((v) => h('option', { value: String(v), selected: v === cur }, locationIntervalLabel(v))));
  select.addEventListener('change', async () => {
    const want = Number(select.value);
    select.disabled = true; err.hidden = true;
    try {
      const r = await api.setLocation(want, uuid());
      ctx.me.family.location_interval_min = r.location_interval_min;
      track('location_interval_set', 'settings', `m${want}`);
      ctx.flash(want ? 'Период геолокации сохранён. Телефон узнает при ближайшей связи.' : 'Геолокация выключена. Телефон узнает при ближайшей связи.');
      await reload();
    } catch (e) {
      select.value = String(cur);
      track('error', 'settings', e.code);
      err.hidden = false; err.textContent = errText(e);
      select.disabled = false;
    }
  });
  return h('div', { class: 'card', id: 'location-card' },
    h('strong', {}, 'Местоположение'),
    h('p', { class: 'small' }, 'Как часто телефон присылает, где он находится. По умолчанию каждые 30 минут. Подросток согласился с этим при первом запуске. Службы геолокации на телефоне при этом включены, и выключить их самому нельзя.'),
    h('label', { class: 'field', for: 'location-interval' }, h('span', { class: 'label' }, 'Как часто'), select), err,
    h('h3', {}, 'На телефонах'),
    phoneList(states, (ph) => ({ text: locationText(ph.location, fmtAge), unknown: !ph.location || ph.location.status === 'unknown' || ph.location.status === 'stale' }), 'location'),
    h('p', { class: 'small' }, 'Телефон проверяет период при связи с сервером (раз в 15 минут и чаще), поэтому реже чем раз в 15 минут точки приходить не будут. Последняя точка и ссылка на карту: на экране телефона.'));
}

/** Сбор данных (ADR-017): два выключателя семьи и ночное окно для суточного отчёта. */
function collectCard(ctx, states, reload) {
  const fam = ctx.me.family;
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const sw = (id, field, title, help) => {
    const input = h('input', { type: 'checkbox', role: 'switch', id, class: 'switch' });
    input.checked = fam[field] !== false;
    input.addEventListener('change', async () => {
      const want = input.checked;
      input.disabled = true; err.hidden = true;
      const key = field === 'collect_domains' ? 'domains' : 'comms';
      try {
        const r = await api.setCollect({ [key]: want }, uuid());
        fam.collect_domains = r.collect_domains; fam.collect_comms = r.collect_comms;
        track('collect_toggled', 'settings', `${key}_${want ? 'on' : 'off'}`);
        ctx.flash(want ? 'Сбор включён. Телефон узнает при ближайшей связи.' : 'Сбор выключен. Сервер перестал сохранять такие данные, телефон узнает при ближайшей связи.');
        await reload();
      } catch (e) {
        input.checked = !want;
        track('error', 'settings', e.code);
        err.hidden = false; err.textContent = errText(e);
        input.disabled = false;
      }
    });
    return h('label', { class: 'row', for: id }, h('span', { class: 'grow' }, h('strong', {}, title), h('span', { class: 'small block-text' }, help)), input);
  };
  const start = h('input', { type: 'time', id: 'night-start', value: fam.night_start || '23:00', required: true });
  const end = h('input', { type: 'time', id: 'night-end', value: fam.night_end || '07:00', required: true });
  const nerr = h('p', { class: 'error', role: 'alert', hidden: true });
  const save = h('button', { class: 'btn block', type: 'button', id: 'night-save' }, 'Сохранить ночное окно');
  save.addEventListener('click', async () => {
    nerr.hidden = true;
    if (!/^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(start.value) || !/^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(end.value)) { nerr.hidden = false; nerr.textContent = 'Укажите время начала и конца ночи.'; return; }
    if (start.value === end.value) { nerr.hidden = false; nerr.textContent = 'Начало и конец ночи не должны совпадать.'; return; }
    save.disabled = true;
    try {
      const r = await api.setNight(start.value, end.value, uuid());
      fam.night_start = r.night_start; fam.night_end = r.night_end;
      track('night_window_set', 'settings');
      ctx.flash('Ночное окно сохранено.');
      await reload();
    } catch (e) {
      track('error', 'settings', e.code);
      nerr.hidden = false; nerr.textContent = errText(e); save.disabled = false;
    }
  });
  const applied = (ph) => {
    const c = ph.collect;
    if (!c) return { text: 'неизвестно', unknown: true };
    return { text: `сайты и трафик: ${c.domains ? 'включено' : 'выключено'}; звонки и SMS: ${c.comms ? 'включено' : 'выключено'}`, unknown: false };
  };
  return h('div', { class: 'card', id: 'collect-card' },
    h('strong', {}, 'Что собирает телефон'),
    h('p', { class: 'small' }, 'Подросток согласился с этим при первом запуске. Выключили: сервер сразу перестаёт сохранять такие данные, а телефон перестаёт их собирать, когда получит новые настройки. Уже сохранённое остаётся. Включено по умолчанию.'),
    sw('collect-domains', 'collect_domains', 'Сайты и трафик по приложениям', 'Какие сайты (домены) открывали и сколько данных потратило каждое приложение. Содержимое страниц не собирается.'),
    sw('collect-comms', 'collect_comms', 'Звонки и SMS (кто и когда, без текста)', 'Направление, время и длительность звонков, номера с маской, SMS без текста, счётчики входящих в мессенджерах. Текста разговоров и сообщений нет.'),
    err,
    h('h3', {}, 'На телефонах'),
    phoneList(states, applied, 'collect'),
    h('h3', {}, 'Ночное окно'),
    h('p', { class: 'small' }, 'Время по поясу семьи. Окно может переходить через полночь. По нему экран «День» показывает, что делал телефон ночью.'),
    h('div', { class: 'row' },
      h('label', { class: 'field grow', for: 'night-start' }, h('span', { class: 'label' }, 'С'), start),
      h('label', { class: 'field grow', for: 'night-end' }, h('span', { class: 'label' }, 'До'), end)),
    nerr, save);
}

export async function render(root, ctx) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const input = h('input', { type: 'checkbox', role: 'switch', id: 'show-reasons', class: 'switch' });
  input.checked = !!ctx.me.family.show_reasons_to_teen;
  input.addEventListener('change', async () => {
    const want = input.checked;
    input.disabled = true; err.hidden = true;
    try {
      const r = await api.setShowReasons(want, uuid());
      ctx.me.family.show_reasons_to_teen = r.show_reasons_to_teen;
      track('settings_changed', 'settings');
      ctx.flash(want ? 'Причины будут показываться' : 'Причины скрыты');
    } catch (e) {
      input.checked = !want;
      track('error', 'settings', e.code);
      err.hidden = false; err.textContent = errText(e);
    } finally { input.disabled = false; }
  });
  root.append(h('h1', {}, 'Настройки'),
    h('a', { class: 'card', id: 'link-principles', href: '#/principles' }, h('strong', {}, 'Принципы семьи'),
      h('span', { class: 'small block-text' }, 'Ваши правила обычными словами: на них опирается ИИ-помощник.')),
    h('a', { class: 'card', id: 'link-precedents', href: '#/precedents' }, h('strong', {}, 'Решения по советам помощника'),
      h('span', { class: 'small block-text' }, 'Как вы отвечали на советы. Лишнее можно удалить.')),
    h('div', { class: 'card' },
      h('label', { class: 'row', for: 'show-reasons' },
        h('span', { class: 'grow' }, h('strong', {}, 'Показывать подростку причину мер'),
          h('span', { class: 'small block-text' }, 'Когда мера сработала, подросток видит, почему. По умолчанию включено.')),
        input), err));

  const [protResult, states] = await Promise.all([
    api.protection().then((p) => ({ p }), (e) => { track('error', 'settings', e.code); return { e }; }), phoneStates()]);
  const reloadRf = () => ctx.rerender();
  root.append(locationCard(ctx, states, reloadRf), redFlagsCard(ctx, states, reloadRf), collectCard(ctx, states, reloadRf));
  if (protResult.e) {
    root.append(h('div', { class: 'card', id: 'protection-error' }, h('p', { class: 'error', role: 'alert' }, errText(protResult.e)),
      h('p', { class: 'small' }, 'Код доступа и защита от сброса: неизвестно, не удалось получить настройки.')));
    return;
  }
  const reload = () => ctx.rerender();
  root.append(accessCodeCard(ctx, protResult.p, states, reload), frpCard(ctx, protResult.p, states, reload));
}
