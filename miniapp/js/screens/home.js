import { h } from '../util.js';
import { fmtAge, fmtDateTime } from '../util.js';
import { STATUS, reasonText } from '../labels.js';
import { api } from '../api.js';

export function statusBadge(status) {
  const s = STATUS[status] || STATUS.unknown;
  return h('span', { class: `badge ${s.cls}`, 'data-status': status }, s.text);
}

export async function render(root, ctx) {
  const [{ devices }] = await Promise.all([api.devices()]);
  const tz = ctx.me.family.timezone;
  root.append(h('h1', {}, ctx.me.family.name), h('p', { class: 'muted' }, 'Устройства семьи'));
  if (!devices.length) {
    root.append(h('div', { class: 'card empty' },
      h('p', {}, 'Пока нет ни одного телефона.'),
      h('a', { class: 'btn primary', href: '#/add-phone' }, 'Добавить телефон')));
    return;
  }
  for (const d of devices) {
    const note = reasonText(d.status, d.reason);
    const contact = d.last_contact_at
      ? `Последний контакт: ${d.last_contact_age_seconds != null ? `${fmtAge(d.last_contact_age_seconds)} (${fmtDateTime(d.last_contact_at, tz)})` : fmtDateTime(d.last_contact_at, tz)}`
      : 'Последний контакт: не было';
    root.append(h('a', { class: `card device ${d.status}`, href: `#/device/${encodeURIComponent(d.device_id)}`, 'data-device': d.device_id },
      h('div', { class: 'row' }, h('strong', { class: 'grow' }, d.label), statusBadge(d.status)),
      h('div', { class: 'muted' }, d.teen_name),
      note && h('div', { class: d.status === 'unknown' ? 'note warn' : 'note' }, note),
      h('div', { class: 'small' }, contact),
      d.status !== 'revoked' && h('div', { class: 'small' }, d.active_measures ? `Действующих мер: ${d.active_measures}` : 'Действующих мер нет')));
  }
}
