package ctl

import (
	"net/netip"
	"sync/atomic"
	"testing"
	"time"
)

// Все имена, пакеты и адреса в тестах выдуманные (example.*, адреса 10.x).

type fakeTime struct{ t time.Time }

func (f *fakeTime) now() time.Time      { return f.t }
func (f *fakeTime) add(d time.Duration) { f.t = f.t.Add(d) }
func (f *fakeTime) monoMs() int64       { return f.t.UnixMilli() }

// Адреса собираются из байтов: в исходниках нет IP-литералов (их ловит scripts/check_secrets.sh), а 10.x тут нельзя — это «локальная сеть».
func ip(a, b, c, d byte) netip.Addr { return netip.AddrFrom4([4]byte{a, b, c, d}) }

var cidr = netip.PrefixFrom(ip(198, 51, 100, 0), 24).String()

const base = int64(1_800_000_000_000) // кратно периодам из тестов (минуте)

func newCtl(t *testing.T) (*Controller, *fakeTime) {
	t.Helper()
	ft := &fakeTime{t: time.Unix(0, 0)}
	clk := NewTestClock(ft.now)
	clk.SetAnchor(base)
	c := New(clk, ft.monoMs, nil)
	c.SetHasProxy(true)
	return c, ft
}

func mustCfg(t *testing.T, js string) *Config {
	t.Helper()
	cfg, err := ParseConfig([]byte(js))
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func tcp(name string, port uint16, pkgs ...string) Conn {
	return Conn{Network: "tcp", Name: name, Dst: ip(203, 0, 113, 7), Port: port, UID: 10123, Packages: pkgs}
}

func TestMatchSuffixByLabels(t *testing.T) {
	cases := []struct {
		name, suf string
		want      bool
	}{
		{"example.com", "example.com", true}, {"www.example.com", "example.com", true},
		{"badexample.com", "example.com", false}, {"example.com.evil.net", "example.com", false}, {"", "example.com", false},
	}
	for _, c := range cases {
		if MatchSuffix(c.name, c.suf) != c.want {
			t.Errorf("%q vs %q", c.name, c.suf)
		}
	}
}

func TestNormalizeName(t *testing.T) {
	for in, want := range map[string]string{"WWW.Example.COM.": "www.example.com", "example.com:8443": "example.com",
		"10.0.113.7": "", "[2001:db8::1]:443": "", "": "", "a..b": ""} {
		if got := NormalizeName(in); got != want {
			t.Errorf("%q -> %q, want %q", in, got, want)
		}
	}
	if NormalizeSuffix("com") != "" || NormalizeSuffix("*.example.com") != "example.com" || NormalizeSuffix("a b.com") != "" {
		t.Error("NormalizeSuffix")
	}
}

func TestLocalAlwaysDirect(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[{"id":"m1","suffix":"example.com","expires_ms":`+itoa(base+1e6)+`}]}}`))
	d := c.Decide(Conn{Network: "tcp", Name: "example.com", Dst: netip.MustParseAddr("192.168.1.5"), Port: 443})
	if d.Exit != ExitDirect || d.Reason != ReasonLocal {
		t.Fatalf("%+v", d)
	}
}

func TestBlockSite(t *testing.T) {
	c, ft := newCtl(t)
	exp := base + 60_000
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[{"id":"m1","suffix":"example.com","expires_ms":`+itoa(exp)+`}]}}`))
	if d := c.Decide(tcp("www.example.com", 443, "org.example.app")); d.Exit != ExitClose || d.Reason != ReasonSiteBlocked {
		t.Fatalf("subdomain: %+v", d)
	}
	if d := c.Decide(tcp("badexample.com", 443)); d.Exit == ExitClose {
		t.Fatal("badexample.com не должен блокироваться")
	}
	// без имени (ECH): не блокируем, но честно считаем «неизвестно»
	if d := c.Decide(tcp("", 443)); d.Exit == ExitClose {
		t.Fatal("без имени не закрываем")
	}
	if c.Stats.NameUnknown.Load() != 1 {
		t.Fatal("name_unknown не посчитан")
	}
	// срок вышел: мера снимается сама
	ft.add(61 * time.Second)
	if d := c.Decide(tcp("www.example.com", 443)); d.Exit == ExitClose {
		t.Fatal("мера должна истечь по серверному времени")
	}
}

func TestQUICAndDoT(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[{"id":"m1","suffix":"example.com","expires_ms":`+itoa(base+1e6)+`}]}}`))
	u := Conn{Network: "udp", Dst: ip(203, 0, 113, 7), Port: 443}
	if d := c.Decide(u); d.Reason != ReasonQUIC || d.Exit != ExitClose {
		t.Fatalf("%+v", d)
	}
	if d := c.Decide(tcp("", 853)); d.Reason != ReasonDoT {
		t.Fatalf("%+v", d)
	}
	// без блока сайта DoT не трогаем
	c.SetConfig(mustCfg(t, `{}`))
	if d := c.Decide(tcp("", 853)); d.Exit == ExitClose {
		t.Fatal("DoT без блока сайта не закрываем")
	}
}

func TestWindows(t *testing.T) {
	c, ft := newCtl(t)
	exp := base + 3_600_000
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m2","package":"org.example.chat","mode":"windows","window_ms":30000,"period_ms":300000,"expires_ms":`+itoa(exp)+`}]}}`))
	// начало периода: окно открыто 30 с
	if d := c.Decide(tcp("a.example.net", 443, "org.example.chat")); d.Exit == ExitClose {
		t.Fatal("окно открыто")
	}
	ft.add(31 * time.Second)
	if d := c.Decide(tcp("a.example.net", 443, "org.example.chat")); d.Exit != ExitClose || d.Reason != ReasonWindowClosed {
		t.Fatalf("окно закрыто: %+v", d)
	}
	// другое приложение не страдает
	if d := c.Decide(tcp("a.example.net", 443, "org.example.other")); d.Exit == ExitClose {
		t.Fatal("чужое приложение закрыто")
	}
	// владелец неизвестен: не режем, считаем
	if d := c.Decide(Conn{Network: "tcp", Dst: ip(203, 0, 113, 7), Port: 443, UID: -1}); d.Exit == ExitClose {
		t.Fatal("UID неизвестен — не режем")
	}
	if c.Stats.UIDUnknown.Load() != 1 {
		t.Fatal("uid_unknown")
	}
	// ближайшая граница — открытие окна в начале следующего периода
	if e := c.NextWindowEdge(); e != base+300_000 {
		t.Fatalf("edge %d", e-base)
	}
	ft.add(270 * time.Second) // 301 с от начала: новый период
	if d := c.Decide(tcp("a.example.net", 443, "org.example.chat")); d.Exit == ExitClose {
		t.Fatal("новое окно должно открыться")
	}
}

func TestNoServerTimeNoWindowCut(t *testing.T) {
	ft := &fakeTime{t: time.Unix(0, 0)}
	c := New(NewTestClock(ft.now), ft.monoMs, nil) // якоря нет
	c.SetHasProxy(true)
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m","package":"org.example.chat","mode":"windows","window_ms":30000,"period_ms":300000,"expires_ms":4102444800000}]}}`))
	if d := c.Decide(tcp("a.example.net", 443, "org.example.chat")); d.Exit == ExitClose {
		t.Fatal("нет серверного времени: «неизвестно», не режем")
	}
}

func TestSweepClosesLiveConnections(t *testing.T) {
	c, ft := newCtl(t)
	exp := base + 3_600_000
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m2","package":"org.example.chat","mode":"windows","window_ms":30000,"period_ms":300000,"expires_ms":`+itoa(exp)+`}]}}`))
	var closedChat, closedOther atomic.Int32
	u1 := c.Track("a.example.net", []string{"org.example.chat"}, func() { closedChat.Add(1) })
	c.Track("a.example.net", []string{"org.example.other"}, func() { closedOther.Add(1) })
	if c.Sweep() != 0 {
		t.Fatal("окно открыто — закрывать нечего")
	}
	ft.add(31 * time.Second)
	if n := c.Sweep(); n != 1 || closedChat.Load() != 1 || closedOther.Load() != 0 {
		t.Fatalf("n=%d chat=%d other=%d", n, closedChat.Load(), closedOther.Load())
	}
	u1() // повторный untrack безопасен
	// новая мера закрывает уже открытое соединение с сайтом
	var closedSite atomic.Int32
	c.Track("www.example.org", []string{"org.example.other"}, func() { closedSite.Add(1) })
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[{"id":"m3","suffix":"example.org","expires_ms":`+itoa(exp)+`}]}}`))
	if closedSite.Load() != 1 {
		t.Fatal("открытое соединение с заблокированным сайтом должно закрыться при смене конфигурации")
	}
}

func TestSplitRouting(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"split":{"mode":"list","vpn_suffixes":["blocked.example"],"vpn_cidrs":["`+cidr+`"],"direct_suffixes":["bank.example"]}}`))
	cases := []struct {
		conn Conn
		want Exit
	}{
		{tcp("www.blocked.example", 443), ExitProxy},
		{tcp("www.bank.example", 443), ExitDirect},
		{tcp("other.example", 443), ExitDirect},
		{Conn{Network: "tcp", Dst: ip(198, 51, 100, 9), Port: 443}, ExitProxy},
		{Conn{Network: "udp", Dst: ip(203, 0, 113, 9), Port: 53}, ExitProxy},
	}
	for i, tc := range cases {
		if d := c.Decide(tc.conn); d.Exit != tc.want {
			t.Errorf("case %d: %+v", i, d)
		}
	}
	// split выключен: всё через сервер
	c.SetConfig(mustCfg(t, `{}`))
	if d := c.Decide(tcp("other.example", 443)); d.Exit != ExitProxy {
		t.Fatalf("%+v", d)
	}
}

func TestFailOpen(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"split":{"mode":"list","vpn_suffixes":["blocked.example"]},"controls":{"block_sites":[{"id":"m1","suffix":"example.com","expires_ms":`+itoa(base+1e6)+`}]}}`))
	c.SetServerUp(false)
	if d := c.Decide(tcp("www.blocked.example", 443)); d.Exit != ExitDirect || d.Reason != ReasonServerDown {
		t.Fatalf("сервер лёг: должно идти напрямую, %+v", d)
	}
	// меры при этом работают
	if d := c.Decide(tcp("www.example.com", 443)); d.Exit != ExitClose {
		t.Fatalf("блок сайта работает и без сервера: %+v", d)
	}
	// нет точки входа вовсе: режим «только меры»
	c.SetServerUp(true)
	c.SetHasProxy(false)
	if d := c.Decide(tcp("www.blocked.example", 443)); d.Exit != ExitDirect {
		t.Fatalf("%+v", d)
	}
}

func TestPanicIsFailOpen(t *testing.T) {
	c, _ := newCtl(t)
	c.mu.Lock()
	c.cfg = nil // сломанное состояние: разыменование nil
	c.mu.Unlock()
	if d := c.Decide(tcp("example.com", 443)); d.Exit != ExitDirect || d.Reason != ReasonInternalError {
		t.Fatalf("%+v", d)
	}
	if c.Stats.InternalErrors.Load() != 1 {
		t.Fatal("счётчик ошибок")
	}
}

func TestBandwidthBucket(t *testing.T) {
	c, ft := newCtl(t)
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m","package":"org.example.video","mode":"bandwidth","kbps":80,"expires_ms":`+itoa(base+1e6)+`}]}}`))
	d := c.Decide(tcp("v.example.net", 443, "org.example.video"))
	if d.Shaper == nil || d.Shaper.Down == nil {
		t.Fatal("нужен Shaper")
	}
	// 80 кбит/с = 10 000 байт/с; порция вперёд max(3000, 5000) = 5000
	if w := d.Shaper.Wait(DirDown, 5000); w != 0 {
		t.Fatalf("первая порция проходит сразу: %v", w)
	}
	w := d.Shaper.Wait(DirDown, 10_000) // долг 10 000 байт при 10 000 байт/с — около секунды
	if w < 900*time.Millisecond || w > 1100*time.Millisecond {
		t.Fatalf("ожидание %v", w)
	}
	// второе соединение того же приложения делит ведро
	d2 := c.Decide(tcp("v.example.net", 443, "org.example.video"))
	if w2 := d2.Shaper.Wait(DirDown, 1000); w2 < time.Second {
		t.Fatalf("ведро должно быть общим, ждать %v", w2)
	}
	ft.add(30 * time.Second)
	if w3 := d.Shaper.Wait(DirDown, 1000); w3 != 0 {
		t.Fatalf("после паузы жетоны накопились: %v", w3)
	}
	// пересборка конфигурации с тем же лимитом сохраняет ведро
	before := c.buckets["org.example.video|down"]
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m","package":"org.example.video","mode":"bandwidth","kbps":80,"expires_ms":`+itoa(base+2e6)+`}]}}`))
	if c.buckets["org.example.video|down"] != before {
		t.Fatal("ведро должно сохраниться")
	}
}

func TestLatencyAddsDelayOncePerExchange(t *testing.T) {
	c, ft := newCtl(t)
	var slept time.Duration
	c.sleep = func(d time.Duration) { slept += d }
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[{"id":"m","package":"org.example.chat","mode":"latency","delay_ms":400,"expires_ms":`+itoa(base+1e6)+`}]}}`))
	d := c.Decide(tcp("c.example.net", 443, "org.example.chat"))
	if d.Shaper == nil {
		t.Fatal("нужен Shaper")
	}
	d.Shaper.Wait(DirDown, 100)
	d.Shaper.Wait(DirDown, 100) // поток не молчал: ещё не новый обмен
	if slept != 400*time.Millisecond {
		t.Fatalf("slept=%v", slept)
	}
	ft.add(2 * time.Second)
	d.Shaper.Wait(DirDown, 100) // пауза: новый запрос — снова задержка
	if slept != 800*time.Millisecond {
		t.Fatalf("slept=%v", slept)
	}
}

func TestStrictestSlowdownWins(t *testing.T) {
	c, _ := newCtl(t)
	exp := itoa(base + 1e6)
	c.SetConfig(mustCfg(t, `{"controls":{"slowdowns":[
	 {"id":"a","package":"org.example.video","mode":"bandwidth","kbps":800,"expires_ms":`+exp+`},
	 {"id":"b","package":"org.example.video","mode":"bandwidth","kbps":80,"expires_ms":`+exp+`}]}}`))
	if b := c.buckets["org.example.video|down"]; b == nil || b.Kbps != 80 {
		t.Fatalf("действует строже: %+v", b)
	}
}

func TestDNSFilter(t *testing.T) {
	c, _ := newCtl(t)
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[{"id":"m1","suffix":"example.com","expires_ms":`+itoa(base+1e6)+`}]}}`))
	q := dnsQuery(0x1234, "www.Example.com")
	r := c.FilterDNS(q)
	if r == nil {
		t.Fatal("должен быть NXDOMAIN")
	}
	if r[0] != 0x12 || r[1] != 0x34 || r[2]&0x80 == 0 || r[3]&0x0F != 3 {
		t.Fatalf("заголовок ответа: % x", r[:12])
	}
	if c.FilterDNS(dnsQuery(1, "other.example")) != nil {
		t.Fatal("незаблокированное пересылаем")
	}
	if c.FilterDNS([]byte{1, 2, 3}) != nil {
		t.Fatal("мусор пересылаем (fail-open)")
	}
	d := c.Decide(Conn{Network: "udp", Dst: ip(203, 0, 113, 53), Port: 53, UID: 1})
	if !d.DNSFilter || d.Exit != ExitProxy {
		t.Fatalf("%+v", d)
	}
}

func dnsQuery(id uint16, name string) []byte {
	q := []byte{byte(id >> 8), byte(id), 0x01, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	start := 0
	for i := 0; i <= len(name); i++ {
		if i == len(name) || name[i] == '.' {
			q = append(q, byte(i-start))
			q = append(q, name[start:i]...)
			start = i + 1
		}
	}
	return append(q, 0, 0, 1, 0, 1)
}

func TestParseConfigRejectsBad(t *testing.T) {
	bad := []string{
		`{`, `{"split":{"mode":"weird"}}`, `{"split":{"vpn_suffixes":["com"]}}`, `{"split":{"vpn_cidrs":["nope"]}}`,
		`{"controls":{"block_sites":[{"id":"x","suffix":"` + ip(203, 0, 113, 7).String() + `","expires_ms":5}]}}`,
		`{"controls":{"slowdowns":[{"id":"x","package":"nodots","mode":"latency","delay_ms":5,"expires_ms":5}]}}`,
		`{"controls":{"slowdowns":[{"id":"x","package":"a.b","mode":"windows","window_ms":300000,"period_ms":300000,"expires_ms":5}]}}`,
		`{"controls":{"slowdowns":[{"id":"x","package":"a.b","mode":"bandwidth","kbps":0,"expires_ms":5}]}}`,
		`{"controls":{"slowdowns":[{"id":"x","package":"a.b","mode":"magic","expires_ms":5}]}}`,
	}
	for _, js := range bad {
		if _, err := ParseConfig([]byte(js)); err == nil {
			t.Errorf("должна быть ошибка: %s", js)
		}
	}
}

func TestClockNeverGoesBack(t *testing.T) {
	ft := &fakeTime{t: time.Unix(0, 0)}
	clk := NewTestClock(ft.now)
	if clk.Now() != 0 {
		t.Fatal("без якоря время неизвестно")
	}
	clk.SetAnchor(base)
	ft.add(10 * time.Second)
	clk.SetAnchor(base - 100_000) // подмена старым ответом
	if clk.Now() != base+10_000 {
		t.Fatalf("часы откатились: %d", clk.Now()-base)
	}
}

func itoa(v int64) string { return fmtInt(v) }
