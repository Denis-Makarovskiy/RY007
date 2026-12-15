package ctl

import (
	"sort"
	"strings"
	"sync"
	"sync/atomic"
)

// Сбор сетевого использования по приложениям и часам (ADR-017 п. 3). Включается флагом collect_domains; выключено —
// ничего не считается и не хранится. Хранятся только числа, имя приложения (пакет) и зарегистрированный домен:
// без путей, адресов страниц и содержимого.

const (
	NetMaxApps        = 200 // приложений на час; лишние сводятся в "unknown"
	NetMaxDomains     = 20  // доменов в итоге по приложению за час (включая "?")
	netWorkDomains    = 60  // рабочий предел доменов на приложение, пока идёт час (потом отбираем 20 крупнейших)
	NetMaxClosedHours = 48  // закрытых часов в памяти
	hourMs            = int64(3_600_000)
	UnknownDomain     = "?"
	AppSystem         = "system"
	AppUnknown        = "unknown"
	firstAppUID       = 10000
)

// DomainStat — трафик приложения к одному зарегистрированному домену за час.
type DomainStat struct {
	Domain      string `json:"domain"`
	Bytes       int64  `json:"bytes"`
	Connections int64  `json:"connections"`
}

// HourStat — итог по приложению за закрытый час (по серверному времени). Домены по убыванию байтов.
type HourStat struct {
	HourStartMs int64        `json:"hour_start_ms"`
	Package     string       `json:"package"`
	BytesUp     int64        `json:"bytes_up"`
	BytesDown   int64        `json:"bytes_down"`
	Connections int64        `json:"connections"`
	Domains     []DomainStat `json:"domains"`
}

// Двухуровневые зоны, у которых зарегистрированный домен — три метки. RY007-ASSUMPTION: список из общих знаний,
// пакета publicsuffix в go.mod нет (ctl без зависимостей, ADR-008); неполный список даёт грубее сведение
// («x.co.zz» станет «co.zz»), но не ошибку и не потерю байтов.
var twoLevelZones = map[string]bool{
	"co.uk": true, "org.uk": true, "ac.uk": true, "gov.uk": true, "me.uk": true,
	"com.ru": true, "net.ru": true, "org.ru": true,
	"com.kz": true, "org.kz": true, "net.kz": true, "edu.kz": true, "gov.kz": true,
	"com.ua": true, "org.ua": true, "com.by": true, "com.tr": true, "com.br": true, "com.au": true, "net.au": true,
	"org.au": true, "co.jp": true, "co.kr": true, "co.in": true, "co.za": true, "co.nz": true, "com.cn": true,
	"com.mx": true, "com.ar": true, "com.hk": true, "com.sg": true, "com.tw": true,
}

// RegisteredDomain сводит имя к зарегистрированному домену; пустое или неразборчивое имя — "?".
func RegisteredDomain(name string) string {
	n := NormalizeName(name)
	if n == "" {
		return UnknownDomain
	}
	labels := strings.Split(n, ".")
	if len(labels) < 2 {
		return UnknownDomain
	}
	last2 := strings.Join(labels[len(labels)-2:], ".")
	if twoLevelZones[last2] {
		if len(labels) < 3 {
			return UnknownDomain // сама зона («co.uk»), не домен
		}
		return strings.Join(labels[len(labels)-3:], ".")
	}
	return last2
}

// AppOf — приложение владельца соединения: системные UID (<10000) — "system"; иначе первый пакет по алфавиту;
// нет пакета — "unknown".
func AppOf(uid int, pkgs []string) string {
	if uid >= 0 && uid < firstAppUID {
		return AppSystem
	}
	best := ""
	for _, p := range pkgs {
		if p != "" && (best == "" || p < best) {
			best = p
		}
	}
	if best == "" {
		return AppUnknown
	}
	return best
}

type domAcc struct{ bytes, conns int64 }

type appAcc struct {
	up, down, conns int64
	domains         map[string]*domAcc
}

type hourAcc struct {
	apps map[string]*appAcc
}

type netUsage struct {
	mu       sync.Mutex
	hours    map[int64]*hourAcc
	overflow atomic.Int64
	noTime   atomic.Int64
}

// NetConn — учёт одного соединения: приложение и домен определены при открытии, байты добавляются по мере передачи.
// nil-значение безопасно (сбор выключен).
type NetConn struct {
	c      *Controller
	app    string
	domain string
}

// NetOpen открывает учёт соединения и считает его (число соединений в часе открытия). nil — сбор выключен или нет
// серверного времени: тогда ничего не считается.
func (c *Controller) NetOpen(conn Conn) *NetConn {
	if !c.collectDomains() {
		return nil
	}
	now := c.clock.Now()
	if now <= 0 {
		c.nu.noTime.Add(1) // «неизвестно»: без серверного времени час не определить, часы телефона не читаем
		return nil
	}
	nc := &NetConn{c: c, app: AppOf(conn.UID, conn.Packages), domain: RegisteredDomain(conn.Name)}
	c.nu.add(now, nc.app, nc.domain, 0, 0, 1)
	return nc
}

// Add учитывает n байт в направлении dir (DirUp: приложение -> сеть, DirDown: сеть -> приложение). Безопасно на nil.
func (n *NetConn) Add(dir, bytes int) {
	if n == nil || bytes <= 0 {
		return
	}
	if !n.c.collectDomains() { // выключили на лету: новое не копим
		return
	}
	now := n.c.clock.Now()
	if now <= 0 {
		return
	}
	var up, down int64
	if dir == DirDown {
		down = int64(bytes)
	} else {
		up = int64(bytes)
	}
	n.c.nu.add(now, n.app, n.domain, up, down, 0)
}

func (u *netUsage) add(now int64, app, domain string, up, down, conns int64) {
	hs := now - now%hourMs
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.hours == nil {
		u.hours = map[int64]*hourAcc{}
	}
	h := u.hours[hs]
	if h == nil {
		h = &hourAcc{apps: map[string]*appAcc{}}
		u.hours[hs] = h
		u.trimLocked(hs)
	}
	a := h.apps[app]
	if a == nil {
		if len(h.apps) >= NetMaxApps && app != AppUnknown {
			if conns > 0 {
				u.overflow.Add(1) // лишнее приложение: в "unknown" (оно всегда допустимо); считаем по соединениям
			}
			app, domain = AppUnknown, UnknownDomain
			a = h.apps[app]
		}
		if a == nil {
			a = &appAcc{domains: map[string]*domAcc{}}
			h.apps[app] = a
		}
	}
	a.up += up
	a.down += down
	a.conns += conns
	d := a.domains[domain]
	if d == nil {
		if len(a.domains) >= netWorkDomains && domain != UnknownDomain {
			if conns > 0 {
				u.overflow.Add(1) // слишком много разных доменов у одного приложения: в "?"; считаем по соединениям
			}
			domain = UnknownDomain
			d = a.domains[domain]
		}
		if d == nil {
			d = &domAcc{}
			a.domains[domain] = d
		}
	}
	d.bytes += up + down
	d.conns += conns
}

// trimLocked оставляет не больше NetMaxClosedHours закрытых часов (старейшие отбрасываются, счётчик растёт).
func (u *netUsage) trimLocked(openHour int64) {
	var closed []int64
	for h := range u.hours {
		if h < openHour {
			closed = append(closed, h)
		}
	}
	if len(closed) <= NetMaxClosedHours {
		return
	}
	sort.Slice(closed, func(i, j int) bool { return closed[i] < closed[j] })
	for _, h := range closed[:len(closed)-NetMaxClosedHours] {
		delete(u.hours, h)
		u.overflow.Add(1)
	}
}

// topDomains отбирает не больше NetMaxDomains записей: крупнейшие по байтам; остальные сводятся в "?".
func topDomains(m map[string]*domAcc) []DomainStat {
	var named []DomainStat
	var rest domAcc
	for k, v := range m {
		if k == UnknownDomain {
			rest.bytes += v.bytes
			rest.conns += v.conns
			continue
		}
		named = append(named, DomainStat{Domain: k, Bytes: v.bytes, Connections: v.conns})
	}
	sort.Slice(named, func(i, j int) bool {
		if named[i].Bytes != named[j].Bytes {
			return named[i].Bytes > named[j].Bytes
		}
		return named[i].Domain < named[j].Domain
	})
	keep := NetMaxDomains
	if len(named) > NetMaxDomains || rest.bytes > 0 || rest.conns > 0 {
		keep = NetMaxDomains - 1 // место под "?"
	}
	if len(named) > keep {
		for _, d := range named[keep:] {
			rest.bytes += d.Bytes
			rest.conns += d.Connections
		}
		named = named[:keep]
	}
	if rest.bytes > 0 || rest.conns > 0 {
		named = append(named, DomainStat{Domain: UnknownDomain, Bytes: rest.bytes, Connections: rest.conns})
	}
	return named
}

// TakeNetUsage отдаёт и удаляет итоги закрытых часов (открытый час не отдаётся). Порядок: час, затем пакет.
// Нет серверного времени — пусто (час не определить).
func (c *Controller) TakeNetUsage() []HourStat {
	now := c.clock.Now()
	if now <= 0 {
		return nil
	}
	open := now - now%hourMs
	u := &c.nu
	u.mu.Lock()
	defer u.mu.Unlock()
	u.trimLocked(open)
	var hs []int64
	for h := range u.hours {
		if h < open {
			hs = append(hs, h)
		}
	}
	sort.Slice(hs, func(i, j int) bool { return hs[i] < hs[j] })
	var out []HourStat
	for _, h := range hs {
		var pk []string
		for p := range u.hours[h].apps {
			pk = append(pk, p)
		}
		sort.Strings(pk)
		for _, p := range pk {
			a := u.hours[h].apps[p]
			out = append(out, HourStat{HourStartMs: h, Package: p, BytesUp: a.up, BytesDown: a.down, Connections: a.conns,
				Domains: topDomains(a.domains)})
		}
		delete(u.hours, h)
	}
	return out
}

// NetOverflow — сколько раз пришлось свести лишнее (приложения, домены, старые часы) с запуска. NetNoTime — сколько
// соединений не учтено из-за отсутствия серверного времени.
func (c *Controller) NetOverflow() int64 { return c.nu.overflow.Load() }
func (c *Controller) NetNoTime() int64   { return c.nu.noTime.Load() }

// SetCollectDomains включает и выключает сбор на лету (флаг передаёт агент). Выключение стирает накопленное.
func (c *Controller) SetCollectDomains(on bool) {
	c.mu.Lock()
	cp := *c.cfg
	cp.CollectDomains = on
	c.cfg = &cp
	c.mu.Unlock()
	if !on {
		c.nu.mu.Lock()
		c.nu.hours = nil
		c.nu.mu.Unlock()
	}
}

func (c *Controller) collectDomains() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.cfg.CollectDomains
}
