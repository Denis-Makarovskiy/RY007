package ctl

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"regexp"
)

// Режимы замедления приложения (как в мерах сервера).
const (
	ModeWindows   = "windows"
	ModeBandwidth = "bandwidth"
	ModeLatency   = "latency"
)

// Режимы раздельной маршрутизации. Нет поля — off (всё через сервер, если он есть).
const (
	SplitOff  = "off"
	SplitList = "list"
)

var packageRe = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)

// BlockSite — действующая мера «закрыть сайт» (суффикс имени) до expires_ms по серверному времени.
type BlockSite struct {
	ID        string
	Suffix    string
	ExpiresMs int64
}

// Slowdown — действующая мера «замедлить приложение».
type Slowdown struct {
	ID        string
	Package   string
	Mode      string
	WindowMs  int64
	PeriodMs  int64
	Kbps      int
	DelayMs   int
	ExpiresMs int64
}

// Interval — полуоткрытый отрезок [FromMs, ToMs) в мс по серверному времени.
type Interval struct{ FromMs, ToMs int64 }

// DeviceSlowdown — действующая мера «замедлить весь интернет телефона» (ADR-021): Kbps в отрезках Intervals (серверное
// время), всё это не позже ExpiresMs. Отрезки считает сервер (часовой пояс семьи, летнее время); телефон поясов не знает.
type DeviceSlowdown struct {
	ID        string
	Kbps      int
	ExpiresMs int64
	Intervals []Interval
}

// Split — раздельная маршрутизация: что идёт через сервер, что напрямую.
type Split struct {
	Mode           string
	VPNSuffixes    []string
	VPNCIDRs       []netip.Prefix
	DirectSuffixes []string
}

// Config — всё, что обработчику нужно знать. Собирается Java-слоем из проверенного подписанного конверта.
type Config struct {
	Split      Split
	BlockSites []BlockSite
	Slowdowns  []Slowdown
	// DeviceSlowdowns — замедление всего интернета по расписанию (ADR-021). Нет поля в JSON — пусто (старый сервер).
	DeviceSlowdowns []DeviceSlowdown
	CloseQUIC       bool
	// CollectDomains — сбор сети по приложениям и часам (ADR-017 п. 3), по умолчанию выключен.
	CollectDomains bool
	collectSet     bool // поле было в JSON; нет поля — при смене конфигурации остаётся прежнее значение
}

type rawConfig struct {
	Split struct {
		Mode           string   `json:"mode"`
		VPNSuffixes    []string `json:"vpn_suffixes"`
		VPNCIDRs       []string `json:"vpn_cidrs"`
		DirectSuffixes []string `json:"direct_suffixes"`
	} `json:"split"`
	Controls struct {
		BlockSites []struct {
			ID        string `json:"id"`
			Suffix    string `json:"suffix"`
			ExpiresMs int64  `json:"expires_ms"`
		} `json:"block_sites"`
		Slowdowns []struct {
			ID        string `json:"id"`
			Package   string `json:"package"`
			Mode      string `json:"mode"`
			WindowMs  int64  `json:"window_ms"`
			PeriodMs  int64  `json:"period_ms"`
			Kbps      int    `json:"kbps"`
			DelayMs   int    `json:"delay_ms"`
			ExpiresMs int64  `json:"expires_ms"`
		} `json:"slowdowns"`
		DeviceSlowdowns []struct {
			ID          string     `json:"id"`
			Kbps        int        `json:"kbps"`
			ExpiresMs   int64      `json:"expires_ms"`
			IntervalsMs [][2]int64 `json:"intervals_ms"`
		} `json:"device_slowdowns"`
	} `json:"controls"`
	CloseQUIC      *bool `json:"close_quic"`
	CollectDomains *bool `json:"collect_domains"`
}

const (
	maxItems           = 5000
	maxDeviceSlowdowns = 16 // мер device_slowdown на устройство
	maxIntervals       = 64 // отрезков на меру
	maxKbps            = 1_000_000
	maxDelayMs         = 60_000
	minPeriodMs        = 60_000
	maxPeriodMs        = 3_600_000
	minWindowMs        = 1_000
	defaultQUIC        = true
)

// ParseConfig разбирает JSON и проверяет всё до применения. Непонятная запись не «угадывается»: ошибка, конфигурация не
// принимается целиком (Java-слой оставляет прежнюю и шлёт событие). Список пуст — допустимо.
func ParseConfig(data []byte) (*Config, error) {
	var r rawConfig
	if err := json.Unmarshal(data, &r); err != nil {
		return nil, fmt.Errorf("bad_config: json: %w", err)
	}
	c := &Config{CloseQUIC: defaultQUIC}
	if r.CloseQUIC != nil {
		c.CloseQUIC = *r.CloseQUIC
	}
	if r.CollectDomains != nil {
		c.CollectDomains, c.collectSet = *r.CollectDomains, true
	}
	switch r.Split.Mode {
	case "", SplitOff:
		c.Split.Mode = SplitOff
	case SplitList:
		c.Split.Mode = SplitList
	default:
		return nil, errors.New("bad_config: split.mode")
	}
	if len(r.Split.VPNSuffixes) > maxItems || len(r.Split.VPNCIDRs) > maxItems || len(r.Split.DirectSuffixes) > maxItems ||
		len(r.Controls.BlockSites) > maxItems || len(r.Controls.Slowdowns) > maxItems {
		return nil, errors.New("bad_config: too_many_items")
	}
	for _, s := range r.Split.VPNSuffixes {
		n := NormalizeSuffix(s)
		if n == "" {
			return nil, errors.New("bad_config: split.vpn_suffixes")
		}
		c.Split.VPNSuffixes = append(c.Split.VPNSuffixes, n)
	}
	for _, s := range r.Split.DirectSuffixes {
		n := NormalizeSuffix(s)
		if n == "" {
			return nil, errors.New("bad_config: split.direct_suffixes")
		}
		c.Split.DirectSuffixes = append(c.Split.DirectSuffixes, n)
	}
	for _, s := range r.Split.VPNCIDRs {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			return nil, errors.New("bad_config: split.vpn_cidrs")
		}
		c.Split.VPNCIDRs = append(c.Split.VPNCIDRs, p.Masked())
	}
	for _, b := range r.Controls.BlockSites {
		n := NormalizeSuffix(b.Suffix)
		if n == "" || b.ID == "" || b.ExpiresMs <= 0 {
			return nil, errors.New("bad_config: block_sites")
		}
		c.BlockSites = append(c.BlockSites, BlockSite{ID: b.ID, Suffix: n, ExpiresMs: b.ExpiresMs})
	}
	for _, s := range r.Controls.Slowdowns {
		if !packageRe.MatchString(s.Package) || s.ID == "" || s.ExpiresMs <= 0 {
			return nil, errors.New("bad_config: slowdowns")
		}
		d := Slowdown{ID: s.ID, Package: s.Package, Mode: s.Mode, ExpiresMs: s.ExpiresMs}
		switch s.Mode {
		case ModeWindows:
			if s.WindowMs < minWindowMs || s.PeriodMs < minPeriodMs || s.PeriodMs > maxPeriodMs || s.WindowMs >= s.PeriodMs {
				return nil, errors.New("bad_config: slowdown.windows")
			}
			d.WindowMs, d.PeriodMs = s.WindowMs, s.PeriodMs
		case ModeBandwidth:
			if s.Kbps < 1 || s.Kbps > maxKbps {
				return nil, errors.New("bad_config: slowdown.kbps")
			}
			d.Kbps = s.Kbps
		case ModeLatency:
			if s.DelayMs < 1 || s.DelayMs > maxDelayMs {
				return nil, errors.New("bad_config: slowdown.delay_ms")
			}
			d.DelayMs = s.DelayMs
		default:
			return nil, errors.New("bad_config: slowdown.mode")
		}
		c.Slowdowns = append(c.Slowdowns, d)
	}
	if len(r.Controls.DeviceSlowdowns) > maxDeviceSlowdowns {
		return nil, errors.New("bad_config: device_slowdowns.too_many")
	}
	for _, d := range r.Controls.DeviceSlowdowns {
		if d.ID == "" || d.ExpiresMs <= 0 || d.Kbps < 1 || d.Kbps > maxKbps || len(d.IntervalsMs) == 0 || len(d.IntervalsMs) > maxIntervals {
			return nil, errors.New("bad_config: device_slowdowns")
		}
		out := DeviceSlowdown{ID: d.ID, Kbps: d.Kbps, ExpiresMs: d.ExpiresMs}
		var prevTo int64
		for _, iv := range d.IntervalsMs {
			// от < до, по возрастанию и без наложений: иначе отрезок «угадывать» нельзя
			if iv[0] <= 0 || iv[0] >= iv[1] || iv[0] < prevTo {
				return nil, errors.New("bad_config: device_slowdowns.intervals")
			}
			prevTo = iv[1]
			out.Intervals = append(out.Intervals, Interval{FromMs: iv[0], ToMs: iv[1]})
		}
		c.DeviceSlowdowns = append(c.DeviceSlowdowns, out)
	}
	return c, nil
}
