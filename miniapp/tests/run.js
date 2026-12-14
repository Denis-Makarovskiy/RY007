// Сквозной тест Mini App в мок-режиме (Playwright, без @playwright/test).
// Запуск: node miniapp/tests/run.js   (сервер поднимается сам из venv: RY007_PYTHON, по умолчанию python3).
const { chromium } = require('playwright');
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const net = require('net');
const assert = require('assert');

const ROOT = path.resolve(__dirname, '..', '..');
const SHOTS = process.env.RY007_SHOTS || '/tmp/ry007-shots';

function freePort() {
  return new Promise((res) => { const s = net.createServer(); s.listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => res(p)); }); });
}
async function waitUp(url) {
  for (let i = 0; i < 100; i += 1) {
    try { if ((await fetch(url)).ok) return; } catch { /* ждём */ }
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error('сервер не поднялся');
}

async function main() {
  fs.mkdirSync(SHOTS, { recursive: true });
  const port = await freePort();
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ry007-ui-'));
  const server = spawn(process.env.RY007_PYTHON || 'python3', ['-m', 'uvicorn', '--factory', 'ry007.app:create_app', '--port', String(port), '--log-level', 'warning'], {
    cwd: path.join(ROOT, 'server'), stdio: ['ignore', 'inherit', 'inherit'],
    env: { ...process.env, RY007_ENV: 'dev', RY007_DB_PATH: path.join(tmp, 't.sqlite3') },
  });
  const base = `http://127.0.0.1:${port}`;
  const browser = await chromium.launch();
  let failed = false;
  try {
    await waitUp(`${base}/healthz`);
    const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1, locale: 'ru-RU' });
    const page = await ctx.newPage();
    const problems = [];
    let dialogs = 0;
    page.on('dialog', async (d) => { dialogs += 1; await d.dismiss(); });
    page.on('pageerror', (e) => problems.push(`pageerror: ${e.message}`));
    page.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    const ready = (s) => page.waitForSelector(`body[data-ready="${s}"]`);
    const step = (name) => console.log(`ok  ${name}`);

    // 1. Главная
    await page.goto(`${base}/app/?mock=1&theme=light`);
    await ready('home');
    assert.equal(await page.locator('.card.device').count(), 4);
    step('главная показывает 4 устройства');
    // молчащее устройство: «Неизвестно», не «На связи»
    const stale = page.locator('[data-device="d-2"]');
    assert.match(await stale.innerText(), /Неизвестно/);
    assert.doesNotMatch(await stale.innerText(), /На связи/);
    assert.equal(await stale.locator('.badge').getAttribute('data-status'), 'unknown');
    const never = page.locator('[data-device="d-3"]');
    assert.match(await never.innerText(), /ни разу не выходил на связь/);
    assert.match(await page.locator('[data-device="d-4"]').innerText(), /Отозвано/);
    assert.match(await page.locator('[data-device="d-1"]').innerText(), /На связи/);
    step('молчащее устройство: «Неизвестно» с причиной');
    await page.screenshot({ path: path.join(SHOTS, 'home.png') });

    // 2. Устройство
    await page.locator('[data-device="d-1"]').click();
    await ready('device');
    assert.equal(await page.locator('.card.measure').count(), 2);
    assert.match(await page.locator('[data-measure="m-b"]').innerText(), /Поставил ИИ/);
    assert.match(await page.locator('[data-measure="m-a"]').innerText(), /Поставил родитель/);
    assert.equal(await page.locator('.card.flag').count(), 4);
    step('устройство: меры, кто поставил, флажки');
    // ADR-013: новые темы, «кто или где» для незнакомого контакта, состояние распознавания на телефоне
    assert.match(await page.locator('[data-flag="r-4"]').innerText(), /Шантаж или угрозы/);
    assert.match(await page.locator('[data-flag="r-3"]').innerText(), /не из контактов/);
    assert.match(await page.locator('[data-flag="r-3"]').innerText(), /Кто или где/);
    assert.equal(await page.locator('[data-flag="r-1"]').innerText().then((t) => /Кто или где/.test(t)), false);
    assert.equal(await page.locator('[data-flag="r-3"] .quote b').count(), 0);   // имя с телефона: текст, не разметка
    assert.match(await page.locator('[data-kv="red_flags"]').innerText(), /не полностью.*служба специальных возможностей/);
    // partial из-за уведомлений: та же инструкция, что в боте (раскрывающийся блок)
    assert.match(await page.locator('#red-flags-notif-help').textContent(), /Разрешить ограниченные настройки[\s\S]*Доступ к уведомлениям/);
    assert.match(await page.locator('#red-flags-notif-help').textContent(), /удалённо нельзя/);
    step('красные флажки: новые темы, «кто или где», состояние на телефоне (работает не полностью)');
    // ADR-015: последняя точка со временем и ссылкой на карту OpenStreetMap (без встроенной карты)
    assert.match(await page.locator('[data-kv="location"]').innerText(), /работает, последняя точка 10 мин назад/);
    assert.match(await page.locator('[data-loc="last"]').innerText(), /10 мин назад.*точность около 15 м/);
    const mapHref = await page.locator('#location-map').getAttribute('href');
    assert.equal(mapHref, 'https://www.openstreetmap.org/?mlat=10.50000&mlon=20.25000#map=16/10.50000/20.25000');
    assert.equal(await page.locator('iframe, img, canvas').count(), 0);   // карта внутрь не встраивается
    await page.evaluate(() => { window.__opened = []; window.Telegram = { WebApp: { initData: '', ready() {}, expand() {}, openLink(u) { window.__opened.push(u); } } }; });
    await page.locator('#location-map').click();
    assert.deepEqual(await page.evaluate(() => window.__opened), [mapHref]);   // во внешнем браузере через openLink
    await page.evaluate(() => { delete window.Telegram; });
    step('геолокация: последняя точка, возраст, ссылка на карту через внешний браузер');
    // XSS: фрагмент — текст
    const xss = page.locator('[data-flag="r-1"] .quote');
    assert.match(await xss.innerText(), /<img src=x onerror=alert\(1\)>/);
    assert.equal(await page.locator('.quote img').count(), 0);
    assert.equal(await page.locator('img').count(), 0);
    assert.equal(dialogs, 0);
    step('фрагмент флажка с <img onerror> выведен как текст');
    // неизвестное устройство
    await page.goto(`${base}/app/?mock=1#/device/d-2`);
    await ready('device');
    assert.match(await page.locator('.note.warn').innerText(), /Состояние неизвестно/);
    step('экран молчащего устройства: «неизвестно»');

    // 3. Новая мера: пустая причина -> ошибка
    await page.goto(`${base}/app/?mock=1#/device/d-1/new`);
    await ready('new_measure');
    await page.locator('[data-kind="app_slowdown"]').click();
    await page.locator('[data-mode="windows"]').click();
    await page.fill('#target', 'com.example.shortvideo');
    await page.screenshot({ path: path.join(SHOTS, 'new_measure.png'), fullPage: true });
    await page.click('#next');
    assert.match(await page.locator('#form-error').innerText(), /Напишите причину/);
    assert.ok(page.url().includes('/new'));
    step('пустая причина: ошибка, дальше не пускает');

    // 4. Заполняем и подтверждаем
    await page.fill('#reason', 'Ночью листает ленту вместо сна');
    await page.locator('[data-dur="2h"]').click();
    await page.click('#next');
    await ready('confirm');
    assert.match(await page.locator('#sum-who').innerText(), /Алекс/);
    assert.match(await page.locator('#sum-what').innerText(), /Замедление приложения.*com\.example\.shortvideo.*окна связи/);
    assert.match(await page.locator('#sum-until').innerText(), /2 ч/);
    assert.match(await page.locator('#sum-why').innerText(), /Ночью листает/);
    await page.screenshot({ path: path.join(SHOTS, 'confirm.png'), fullPage: true });
    await page.click('#submit');
    await ready('device');
    assert.equal(await page.locator('.card.measure').count(), 3);
    assert.match(await page.locator('.flash').innerText(), /Мера поставлена/);
    const post = await page.evaluate(() => window.__mockLog.filter((l) => l.method === 'POST' && l.route === '/measures'));
    assert.equal(post.length, 1);
    assert.match(post[0].key, /^[0-9a-f-]{36}$/);
    assert.deepEqual(post[0].body.params, { mode: 'windows', window_seconds: 30, period_minutes: 5 });
    assert.equal(post[0].body.kind, 'app_slowdown');
    step('мера «замедление / окна связи» создана через подтверждение');

    // 5. Снять меру
    await page.locator('[data-measure="m-a"] button', { hasText: 'Снять' }).click();
    await page.locator('[data-measure="m-a"] button', { hasText: 'Да, снять' }).click();
    await page.waitForFunction(() => document.querySelectorAll('.card.measure').length === 2);
    step('мера снята');

    // 6. Повтор при сбое сети с тем же ключом
    const page2 = await ctx.newPage();
    await page2.goto(`${base}/app/?mock=1&mock_net_fail=1#/device/d-1/new`);
    await page2.waitForSelector('body[data-ready="new_measure"]');
    await page2.locator('[data-kind="block_app"]').click();
    await page2.fill('#target', 'com.example.game');
    await page2.fill('#reason', 'Уроки не сделаны');
    await page2.click('#next');
    await page2.waitForSelector('#submit');
    await page2.click('#submit');
    await page2.waitForSelector('body[data-ready="device"]');
    const keys = await page2.evaluate(() => window.__mockLog.filter((l) => l.route === '/measures' && l.method === 'POST').map((l) => l.key));
    assert.equal(keys.length, 2);
    assert.equal(keys[0], keys[1]);
    step('сбой сети: повтор с тем же Idempotency-Key');

    // 7. Добавить телефон и настройки
    await page.goto(`${base}/app/?mock=1#/add-phone`);
    await ready('add_phone');
    await page.selectOption('#teen', 't-2');
    await page.click('#get-code');
    await page.waitForSelector('#code');
    assert.match(await page.locator('#code').innerText(), /^[A-Z0-9]{5}-[A-Z0-9]{5}$/);
    assert.match(await page.locator('#code-box').innerText(), /Действует до/);
    step('код привязки и срок');
    assert.equal(await page.locator('#install-qr').count(), 1);
    assert.match(await page.locator('#install-qr').getAttribute('src'), /^data:image\/png;base64,/);
    assert.equal(await page.locator('#install-steps li').count(), 5);
    assert.match(await page.locator('#install-steps').innerText(), /6 раз нажмите/);
    assert.match(await page.locator('#install-steps').innerText(), /Wi-Fi/);
    assert.match(await page.locator('#install-steps').innerText(), /соглашается/);
    assert.equal(await page.locator('#qr-missing').count(), 0);
    step('QR установки и шаги показаны перед кодом');
    // QR не готов: понятная причина, код всё равно выдан
    const pageQ = await ctx.newPage();
    pageQ.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    await pageQ.goto(`${base}/app/?mock=1&mock_qr=none#/add-phone`);
    await pageQ.waitForSelector('body[data-ready="add_phone"]');
    await pageQ.click('#get-code');
    await pageQ.waitForSelector('#code');
    assert.match(await pageQ.locator('#qr-missing').innerText(), /QR установки пока не готов: на сервере не указана ссылка на сборку/);
    assert.equal(await pageQ.locator('img').count(), 0);
    step('QR не готов: «пока не готов» с причиной, без картинки');
    await pageQ.close();

    // состояние телефона: известное и неизвестное
    await page.goto(`${base}/app/?mock=1#/device/d-1`);
    await ready('device');
    const kvText = async (pg, id) => (await pg.locator(`[data-kv="${id}"]`).innerText()).replace(/\s+/g, ' ');
    assert.match(await kvText(page, 'agent'), /0\.3\.0/);
    assert.match(await kvText(page, 'vpn_app'), /0\.2\.1/);
    assert.match(await kvText(page, 'owner'), /да$/);
    assert.match(await kvText(page, 'vpn'), /Только меры.*нет точки входа/);
    assert.match(await kvText(page, 'contact'), /2 мин назад/);
    const setupText = await page.locator('#phone-state').innerText();
    assert.match(setupText, /Батарея ограничивает RY007/);
    assert.match(setupText, /Без ограничений/);
    assert.match(setupText, /Автозапуск не подтверждён/);
    step('состояние телефона: версии, Device Owner, VPN, что не настроено и как исправить');
    await page.goto(`${base}/app/?mock=1#/device/d-2`);
    await ready('device');
    for (const id of ['vpn_app', 'owner', 'vpn']) assert.match(await kvText(page, id), /неизвестно$/);
    assert.doesNotMatch(await page.locator('#phone-state').innerText(), /не гарантия, что всё включено[\s\S]*да\b/);
    assert.match(await page.locator('[data-setup="none"]').innerText(), /не гарантия/);
    step('состояние телефона без данных: везде «неизвестно»');

    // отвязка: подтверждение именем, потом возврат на главную
    await page.goto(`${base}/app/?mock=1#/device/d-1`);
    await ready('device');
    await page.click('#disconnect');
    assert.equal(await page.locator('#disconnect-go').isDisabled(), true);
    await page.fill('#confirm-name', 'Мира');
    assert.equal(await page.locator('#disconnect-go').isDisabled(), true);
    await page.click('#disconnect-cancel');
    assert.equal(await page.locator('#disconnect').count(), 1);
    assert.equal(await page.evaluate(() => window.__mockLog.filter((l) => /\/revoke$/.test(l.route) && l.route.startsWith('/devices')).length), 0);
    await page.click('#disconnect');
    await page.fill('#confirm-name', ' алекс ');
    assert.equal(await page.locator('#disconnect-go').isDisabled(), false);
    await page.screenshot({ path: path.join(SHOTS, 'disconnect_confirm.png'), fullPage: true });
    await page.click('#disconnect-go');
    await ready('home');
    assert.match(await page.locator('.flash').innerText(), /отвязан/);
    assert.match(await page.locator('[data-device="d-1"]').innerText(), /Отозвано/);
    const rv = await page.evaluate(() => window.__mockLog.filter((l) => l.method === 'POST' && l.route === '/devices/d-1/revoke'));
    assert.equal(rv.length, 1);
    assert.match(rv[0].key, /^[0-9a-f-]{36}$/);
    step('отвязка: подтверждение именем, Idempotency-Key, возврат на главную с сообщением');
    await page.goto(`${base}/app/?mock=1#/device/d-1`);
    await ready('device');
    assert.equal(await page.locator('#disconnect').count(), 0);
    step('у отвязанного устройства кнопки отвязки нет');
    await page.goto(`${base}/app/?mock=1#/settings`);
    await ready('settings');
    assert.equal(await page.locator('#show-reasons').isChecked(), true);
    await page.locator('#show-reasons').click();
    await page.waitForFunction(() => window.__mockLog.some((l) => l.route === '/family/settings'));
    const st = await page.evaluate(() => window.__mockLog.find((l) => l.route === '/family/settings').body);
    assert.deepEqual(st, { show_reasons_to_teen: false });
    step('настройка показа причин');

    // 7а. Красные флажки: включатель семьи (ADR-013)
    assert.equal(await page.locator('#red-flags').isChecked(), true);
    assert.match((await page.locator('[data-phones="red-flags"] [data-phone="d-2"]').innerText()).replace(/\s+/g, ' '), /неизвестно/);   // телефон без данных
    await page.locator('#red-flags').click();
    await page.waitForFunction(() => window.__mockLog.some((l) => l.route === '/family/red-flags'));
    const rfReq = await page.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/red-flags'));
    assert.equal(rfReq.length, 1);
    assert.deepEqual(rfReq[0].body, { enabled: false });
    assert.match(rfReq[0].key, /^[0-9a-f-]{36}$/);
    await page.waitForFunction(() => /выключено в настройках семьи/.test(document.querySelector('[data-phones="red-flags"]').textContent));
    await page.locator('#red-flags').click();
    await page.waitForFunction(() => window.__mockLog.filter((l) => l.route === '/family/red-flags').length === 2);
    assert.equal(await page.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/red-flags')[1].body.enabled), true);
    step('красные флажки: переключатель семьи, Idempotency-Key, состояние телефонов (off и «неизвестно»)');

    // 7а-2. Местоположение (ADR-015): период, Idempotency-Key, состояние телефонов
    await page.waitForSelector('[data-phones="location"] [data-phone="d-2"]');
    assert.equal(await page.locator('#location-interval').inputValue(), '30');
    assert.match((await page.locator('[data-phones="location"] [data-phone="d-3"]').innerText()).replace(/\s+/g, ' '), /устарело: последняя точка 25 ч назад \(на телефоне выключены службы геолокации\)/);   // старая точка: «устарело», не «работает»
    assert.match((await page.locator('[data-phones="location"] [data-phone="d-2"]').innerText()).replace(/\s+/g, ' '), /неизвестно \(точек ещё не было\)/);   // нет точки: «неизвестно»
    await page.selectOption('#location-interval', '60');
    await page.waitForFunction(() => window.__mockLog.some((l) => l.route === '/family/location'));
    const locReq = await page.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/location'));
    assert.equal(locReq.length, 1);
    assert.deepEqual(locReq[0].body, { interval_min: 60 });
    assert.match(locReq[0].key, /^[0-9a-f-]{36}$/);
    await page.waitForFunction(() => document.querySelector('#location-interval') && document.querySelector('#location-interval').value === '60');
    await page.selectOption('#location-interval', '0');
    await page.waitForFunction(() => window.__mockLog.filter((l) => l.route === '/family/location').length === 2);
    await page.waitForFunction(() => /выключено/.test(document.querySelector('[data-phones="location"] [data-phone="d-3"]').textContent));
    step('местоположение: выбор периода, Idempotency-Key, выключено и «неизвестно» на телефонах');

    // 7б. Код доступа к приложению и защита от сброса (ADR-012, ADR-010)
    const kvOf = async (pg, id) => (await pg.locator(`[data-kv="${id}"]`).innerText()).replace(/\s+/g, ' ');
    const phoneOf = async (pg, grp, dev) => (await pg.locator(`[data-phones="${grp}"] [data-phone="${dev}"]`).innerText()).replace(/\s+/g, ' ');
    const flashIs = (pg, src) => pg.waitForFunction((x) => { const f = document.querySelector('.flash'); return !!f && new RegExp(x).test(f.textContent); }, src);
    const pc = await ctx.newPage();
    pc.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    pc.on('pageerror', (e) => problems.push(`pageerror: ${e.message}`));
    await pc.goto(`${base}/app/?mock=1&fresh=1#/settings`);
    await pc.waitForSelector('#access-code-card');
    assert.match(await kvOf(pc, 'ac-server'), /не задан/);
    assert.match(await phoneOf(pc, 'access-code', 'd-1'), /кода нет/);
    assert.match(await phoneOf(pc, 'access-code', 'd-2'), /неизвестно/);
    assert.equal(await pc.locator('[data-phones="access-code"] [data-phone="d-4"]').count(), 0);   // отозванный телефон не в списке
    await pc.screenshot({ path: path.join(SHOTS, 'settings.png'), fullPage: true });
    step('настройки: код не задан, статус по телефонам (нет / неизвестно)');
    await pc.click('#ac-open');
    await pc.fill('#ac-code', '12');
    await pc.fill('#ac-code2', '12');
    await pc.click('#ac-save');
    assert.match(await pc.locator('#access-code-card .error').innerText(), /от 4 до 8 цифр/);
    await pc.fill('#ac-code', '482913');
    await pc.fill('#ac-code2', '482914');
    await pc.click('#ac-save');
    assert.match(await pc.locator('#access-code-card .error').innerText(), /не совпадают/);
    assert.equal(await pc.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/access-code').length), 0);
    step('код: короткий и несовпадающий не уходят на сервер');
    await pc.fill('#ac-code2', '482913');
    await pc.click('#ac-save');
    await flashIs(pc, 'Код сохранён');
    assert.match(await pc.locator('.flash').innerText(), /Код сохранён/);
    assert.match(await kvOf(pc, 'ac-server'), /задан/);
    assert.match(await phoneOf(pc, 'access-code', 'd-1'), /ещё не применён/);
    const setReq = await pc.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/access-code'));
    assert.equal(setReq.length, 1);
    assert.deepEqual(setReq[0].body, { code: '482913' });
    assert.match(setReq[0].key, /^[0-9a-f-]{36}$/);
    assert.doesNotMatch(await pc.locator('body').innerText(), /482913/);   // код на экране не остаётся
    assert.equal(await pc.locator('#ac-code').count(), 0);
    step('код задан: Idempotency-Key, статус «ещё не применён», код на экране не остаётся');
    await pc.click('#ac-remove');
    await pc.click('#ac-remove-cancel');
    assert.equal(await pc.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/access-code/remove').length), 0);
    await pc.click('#ac-remove');
    await pc.click('#ac-remove-go');
    await flashIs(pc, 'Код убран');
    assert.match(await kvOf(pc, 'ac-server'), /не задан/);
    assert.equal(await pc.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/access-code/remove').length), 1);
    step('код убран только после подтверждения');
    // телефон уже применил код: «код применён», а после снятия «ещё не снят»
    const pa = await ctx.newPage();
    pa.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    await pa.goto(`${base}/app/?mock=1&fresh=2&mock_phone_applied=1#/settings`);
    await pa.waitForSelector('#access-code-card');
    await pa.click('#ac-open'); await pa.fill('#ac-code', '7391'); await pa.fill('#ac-code2', '7391'); await pa.click('#ac-save');
    await flashIs(pa, 'Код сохранён');
    assert.match(await phoneOf(pa, 'access-code', 'd-1'), /код применён на телефоне/);
    await pa.click('#ac-remove'); await pa.click('#ac-remove-go');
    await flashIs(pa, 'Код убран');
    assert.match(await phoneOf(pa, 'access-code', 'd-1'), /ещё не снят/);
    step('статус по телефону: «применён» и «ещё не снят»');
    // защита от сброса
    assert.match(await kvOf(pc, 'frp-server'), /не заданы/);
    assert.equal(await pc.locator('#frp-link').getAttribute('href'), 'https://developers.google.com/people/api/rest/v1/people/get');
    assert.equal(await pc.locator('#frp-link').getAttribute('target'), '_blank');
    assert.match(await pc.locator('#frp-link').getAttribute('rel'), /noopener/);
    assert.match(await pc.locator('#frp-help').textContent(), /people\/me/);
    assert.match(await phoneOf(pc, 'frp', 'd-1'), /защита включена/);
    assert.match(await phoneOf(pc, 'frp', 'd-2'), /неизвестно/);
    await pc.click('#frp-open');
    await pc.fill('#frp-ids', 'owner-account-name');
    await pc.click('#frp-save');
    assert.match(await pc.locator('#frp-card .error').innerText(), /только из цифр/);
    await pc.fill('#frp-ids', '100000000000000011\n200000000000000012, 100000000000000011');
    await pc.click('#frp-save');
    await flashIs(pc, 'ID сохранены');
    const frpReq = await pc.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/frp-accounts'));
    assert.equal(frpReq.length, 1);
    assert.deepEqual(frpReq[0].body, { account_ids: ['100000000000000011', '200000000000000012'] });
    assert.match(frpReq[0].key, /^[0-9a-f-]{36}$/);
    assert.match(await kvOf(pc, 'frp-server'), /2 \(…0011, …0012\)/);
    assert.doesNotMatch(await pc.locator('body').innerText(), /100000000000000011/);   // полные ID не показываем
    step('защита от сброса: проверка ввода, ID без повторов, скрытый показ, подсказка и ссылка');
    await pc.click('#frp-clear'); await pc.click('#frp-clear-go');
    await flashIs(pc, 'ID убраны');
    assert.match(await kvOf(pc, 'frp-server'), /не заданы/);
    step('ID убраны после подтверждения');
    // ADR-014: вход через Google вместо ввода ID
    const pg = await ctx.newPage();
    pg.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    await pg.addInitScript(() => { window.__opened = []; window.open = (u) => { window.__opened.push(u); return null; }; });
    await pg.goto(`${base}/app/?mock=1&fresh=4&mock_google=1#/settings`);
    await pg.waitForSelector('#frp-card');
    assert.equal(await pg.locator('#frp-help').count(), 0);   // инструкции про People API нет
    assert.match(await pg.locator('#frp-google').innerText(), /Привязать аккаунт/);
    await pg.click('#frp-google');
    await pg.waitForSelector('#frp-google-wait');
    assert.deepEqual(await pg.evaluate(() => window.__opened), ['https://example.invalid/v1/public/frp/google/start?ticket=mock']);   // без Telegram — обычное окно
    // ничего не нажимаем: экран сам замечает привязку
    await flashIs(pg, 'Аккаунт привязан');
    await pg.waitForFunction(() => /gmail/.test((document.querySelector('[data-kv="frp-server"]') || {}).textContent || ''));
    assert.match(await kvOf(pg, 'frp-server'), /1 \(d\*\*\*@gmail\.com\)/);
    assert.ok((await pg.evaluate(() => window.__mockLog.filter((l) => l.route === '/family/frp-google-link').length)) === 1);
    await pg.close();
    step('защита от сброса: «Привязать аккаунт», дальше всё само');
    await pc.close(); await pa.close();
    // на экране устройства те же статусы
    const pd = await ctx.newPage();
    pd.on('console', (m) => { if (['error', 'warning'].includes(m.type())) problems.push(`console.${m.type()}: ${m.text()}`); });
    await pd.goto(`${base}/app/?mock=1&fresh=3#/device/d-1`);
    await pd.waitForSelector('body[data-ready="device"]');
    assert.match(await kvText(pd, 'access_code'), /кода нет/);
    assert.match(await kvText(pd, 'frp'), /защита включена/);
    await pd.goto(`${base}/app/?mock=1&fresh=4#/device/d-2`);
    await pd.waitForSelector('body[data-ready="device"]');
    assert.match(await kvText(pd, 'access_code'), /неизвестно$/);
    assert.match(await kvText(pd, 'frp'), /неизвестно$/);
    step('экран устройства: код доступа и защита от сброса, без данных «неизвестно»');
    await pd.close();

    // 8. События интерфейса ушли: только имя, экран, код; без текстов
    await page.waitForFunction(() => { const n = window.__mockLog.filter((l) => l.route === '/ui-events').flatMap((l) => l.body.events).map((e) => e.name); return n.includes('install_qr_shown') && n.includes('device_revoked'); }, null, { timeout: 8000 });
    const ev = await page.evaluate(() => window.__mockLog.filter((l) => l.route === '/ui-events').flatMap((l) => l.body.events));
    assert.ok(ev.some((e) => e.name === 'screen_opened' && e.screen === 'add_phone'));
    assert.ok(ev.some((e) => e.name === 'install_qr_shown') && ev.some((e) => e.name === 'device_revoked'));
    assert.ok(ev.every((e) => Object.keys(e).every((k) => ['name', 'screen', 'code'].includes(k))));
    step('события интерфейса отправлены без лишних полей');
    await page.goto('about:blank');
    // тёмная тема, скриншот
    await page.goto(`${base}/app/?mock=1&theme=dark`);
    await ready('home');
    await page.screenshot({ path: path.join(SHOTS, 'home_dark.png') });

    // 9. CSP и ошибки консоли
    assert.deepEqual(problems.filter((p) => !/telegram\.org/.test(p)), [], 'в консоли ошибки/предупреждения (включая нарушения CSP)');
    step('нет ошибок консоли и нарушений CSP');

    // 10. Вне мока и вне Telegram — просьба открыть из Telegram, данных нет
    const page3 = await ctx.newPage();
    await page3.route('https://telegram.org/**', (r) => r.fulfill({ status: 200, contentType: 'text/javascript', body: '' }));
    await page3.goto(`${base}/app/`);
    await page3.waitForSelector('text=Откройте приложение из Telegram');
    step('без Telegram и без мока: просьба открыть из Telegram');
  } catch (e) {
    failed = true;
    console.error('FAIL', e);
  } finally {
    await browser.close();
    server.kill();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
  process.exit(failed ? 1 : 0);
}
main();
