// Package ctl — чистая логика приложения VPN RY007 (ADR-008): что сделать с каждым соединением, которое видит
// обработчик ядра. Нет ни Xray, ни Android, ни сети: время, имена и приложения приходят аргументами, поэтому всё
// проверяется `go test` без устройства.
package ctl

import (
	"net/netip"
	"strings"
)

// NormalizeName приводит имя из SNI или заголовка Host к виду для сравнения: нижний регистр, без порта, без точки в конце.
// Пустая строка — имени нет (адрес числом, ECH, неразобранный трафик): это «неизвестно», а не «не совпало».
func NormalizeName(s string) string {
	s = strings.ToLower(strings.TrimSpace(s))
	if strings.HasPrefix(s, "[") { // IPv6 в скобках: имени нет
		return ""
	}
	if i := strings.LastIndexByte(s, ':'); i >= 0 && !strings.Contains(s[:i], ":") {
		s = s[:i]
	}
	s = strings.TrimSuffix(s, ".")
	if s == "" || len(s) > 253 {
		return ""
	}
	if _, err := netip.ParseAddr(s); err == nil { // IP-адрес — не имя
		return ""
	}
	for _, label := range strings.Split(s, ".") {
		if label == "" || len(label) > 63 {
			return ""
		}
	}
	return s
}

// NormalizeSuffix проверяет суффикс из политики: минимум две метки (не «com»), без IP и подстановочных знаков.
func NormalizeSuffix(s string) string {
	s = strings.TrimPrefix(NormalizeName(s), "*.")
	if s == "" || !strings.Contains(s, ".") || strings.ContainsAny(s, "*/ ") {
		return ""
	}
	return s
}

// MatchSuffix: имя равно суффиксу или оканчивается на «.суффикс». Сравнение по меткам, не по подстроке:
// «badexample.com» не подходит под «example.com».
func MatchSuffix(name, suffix string) bool {
	if name == "" || suffix == "" {
		return false
	}
	return name == suffix || strings.HasSuffix(name, "."+suffix)
}

func matchAny(name string, suffixes []string) bool {
	for _, s := range suffixes {
		if MatchSuffix(name, s) {
			return true
		}
	}
	return false
}

var localPrefixes = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("172.16.0.0/12"), netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("169.254.0.0/16"), netip.MustParsePrefix("100.64.0.0/10"), netip.MustParsePrefix("127.0.0.0/8"),
	netip.MustParsePrefix("fc00::/7"), netip.MustParsePrefix("fe80::/10"), netip.MustParsePrefix("::1/128"),
}

// IsLocal — адрес назначения в локальной сети, группе или широковещательный: такой трафик всегда напрямую и мерами не режется.
func IsLocal(a netip.Addr) bool {
	a = a.Unmap()
	if !a.IsValid() {
		return false
	}
	if a.IsMulticast() || a == netip.AddrFrom4([4]byte{255, 255, 255, 255}) {
		return true
	}
	for _, p := range localPrefixes {
		if p.Contains(a) {
			return true
		}
	}
	return false
}
