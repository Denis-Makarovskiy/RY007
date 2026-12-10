import { h, uuid, fmtDateTime, serverNow } from '../util.js';
import { api } from '../api.js';
import { errText, QR_REASONS } from '../labels.js';
import { track } from '../events.js';

let codeShown = false;
/** Экран открыли, а код так и не получили: событие «брошен» (проверяет main.js при уходе с экрана). */
export const abandoned = () => !codeShown;

async function loadQr() {
  try { return await api.installQr(); } catch (e) { track('error', 'add_phone', e.code); return { ready: false, reason: 'request_failed' }; }
}

function qrBlock(qr) {
  if (qr.ready && qr.png_data_url) {
    track('install_qr_shown', 'add_phone');
    return h('div', { class: 'qr-box' }, h('img', { id: 'install-qr', class: 'qr', alt: 'QR установки RY007', src: qr.png_data_url }));
  }
  track('install_qr_unavailable', 'add_phone', qr.reason);
  const why = QR_REASONS[qr.reason] || 'не удалось получить QR с сервера';
  return h('div', { id: 'qr-missing', class: 'note warn' }, `QR установки пока не готов: ${why}. Администратор видит это у себя. Код привязки ниже пригодится после установки.`);
}

export async function render(root, ctx) {
  codeShown = false;
  const teens = ctx.me.teens;
  const tz = ctx.me.family.timezone;
  let teenId = teens[0] ? teens[0].id : '';
  let key = uuid();
  const out = h('div', { id: 'code-box' });
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const btn = h('button', { class: 'btn primary block', type: 'button', id: 'get-code' }, 'Показать QR и код');

  const sel = teens.length > 1 ? h('label', { class: 'field' }, h('span', { class: 'label' }, 'Чей телефон'),
    h('select', { id: 'teen', onchange: (e) => { teenId = e.target.value; key = uuid(); } },
      ...teens.map((t) => h('option', { value: t.id }, t.display_name)))) : null;

  btn.addEventListener('click', async () => {
    btn.disabled = true; err.hidden = true;
    try {
      const [qr, r] = await Promise.all([loadQr(), api.enrollCode(teenId, key)]);
      key = uuid();   // следующее нажатие — новая попытка и новый код
      codeShown = true;
      track('enroll_code_shown', 'add_phone');
      const left = Math.max(0, Math.round((Date.parse(r.expires_at) - serverNow().getTime()) / 60000));
      out.replaceChildren(
        h('h2', {}, 'Шаг 1. Установка на телефон'),
        h('ol', { class: 'steps', id: 'install-steps' },
          h('li', {}, 'Сбросьте телефон до заводских настроек.'),
          h('li', {}, 'На экране приветствия 6 раз нажмите в одно место: откроется сканер.'),
          h('li', {}, 'Отсканируйте этот QR.'),
          h('li', {}, 'Подключитесь к Wi-Fi, когда телефон попросит. Он сам скачает и поставит RY007.'),
          h('li', {}, 'На экране RY007 подросток читает условия и соглашается.')),
        qrBlock(qr),
        h('h2', {}, 'Шаг 2. Код привязки'),
        h('p', { class: 'small' }, 'Введите код на экране RY007 после согласия подростка.'),
        h('div', { class: 'card code' },
          h('div', { class: 'small' }, 'Код привязки'),
          h('div', { class: 'code-text', id: 'code' }, r.code),
          h('div', { class: 'small' }, `Действует до ${fmtDateTime(r.expires_at, tz)} (около ${left} мин). Код одноразовый, никому его не показывайте.`)));
    } catch (e) {
      track('error', 'add_phone', e.code);
      err.hidden = false; err.textContent = errText(e);
    } finally { btn.disabled = false; }
  });

  root.append(h('h1', {}, 'Добавить телефон'),
    h('p', { class: 'muted' }, 'Выберите подростка и нажмите кнопку: покажу QR установки, шаги и код привязки.'),
    !teens.length && h('p', { class: 'error' }, 'В семье нет подростка. Начните с бота: команда /start.'),
    sel, teens.length ? btn : null, err, out);
}
