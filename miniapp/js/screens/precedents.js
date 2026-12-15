// Прецеденты (ADR-016): как родитель решал по советам помощника. Текст помощника это его мнение, а не факт.
import { h, uuid, fmtDateTime } from '../util.js';
import { api } from '../api.js';
import { DECISIONS, measureWords, errText } from '../labels.js';
import { track } from '../events.js';

function card(ctx, p, reload) {
  const box = h('div', { class: 'card precedent', 'data-precedent': p.id });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const actions = h('div', { class: 'row end' });
  const key = uuid();
  const doDelete = async () => {
    actions.querySelectorAll('button').forEach((b) => { b.disabled = true; });
    try {
      await api.deletePrecedent(p.id, key);
      track('precedent_deleted', 'precedents');
      ctx.flash('Прецедент удалён');
      await reload();
    } catch (e) {
      track('error', 'precedents', e.code);
      err.hidden = false; err.textContent = errText(e);
      showButton();
    }
  };
  const showButton = () => { actions.replaceChildren(h('button', { class: 'btn danger small-btn', type: 'button', 'data-act': 'delete', onclick: ask }, 'Удалить')); };
  const ask = () => {
    actions.replaceChildren(
      h('span', { class: 'small grow' }, 'Удалить навсегда? Помощник перестанет на него опираться.'),
      h('button', { class: 'btn small-btn', type: 'button', onclick: showButton }, 'Отмена'),
      h('button', { class: 'btn danger small-btn', type: 'button', 'data-act': 'delete-go', onclick: doDelete }, 'Да, удалить'));
  };
  showButton();
  box.append(
    h('div', { class: 'row' }, h('strong', { class: 'grow' }, p.principle_text || 'Без принципа'),
      h('span', { class: `chip decision-${p.decision}` }, DECISIONS[p.decision] || 'неизвестно')),
    h('div', { class: 'detail' }, measureWords(p.measure_kind, p.target_kind, p.target)),
    p.parent_reason && h('div', {}, h('span', { class: 'muted' }, 'Ваша причина: '), p.parent_reason),
    p.untrusted_situation && h('div', { class: 'small muted' }, 'Мнение помощника:'),
    p.untrusted_situation && h('blockquote', { class: 'quote' }, p.untrusted_situation),   // только текстовый узел
    h('div', { class: 'small' }, fmtDateTime(p.created_at, ctx.me.family.timezone)),
    err, actions);
  return box;
}

export async function render(root, ctx) {
  const { precedents } = await api.precedents();
  const reload = () => ctx.rerender();
  root.append(
    h('a', { class: 'back', href: '#/settings' }, '‹ Настройки'),
    h('h1', {}, 'Решения по советам помощника'),
    h('p', { class: 'small' }, 'Когда помощник советует меру, а вы отвечаете «да», «нет» или выбираете другую, ответ запоминается. В похожих случаях помощник смотрит на эти решения. Лишнее можно удалить.'));
  if (!precedents.length) {
    root.append(h('div', { class: 'card empty', id: 'precedents-empty' },
      h('p', {}, 'Пока нет ни одного решения. Они появятся, когда вы ответите на первый совет помощника.')));
    return;
  }
  for (const p of precedents) root.append(card(ctx, p, reload));
}
