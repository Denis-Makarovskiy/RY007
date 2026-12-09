import { h, uuid } from '../util.js';
import { api } from '../api.js';
import { errText } from '../labels.js';
import { track } from '../events.js';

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
    h('div', { class: 'card' },
      h('label', { class: 'row', for: 'show-reasons' },
        h('span', { class: 'grow' }, h('strong', {}, 'Показывать подростку причину мер'),
          h('span', { class: 'small block-text' }, 'Когда мера сработала, подросток видит, почему. По умолчанию включено.')),
        input), err));
}
