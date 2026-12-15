package ctl

import (
	"fmt"
	"sync"
	"testing"
	"time"
)

// Имена и пакеты выдуманные.

func TestRegisteredDomain(t *testing.T) {
	cases := map[string]string{
		"www.example.com": "example.com", "a.b.example.com": "example.com", "example.com": "example.com",
		"shop.example.co.uk": "example.co.uk", "example.co.uk": "example.co.uk", "co.uk": "?",
		"x.example.com.ru": "example.com.ru", "news.example.com.kz": "example.com.kz",
		"WWW.Example.COM.": "example.com", "localhost": "?", "": "?",
	}
	for in, want := range cases {
		if got := RegisteredDomain(in); got != want {
			t.Errorf("%q: %q, ждали %q", in, got, want)
		}
	}
	if RegisteredDomain(fmt.Sprintf("%d.%d.%d.%d", 203, 0, 113, 7)) != "?" {
		t.Error("адрес числом — не имя")
	}
}

func TestAppOf(t *testing.T) {
	if AppOf(1000, []string{"android"}) != "system" || AppOf(0, nil) != "system" {
		t.Error("системные UID")
	}
	if AppOf(10123, []string{"org.example.zeta", "org.example.alpha"}) != "org.example.alpha" {
		t.Error("первый по алфавиту")
	}
	if AppOf(10123, nil) != "unknown" || AppOf(-1, nil) != "unknown" {
		t.Error("без пакета")
	}
}

func collectCtl(t *testing.T) (*Controller, *fakeTime) {
	c, ft := newCtl(t)
	c.SetCollectDomains(true)
	return c, ft
}

func TestNetCountsAndClosedHourOnly(t *testing.T) {
	c, ft := collectCtl(t)
	a := c.NetOpen(tcp("www.example.com", 443, "org.example.b", "org.example.a"))
	a.Add(DirUp, 100)
	a.Add(DirDown, 900)
	b := c.NetOpen(tcp("cdn.example.com", 443, "org.example.a"))
	b.Add(DirDown, 50)
	c.NetOpen(tcp("", 443, "org.example.a")).Add(DirUp, 7)
	if got := c.TakeNetUsage(); len(got) != 0 {
		t.Fatalf("открытый час не отдаётся: %+v", got)
	}
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got) != 1 {
		t.Fatalf("%+v", got)
	}
	h := got[0]
	if h.Package != "org.example.a" || h.HourStartMs != base || h.BytesUp != 107 || h.BytesDown != 950 || h.Connections != 3 {
		t.Fatalf("%+v", h)
	}
	if len(h.Domains) != 2 || h.Domains[0].Domain != "example.com" || h.Domains[0].Bytes != 1050 || h.Domains[0].Connections != 2 ||
		h.Domains[1].Domain != "?" || h.Domains[1].Bytes != 7 {
		t.Fatalf("%+v", h.Domains)
	}
	if len(c.TakeNetUsage()) != 0 {
		t.Fatal("после выдачи пусто")
	}
}

func TestNetBytesGoToTheirHour(t *testing.T) {
	c, ft := collectCtl(t)
	n := c.NetOpen(tcp("example.org", 443, "org.example.a"))
	n.Add(DirUp, 10)
	ft.add(time.Hour)
	n.Add(DirUp, 20) // тот же долгий соединение, уже следующий час
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got) != 2 || got[0].BytesUp != 10 || got[0].Connections != 1 || got[1].BytesUp != 20 || got[1].Connections != 0 {
		t.Fatalf("%+v", got)
	}
}

func TestNetSystemAndUnknown(t *testing.T) {
	c, ft := collectCtl(t)
	c.NetOpen(Conn{Network: "tcp", Name: "example.net", UID: 1000, Packages: []string{"android"}}).Add(DirDown, 5)
	c.NetOpen(Conn{Network: "tcp", Name: "example.net", UID: -1}).Add(DirDown, 6)
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got) != 2 || got[0].Package != "system" || got[1].Package != "unknown" {
		t.Fatalf("%+v", got)
	}
}

func TestNetDomainsTop20AndOverflowToUnknown(t *testing.T) {
	c, ft := collectCtl(t)
	for i := 0; i < 30; i++ {
		c.NetOpen(tcp(fmt.Sprintf("www.site%02d.example", i), 443, "org.example.a")).Add(DirDown, 100+i)
	}
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got) != 1 || len(got[0].Domains) != NetMaxDomains {
		t.Fatalf("%d", len(got[0].Domains))
	}
	d := got[0].Domains
	if d[0].Domain != "site29.example" || d[0].Bytes != 129 {
		t.Fatalf("крупнейший первым: %+v", d[0])
	}
	last := d[len(d)-1]
	if last.Domain != "?" || last.Connections != 11 { // 30 - 19 именованных
		t.Fatalf("остаток в «?»: %+v", last)
	}
	var sum int64
	for _, x := range d {
		sum += x.Bytes
	}
	if sum != got[0].BytesDown {
		t.Fatalf("байты не теряются: %d != %d", sum, got[0].BytesDown)
	}
}

func TestNetWorkingSetOverflowCounter(t *testing.T) {
	c, ft := collectCtl(t)
	for i := 0; i < netWorkDomains+5; i++ {
		c.NetOpen(tcp(fmt.Sprintf("www.s%03d.example", i), 443, "org.example.a")).Add(DirDown, 1)
	}
	if c.NetOverflow() != 5 {
		t.Fatalf("net_overflow=%d", c.NetOverflow())
	}
	if c.Snapshot()["net_overflow"] != 5 {
		t.Fatal("счётчик в Snapshot")
	}
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got[0].Domains) > NetMaxDomains || got[0].Connections != int64(netWorkDomains+5) {
		t.Fatalf("%d %d", len(got[0].Domains), got[0].Connections)
	}
}

func TestNetAppsOverflow(t *testing.T) {
	c, ft := collectCtl(t)
	for i := 0; i < NetMaxApps+10; i++ {
		c.NetOpen(tcp("example.com", 443, fmt.Sprintf("org.example.app%03d", i))).Add(DirUp, 1)
	}
	if c.NetOverflow() != 10 {
		t.Fatalf("net_overflow=%d", c.NetOverflow())
	}
	ft.add(time.Hour)
	got := c.TakeNetUsage()
	if len(got) != NetMaxApps+1 { // 200 приложений и сводная «unknown»
		t.Fatalf("%d", len(got))
	}
	var unk *HourStat
	for i := range got {
		if got[i].Package == "unknown" {
			unk = &got[i]
		}
	}
	if unk == nil || unk.BytesUp != 10 || unk.Connections != 10 {
		t.Fatalf("%+v", unk)
	}
}

func TestNetKeepsAtMost48ClosedHours(t *testing.T) {
	c, ft := collectCtl(t)
	for i := 0; i < 60; i++ {
		c.NetOpen(tcp("example.com", 443, "org.example.a")).Add(DirUp, 1)
		ft.add(time.Hour)
	}
	got := c.TakeNetUsage()
	if len(got) != NetMaxClosedHours {
		t.Fatalf("%d", len(got))
	}
	if got[0].HourStartMs != base+12*hourMs { // самые старые 12 отброшены
		t.Fatalf("%d", got[0].HourStartMs)
	}
	if c.NetOverflow() < 12 {
		t.Fatalf("net_overflow=%d", c.NetOverflow())
	}
}

func TestNetOffCountsNothing(t *testing.T) {
	c, ft := newCtl(t) // по умолчанию выключено
	n := c.NetOpen(tcp("example.com", 443, "org.example.a"))
	if n != nil {
		t.Fatal("nil при выключенном сборе")
	}
	n.Add(DirUp, 100) // безопасно на nil
	ft.add(time.Hour)
	if len(c.TakeNetUsage()) != 0 {
		t.Fatal("ничего не считается")
	}
	c.SetCollectDomains(true)
	c.NetOpen(tcp("example.com", 443, "org.example.a")).Add(DirUp, 1)
	c.SetCollectDomains(false) // выключение стирает накопленное
	ft.add(time.Hour)
	if len(c.TakeNetUsage()) != 0 {
		t.Fatal("после выключения пусто")
	}
}

func TestNetNoServerTimeIsUnknown(t *testing.T) {
	ft := &fakeTime{t: time.Unix(0, 0)}
	c := New(NewTestClock(ft.now), ft.monoMs, nil) // якоря нет
	c.SetCollectDomains(true)
	if c.NetOpen(tcp("example.com", 443, "org.example.a")) != nil || c.NetNoTime() != 1 {
		t.Fatal("без серверного времени не считаем")
	}
}

func TestNetFlagSurvivesConfigWithoutField(t *testing.T) {
	c, _ := newCtl(t)
	c.SetCollectDomains(true)
	c.SetConfig(mustCfg(t, `{"controls":{"block_sites":[],"slowdowns":[]}}`))
	if c.NetOpen(tcp("example.com", 443, "org.example.a")) == nil {
		t.Fatal("флаг от агента сохраняется при смене конфигурации без поля")
	}
	c.SetConfig(mustCfg(t, `{"collect_domains":false}`))
	if c.NetOpen(tcp("example.com", 443, "org.example.a")) != nil {
		t.Fatal("явное false в конфигурации выключает")
	}
	if !mustCfg(t, `{"collect_domains":true}`).CollectDomains || mustCfg(t, `{}`).CollectDomains {
		t.Fatal("разбор collect_domains, по умолчанию false")
	}
}

func TestNetRaces(t *testing.T) {
	c, ft := collectCtl(t)
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func(g int) {
			defer wg.Done()
			for i := 0; i < 300; i++ {
				n := c.NetOpen(tcp(fmt.Sprintf("h%d.example.com", i%7), 443, fmt.Sprintf("org.example.p%d", g)))
				n.Add(DirUp, 10)
				n.Add(DirDown, 20)
				if i%50 == 0 {
					c.TakeNetUsage()
				}
				if g == 0 && i == 100 {
					c.SetCollectDomains(true)
				}
			}
		}(g)
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; i < 20; i++ {
			c.Snapshot()
			c.SetConfig(mustCfg(t, `{}`))
		}
	}()
	wg.Wait()
	ft.add(time.Hour)
	var total int64
	for _, h := range c.TakeNetUsage() {
		total += h.Connections
	}
	if total != 8*300 {
		t.Fatalf("соединений %d", total)
	}
}
