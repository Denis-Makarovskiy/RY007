package xraycore

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
)

// Params — настройки точки входа из подписанной конфигурации (закрытый набор полей, не произвольный JSON Xray:
// приложение не исполняет чужую маршрутизацию). Пустой Address — режим «только меры»: точки входа нет, соединения
// идут напрямую, а меры (блок сайта, окна, скорость, задержка) работают.
type Params struct {
	Address     string `json:"address"`
	Port        int    `json:"port"`
	UserID      string `json:"user_id"`
	SNI         string `json:"sni"`
	PublicKey   string `json:"public_key"`
	ShortID     string `json:"short_id"`
	Fingerprint string `json:"fingerprint"`
	MTU         int    `json:"mtu"`
}

var allowedFingerprints = map[string]bool{"chrome": true, "firefox": true, "safari": true, "ios": true, "android": true, "edge": true, "random": true}

// HasProxy — задана ли точка входа.
func (p *Params) HasProxy() bool { return strings.TrimSpace(p.Address) != "" }

// Validate отклоняет негодные настройки до запуска ядра.
func (p *Params) Validate() error {
	if p.MTU != 0 && (p.MTU < 1280 || p.MTU > 1500) {
		return errors.New("bad_config: mtu")
	}
	if !p.HasProxy() {
		return nil
	}
	if p.Port < 1 || p.Port > 65535 {
		return errors.New("bad_config: port")
	}
	if p.UserID == "" || p.SNI == "" || p.PublicKey == "" {
		return errors.New("bad_config: user/sni/publicKey")
	}
	if p.Fingerprint != "" && !allowedFingerprints[p.Fingerprint] {
		return fmt.Errorf("bad_config: fingerprint %q", p.Fingerprint)
	}
	return nil
}

const (
	tagProxy  = "proxy"
	tagDirect = "direct"
	tagCtl    = "ry007ctl"
)

// buildJSON собирает конфигурацию Xray. Исходящие: proxy (VLESS + Reality + Vision, если есть точка входа), direct
// (freedom) и ry007ctl — заглушка freedom, которую до запуска ядра заменяет наш обработчик (handler.go). Правило
// маршрутизации одно: всё из tun идёт в ry007ctl. Журнал доступа выключен, открытых портов нет, статистика — только байты.
func buildJSON(p *Params) ([]byte, error) {
	if err := p.Validate(); err != nil {
		return nil, err
	}
	fp := p.Fingerprint
	if fp == "" {
		fp = "chrome"
	}
	mtu := p.MTU
	if mtu == 0 {
		mtu = 1400
	}
	var outs []any
	if p.HasProxy() {
		outs = append(outs, map[string]any{
			"tag": tagProxy, "protocol": "vless",
			"settings": map[string]any{"vnext": []any{map[string]any{
				"address": p.Address, "port": p.Port,
				"users": []any{map[string]any{"id": p.UserID, "encryption": "none", "flow": "xtls-rprx-vision"}},
			}}},
			"streamSettings": map[string]any{
				"network": "tcp", "security": "reality",
				"realitySettings": map[string]any{"serverName": p.SNI, "fingerprint": fp, "publicKey": p.PublicKey, "shortId": p.ShortID, "spiderX": ""},
			},
		})
	}
	outs = append(outs,
		map[string]any{"tag": tagDirect, "protocol": "freedom", "settings": map[string]any{}},
		map[string]any{"tag": tagCtl, "protocol": "freedom", "settings": map[string]any{}})
	m := map[string]any{
		"stats":     map[string]any{},
		"policy":    map[string]any{"system": map[string]any{"statsOutboundUplink": true, "statsOutboundDownlink": true}},
		"log":       map[string]any{"loglevel": "warning", "access": "none"},
		"outbounds": outs,
		"routing": map[string]any{"domainStrategy": "AsIs", "rules": []any{
			map[string]any{"type": "field", "inboundTag": []string{"tun-in"}, "outboundTag": tagCtl},
		}},
		"inbounds": []any{map[string]any{
			"tag": "tun-in", "protocol": "tun",
			"settings": map[string]any{"name": "xray0", "MTU": mtu},
			// только http и tls: имя нужно для блока сайта и раздельной маршрутизации; QUIC закрывается правилом, не сниффится
			"sniffing": map[string]any{"enabled": true, "destOverride": []string{"http", "tls"}},
		}},
	}
	return json.Marshal(m)
}
