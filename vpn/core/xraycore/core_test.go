package xraycore

import (
	"bytes"
	"context"
	"encoding/json"
	"reflect"
	"strings"
	"testing"

	xcore "github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/infra/conf/serial"
	xtun "github.com/xtls/xray-core/proxy/tun"

	"ry007.local/vpn/ctl"
)

// Все значения выдуманные: адрес выдуманный (10.x), ключ и UUID — не настоящие.
func fakeParams() *Params {
	return &Params{Address: "10.0.113.10", Port: 443, UserID: "00000000-0000-4000-8000-000000000001", SNI: "example.com",
		PublicKey: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", ShortID: "0123456789abcdef", Fingerprint: "chrome"}
}

func TestValidate(t *testing.T) {
	bad := []Params{{Address: "10.0.113.10", Port: 0}, {Address: "10.0.113.10", Port: 443}, {MTU: 100},
		func() Params { p := *fakeParams(); p.Fingerprint = "weird"; return p }()}
	for i := range bad {
		if bad[i].Validate() == nil {
			t.Errorf("case %d должен отклоняться", i)
		}
	}
	if (&Params{}).Validate() != nil {
		t.Error("пустые параметры = режим «только меры», допустимо")
	}
}

func TestBuildJSONHasNoAccessLogAndOneRule(t *testing.T) {
	for _, p := range []*Params{fakeParams(), {}} {
		js, err := buildJSON(p)
		if err != nil {
			t.Fatal(err)
		}
		var m map[string]any
		if err := json.Unmarshal(js, &m); err != nil {
			t.Fatal(err)
		}
		if m["log"].(map[string]any)["access"] != "none" {
			t.Fatal("журнал доступа должен быть выключен")
		}
		rules := m["routing"].(map[string]any)["rules"].([]any)
		if len(rules) != 1 || rules[0].(map[string]any)["outboundTag"] != tagCtl {
			t.Fatalf("правила: %v", rules)
		}
		hasProxy := strings.Contains(string(js), `"tag":"proxy"`)
		if hasProxy != p.HasProxy() {
			t.Fatal("proxy-выход должен быть ровно тогда, когда есть точка входа")
		}
	}
}

// Ядро собирается из нашей конфигурации, и заглушку ry007ctl можно заменить нашим обработчиком (то, что делает Start).
func TestCoreBuildsAndHandlerSwaps(t *testing.T) {
	for _, p := range []*Params{fakeParams(), {}} {
		js, err := buildJSON(p)
		if err != nil {
			t.Fatal(err)
		}
		// без входа tun: настоящему tun нужен дескриптор устройства, в тесте его нет
		var m map[string]any
		_ = json.Unmarshal(js, &m)
		delete(m, "inbounds")
		js, _ = json.Marshal(m)
		cfg, err := serial.LoadJSONConfig(bytes.NewReader(js))
		if err != nil {
			t.Fatal(err)
		}
		inst, err := xcore.New(cfg)
		if err != nil {
			t.Fatal(err)
		}
		ohm := inst.GetFeature(outbound.ManagerType()).(outbound.Manager)
		ctx := context.Background()
		if err := ohm.RemoveHandler(ctx, tagCtl); err != nil {
			t.Fatal(err)
		}
		if err := ohm.AddHandler(ctx, &ctlHandler{c: control, ohm: ohm, uid: uids}); err != nil {
			t.Fatal(err)
		}
		if h := ohm.GetHandler(tagCtl); h == nil || h.Tag() != tagCtl {
			t.Fatal("обработчик не встал")
		}
		if ohm.GetHandler(tagDirect) == nil {
			t.Fatal("нет direct")
		}
		if (ohm.GetHandler(tagProxy) != nil) != p.HasProxy() {
			t.Fatal("proxy")
		}
		_ = inst.Close()
	}
}

// Закрытие стека tun держится на неэкспортируемом поле tun.Handler.stack (tunstop.go): смена версии Xray должна
// ронять тест здесь, а не оставлять tun открытым на устройстве.
func TestTunHandlerShape(t *testing.T) {
	f, ok := reflect.TypeOf(xtun.Handler{}).FieldByName("stack")
	if !ok {
		t.Fatal("в tun.Handler нет поля stack: closeTunStack надо переписать")
	}
	if _, ok := f.Type.MethodByName("Close"); !ok {
		t.Fatalf("у %v нет Close", f.Type)
	}
}

func TestStartRejectsBadInput(t *testing.T) {
	if err := Start(`{`, 5); err == nil {
		t.Error("битый JSON")
	}
	if err := Start(`{}`, 0); err == nil {
		t.Error("без дескриптора tun")
	}
	if err := Start(`{"address":"10.0.113.10","port":0}`, 5); err == nil {
		t.Error("негодный порт")
	}
	if Running() {
		t.Error("ядро не должно быть запущено")
	}
}

func TestSetControlsRejectsBad(t *testing.T) {
	if err := SetControls(`{"split":{"mode":"x"}}`); err == nil {
		t.Fatal("плохая конфигурация должна отклоняться")
	}
	if err := SetControls(`{}`); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(ControlStats(), `"closed"`) {
		t.Fatal("счётчики")
	}
}

func TestTakeNetUsageJSON(t *testing.T) {
	if TakeNetUsage() != "[]" {
		t.Fatal("пусто — [] (не null)")
	}
	SetCollectDomains(true)
	defer SetCollectDomains(false)
	SetServerTime(1_800_000_000_000)
	n := control.NetOpen(ctl.Conn{Network: "tcp", Name: "www.example.com", UID: 10123, Packages: []string{"org.example.a"}})
	n.Add(ctl.DirUp, 5)
	if TakeNetUsage() != "[]" {
		t.Fatal("открытый час не отдаётся")
	}
	SetCollectDomains(false)
	if TakeNetUsage() != "[]" {
		t.Fatal("выключение стирает накопленное")
	}
}
