// Тексты интерфейса: виды мер, режимы замедления, темы красных флажков.
export const KINDS = [
  { id: 'warn', title: 'Предупреждение', target: 'app', hint: 'Подросток видит напоминание при запуске приложения.' },
  { id: 'pause_before_launch', title: 'Пауза перед запуском', target: 'app', hint: 'Приложение открывается после короткого ожидания.' },
  { id: 'app_slowdown', title: 'Замедление приложения', target: 'app', hint: 'Приложение работает медленнее, но не отключается.' },
  { id: 'block_app', title: 'Блок приложения', target: 'app', hint: 'Приложение не открывается до конца срока.' },
  { id: 'block_site', title: 'Блок сайта', target: 'site', hint: 'Сайт не открывается до конца срока.' },
  { id: 'block_device', title: 'Блок телефона', target: 'device', hint: 'Самая жёсткая мера: телефон закрыт до конца срока.' },
];
// Меры, которых нет в форме «Новая мера», но которые бывают в списке (ставятся через MCP): device_slowdown (ADR-021), group_limit (ADR-023).
const LISTED_ONLY = { device_slowdown: 'Замедление интернета на телефоне', group_limit: 'Общий лимит на развлечения' };
export const kindTitle = (id) => (KINDS.find((k) => k.id === id) || { title: LISTED_ONLY[id] || id }).title;

export const SLOWDOWN_MODES = [
  { id: 'windows', title: 'Окна связи', hint: 'Сеть приложения работает только короткие «окна» раз в несколько минут.' },
  { id: 'bandwidth', title: 'Медленная сеть', hint: 'Скорость приложения ограничена.' },
  { id: 'latency', title: 'Задержка', hint: 'Каждый запрос приложения ждёт несколько секунд.' },
];

export function paramsText(kind, p) {
  if (kind === 'pause_before_launch') return `ожидание ${p.wait_seconds} с`;
  if (kind === 'device_slowdown') {
    const w = p.daily_window;
    return `весь интернет: ${p.kbps} кбит/с` + (w ? `, каждые сутки с ${w.start} до ${w.end} по времени семьи` : '');
  }
  if (kind === 'group_limit') {
    const then = p.redirect_package === 'com.duolingo' ? 'Duolingo' : p.redirect_package;
    const cats = (p.auto_categories || []).map((c) => ({ game: 'игры', video: 'видео' }[c] || c)).join(' и ');
    return `${p.minutes} мин в сутки на всю группу, потом открывается ${then}; приложений в списке: ${(p.packages || []).length}` + (cats ? `, плюс все ${cats}` : '');
  }
  if (kind !== 'app_slowdown') return '';
  if (p.mode === 'windows') return `окна связи: ${p.window_seconds} с раз в ${p.period_minutes} мин`;
  if (p.mode === 'bandwidth') return `медленная сеть: ${p.kbps} кбит/с`;
  if (p.mode === 'latency') return `задержка: ${(p.delay_ms / 1000).toLocaleString('ru-RU')} с`;
  return '';
}

/** Общий лимит: сколько потрачено за сегодня. Нет данных — «неизвестно», а не 0. Пустая строка у прочих мер. */
export function progressText(pr) {
  if (!pr) return '';
  const subs = pr.redirects == null ? '' : `, подмен: ${pr.redirects}`;
  if (pr.used_minutes == null) return `Сегодня: неизвестно (лимит ${pr.limit_minutes} мин)${subs}`;
  return `Сегодня: ${pr.used_minutes} из ${pr.limit_minutes} мин${subs}`;
}

export const TOPICS = {
  suicide_selfharm: 'Суицид или самоповреждение', drugs: 'Наркотики', alcohol: 'Алкоголь', obsession: 'Одержимость',
  bullying: 'Травля', adult_stranger: 'Взрослый незнакомец или давление (фото, встреча, секрет)', blackmail: 'Шантаж или угрозы',
  money_request: 'Просьбы о деньгах или кодах', unknown_contact: 'Пишет человек не из контактов',
  new_group: 'Подростка добавили в новую группу или чат', other: 'Другое',
};
// У этих тем «фрагмент» это имя собеседника или группы, а не текст переписки (ADR-013).
export const CONTACT_TOPICS = ['unknown_contact', 'new_group'];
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
  limit_reached: 'Уже 20 активных принципов. Выключите ненужный, чтобы добавить или включить другой.',
  no_principle: 'Этот принцип выключен или не найден. Выберите другой или оставьте поле пустым.',
};
// Ошибки при отправке меры из черновика совета помощника (ADR-016): форма остаётся, можно поправить или уйти.
export const ADVICE_ERRORS = {
  advice_expired: 'Срок ответа на этот совет истёк (на ответ даётся 24 часа). Меру можно поставить и вручную.',
  advice_already_decided: 'По этому совету уже принято решение (возможно, другим родителем или в боте). Мера не поставлена.',
  not_found: 'Этот совет или устройство не найдены. Меру можно поставить и вручную.',
};
export const DECISIONS = { accepted: 'принято', rejected: 'отклонено', changed: 'изменено' };
export const ADVICE_STATUS_TEXT = {
  accepted: 'По этому совету уже принято решение: меру поставили.',
  rejected: 'По этому совету уже принято решение: его отклонили.',
  changed: 'По этому совету уже принято решение: меру поставили в изменённом виде.',
  expired: 'Срок ответа на этот совет истёк (на ответ даётся 24 часа).',
};
/** Мера словами для прецедента: вид, цель. Телефон целиком — без цели. */
export function measureWords(kind, targetKind, target) {
  const base = kindTitle(kind);
  if (targetKind === 'device') return `${base}: весь телефон`;
  return target ? `${base}: ${target}` : base;
}
export const errText = (e) => ERRORS[e.code] || e.detail || 'Что-то пошло не так. Повторите позже.';

// --- состояние телефона и QR установки (ADR-011). Неизвестное остаётся «неизвестно», а не «в порядке». ---
export const SETUP_ITEMS = {
  usage: { title: 'Нет доступа к данным об использовании', fix: 'Настройки телефона, Приложения, Особый доступ, Доступ к данным об использовании, RY007: включить.' },
  battery: { title: 'Батарея ограничивает RY007', fix: 'Настройки телефона, Приложения, RY007, Батарея: выбрать «Без ограничений».' },
  autostart: { title: 'Автозапуск не подтверждён', fix: 'Включите автозапуск RY007 в настройках телефона (на Xiaomi и похожих: Безопасность, Автозапуск).' },
  notif: { title: 'Уведомления выключены', fix: 'Настройки телефона, Приложения, RY007, Уведомления: включить.' },
  loc: { title: 'Нет доступа к местоположению', fix: 'Настройки телефона, Приложения, RY007, Разрешения, Местоположение: разрешить.' },
  // красные флажки (ADR-013)
  nacc: { title: 'Нет доступа к уведомлениям (красные флажки)', fix: 'На телефоне откройте RY007: пункт «Доступ к уведомлениям» и включите его. Если пункт неактивен: Настройки, Приложения, RY007, меню с тремя точками, «Разрешить ограниченные настройки».' },
  a11y: { title: 'Не включена служба специальных возможностей RY007 (красные флажки)', fix: 'На телефоне откройте RY007: пункт «Служба специальных возможностей RY007» и включите её. Если пункт неактивен: «Разрешить ограниченные настройки» в сведениях о приложении.' },
  cont: { title: 'Нет доступа к контактам (без него не видно «пишет незнакомый человек»)', fix: 'Обычно выдаётся автоматически. Если нет: Настройки телефона, Приложения, RY007, Разрешения, Контакты: разрешить.' },
};
export const VPN_STATES = {
  up: 'Работает через туннель',
  controls_only: 'Только меры: туннеля нет, меры действуют',
  open: 'Напрямую: туннель не используется',
  stopped: 'Выключен',
  starting: 'Запускается',
  error: 'Ошибка приложения VPN',
  unknown: 'Неизвестно',
};
export const VPN_REASONS = { no_endpoint: 'нет точки входа', no_config: 'нет настроек', server_down: 'сервер VPN не отвечает', permission: 'нет разрешения на VPN' };
export function vpnText(vpn) {
  if (!vpn) return 'неизвестно';
  if (vpn.app_installed === false) return 'Приложение VPN не установлено';
  const base = VPN_STATES[vpn.state] || 'неизвестно';
  return vpn.reason && vpn.state !== 'up' ? `${base} (причина: ${VPN_REASONS[vpn.reason] || vpn.reason})` : base;
}
export const ownerText = (v) => (v === true ? 'да' : v === false ? 'нет' : 'неизвестно');
export const QR_REASONS = {
  no_apk_url: 'на сервере не указана ссылка на сборку агента',
  no_signature: 'на сервере нет подписи сборки агента',
  no_server_url: 'на сервере не указан свой адрес',
  no_key: 'на сервере нет ключа подписи',
  qr_render_failed: 'не удалось нарисовать картинку',
};

// --- код доступа к приложению и защита от сброса (ADR-012, ADR-010) ---
export const CODE_STATUS = {
  applied: { text: 'код применён на телефоне', cls: 'ok' },
  pending: { text: 'ещё не применён: телефон получит код при ближайшей связи', cls: 'unknown' },
  pending_removal: { text: 'код ещё не снят на телефоне: он получит это при ближайшей связи', cls: 'unknown' },
  none: { text: 'кода нет (и на телефоне тоже)', cls: '' },
  unknown: { text: 'неизвестно', cls: 'unknown' },
};
export const codeStatusText = (st) => (CODE_STATUS[st] || CODE_STATUS.unknown).text;
export const FRP_STATUS = {
  on: 'защита включена',
  off: 'защита выключена',
  unsupported: 'телефон не поддерживает защиту',
  failed: 'не удалось включить защиту',
  unknown: 'неизвестно',
};
export const frpStatusText = (v) => FRP_STATUS[v] || 'неизвестно';
export const PEOPLE_API_URL = 'https://developers.google.com/people/api/rest/v1/people/get';

// --- красные флажки (ADR-013) ---
export const RED_FLAGS_STATUS = {
  on: { text: 'работает: уведомления и экран мессенджеров', cls: 'ok' },
  partial: { text: 'работает не полностью', cls: 'unknown' },
  off: { text: 'выключено в настройках семьи', cls: '' },
  unknown: { text: 'неизвестно', cls: 'unknown' },
};
export const RED_FLAGS_MISSING = { notification_access: 'нет доступа к уведомлениям', accessibility: 'не включена служба специальных возможностей', contacts: 'нет доступа к контактам' };
export function redFlagsText(rf) {
  if (!rf || !RED_FLAGS_STATUS[rf.status]) return 'неизвестно';
  const base = RED_FLAGS_STATUS[rf.status].text;
  if (rf.status !== 'partial') return base;
  const miss = (rf.missing || []).map((m) => RED_FLAGS_MISSING[m] || m).join(', ');
  return miss ? `${base}: ${miss}` : base;
}

// RY007-ASSUMPTION: названия пунктов Xiaomi/HyperOS взяты из общих знаний и не проверены на устройстве.
export const RED_FLAGS_NOTIF_HELP = {
  title: 'Как включить доступ к уведомлениям',
  lines: [
    'Включить можно только на самом телефоне подростка, удалённо нельзя.',
    'Xiaomi, HyperOS: Настройки, Приложения, Управление приложениями, RY007, меню с тремя точками, «Разрешить ограниченные настройки» (Android 13 и новее, если пункт ниже серый).',
    'Затем: Настройки, Конфиденциальность (или «Защита конфиденциальности»), Специальные разрешения, Доступ к уведомлениям, RY007: включить.',
    'Другие Android: Настройки, Уведомления, Доступ к уведомлениям.',
  ],
};
/** Подсказка нужна, когда телефон сообщил, что доступа к уведомлениям нет (статус partial и в missing есть notification_access). */
export const redFlagsNeedsNotifHelp = (rf) => !!rf && rf.status === 'partial' && (rf.missing || []).includes('notification_access');

// Геолокация (ADR-015). Нет точки или она старая — «неизвестно» или «устарело», а не «где-то там».
export const LOCATION_INTERVALS = [
  { v: 0, t: 'Выключено' }, { v: 15, t: 'Каждые 15 минут' }, { v: 30, t: 'Каждые 30 минут' }, { v: 60, t: 'Раз в час' }, { v: 180, t: 'Раз в 3 часа' },
];
export const LOCATION_REASONS = {
  no_point: 'точек ещё не было',
  old_point: 'телефон давно не присылал точку',
  location_permission_missing: 'на телефоне не выдано разрешение на геолокацию',
  location_off: 'на телефоне выключены службы геолокации',
};
export function locationIntervalLabel(v) {
  const o = LOCATION_INTERVALS.find((x) => x.v === v);
  return o ? o.t : `Каждые ${v} мин`;
}
/** Текст состояния геолокации на телефоне. ageText: функция «секунды -> «5 мин назад»». */
export function locationText(loc, ageText) {
  if (!loc || !loc.status) return 'неизвестно';
  const why = loc.reason && LOCATION_REASONS[loc.reason] ? ` (${LOCATION_REASONS[loc.reason]})` : '';
  const age = loc.last && loc.last.age_seconds != null ? ageText(loc.last.age_seconds) : '';
  if (loc.status === 'off') return 'выключено';
  if (loc.status === 'ok') return age ? `работает, последняя точка ${age}` : 'работает';
  if (loc.status === 'stale') return `устарело${age ? `: последняя точка ${age}` : ''}${why}`;
  return `неизвестно${why}`;
}
/** Ссылка на карту OpenStreetMap. Координаты с телефона проверены сервером; в ссылку идут только числа. */
export function osmUrl(lat, lon) {
  const a = Number(lat).toFixed(5), b = Number(lon).toFixed(5);
  return `https://www.openstreetmap.org/?mlat=${a}&mlon=${b}#map=16/${a}/${b}`;
}

// --- экран «День» (ADR-017) ---
export const SILENCE_REASONS = {
  powered_off: 'выключен', battery_dead: 'сел', airplane: 'режим полёта', no_network: 'нет сети',
  agent_stopped: 'агент выгружен системой', unknown: 'неизвестно',
};
export const silenceReasonText = (r) => SILENCE_REASONS[r] || SILENCE_REASONS.unknown;

/** Причина неполного дня («coverage.reasons») по-русски; неизвестная причина показывается как есть, но не скрывается. */
export function coverageReasonText(r) {
  if (r === 'no_usage_access') return 'Нет доступа к истории использования на телефоне: приложения и экранное время неизвестны.';
  if (r === 'old_agent') return 'Старая версия агента не присылает сеансы приложений: обновите агент на телефоне.';
  if (r === 'collect_off:domains') return 'Сбор сайтов и трафика выключен родителем.';
  if (r === 'collect_off:comms') return 'Сбор звонков и SMS выключен родителем.';
  if (r === 'no_data') return 'За этот день с телефона ничего не пришло.';
  const m = /^silence_minutes:(\d+)$/.exec(r);
  if (m) return `Телефон молчал ${m[1]} мин: что было в это время, неизвестно.`;
  return `Другая причина: ${r}`;
}

export const DIRECTIONS = { in: 'входящий', out: 'исходящий', missed: 'пропущенный', rejected: 'отклонённый' };
export const SMS_DIRECTIONS = { in: 'входящее', out: 'исходящее' };
export const COMMS_STATUS_TEXT = { no_permission: 'нет доступа на телефоне', off: 'выключено вами', unknown: 'нет данных' };
export const CHARGING_SOURCES = { ac: 'от сети', usb: 'по USB', wireless: 'беспроводная', none: 'не заряжается' };
export const HEADPHONES = { wired: 'проводные', bluetooth: 'Bluetooth', none: 'нет' };
export const commsStatusText = (st) => (st === 'ok' ? 'работает' : COMMS_STATUS_TEXT[st] || 'неизвестно');
