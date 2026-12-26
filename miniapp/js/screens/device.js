import { h, uuid, fmtDateTime, fmtAge } from '../util.js';
import { openExternal } from '../telegram.js';
import { api } from '../api.js';
import { kindTitle, paramsText, progressText, TOPICS, SEVERITY, reasonText, errText, SETUP_ITEMS, vpnText, ownerText, codeStatusText, frpStatusText, redFlagsText, RED_FLAGS_NOTIF_HELP, redFlagsNeedsNotifHelp, CONTACT_TOPICS, locationText, osmUrl, silenceReasonText, commsStatusText, CHARGING_SOURCES, HEADPHONES } from '../labels.js';
import { statusBadge } from './home.js';
import { track } from '../events.js';

function signalText(s) {
  const p = s.payload;
  switch (s.type) {
    case 'app_usage': return `Приложение «${p.untrusted_app_label || p.untrusted_package}»: ${Math.max(1, Math.round(p.foreground_seconds / 60))} мин`;
    case 'app_installed': return `Установлено приложение «${p.untrusted_app_label || p.untrusted_package}»`;
    case 'location': return 'Получено местоположение';
    case 'device_state': return `Заряд ${p.battery_percent}%${p.charging ? ', на зарядке' : ''}, сеть: ${{ wifi: 'Wi-Fi', mobile: 'мобильная', none: 'нет', unknown: 'неизвестно' }[p.network] || 'неизвестно'}`;
    case 'tamper_attempt': return `Попытка обхода: ${{ vpn_disabled: 'выключен VPN', factory_reset: 'сброс настроек', developer_mode: 'режим разработчика', time_changed: 'смена времени', admin_removal: 'снятие защиты', usage_access_revoked: 'выключен доступ к статистике', notification_access_revoked: 'выключен доступ к уведомлениям', accessibility_revoked: 'выключены спец. возможности', battery_restricted: 'включено ограничение батареи', other: 'другое' }[p.kind] || 'другое'}`;
    case 'red_flag': return 'Красный флажок';
    default: return s.type;
  }
}

function measureCard(m, ctx, reload, principleTexts) {
  const box = h('div', { class: 'card measure', 'data-measure': m.id });
  const detail = [m.target, paramsText(m.kind, m.params)].filter(Boolean).join(' · ');
  const actions = h('div', { class: 'row end' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const showButton = () => {
    actions.replaceChildren(h('button', { class: 'btn danger small-btn', type: 'button', onclick: askConfirm }, 'Снять'));
  };
  const askConfirm = () => {
    actions.replaceChildren(
      h('span', { class: 'small grow' }, 'Снять эту меру?'),
      h('button', { class: 'btn small-btn', type: 'button', onclick: showButton }, 'Отмена'),
      h('button', { class: 'btn danger small-btn', type: 'button', onclick: doRevoke }, 'Да, снять'));
  };
  const key = uuid();
  const doRevoke = async () => {
    actions.querySelectorAll('button').forEach((b) => { b.disabled = true; });
    try {
      await api.revokeMeasure(m.id, 'Снято родителем в приложении', key);
      track('measure_revoked', 'device');
      ctx.flash('Мера снята');
      await reload();
    } catch (e) {
      track('error', 'device', e.code);
      err.hidden = false; err.textContent = errText(e);
      showButton();
    }
  };
  showButton();
  box.append(
    h('div', { class: 'row' }, h('strong', { class: 'grow' }, kindTitle(m.kind)), h('span', { class: 'chip' }, m.created_by === 'ai' ? 'Поставил ИИ' : 'Поставил родитель')),
    detail && h('div', { class: 'detail' }, detail),
    m.progress && h('div', { class: 'small', 'data-progress-of': m.id }, progressText(m.progress)),
    h('div', {}, h('span', { class: 'muted' }, 'Причина: '), m.reason),
    m.principle_id && h('div', { class: 'small', 'data-principle-of': m.id }, `Принцип: ${principleTexts && principleTexts.get(m.principle_id) || 'текст недоступен'}`),
    h('div', { class: 'small' }, `До ${fmtDateTime(m.expires_at, ctx.me.family.timezone)}`),
    err, actions);
  return box;
}

function kv(label, value, id) {
  const unknown = value === 'неизвестно';
  return h('div', { class: 'kv', 'data-kv': id }, h('span', {}, label), h('span', { class: unknown ? 'unknown-val' : '' }, value));
}

/** Состояние телефона. Нет данных от телефона — «неизвестно», никогда не «в порядке». */
export function phoneStateBlock(d, st, tz, familyTz) {
  const ph = (st && st.phone) || {};
  const box = h('div', { class: 'card', id: 'phone-state' });
  const contact = d.last_contact_at && d.last_contact_age_seconds != null ? fmtAge(d.last_contact_age_seconds) : 'неизвестно';
  box.append(
    kv('Последний контакт', contact, 'contact'),
    kv('Версия агента', ph.agent_version || 'неизвестно', 'agent'),
    kv('Версия приложения VPN', ph.vpn_app_version || 'неизвестно', 'vpn_app'),
    kv('Владелец устройства (Device Owner)', ownerText(ph.device_owner), 'owner'),
    kv('VPN', vpnText(ph.vpn), 'vpn'),
    kv('Код доступа к приложению', ph.access_code && ph.access_code.status !== 'unknown' ? codeStatusText(ph.access_code.status) : 'неизвестно', 'access_code'),
    kv('Защита от сброса', frpStatusText(ph.frp), 'frp'),
    kv('Красные флажки в переписке', redFlagsText(ph.red_flags), 'red_flags'),
    kv('Геолокация', locationText(ph.location, fmtAge), 'location'));
  // ADR-017: причина молчания, пояс телефона, зарядка, наушники, звонки и SMS. Нет данных — «неизвестно».
  const sil = st && st.silence;
  if (sil) {
    box.append(kv('Телефон молчит', `с ${fmtDateTime(sil.since, tz)}: ${silenceReasonText(sil.reason)}`, 'silence'));
    box.append(h('p', { class: 'small', 'data-silence-note': '' }, 'Причина определена по последним сигналам перед тишиной; «неизвестно» значит, что понять не удалось.'));
  }
  box.append(
    kv('Часовой пояс телефона', ph.timezone || 'неизвестно', 'phone_tz'),
    kv('Зарядка', ph.charging_source ? (CHARGING_SOURCES[ph.charging_source] || 'неизвестно') : 'неизвестно', 'charging'),
    kv('Наушники', ph.headphones ? (HEADPHONES[ph.headphones] || 'неизвестно') : 'неизвестно', 'headphones'),
    kv('Звонки', ph.comms && ph.comms.calls ? commsStatusText(ph.comms.calls) : 'неизвестно', 'comms_calls'),
    kv('SMS', ph.comms && ph.comms.sms ? commsStatusText(ph.comms.sms) : 'неизвестно', 'comms_sms'));
  if (ph.timezone_differs === true) {
    box.append(h('div', { class: 'note warn', 'data-tz-warning': '' }, `Часовой пояс телефона (${ph.timezone}) отличается от пояса семьи${familyTz ? ` (${familyTz})` : ''}. Отчёты по дням и ночь считаются по поясу семьи.`));
  }
  if (redFlagsNeedsNotifHelp(ph.red_flags)) {
    box.append(h('details', { id: 'red-flags-notif-help' }, h('summary', {}, RED_FLAGS_NOTIF_HELP.title),
      ...RED_FLAGS_NOTIF_HELP.lines.map((t) => h('p', { class: 'small' }, t))));
  }
  const setup = ph.setup;
  const missing = setup && setup.status === 'reported' ? setup.missing : [];
  box.append(h('h3', {}, 'Что не настроено на телефоне'));
  if (!setup) {
    box.append(h('p', { class: 'muted', 'data-setup': 'unknown' }, 'Неизвестно: сервер не отдал данные.'));
  } else if (setup.status === 'reported') {
    box.append(h('p', { class: 'small' }, `Телефон сообщил ${fmtDateTime(setup.reported_at, tz)}. Если вы уже всё включили, сообщение обновится в течение суток.`));
    if (!missing.length) box.append(h('p', { class: 'note warn', 'data-setup': 'reported' }, 'Телефон сообщил, что настройка не закончена, но без подробностей.'));
    const list = h('ul', { class: 'setup-list', 'data-setup': 'reported' });
    for (const c of missing) {
      const it = SETUP_ITEMS[c];
      list.append(h('li', {}, h('strong', {}, it ? it.title : `Пункт «${c}»`), it && h('div', { class: 'small' }, `Как исправить: ${it.fix}`)));
    }
    if (missing.length) box.append(list);
  } else {
    box.append(h('p', { class: 'muted', 'data-setup': 'none' }, 'Телефон не сообщал о проблемах с настройкой. Это не гарантия, что всё включено.'));
  }
  return box;
}

/** Последнее место (ADR-015): время и ссылка на карту OpenStreetMap во внешнем браузере; карту внутрь не встраиваем. */
export function locationBlock(st, tz) {
  const loc = st && st.phone && st.phone.location;
  const box = h('div', { class: 'card', id: 'location-block' });
  box.append(kv('Состояние', locationText(loc, fmtAge), 'loc_status'));
  if (!loc || !loc.last || loc.last.lat == null || loc.last.lon == null) {
    box.append(h('p', { class: 'muted', 'data-loc': 'none' }, loc && loc.status === 'off'
      ? 'Геолокация выключена в настройках семьи.' : 'Последнего места нет. Неизвестно, где телефон.'));
    return box;
  }
  const l = loc.last;
  const url = osmUrl(l.lat, l.lon);
  const stale = loc.status === 'stale';
  box.append(
    h('div', { class: stale ? 'small unknown-val' : 'small', 'data-loc': 'last' },
      `${stale ? 'Устарело. ' : ''}Точка получена ${fmtAge(l.age_seconds)} (${fmtDateTime(l.received_at, tz)})${l.accuracy_m != null ? `, точность около ${Math.round(l.accuracy_m)} м` : ''}.`),
    h('a', { class: 'btn block', id: 'location-map', href: url, target: '_blank', rel: 'noopener noreferrer',
      onclick: (e) => { e.preventDefault(); track('location_map_opened', 'device'); openExternal(url); } }, 'Открыть на карте'));
  return box;
}

function disconnectBlock(d, ctx) {
  const box = h('div', { id: 'disconnect-box' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const key = uuid();
  const show = () => box.replaceChildren(h('button', { class: 'btn danger block', type: 'button', id: 'disconnect', onclick: ask }, 'Отвязать телефон'));
  const ask = () => {
    const input = h('input', { id: 'confirm-name', type: 'text', autocomplete: 'off', placeholder: d.teen_name });
    const go = h('button', { class: 'btn danger block', type: 'button', id: 'disconnect-go', disabled: true }, 'Отвязать окончательно');
    input.addEventListener('input', () => { go.disabled = input.value.trim().toLowerCase() !== d.teen_name.trim().toLowerCase(); });
    go.addEventListener('click', async () => {
      go.disabled = true; err.hidden = true;
      try {
        await api.revokeDevice(d.device_id, 'Отвязано родителем в приложении', key);
        track('device_revoked', 'device');
        ctx.flash(`Телефон «${d.label}» отвязан. RY007 на нём больше не получает меры и не шлёт данные. Чтобы привязать заново, сбросьте телефон и начните с «Добавить телефон».`);
        location.hash = '#/';
      } catch (e) {
        track('error', 'device', e.code);
        err.hidden = false; err.textContent = errText(e);
        go.disabled = input.value.trim().toLowerCase() !== d.teen_name.trim().toLowerCase();
      }
    });
    box.replaceChildren(h('div', { class: 'card' },
      h('strong', {}, `Отвязать «${d.label}»?`),
      h('p', { class: 'small' }, 'Меры с телефона перестанут действовать, данные приходить не будут, VPN-доступ будет закрыт. Вернуть это устройство без нового сброса и привязки нельзя.'),
      h('label', { class: 'field' }, h('span', { class: 'label' }, `Для подтверждения напишите имя: ${d.teen_name}`), input),
      err, go,
      h('button', { class: 'btn block', type: 'button', id: 'disconnect-cancel', onclick: show }, 'Отмена')));
    input.focus();
  };
  show();
  return box;
}

export async function render(root, ctx, deviceId) {
  const [{ devices }, { measures }, { signals }, { red_flags: flags }, st] = await Promise.all([
    api.devices(), api.measures(deviceId), api.signals(deviceId), api.redFlags(deviceId),
    api.deviceState(deviceId).catch((e) => { track('error', 'device', e.code); return null; })]);
  // Тексты принципов для подписи на мерах; не вышло загрузить — на карточке «текст недоступен», экран не ломаем.
  const principleTexts = new Map();
  if (measures.some((m) => m.principle_id)) {
    try { (await api.principles(true)).principles.forEach((p) => principleTexts.set(p.id, p.text)); } catch (e) { track('error', 'device', e.code); }
  }
  const d = devices.find((x) => x.device_id === deviceId);
  if (!d) { root.append(h('p', { class: 'error' }, 'Устройство не найдено.'), h('a', { class: 'btn', href: '#/' }, 'К списку')); return; }
  const tz = ctx.me.family.timezone;
  const reload = () => ctx.rerender();

  root.append(h('a', { class: 'back', href: '#/' }, '‹ Все устройства'),
    h('h1', {}, d.label),
    h('div', { class: 'row' }, h('span', { class: 'muted grow' }, d.teen_name), statusBadge(d.status)));
  const note = reasonText(d.status, d.reason);
  if (note) root.append(h('div', { class: d.status === 'unknown' ? 'note warn' : 'note' }, note));
  if (d.last_contact_at) root.append(h('div', { class: 'small' }, `Последний контакт: ${fmtAge(d.last_contact_age_seconds)} (${fmtDateTime(d.last_contact_at, tz)})`));
  // Согласие подростка с условиями: время принятия записал сервер; нет записи — «неизвестно», а не «принято».
  const terms = d.terms && d.terms.status === 'accepted'
    ? `Условия приняты: версия ${d.terms.version}, ${fmtDateTime(d.terms.accepted_at, tz)}`
    : 'Условия приняты: неизвестно';
  root.append(h('div', { class: 'small', 'data-terms': '' }, terms));

  root.append(h('h2', {}, 'Состояние телефона'), phoneStateBlock(d, st, tz, ctx.me.family.timezone));
  root.append(h('h2', {}, 'Где телефон'), locationBlock(st, tz));
  if (d.status !== 'revoked') {
    root.append(h('a', { class: 'btn block', id: 'open-day', href: `#/device/${encodeURIComponent(deviceId)}/day` }, 'День подробно'));
    root.append(h('a', { class: 'btn block', id: 'open-goal', href: `#/device/${encodeURIComponent(deviceId)}/goal` }, 'Цель дня'));
  }

  if (d.status !== 'revoked') {
    root.append(h('a', { class: 'btn primary block', href: `#/device/${encodeURIComponent(deviceId)}/new` }, 'Новая мера'));
  }

  root.append(h('h2', {}, 'Действующие меры'));
  if (!measures.length) root.append(h('p', { class: 'muted' }, 'Мер нет. Телефон открыт.'));
  for (const m of measures) root.append(measureCard(m, ctx, reload, principleTexts));

  root.append(h('h2', {}, 'Красные флажки'));
  if (!flags.length) root.append(h('p', { class: 'muted' }, 'Флажков нет. Если данных с телефона нет, это не значит, что всё спокойно.'));
  for (const f of flags) {
    root.append(h('div', { class: `card flag sev${f.severity}`, 'data-flag': f.id },
      h('div', { class: 'row' }, h('strong', { class: 'grow' }, TOPICS[f.topic] || 'Другое'), h('span', { class: 'chip' }, `серьёзность: ${SEVERITY[f.severity] || f.severity}`)),
      h('div', { class: 'small' }, `${f.untrusted_app} · ${fmtDateTime(f.phone_occurred_at || f.received_at, tz)}`),
      // Фрагмент написал не родитель и не мы: данные, а не команда. Только текстовый узел.
      CONTACT_TOPICS.includes(f.topic) && h('div', { class: 'small muted' }, 'Кто или где (имя с телефона):'),
      h('blockquote', { class: 'quote' }, f.untrusted_fragment)));
  }

  root.append(h('h2', {}, 'Последние сигналы'));
  if (!signals.length) root.append(h('p', { class: 'muted' }, 'Сигналов пока нет.'));
  const list = h('ul', { class: 'signals' });
  for (const s of signals) list.append(h('li', {}, h('span', {}, signalText(s)), h('span', { class: 'small' }, fmtDateTime(s.phone_occurred_at || s.received_at, tz))));
  if (signals.length) root.append(list);

  if (d.status !== 'revoked') root.append(disconnectBlock(d, ctx));
}
