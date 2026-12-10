// Обёртка над Telegram WebApp. Вне Telegram работает только режим разработки с мок-данными (?mock=1, только localhost).
const qs = new URLSearchParams(location.search);
const DEV_HOSTS = ['localhost', '127.0.0.1', '[::1]', '::1'];

export const devMode = DEV_HOSTS.includes(location.hostname);
export const params = qs;

export function loadSdk() {
  if (devMode && qs.get('mock') === '1') return Promise.resolve();   // в моке SDK не грузим: работаем без сети
  return new Promise((resolve) => {
    const s = document.createElement('script');
    s.src = 'https://telegram.org/js/telegram-web-app.js';
    s.onload = s.onerror = () => resolve();
    document.head.append(s);
  });
}

export function webApp() { return (window.Telegram && window.Telegram.WebApp) || null; }
/** Открыть внешнюю ссылку: в Telegram — через openLink (во внешнем браузере), иначе обычным окном. */
export function openExternal(url) {
  const wa = webApp();
  if (wa && wa.openLink) wa.openLink(url); else window.open(url, '_blank', 'noopener');
}
export function isMock() { return devMode && qs.get('mock') === '1'; }

/** Подписанная строка initData (идёт в заголовок). Идентификатор родителя из неё сервер берёт сам, проверив подпись. */
export function initData() {
  const wa = webApp();
  return (wa && wa.initData) || '';
}

const THEME_VARS = {
  bg_color: '--bg', text_color: '--text', hint_color: '--hint', link_color: '--link', button_color: '--btn',
  button_text_color: '--btn-text', secondary_bg_color: '--card', destructive_text_color: '--danger',
};

export function init() {
  const wa = webApp();
  if (wa) { try { wa.ready(); wa.expand(); } catch { /* вне Telegram */ } }
  applyTheme();
  if (wa && wa.onEvent) wa.onEvent('themeChanged', applyTheme);
}

export function applyTheme() {
  const root = document.documentElement;
  const forced = qs.get('theme');
  const wa = webApp();
  const dark = forced ? forced === 'dark' : (wa && wa.colorScheme ? wa.colorScheme === 'dark'
    : window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
  root.dataset.theme = dark ? 'dark' : 'light';
  // Цвета темы Telegram — через CSSOM (CSP не разрешает inline-стили в разметке, а CSSOM разрешён).
  if (wa && wa.themeParams && !forced) {
    for (const [k, v] of Object.entries(wa.themeParams)) {
      if (THEME_VARS[k] && /^#[0-9a-fA-F]{3,8}$/.test(String(v))) root.style.setProperty(THEME_VARS[k], v);
    }
  }
}

export function haptic(kind) {
  const wa = webApp();
  try { if (wa && wa.HapticFeedback) wa.HapticFeedback.notificationOccurred(kind); } catch { /* ничего */ }
}
