package ctl

import (
	"strings"
	"testing"
	"time"
)

// Замедление всего интернета (ADR-021). Время в тестах: base — серверное «сейчас», ft.add двигает его вперёд.

// dev собирает JSON одной меры: интервалы [from,to) в мс относительно base.
func dev(id string, kbps int, expires int64, ivs ...[2]int64) string {
	var parts []string
	for _, iv := range ivs {
		parts = append(parts, "["+itoa(base+iv[0])+","+itoa(base+iv[1])+"]")
	}
	return `{"id":"` + id + `","kbps":` + itoa(int64(kbps)) + `,"expires_ms":` + itoa(base+expires) + `,"intervals_ms":[` + strings.Join(parts, ",") + `]}`
}

func devCfg(t *testing.T, items ...string) *Config {
	t.Helper()
	return mustCfg(t, `{"controls":{"device_slowdowns":[`+strings.Join(items, ",")+`]}}`)
}

const hour = int64(3_600_000)

func TestDeviceSlowdownParseValidation(t *testing.T) {
	ok := dev("m", 256, 100*hour, [2]int64{hour, 2 * hour}, [2]int64{3 * hour, 4 * hour})
	cfg, err := ParseConfig([]byte(`{"controls":{"device_slowdowns":[` + ok + `]}}`))
	if err != nil || len(cfg.DeviceSlowdowns) != 1 || len(cfg.DeviceSlowdowns[0].Intervals) != 2 || cfg.DeviceSlowdowns[0].Kbps != 256 {
		t.Fatalf("%+v %v", cfg, err)
	}
	if c, err := ParseConfig([]byte(`{"controls":{}}`)); err != nil || len(c.DeviceSlowdowns) != 0 {
		t.Fatal("старый сервер без поля: пусто, не ошибка")
	}
	e := itoa(base + 100*hour)
	bad := map[string]string{
		"нет id":              `{"kbps":256,"expires_ms":` + e + `,"intervals_ms":[[1,2]]}`,
		"kbps 0":              `{"id":"m","kbps":0,"expires_ms":` + e + `,"intervals_ms":[[1,2]]}`,
		"kbps больше предела": `{"id":"m","kbps":1000001,"expires_ms":` + e + `,"intervals_ms":[[1,2]]}`,
		"нет срока":           `{"id":"m","kbps":256,"intervals_ms":[[1,2]]}`,
		"нет отрезков":        `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[]}`,
		"от равно до":         `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[[5,5]]}`,
		"от больше до":        `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[[9,5]]}`,
		"не по возрастанию":   `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[[10,20],[5,8]]}`,
		"наложение":           `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[[10,20],[15,30]]}`,
		"ноль в отрезке":      `{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[[0,5]]}`,
	}
	for name, item := range bad {
		if _, err := ParseConfig([]byte(`{"controls":{"device_slowdowns":[` + item + `]}}`)); err == nil {
			t.Errorf("%s: конфигурация должна отвергаться целиком", name)
		}
	}
	// одна плохая запись отвергает всё, даже если соседняя хорошая
	if _, err := ParseConfig([]byte(`{"controls":{"device_slowdowns":[` + ok + `,` + bad["kbps 0"] + `]}}`)); err == nil {
		t.Error("плохая запись рядом с хорошей")
	}
	var many []string
	for i := 0; i <= maxIntervals; i++ {
		many = append(many, "["+itoa(int64(i)*10+1)+","+itoa(int64(i)*10+5)+"]")
	}
	if _, err := ParseConfig([]byte(`{"controls":{"device_slowdowns":[{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[` + strings.Join(many, ",") + `]}]}}`)); err == nil {
		t.Error("отрезков больше предела")
	}
	many = many[:maxIntervals]
	if _, err := ParseConfig([]byte(`{"controls":{"device_slowdowns":[{"id":"m","kbps":256,"expires_ms":` + e + `,"intervals_ms":[` + strings.Join(many, ",") + `]}]}}`)); err != nil {
		t.Errorf("ровно предел допустим: %v", err)
	}
}

func TestDeviceSlowdownActiveByServerTime(t *testing.T) {
	c, ft := newCtl(t)
	c.SetConfig(devCfg(t, dev("m", 256, 10*hour, [2]int64{hour, 2 * hour}, [2]int64{3 * hour, 4 * hour})))
	d := c.Decide(tcp("example.com", 443, "org.example.chat"))
	if d.Shaper == nil || d.Shaper.Device == nil {
		t.Fatal("Shaper нужен, даже пока мера не действует")
	}
	if up, _ := d.Shaper.Device(); up != nil {
		t.Fatal("до первого отрезка не действует")
	}
	if c.Snapshot()["device_slowdown_active"] != 0 {
		t.Fatal("gauge 0")
	}
	ft.add(90 * time.Minute) // внутри первого отрезка
	if up, down := d.Shaper.Device(); up == nil || down == nil || up.Kbps != 256 {
		t.Fatal("в отрезке действует")
	}
	if c.Snapshot()["device_slowdown_active"] != 1 {
		t.Fatal("gauge 1")
	}
	ft.add(30 * time.Minute) // ровно конец полуоткрытого отрезка
	if up, _ := d.Shaper.Device(); up != nil {
		t.Fatal("граница ToMs не входит")
	}
	ft.add(time.Hour + 10*time.Minute) // второй отрезок
	if up, _ := d.Shaper.Device(); up == nil {
		t.Fatal("второй отрезок")
	}
	ft.add(2 * time.Hour) // после всех отрезков
	if up, _ := d.Shaper.Device(); up != nil {
		t.Fatal("после отрезков не действует")
	}
}

func TestDeviceSlowdownNotAppliedWithoutServerTimeOrAfterExpiry(t *testing.T) {
	ft := &fakeTime{t: time.Unix(0, 0)}
	c := New(NewTestClock(ft.now), ft.monoMs, nil) // якоря нет: серверное время неизвестно
	c.SetConfig(devCfg(t, dev("m", 256, 10*hour, [2]int64{-hour, 5 * hour})))
	d := c.Decide(tcp("example.com", 443))
	if d.Shaper == nil {
		t.Fatal("Shaper есть")
	}
	if up, _ := d.Shaper.Device(); up != nil {
		t.Fatal("нет серверного времени: не режем")
	}
	c2, ft2 := newCtl(t)
	c2.SetConfig(devCfg(t, dev("m", 256, 2*hour, [2]int64{-hour, 5 * hour}))) // срок раньше конца отрезка
	d2 := c2.Decide(tcp("example.com", 443))
	if up, _ := d2.Shaper.Device(); up == nil {
		t.Fatal("до срока действует")
	}
	ft2.add(2 * time.Hour)
	if up, _ := d2.Shaper.Device(); up != nil {
		t.Fatal("срок меры вышел: не действует, хотя отрезок ещё идёт")
	}
}

func TestDeviceSlowdownSwitchesOnLongLivedConnection(t *testing.T) {
	c, ft := newCtl(t)
	c.SetConfig(devCfg(t, dev("m", 80, 10*hour, [2]int64{hour, 2 * hour})))
	closed := 0
	untrack := c.Track("example.com", nil, func() { closed++ })
	defer untrack()
	d := c.Decide(tcp("example.com", 443))
	s := d.Shaper
	if w := s.Wait(DirDown, 1_000_000); w != 0 {
		t.Fatalf("до отрезка ничто не ограничивает: %v", w)
	}
	ft.add(time.Hour + time.Minute) // то же соединение, граница пройдена
	// 80 кбит/с = 10 000 байт/с; порция вперёд 5000; 20 000 байт дают долг 15 000 байт — около 1,5 с
	w := s.Wait(DirDown, 20_000)
	if w < time.Second || w > 2*time.Second {
		t.Fatalf("внутри отрезка соединение замедлено без переоткрытия: %v", w)
	}
	if c.Stats.DeviceShaped.Load() == 0 || c.Snapshot()["device_shaped"] == 0 {
		t.Fatal("счётчик device_shaped")
	}
	ft.add(time.Hour) // отрезок кончился
	if w := s.Wait(DirDown, 1_000_000); w != 0 {
		t.Fatalf("после отрезка снова без ограничения: %v", w)
	}
	if closed != 0 {
		t.Fatal("границы отрезков не должны закрывать соединения")
	}
}

func TestDeviceSlowdownStrictestKbpsAndBucketReuse(t *testing.T) {
	c, ft := newCtl(t)
	exp := 10 * hour
	c.SetConfig(devCfg(t,
		dev("a", 800, exp, [2]int64{0 + 1, 5 * hour}),
		dev("b", 256, exp, [2]int64{hour, 2 * hour})))
	d := c.Decide(tcp("example.com", 443))
	ft.add(time.Second) // только мера a
	u1, _ := d.Shaper.Device()
	if u1 == nil || u1.Kbps != 800 {
		t.Fatalf("действует a: %+v", u1)
	}
	ft.add(90 * time.Minute) // обе действуют: строже
	u2, dn2 := d.Shaper.Device()
	if u2 == nil || u2.Kbps != 256 || dn2.Kbps != 256 {
		t.Fatalf("строже 256: %+v", u2)
	}
	// SetConfig с тем же лимитом сохраняет ведро
	c.SetConfig(devCfg(t,
		dev("a", 800, exp, [2]int64{0 + 1, 5 * hour}),
		dev("b", 256, exp+hour, [2]int64{hour, 2 * hour})))
	u3, _ := d.Shaper.Device()
	if u3 != u2 {
		t.Fatal("ведро должно сохраниться при том же лимите")
	}
	// лимит поменялся: новое ведро
	c.SetConfig(devCfg(t, dev("a", 128, exp, [2]int64{0 + 1, 5 * hour})))
	u4, _ := d.Shaper.Device()
	if u4 == nil || u4.Kbps != 128 || u4 == u2 {
		t.Fatalf("новое ведро с новым лимитом: %+v", u4)
	}
	// мер больше нет: вёдер нет
	c.SetConfig(mustCfg(t, `{}`))
	if c.dev != nil {
		t.Fatal("вёдра освобождены")
	}
}

// Ведро приложения и ведро устройства: ждём дольше из двух, скорость не выше строгого лимита (не сумма ожиданий).
func TestDeviceAndAppBucketsTakeMaxWait(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"s","package":"org.example.video","mode":"bandwidth","kbps":160,"expires_ms":`+itoa(base+10*hour)+`}],
	 "device_slowdowns":[`+dev("m", 80, 10*hour, [2]int64{-hour, 5 * hour})+`]}}`))
	d := c.Decide(tcp("v.example.net", 443, "org.example.video"))
	// приложение 160 кбит/с = 20 000 Б/с (запас 10 000), устройство 80 кбит/с = 10 000 Б/с (запас 5000)
	d.Shaper.Wait(DirDown, 5000) // выбираем запас устройства
	w := d.Shaper.Wait(DirDown, 10_000)
	// устройство: долг 10 000 при 10 000 Б/с = 1 с; приложение: долг 0 (запас 5000 остался) ... max ~1 с, но не сумма
	if w < 900*time.Millisecond || w > 1100*time.Millisecond {
		t.Fatalf("ожидание max(app, device)=~1с, получено %v", w)
	}
	// только приложение (устройство не действует): ведро устройства не участвует
	c2, _ := newCtl(t)
	c2.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"s","package":"org.example.video","mode":"bandwidth","kbps":160,"expires_ms":`+itoa(base+10*hour)+`}],
	 "device_slowdowns":[`+dev("m", 80, 10*hour, [2]int64{hour, 5 * hour})+`]}}`))
	d2 := c2.Decide(tcp("v.example.net", 443, "org.example.video"))
	if w := d2.Shaper.Wait(DirDown, 10_000); w != 0 {
		t.Fatalf("устройство не действует, запас приложения 10 000: %v", w)
	}
	if c2.Stats.DeviceShaped.Load() != 0 || c2.Stats.Shaped.Load() != 1 {
		t.Fatalf("счётчики: device=%d app=%d", c2.Stats.DeviceShaped.Load(), c2.Stats.Shaped.Load())
	}
}

func TestDeviceOnlyShaperDoesNotCountAppShaped(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(devCfg(t, dev("m", 256, 10*hour, [2]int64{hour, 2 * hour})))
	d := c.Decide(tcp("example.com", 443))
	if d.Shaper == nil || c.Stats.Shaped.Load() != 0 {
		t.Fatalf("vpn_shaped считает замедления приложений: %d", c.Stats.Shaped.Load())
	}
	// локальные адреса не режем
	if d := c.Decide(Conn{Network: "tcp", Dst: ip(10, 0, 0, 1), Port: 80, UID: -1}); d.Shaper != nil {
		t.Fatal("локальная сеть без замедления")
	}
}
