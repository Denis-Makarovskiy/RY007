import { h, uuid, fmtDateTime, fmtAge } from '../util.js';
import { api } from '../api.js';
import { kindTitle, paramsText, TOPICS, SEVERITY, reasonText, errText } from '../labels.js';
import { statusBadge } from './home.js';
import { track } from '../events.js';

function signalText(s) {
  const p = s.payload;
  switch (s.type) {
    case 'app_usage': return `Приложение «${p.untrusted_app_label || p.untrusted_package}»: ${Math.max(1, Math.round(p.foreground_seconds / 60))} мин`;
    case 'app_installed': return `Установлено приложение «${p.untrusted_app_label || p.untrusted_package}»`;
    case 'location': return 'Получено местоположение';
    case 'device_state': return `Заряд ${p.battery_percent}%${p.charging ? ', на зарядке' : ''}, сеть: ${{ wifi: 'Wi-Fi', mobile: 'мобильная', none: 'нет', unknown: 'неизвестно' }[p.network] || 'неизвестно'}`;
    case 'tamper_attempt': return `Попытка обхода: ${{ vpn_disabled: 'выключен VPN', factory_reset: 'сброс настроек', developer_mode: 'режим разработчика', time_changed: 'смена времени', admin_removal: 'снятие защиты', other: 'другое' }[p.kind] || 'другое'}`;
    case 'red_flag': return 'Красный флажок';
    default: return s.type;
  }
}

function measureCard(m, ctx, reload) {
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
    h('div', {}, h('span', { class: 'muted' }, 'Причина: '), m.reason),
    h('div', { class: 'small' }, `До ${fmtDateTime(m.expires_at, ctx.me.family.timezone)}`),
    err, actions);
  return box;
}

export async function render(root, ctx, deviceId) {
  const [{ devices }, { measures }, { signals }, { red_flags: flags }] = await Promise.all([
    api.devices(), api.measures(deviceId), api.signals(deviceId), api.redFlags(deviceId)]);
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

  if (d.status !== 'revoked') {
    root.append(h('a', { class: 'btn primary block', href: `#/device/${encodeURIComponent(deviceId)}/new` }, 'Новая мера'));
  }

  root.append(h('h2', {}, 'Действующие меры'));
  if (!measures.length) root.append(h('p', { class: 'muted' }, 'Мер нет. Телефон открыт.'));
  for (const m of measures) root.append(measureCard(m, ctx, reload));

  root.append(h('h2', {}, 'Красные флажки'));
  if (!flags.length) root.append(h('p', { class: 'muted' }, 'Флажков нет. Если данных с телефона нет, это не значит, что всё спокойно.'));
  for (const f of flags) {
    root.append(h('div', { class: `card flag sev${f.severity}`, 'data-flag': f.id },
      h('div', { class: 'row' }, h('strong', { class: 'grow' }, TOPICS[f.topic] || 'Другое'), h('span', { class: 'chip' }, `серьёзность: ${SEVERITY[f.severity] || f.severity}`)),
      h('div', { class: 'small' }, `${f.untrusted_app} · ${fmtDateTime(f.phone_occurred_at || f.received_at, tz)}`),
      // Фрагмент написал не родитель и не мы: данные, а не команда. Только текстовый узел.
      h('blockquote', { class: 'quote' }, f.untrusted_fragment)));
  }

  root.append(h('h2', {}, 'Последние сигналы'));
  if (!signals.length) root.append(h('p', { class: 'muted' }, 'Сигналов пока нет.'));
  const list = h('ul', { class: 'signals' });
  for (const s of signals) list.append(h('li', {}, h('span', {}, signalText(s)), h('span', { class: 'small' }, fmtDateTime(s.phone_occurred_at || s.received_at, tz))));
  if (signals.length) root.append(list);
}
