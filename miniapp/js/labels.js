// Тексты интерфейса: виды мер, режимы замедления, темы красных флажков.
export const KINDS = [
  { id: 'warn', title: 'Предупреждение', target: 'app', hint: 'Подросток видит напоминание при запуске приложения.' },
  { id: 'pause_before_launch', title: 'Пауза перед запуском', target: 'app', hint: 'Приложение открывается после короткого ожидания.' },
  { id: 'app_slowdown', title: 'Замедление приложения', target: 'app', hint: 'Приложение работает медленнее, но не отключается.' },
  { id: 'block_app', title: 'Блок приложения', target: 'app', hint: 'Приложение не открывается до конца срока.' },
  { id: 'block_site', title: 'Блок сайта', target: 'site', hint: 'Сайт не открывается до конца срока.' },
  { id: 'block_device', title: 'Блок телефона', target: 'device', hint: 'Самая жёсткая мера: телефон закрыт до конца срока.' },
];
export const kindTitle = (id) => (KINDS.find((k) => k.id === id) || { title: id }).title;

export const SLOWDOWN_MODES = [
  { id: 'windows', title: 'Окна связи', hint: 'Сеть приложения работает только короткие «окна» раз в несколько минут.' },
  { id: 'bandwidth', title: 'Медленная сеть', hint: 'Скорость приложения ограничена.' },
  { id: 'latency', title: 'Задержка', hint: 'Каждый запрос приложения ждёт несколько секунд.' },
];

export function paramsText(kind, p) {
  if (kind === 'pause_before_launch') return `ожидание ${p.wait_seconds} с`;
  if (kind !== 'app_slowdown') return '';
  if (p.mode === 'windows') return `окна связи: ${p.window_seconds} с раз в ${p.period_minutes} мин`;
  if (p.mode === 'bandwidth') return `медленная сеть: ${p.kbps} кбит/с`;
  if (p.mode === 'latency') return `задержка: ${(p.delay_ms / 1000).toLocaleString('ru-RU')} с`;
  return '';
}

export const TOPICS = {
  suicide_selfharm: 'Суицид или самоповреждение', drugs: 'Наркотики', alcohol: 'Алкоголь', obsession: 'Одержимость',
  bullying: 'Травля', adult_stranger: 'Взрослый незнакомец', other: 'Другое',
};
export const SEVERITY = { 1: 'низкая', 2: 'средняя', 3: 'высокая' };

export const STATUS = {
  ok: { text: 'На связи', cls: 'ok' },
  unknown: { text: 'Неизвестно', cls: 'unknown' },
  revoked: { text: 'Отозвано', cls: 'revoked' },
};
export function reasonText(status, reason) {
  if (status === 'revoked') return 'Устройство отозвано, данные не приходят.';
  if (status !== 'unknown') return '';
  if (reason === 'never_contacted') return 'Телефон ещё ни разу не выходил на связь. Состояние неизвестно.';
  if (reason === 'stale') return 'Давно нет данных. Состояние неизвестно: это не значит, что всё в порядке.';
  return 'Данных нет. Состояние неизвестно.';
}

export const ERRORS = {
  validation_error: 'Сервер не принял данные. Проверьте цель и срок.',
  not_found: 'Не найдено. Возможно, это уже изменилось.',
  conflict: 'Это уже изменилось. Обновите экран.',
  init_data_expired: 'Вход устарел. Закройте приложение и откройте заново.',
  init_data_invalid: 'Не удалось проверить вход через Telegram.',
  auth_required: 'Откройте приложение из Telegram.',
  forbidden: 'Этот Telegram-аккаунт не привязан к семье. Начните с бота.',
  rate_limited: 'Слишком много попыток. Подождите минуту.',
  network: 'Нет связи с сервером. Проверьте интернет и повторите.',
};
export const errText = (e) => ERRORS[e.code] || e.detail || 'Что-то пошло не так. Повторите позже.';
