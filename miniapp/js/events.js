// События интерфейса для петли обратной связи: имя, экран, короткий код. Никаких текстов и идентификаторов.
let queue = [];
let timer = null;
let sender = null;

export function setSender(fn) { sender = fn; }

export function track(name, screen, code) {
  const e = { name };
  if (screen) e.screen = screen;
  if (code) e.code = String(code).toLowerCase().replace(/[^a-z0-9_]/g, '_').slice(0, 40) || 'unknown';
  queue.push(e);
  if (queue.length >= 20) flush();
  else if (!timer) timer = setTimeout(flush, 1500);
}

export function flush() {
  if (timer) { clearTimeout(timer); timer = null; }
  if (!queue.length || !sender) return Promise.resolve();
  const batch = queue.splice(0, 20);
  return Promise.resolve(sender(batch)).catch(() => { /* телеметрия никогда не ломает приложение */ });
}

document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') flush(); });
