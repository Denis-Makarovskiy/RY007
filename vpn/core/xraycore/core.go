// Package xraycore — обёртка Xray-core для приложения VPN RY007 (ADR-008): туннель VLESS + Reality + Vision и наш
// обработчик соединений (handler.go + пакет ctl). Без правок исходников Xray. Типы на границе — только то, что понимает gomobile.
package xraycore

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"strconv"
	"sync"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	xcore "github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	xstats "github.com/xtls/xray-core/features/stats"
	"github.com/xtls/xray-core/infra/conf/serial"

	// Только то, что нужно клиенту VLESS+Reality(+Vision) и входу tun (список как у Pipidaster, ADR-022 Р11).
	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/dns"
	_ "github.com/xtls/xray-core/app/log"
	_ "github.com/xtls/xray-core/app/policy"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/app/router"
	_ "github.com/xtls/xray-core/app/stats"
	_ "github.com/xtls/xray-core/main/json"
	_ "github.com/xtls/xray-core/proxy/freedom"
	_ "github.com/xtls/xray-core/proxy/tun"
	_ "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/transport/internet/reality"
	_ "github.com/xtls/xray-core/transport/internet/tcp"
	_ "github.com/xtls/xray-core/transport/internet/tls"
	_ "github.com/xtls/xray-core/transport/internet/udp"

	"ry007.local/vpn/ctl"
)

var (
	mu       sync.Mutex
	instance *xcore.Instance
	stopNote string
	clock    = ctl.NewServerClock()
	uids     = newUIDCache()
	control  = ctl.New(clock, func() int64 { return time.Now().UnixMilli() }, time.Sleep)
)

// Version — версия Xray-core, вошедшего в сборку.
func Version() string { return xcore.Version() }

// SetUidResolver передаёт Java-реализацию определения владельца соединения.
func SetUidResolver(r UidResolver) { uids.set(r) }

// SetServerTime — серверное время (мс) из проверенной конфигурации. Часы телефона не читаются; назад время не идёт.
func SetServerTime(ms int64) { clock.SetAnchor(ms) }

// SetControls принимает JSON раздела controls/split (формат ctl.ParseConfig), собранный Java-слоем из проверенного
// подписанного конверта. Ошибка — прежняя конфигурация остаётся. После смены закрываются уже открытые соединения,
// которые новая мера запрещает.
func SetControls(js string) error {
	cfg, err := ctl.ParseConfig([]byte(js))
	if err != nil {
		return err
	}
	control.SetConfig(cfg)
	uids.reset() // пакеты UID могли измениться: сбросить кэш
	return nil
}

// SetServerUp — здоровье точки входа по пробе Java-слоя: false — fail-open, соединения идут напрямую, меры работают.
func SetServerUp(up bool) { control.SetServerUp(up) }

// Sweep закрывает открытые соединения, которые больше нельзя держать (граница окна); возвращает их число.
func Sweep() int { return control.Sweep() }

// NextWindowEdgeMs — ближайшая граница окна связи по серверному времени (мс), 0 — окон нет. Java ставит таймер.
func NextWindowEdgeMs() int64 { return control.NextWindowEdge() }

// NextWindowEdgeInMs — через сколько мс ближайшая граница окна (по серверному времени); -1 — окон нет или время неизвестно.
func NextWindowEdgeInMs() int64 {
	e, now := control.NextWindowEdge(), clock.Now()
	if e == 0 || now == 0 {
		return -1
	}
	return e - now
}

// ControlStats — счётчики решений одним JSON. Только числа: ни имён, ни приложений.
func ControlStats() string {
	b, _ := json.Marshal(control.Snapshot())
	return string(b)
}

// SetCollectDomains включает и выключает учёт сети по приложениям и часам (флаг передаёт агент по своей политике
// device.collect.domains). Выключение стирает накопленное.
func SetCollectDomains(on bool) { control.SetCollectDomains(on) }

// TakeNetUsage отдаёт и удаляет итоги закрытых часов одним JSON-массивом (формат ctl.HourStat); открытый час не
// отдаётся. Пусто или выключено — "[]". Ошибка разбора невозможна, но на случай — тоже "[]".
func TakeNetUsage() string {
	h := control.TakeNetUsage()
	if h == nil {
		h = []ctl.HourStat{}
	}
	b, err := json.Marshal(h)
	if err != nil {
		return "[]"
	}
	return string(b)
}

// Start запускает ядро. paramsJSON — Params; пустой адрес — режим «только меры». tunFd > 0: вход tun читает этот
// дескриптор (создала служба VpnService и остаётся его владельцем, закрывает после Stop).
func Start(paramsJSON string, tunFd int) error {
	var p Params
	if err := json.Unmarshal([]byte(paramsJSON), &p); err != nil {
		return fmt.Errorf("bad_config: %w", err)
	}
	if tunFd <= 0 {
		return errors.New("bad_config: tun_fd")
	}
	js, err := buildJSON(&p)
	if err != nil {
		return err
	}
	mu.Lock()
	defer mu.Unlock()
	if instance != nil {
		return errors.New("already_running")
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(js))
	if err != nil {
		return fmt.Errorf("bad_config: %w", err)
	}
	if err := os.Setenv("xray.tun.fd", strconv.Itoa(tunFd)); err != nil {
		return err
	}
	inst, err := xcore.New(cfg)
	if err != nil {
		return fmt.Errorf("core_new: %w", err)
	}
	// Заменяем заглушку ry007ctl нашим обработчиком до запуска входа: иначе первые соединения получили бы «нет исходящего».
	ohm, _ := inst.GetFeature(outbound.ManagerType()).(outbound.Manager)
	if ohm == nil {
		_ = inst.Close()
		return errors.New("core_new: no_outbound_manager")
	}
	ctx := context.Background()
	if err := ohm.RemoveHandler(ctx, tagCtl); err != nil {
		_ = inst.Close()
		return fmt.Errorf("core_new: %w", err)
	}
	if err := ohm.AddHandler(ctx, &ctlHandler{c: control, ohm: ohm, uid: uids}); err != nil {
		_ = inst.Close()
		return fmt.Errorf("core_new: %w", err)
	}
	control.SetHasProxy(p.HasProxy())
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return fmt.Errorf("core_start: %w", err)
	}
	instance = inst
	return nil
}

// Stop останавливает ядро (гасит стек tun, см. tunstop.go) и закрывает открытые соединения.
func Stop() error {
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return nil
	}
	stopNote = closeTunStack(instance)
	err := instance.Close()
	instance = nil
	return err
}

// StopNote — чем кончилось гашение стека tun: "stack_closed", "no_tun" или причина неудачи.
func StopNote() string { mu.Lock(); defer mu.Unlock(); return stopNote }

func Running() bool { mu.Lock(); defer mu.Unlock(); return instance != nil }

// RxBytes и TxBytes — байты, прошедшие через исходящую точку proxy с момента запуска ядра.
func RxBytes() int64 { return counter("outbound>>>proxy>>>traffic>>>downlink") }
func TxBytes() int64 { return counter("outbound>>>proxy>>>traffic>>>uplink") }

func counter(name string) int64 {
	mu.Lock()
	inst := instance
	mu.Unlock()
	if inst == nil {
		return 0
	}
	m, _ := inst.GetFeature(xstats.ManagerType()).(xstats.Manager)
	if m == nil {
		return 0
	}
	if c := m.GetCounter(name); c != nil {
		return c.Value()
	}
	return 0
}

// Probe — HTTP GET через исходящую точку proxy, минуя tun (core.Dial). Ошибка — сервер недоступен или Reality не прошёл.
func Probe(url string, timeoutSeconds int) (int, error) {
	mu.Lock()
	inst := instance
	mu.Unlock()
	if inst == nil {
		return 0, errors.New("not_running")
	}
	ohm, _ := inst.GetFeature(outbound.ManagerType()).(outbound.Manager)
	if ohm == nil || ohm.GetHandler(tagProxy) == nil {
		return 0, errors.New("no_proxy")
	}
	d := time.Duration(timeoutSeconds) * time.Second
	if d <= 0 {
		d = 8 * time.Second
	}
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			dest, err := xnet.ParseDestination(network + ":" + addr)
			if err != nil {
				return nil, err
			}
			return xcore.Dial(ctx, inst, dest)
		},
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: d, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := client.Get(url)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	return resp.StatusCode, nil
}
