import { h, uuid, fmtDateTime, serverNow } from '../util.js';
import { api } from '../api.js';
import { errText } from '../labels.js';
import { track } from '../events.js';

export async function render(root, ctx) {
  const teens = ctx.me.teens;
  const tz = ctx.me.family.timezone;
  let teenId = teens[0] ? teens[0].id : '';
  let key = uuid();
  const out = h('div', { id: 'code-box' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const btn = h('button', { class: 'btn primary block', type: 'button', id: 'get-code' }, 'Получить код');

  const sel = teens.length > 1 ? h('label', { class: 'field' }, h('span', { class: 'label' }, 'Чей телефон'),
    h('select', { id: 'teen', onchange: (e) => { teenId = e.target.value; key = uuid(); } },
      ...teens.map((t) => h('option', { value: t.id }, t.display_name)))) : null;

  btn.addEventListener('click', async () => {
    btn.disabled = true; err.hidden = true;
    try {
      const r = await api.enrollCode(teenId, key);
      key = uuid();   // следующее нажатие — новая попытка и новый код
      track('enroll_code_shown', 'add_phone');
      const left = Math.max(0, Math.round((Date.parse(r.expires_at) - serverNow().getTime()) / 60000));
      out.replaceChildren(h('div', { class: 'card code' },
        h('div', { class: 'small' }, 'Код привязки'),
        h('div', { class: 'code-text', id: 'code' }, r.code),
        h('div', { class: 'small' }, `Действует до ${fmtDateTime(r.expires_at, tz)} (около ${left} мин). Код одноразовый.`)));
    } catch (e) {
      track('error', 'add_phone', e.code);
      err.hidden = false; err.textContent = errText(e);
    } finally { btn.disabled = false; }
  });

  root.append(h('h1', {}, 'Добавить телефон'),
    h('ol', { class: 'steps' },
      h('li', {}, 'Сбросьте телефон до заводских настроек, на экране приветствия 6 раз нажмите в одно место и отсканируйте QR установки RY007.'),
      h('li', {}, 'Подросток читает условия на экране RY007 и соглашается.'),
      h('li', {}, 'Получите здесь код привязки.'),
      h('li', {}, 'Введите код на экране RY007. Код живёт недолго и подходит один раз.')),
    !teens.length && h('p', { class: 'error' }, 'В семье нет подростка. Начните с бота: команда /start.'),
    sel, teens.length ? btn : null, err, out);
}
