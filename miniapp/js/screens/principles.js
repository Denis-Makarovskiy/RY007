// Принципы семьи (ADR-016): обычный текст, который родитель пишет сам. ИИ-помощник опирается на них, когда советует меру.
import { h, uuid } from '../util.js';
import { api } from '../api.js';
import { errText } from '../labels.js';
import { track } from '../events.js';

const MAX_LEN = 500;
let showInactive = false;   // переключатель «показывать выключенные» живёт, пока открыто приложение

function counter(textarea) {
  const c = h('span', { class: 'small counter', 'aria-live': 'polite' });
  const upd = () => { c.textContent = `${textarea.value.length} из ${MAX_LEN}`; };
  textarea.addEventListener('input', upd);
  upd();
  return c;
}

function addForm(ctx, full, reload) {
  const ta = h('textarea', { id: 'principle-new', rows: 3, maxlength: MAX_LEN, placeholder: 'Например: в будни учёба важнее игр', 'aria-label': 'Новый принцип' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const btn = h('button', { class: 'btn primary block', type: 'button', id: 'principle-add', disabled: full }, 'Добавить принцип');
  let key = uuid();
  btn.addEventListener('click', async () => {
    const text = ta.value.trim();
    err.hidden = true;
    if (!text) { err.hidden = false; err.textContent = 'Напишите принцип хотя бы одной фразой.'; return; }
    btn.disabled = true;
    try {
      await api.addPrinciple(text, key);
      key = uuid();
      track('principle_added', 'principles');
      ctx.flash('Принцип добавлен');
      await reload();
    } catch (e) {
      track('error', 'principles', e.code);
      err.hidden = false; err.textContent = errText(e);
      if (!e.network) key = uuid();
      btn.disabled = full;
    }
  });
  return h('div', { class: 'card', id: 'principle-add-card' },
    h('label', { class: 'field', for: 'principle-new' }, h('span', { class: 'label' }, 'Новый принцип'), ta, counter(ta)), err, btn);
}

function principleCard(ctx, pr, reload) {
  const box = h('div', { class: `card principle${pr.active ? '' : ' off'}`, 'data-principle': pr.id });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const actions = h('div', { class: 'row end' });
  const textEl = h('div', { class: 'principle-text' }, pr.text);   // текст родителя тоже выводим только как текст
  const fail = (e) => { track('error', 'principles', e.code); err.hidden = false; err.textContent = errText(e); };

  const toggle = async (btn) => {
    btn.disabled = true; err.hidden = true;
    try {
      await api.updatePrinciple(pr.id, { active: !pr.active }, uuid());
      track(pr.active ? 'principle_disabled' : 'principle_enabled', 'principles');
      ctx.flash(pr.active ? 'Принцип выключен' : 'Принцип включён');
      await reload();
    } catch (e) { fail(e); btn.disabled = false; }
  };
  const edit = () => {
    const ta = h('textarea', { rows: 3, maxlength: MAX_LEN, 'aria-label': 'Текст принципа', class: 'principle-edit' });
    ta.value = pr.text;
    const save = h('button', { class: 'btn primary small-btn', type: 'button', 'data-act': 'save' }, 'Сохранить');
    let key = uuid();
    save.addEventListener('click', async () => {
      const text = ta.value.trim();
      err.hidden = true;
      if (!text) { err.hidden = false; err.textContent = 'Принцип не может быть пустым.'; return; }
      if (text === pr.text) { show(); return; }
      save.disabled = true;
      try {
        await api.updatePrinciple(pr.id, { text }, key);
        track('principle_updated', 'principles');
        ctx.flash('Принцип изменён');
        await reload();
      } catch (e) { fail(e); if (!e.network) key = uuid(); save.disabled = false; }
    });
    textEl.replaceChildren(ta, counter(ta));
    actions.replaceChildren(h('button', { class: 'btn small-btn', type: 'button', onclick: () => { err.hidden = true; textEl.textContent = pr.text; show(); } }, 'Отмена'), save);
    ta.focus();
  };
  const show = () => {
    const tg = h('button', { class: 'btn small-btn', type: 'button', 'data-act': 'toggle' }, pr.active ? 'Выключить' : 'Включить');
    tg.addEventListener('click', () => toggle(tg));
    actions.replaceChildren(h('button', { class: 'btn small-btn', type: 'button', 'data-act': 'edit', onclick: edit }, 'Изменить'), tg);
  };
  show();
  box.append(pr.active ? null : h('span', { class: 'badge revoked' }, 'Выключен'), textEl, err, actions);
  return box;
}

export async function render(root, ctx) {
  const { principles, max_active: max } = await api.principles(showInactive);
  const reload = () => ctx.rerender();
  const active = principles.filter((p) => p.active).length;
  // Сервер при выключенном показе отдаёт только активные; при включённом — все. Считаем активные сами.
  const full = active >= max;

  const sw = h('input', { type: 'checkbox', role: 'switch', id: 'show-inactive', class: 'switch' });
  sw.checked = showInactive;
  sw.addEventListener('change', () => { showInactive = sw.checked; reload(); });

  root.append(
    h('a', { class: 'back', href: '#/settings' }, '‹ Настройки'),
    h('h1', {}, 'Принципы семьи'),
    h('div', { class: 'card', id: 'principles-help' },
      h('p', {}, 'Принципы — это ваши правила обычными словами. ИИ-помощник читает их, когда предлагает меру, и в каждом совете называет, какой принцип затронут. Помощник только советует: меру ставите вы.'),
      h('p', { class: 'small' }, 'Примеры: «В будни учёба важнее игр», «Ночью телефон для сна». Принципы не удаляются, их можно выключить: так сохраняется история решений.')),
    h('p', { class: 'muted', id: 'principles-count' }, `Активных: ${active} из ${max}`),
    full && h('p', { class: 'note warn', id: 'principles-full', role: 'alert' }, `Достигнут предел: ${max} активных принципов. Чтобы добавить новый, выключите один из старых.`),
    addForm(ctx, full, reload),
    h('h2', {}, 'Ваши принципы'),
    h('label', { class: 'row', for: 'show-inactive' }, h('span', { class: 'grow' }, 'Показывать выключенные'), sw));
  if (!principles.length) {
    root.append(h('div', { class: 'card empty', id: 'principles-empty' }, h('p', {}, showInactive ? 'Принципов пока нет.' : 'Активных принципов пока нет. Помощнику не на что опираться: добавьте первый.')));
    return;
  }
  for (const pr of principles) root.append(principleCard(ctx, pr, reload));
}
