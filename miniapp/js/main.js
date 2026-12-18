// Mini App родителя RY007: чистый JS без сборки. Маршруты по hash: #/, #/device/<id>, #/device/<id>/new|confirm, #/add-phone, #/settings.
import * as tg from './telegram.js';
import { api } from './api.js';
import { h, clear, learnServerTime } from './util.js';
import { track, setSender, flush } from './events.js';
import { errText } from './labels.js';
import * as home from './screens/home.js';
import * as device from './screens/device.js';
import * as newMeasure from './screens/newmeasure.js';
import * as addPhone from './screens/addphone.js';
import * as settings from './screens/settings.js';
import * as principles from './screens/principles.js';
import * as day from './screens/day.js';
import * as precedents from './screens/precedents.js';
import * as goal from './screens/goal.js';
import { params } from './telegram.js';

const app = document.getElementById('app');
const tabs = document.getElementById('tabs');
const ctx = { me: null, flash, rerender: () => route(), };
let flashText = null;
let prev = null;   // { screen, deviceId } предыдущего экрана: чтобы заметить брошенную форму
let seq = 0;
let adviceOpened = false;   // ссылка из бота ?advice=<id> обрабатывается один раз

function flash(text) { flashText = text; }

function parseRoute() {
  const parts = decodeURIComponent(location.hash.replace(/^#\/?/, '')).split('/').filter(Boolean);
  if (!parts.length) {
    const adv = params.get('advice');
    if (adv && !adviceOpened) { adviceOpened = true; return { screen: 'advice', adviceId: adv }; }
    return { screen: 'home' };
  }
  if (parts[0] === 'device' && parts[1]) {
    if (parts[2] === 'new') return { screen: 'new_measure', deviceId: parts[1] };
    if (parts[2] === 'day') return { screen: 'day', deviceId: parts[1], date: parts[3] || null };
    if (parts[2] === 'goal') return { screen: 'goal', deviceId: parts[1] };
    if (parts[2] === 'confirm') return { screen: 'confirm', deviceId: parts[1] };
    return { screen: 'device', deviceId: parts[1] };
  }
  if (parts[0] === 'add-phone') return { screen: 'add_phone' };
  if (parts[0] === 'settings') return { screen: 'settings' };
  if (parts[0] === 'principles') return { screen: 'principles' };
  if (parts[0] === 'precedents') return { screen: 'precedents' };
  return { screen: 'home' };
}

function drawTabs(screen) {
  const items = [['home', '#/', 'Главная'], ['add_phone', '#/add-phone', 'Добавить телефон'], ['settings', '#/settings', 'Настройки']];
  const active = screen === 'device' || screen === 'day' || screen === 'goal' || screen === 'new_measure' || screen === 'confirm' || screen === 'advice' ? 'home'
    : screen === 'principles' || screen === 'precedents' ? 'settings' : screen;
  tabs.replaceChildren(...items.map(([id, href, label]) => h('a', { href, class: id === active ? 'tab active' : 'tab', 'aria-current': id === active ? 'page' : null }, label)));
}

function showError(e) {
  clear(app);
  track('error', null, e.code || 'client_error');
  app.append(h('div', { class: 'card' }, h('p', { class: 'error', role: 'alert' }, errText(e)),
    h('button', { class: 'btn', type: 'button', onclick: () => route() }, 'Повторить')));
}

async function route() {
  const my = ++seq;
  const r = parseRoute();
  // Ушли с формы меры, ничего не отправив: событие «брошена».
  const inForm = (s) => s === 'new_measure' || s === 'confirm';
  if (prev && inForm(prev.screen) && !inForm(r.screen) && newMeasure.abandonedScreenOf(prev.deviceId)) {
    track('form_abandoned', prev.screen);
    newMeasure.dropDraft();
  }
  if (prev && prev.screen === 'add_phone' && r.screen !== 'add_phone' && addPhone.abandoned()) track('form_abandoned', 'add_phone');
  prev = r;
  drawTabs(r.screen);
  const root = h('div', { class: 'screen', 'data-screen': r.screen });
  try {
    if (!ctx.me) { ctx.me = await api.me(); }
    if (r.screen === 'home') await home.render(root, ctx);
    else if (r.screen === 'device') await device.render(root, ctx, r.deviceId);
    else if (r.screen === 'day') await day.render(root, ctx, r.deviceId, r.date);
    else if (r.screen === 'goal') await goal.render(root, ctx, r.deviceId);
    else if (r.screen === 'new_measure') await newMeasure.renderForm(root, ctx, r.deviceId);
    else if (r.screen === 'confirm') await newMeasure.renderConfirm(root, ctx, r.deviceId);
    else if (r.screen === 'add_phone') await addPhone.render(root, ctx);
    else if (r.screen === 'settings') await settings.render(root, ctx);
    else if (r.screen === 'principles') await principles.render(root, ctx);
    else if (r.screen === 'precedents') await precedents.render(root, ctx);
    else if (r.screen === 'advice') {
      const target = await newMeasure.openAdvice(root, ctx, r.adviceId);
      if (target) { location.replace(`#/device/${encodeURIComponent(target)}/new`); return; }   // hashchange откроет заполненную форму
    }
  } catch (e) {
    if (my !== seq) return;
    ctx.me = ctx.me || null;
    showError(e);
    return;
  }
  if (my !== seq) return;   // пока грузилось, ушли на другой экран
  if (location.hash.startsWith('#/device') && parseRoute().screen !== r.screen) return;
  clear(app);
  if (flashText) { root.prepend(h('div', { class: 'flash', role: 'status' }, flashText)); flashText = null; }
  app.append(root);
  window.scrollTo(0, 0);
  track('screen_opened', r.screen === 'advice' ? 'new_measure' : r.screen);
  document.body.dataset.ready = r.screen;
}

async function start() {
  await tg.loadSdk();
  tg.init();
  setSender((events) => api.uiEvents(events));
  if (!tg.isMock() && !tg.initData()) {
    app.replaceChildren(h('div', { class: 'card' }, h('h1', {}, 'RY007'),
      h('p', {}, 'Откройте приложение из Telegram: через кнопку у бота.')));
    return;
  }
  window.addEventListener('hashchange', () => { delete document.body.dataset.ready; route(); });
  window.addEventListener('pagehide', flush);
  learnServerTime(new Date().toISOString());
  route();
}

start();
