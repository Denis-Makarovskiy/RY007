package ctl

import (
	"net/netip"
	"sort"
	"sync"
	"sync/atomic"
	"time"
)

// Exit — куда направить соединение.
type Exit int

const (
	ExitDirect Exit = iota // из процесса VPN напрямую, адрес телефона
	ExitProxy              // через сервер (VLESS + Reality)
	ExitClose              // оборвать
)

func (e Exit) String() string { return [...]string{"direct", "proxy", "close"}[e] }

// Причины решения: короткие коды [a-z0-9_] для счётчиков. Имена сайтов в причины и журнал не попадают.
const (
	ReasonLocal          = "local"
	ReasonQUIC           = "quic_closed"
	ReasonDoT            = "dot_closed"
	ReasonWindowClosed   = "window_closed"
	ReasonSiteBlocked    = "site_blocked"
	ReasonSiteBlockedDNS = "site_blocked_dns"
	ReasonSplitDirect    = "split_direct"
	ReasonSplitProxy     = "split_proxy"
	ReasonDefault        = "default"
	ReasonServerDown     = "server_down_open"
	ReasonInternalError  = "internal_error_open"
)

// Conn — что известно о новом соединении.
type Conn struct {
	Network  string     // "tcp" | "udp"
	Name     string     // SNI или Host, как есть; пусто — имени нет
	Dst      netip.Addr // адрес, который выбрало приложение
	Port     uint16     // порт назначения
	UID      int        // владелец (Android UID); <0 — не определён
	Packages []string   // пакеты этого UID (Java, PackageManager); пусто — не определены
}

// Decision — решение по соединению.
type Decision struct {
	Exit   Exit
	Reason string
	Shaper *Shaper // nil — без замедления
	// DNSBlock: для UDP/53 нужно разобрать каждый запрос и ответить NXDOMAIN на заблокированные (см. Controller.FilterDNS).
	DNSFilter bool
}

// Counters — счётчики для обратной связи. Только числа: имён и приложений в них нет.
type Counters struct {
	Direct, Proxy, Closed          atomic.Int64
	ClosedSite, ClosedWindow       atomic.Int64
	ClosedQUIC, ClosedDoT          atomic.Int64
	DNSBlocked                     atomic.Int64
	Shaped                         atomic.Int64
	DeviceShaped                   atomic.Int64 // куски данных, прошедшие под действующим device_slowdown (ADR-021)
	UIDUnknown, NameUnknown        atomic.Int64
	ServerDownOpen, InternalErrors atomic.Int64
	Swept                          atomic.Int64
}

// Controller принимает решения. Безопасен для вызова из многих горутин; конфигурацию можно менять на лету.
type Controller struct {
	clock *ServerClock
	mono  func() int64 // монотонные мс (для ведер)
	sleep func(time.Duration)

	serverUp atomic.Bool // здоровье исходящей точки (проба связи); по умолчанию «есть», пока не сказано иное
	hasProxy atomic.Bool // есть ли вообще точка входа (иначе режим «только меры»)

	mu      sync.RWMutex
	cfg     *Config
	buckets map[string]*Bucket // ключ: пакет|up|down
	dev     *deviceShaping     // одна пара вёдер устройства (ADR-021); nil, пока в конфигурации нет device_slowdowns

	reg   registry
	nu    netUsage
	Stats Counters
}

// deviceShaping — общие для всех соединений вёдра замедления всего интернета на текущем лимите kbps.
type deviceShaping struct {
	kbps     int
	up, down *Bucket
}

// New создаёт контроллер. sleep == nil — Shaper не спит (удобно в тестах; в боевой сборке передают time.Sleep).
func New(clock *ServerClock, mono func() int64, sleep func(time.Duration)) *Controller {
	c := &Controller{clock: clock, mono: mono, sleep: sleep, cfg: &Config{CloseQUIC: true, Split: Split{Mode: SplitOff}},
		buckets: map[string]*Bucket{}}
	c.serverUp.Store(true)
	return c
}

func (c *Controller) SetServerUp(up bool)  { c.serverUp.Store(up) }
func (c *Controller) SetHasProxy(has bool) { c.hasProxy.Store(has) }
func (c *Controller) ServerUp() bool       { return c.serverUp.Load() }

// SetConfig подменяет конфигурацию целиком. Ведра остаются у тех приложений, у которых не изменился лимит.
func (c *Controller) SetConfig(cfg *Config) {
	c.mu.Lock()
	nb := map[string]*Bucket{}
	for _, s := range cfg.Slowdowns {
		if s.Mode != ModeBandwidth {
			continue
		}
		for _, d := range []string{"up", "down"} {
			k := s.Package + "|" + d
			if old, ok := c.buckets[k]; ok && old.Kbps == s.Kbps {
				nb[k] = old
			} else if cur, ok := nb[k]; !ok || s.Kbps < cur.Kbps { // у приложения несколько мер — строже
				nb[k] = NewBucket(s.Kbps)
			}
		}
	}
	if !cfg.collectSet && c.cfg != nil { // флаг сбора приходит отдельно от агента: конфигурация без поля его не сбрасывает
		cfg.CollectDomains = c.cfg.CollectDomains
	}
	c.cfg, c.buckets = cfg, nb
	if len(cfg.DeviceSlowdowns) == 0 {
		c.dev = nil // мер нет: вёдра не нужны; иначе пара остаётся, если лимит не менялся (см. deviceBuckets)
	}
	c.mu.Unlock()
	c.Sweep() // новая мера действует и на уже открытые соединения
}

func (c *Controller) config() (*Config, map[string]*Bucket) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.cfg, c.buckets
}

// deviceKbpsAt — самый строгий лимит среди device_slowdowns, действующих в момент nowMs (по серверному времени); 0 — нет.
// Нет серверного времени (nowMs <= 0) — «неизвестно», не режем (как окна связи).
func deviceKbpsAt(cfg *Config, nowMs int64) int {
	if nowMs <= 0 {
		return 0
	}
	best := 0
	for _, d := range cfg.DeviceSlowdowns {
		if d.ExpiresMs <= nowMs || (best != 0 && d.Kbps >= best) {
			continue
		}
		for _, iv := range d.Intervals {
			if iv.FromMs <= nowMs && nowMs < iv.ToMs {
				best = d.Kbps
				break
			}
		}
	}
	return best
}

// hasDeviceSlowdowns: в конфигурации есть неистёкшая мера device_slowdown (действует она сейчас или нет). Неизвестное время
// считаем «есть»: Shaper всё равно спросит время на каждом Wait.
func hasDeviceSlowdowns(cfg *Config, nowMs int64) bool {
	for _, d := range cfg.DeviceSlowdowns {
		if nowMs <= 0 || d.ExpiresMs > nowMs {
			return true
		}
	}
	return false
}

// deviceBuckets — для Shaper на каждом Wait: вёдра устройства, если по серверному времени сейчас действует device_slowdown,
// иначе (nil, nil). Лимит — самый строгий из действующих; пока он тот же, вёдра общие и переживают SetConfig и границы отрезков.
func (c *Controller) deviceBuckets() (up, down *Bucket) {
	cfg, _ := c.config()
	kbps := deviceKbpsAt(cfg, c.clock.Now())
	if kbps == 0 {
		return nil, nil
	}
	c.Stats.DeviceShaped.Add(1)
	c.mu.RLock()
	d := c.dev
	c.mu.RUnlock()
	if d != nil && d.kbps == kbps {
		return d.up, d.down
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.dev == nil || c.dev.kbps != kbps {
		c.dev = &deviceShaping{kbps: kbps, up: NewBucket(kbps), down: NewBucket(kbps)}
	}
	return c.dev.up, c.dev.down
}

// activeFor возвращает действующие замедления приложения (по любому из его пакетов) в момент nowMs.
func activeFor(cfg *Config, pkgs []string, nowMs int64) []Slowdown {
	var out []Slowdown
	for _, s := range cfg.Slowdowns {
		if s.ExpiresMs <= nowMs {
			continue
		}
		for _, p := range pkgs {
			if p == s.Package {
				out = append(out, s)
				break
			}
		}
	}
	return out
}

// windowClosed: у приложения есть действующее окно связи и сейчас оно закрыто. Нет серверного времени — не режем (неизвестно).
func windowClosed(sl []Slowdown, nowMs int64) bool {
	if nowMs <= 0 {
		return false
	}
	for _, s := range sl {
		if s.Mode == ModeWindows && nowMs%s.PeriodMs >= s.WindowMs {
			return true
		}
	}
	return false
}

// NextWindowEdge — ближайшая граница окна для любой действующей меры windows; 0 — границ нет. Нужна, чтобы закрывать
// соединения ровно в момент закрытия окна, а не на минутном тике.
func (c *Controller) NextWindowEdge() int64 {
	now := c.clock.Now()
	cfg, _ := c.config()
	var best int64
	for _, s := range cfg.Slowdowns {
		if s.Mode != ModeWindows || s.ExpiresMs <= now {
			continue
		}
		phase := now % s.PeriodMs
		start := now - phase
		e := start + s.PeriodMs
		if phase < s.WindowMs {
			e = start + s.WindowMs
		}
		if e > s.ExpiresMs {
			e = s.ExpiresMs
		}
		if best == 0 || e < best {
			best = e
		}
	}
	return best
}

// Decide выбирает, что сделать с соединением. Любая паника внутри — fail-open: соединение идёт напрямую, счётчик растёт.
func (c *Controller) Decide(conn Conn) (d Decision) {
	defer func() {
		if r := recover(); r != nil {
			c.Stats.InternalErrors.Add(1)
			d = Decision{Exit: ExitDirect, Reason: ReasonInternalError}
		}
		switch d.Exit {
		case ExitDirect:
			c.Stats.Direct.Add(1)
		case ExitProxy:
			c.Stats.Proxy.Add(1)
		case ExitClose:
			c.Stats.Closed.Add(1)
		}
	}()
	cfg, buckets := c.config()
	now := c.clock.Now()
	name := NormalizeName(conn.Name)

	if IsLocal(conn.Dst) {
		return Decision{Exit: ExitDirect, Reason: ReasonLocal}
	}
	// 1. QUIC закрываем всегда: приложение откатывается на TLS, где имя видно (ClientHello), иначе блок сайта обходится.
	if conn.Network == "udp" && conn.Port == 443 && cfg.CloseQUIC {
		c.Stats.ClosedQUIC.Add(1)
		return Decision{Exit: ExitClose, Reason: ReasonQUIC}
	}
	// 2. Окно связи закрыто.
	sl := activeFor(cfg, conn.Packages, now)
	if len(conn.Packages) == 0 && hasAppMeasures(cfg, now) {
		c.Stats.UIDUnknown.Add(1) // владелец неизвестен: мер приложения не применяем, но честно считаем
	}
	if windowClosed(sl, now) {
		c.Stats.ClosedWindow.Add(1)
		return Decision{Exit: ExitClose, Reason: ReasonWindowClosed}
	}
	// 3. Заблокированный сайт: по имени из SNI/Host.
	if name != "" && c.siteBlocked(cfg, name, now) {
		c.Stats.ClosedSite.Add(1)
		return Decision{Exit: ExitClose, Reason: ReasonSiteBlocked}
	}
	if name == "" && conn.Network == "tcp" && (conn.Port == 443 || conn.Port == 80) && siteBlocksActive(cfg, now) {
		c.Stats.NameUnknown.Add(1) // ECH или адрес числом: имя неизвестно, блок по имени не сработает (ADR-008, риск)
	}
	// 4. DNS-over-TLS при действующем блоке сайта закрываем: клиент вернётся к обычному DNS, который мы видим.
	if conn.Network == "tcp" && conn.Port == 853 && siteBlocksActive(cfg, now) {
		c.Stats.ClosedDoT.Add(1)
		return Decision{Exit: ExitClose, Reason: ReasonDoT}
	}
	// 5. Выход.
	exit, reason := c.pickExit(cfg, conn, name)
	d = Decision{Exit: exit, Reason: reason}
	if conn.Network == "udp" && conn.Port == 53 && siteBlocksActive(cfg, now) {
		d.DNSFilter = true
	}
	// 6. Замедление: bandwidth и latency.
	if len(sl) > 0 {
		d.Shaper = c.shaperFor(sl, buckets, conn.Packages)
		if d.Shaper != nil {
			c.Stats.Shaped.Add(1)
		}
	}
	// 7. Замедление всего интернета (ADR-021): Shaper нужен каждому соединению, пока мера есть в конфигурации, даже если
	// сейчас она не действует: включается и выключается на границе отрезка без обрыва соединений.
	if hasDeviceSlowdowns(cfg, now) {
		if d.Shaper == nil {
			d.Shaper = &Shaper{IdleGap: 300 * time.Millisecond, Mono: c.mono, Sleep: c.sleep}
		}
		d.Shaper.Device = c.deviceBuckets
	}
	return d
}

func (c *Controller) pickExit(cfg *Config, conn Conn, name string) (Exit, string) {
	if !c.hasProxy.Load() {
		return ExitDirect, ReasonDefault // режим «только меры»: точки входа нет
	}
	if !c.serverUp.Load() {
		c.Stats.ServerDownOpen.Add(1)
		return ExitDirect, ReasonServerDown // fail-open: сервер лёг, телефон остаётся с интернетом, меры работают
	}
	if conn.Port == 53 || conn.Port == 853 {
		return ExitProxy, ReasonSplitProxy // DNS всегда через сервер: ответы не подменяет сеть
	}
	if cfg.Split.Mode != SplitList {
		return ExitProxy, ReasonDefault
	}
	if name != "" && matchAny(name, cfg.Split.DirectSuffixes) {
		return ExitDirect, ReasonSplitDirect
	}
	if name != "" && matchAny(name, cfg.Split.VPNSuffixes) {
		return ExitProxy, ReasonSplitProxy
	}
	for _, p := range cfg.Split.VPNCIDRs {
		if p.Contains(conn.Dst.Unmap()) {
			return ExitProxy, ReasonSplitProxy
		}
	}
	return ExitDirect, ReasonSplitDirect
}

func (c *Controller) shaperFor(sl []Slowdown, buckets map[string]*Bucket, pkgs []string) *Shaper {
	var delay time.Duration
	var up, down *Bucket
	for _, s := range sl {
		switch s.Mode {
		case ModeLatency:
			if d := time.Duration(s.DelayMs) * time.Millisecond; d > delay {
				delay = d
			}
		case ModeBandwidth:
			if b := buckets[s.Package+"|up"]; b != nil {
				up = b
			}
			if b := buckets[s.Package+"|down"]; b != nil {
				down = b
			}
		}
	}
	if delay == 0 && up == nil && down == nil {
		return nil
	}
	return &Shaper{Up: up, Down: down, Delay: delay, IdleGap: 300 * time.Millisecond, Mono: c.mono, Sleep: c.sleep}
}

func hasAppMeasures(cfg *Config, now int64) bool {
	for _, s := range cfg.Slowdowns {
		if s.ExpiresMs > now {
			return true
		}
	}
	return false
}

func siteBlocksActive(cfg *Config, now int64) bool {
	for _, b := range cfg.BlockSites {
		if b.ExpiresMs > now {
			return true
		}
	}
	return false
}

func (c *Controller) siteBlocked(cfg *Config, name string, now int64) bool {
	for _, b := range cfg.BlockSites {
		if b.ExpiresMs > now && MatchSuffix(name, b.Suffix) {
			return true
		}
	}
	return false
}

// FilterDNS разбирает UDP-запрос к порту 53. Если имя заблокировано, возвращает готовый ответ NXDOMAIN (reply != nil):
// его нужно вернуть приложению, а запрос в туннель не пускать. Иначе запрос пересылается как есть. Не разобрали —
// пересылаем (fail-open: чужой формат не ломаем).
func (c *Controller) FilterDNS(query []byte) (reply []byte) {
	cfg, _ := c.config()
	now := c.clock.Now()
	name, _, err := DNSQueryName(query)
	if err != nil || name == "" || !c.siteBlocked(cfg, name, now) {
		return nil
	}
	r, err := DNSNXDomain(query)
	if err != nil {
		return nil
	}
	c.Stats.DNSBlocked.Add(1)
	return r
}

// ---- живые соединения: закрыть на границе окна и при появлении блока ----

type liveConn struct {
	name     string
	packages []string
	cancel   func()
}

type registry struct {
	mu   sync.Mutex
	next uint64
	m    map[uint64]*liveConn
}

// Track запоминает открытое соединение; возвращает функцию «забыть» (вызвать по закрытии).
func (c *Controller) Track(name string, packages []string, cancel func()) (untrack func()) {
	c.reg.mu.Lock()
	defer c.reg.mu.Unlock()
	if c.reg.m == nil {
		c.reg.m = map[uint64]*liveConn{}
	}
	c.reg.next++
	id := c.reg.next
	c.reg.m[id] = &liveConn{name: NormalizeName(name), packages: packages, cancel: cancel}
	return func() {
		c.reg.mu.Lock()
		delete(c.reg.m, id)
		c.reg.mu.Unlock()
	}
}

// Sweep закрывает открытые соединения, которые по текущей конфигурации и времени уже нельзя держать: окно закрылось,
// сайт заблокирован. Возвращает число закрытых. Вызывается при смене конфигурации и на границах окон.
func (c *Controller) Sweep() int {
	cfg, _ := c.config()
	now := c.clock.Now()
	c.reg.mu.Lock()
	var kill []*liveConn
	for id, lc := range c.reg.m {
		if windowClosed(activeFor(cfg, lc.packages, now), now) || (lc.name != "" && c.siteBlocked(cfg, lc.name, now)) {
			kill = append(kill, lc)
			delete(c.reg.m, id)
		}
	}
	c.reg.mu.Unlock()
	for _, lc := range kill {
		lc.cancel()
	}
	c.Stats.Swept.Add(int64(len(kill)))
	return len(kill)
}

// Snapshot — счётчики одним картежем для отчёта «раз в час». Без имён и приложений.
func (c *Controller) Snapshot() map[string]int64 {
	s := &c.Stats
	m := map[string]int64{
		"direct": s.Direct.Load(), "proxy": s.Proxy.Load(), "closed": s.Closed.Load(), "closed_site": s.ClosedSite.Load(),
		"closed_window": s.ClosedWindow.Load(), "closed_quic": s.ClosedQUIC.Load(), "closed_dot": s.ClosedDoT.Load(),
		"dns_blocked": s.DNSBlocked.Load(), "shaped": s.Shaped.Load(), "device_shaped": s.DeviceShaped.Load(), "uid_unknown": s.UIDUnknown.Load(),
		"name_unknown": s.NameUnknown.Load(), "server_down_open": s.ServerDownOpen.Load(),
		"internal_errors": s.InternalErrors.Load(), "swept": s.Swept.Load(),
		"net_overflow": c.nu.overflow.Load(), "net_no_time": c.nu.noTime.Load(),
	}
	// device_slowdown_active — не счётчик, а состояние в момент отчёта: 1, если по серверному времени сейчас замедление всего
	// интернета действует (ADR-021). Нет серверного времени — 0 («неизвестно» сервер отличает по отсутствию device_shaped).
	cfg, _ := c.config()
	if deviceKbpsAt(cfg, c.clock.Now()) > 0 {
		m["device_slowdown_active"] = 1
	} else {
		m["device_slowdown_active"] = 0
	}
	return m
}

// SnapshotKeys — стабильный порядок ключей (для тестов и вывода).
func SnapshotKeys(m map[string]int64) []string {
	k := make([]string, 0, len(m))
	for key := range m {
		k = append(k, key)
	}
	sort.Strings(k)
	return k
}
