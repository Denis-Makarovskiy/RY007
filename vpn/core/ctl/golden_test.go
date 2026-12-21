package ctl

import (
	"os"
	"testing"
)

// testdata/controls_from_java.json — то, что Java-слой (VpnConfig.goControlsJson) отдаёт ядру для настоящих векторов сервера
// (проверяется тем же файлом в JVM-тесте goControlsMatchGoldenFile). Если форматы разойдутся, упадёт один из двух тестов.
func TestJavaGolden(t *testing.T) {
	data, err := os.ReadFile("testdata/controls_from_java.json")
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := ParseConfig(data)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Split.Mode != SplitList || len(cfg.BlockSites) != 1 || len(cfg.Slowdowns) != 3 {
		t.Fatalf("%+v", cfg)
	}
	modes := map[string]bool{}
	for _, s := range cfg.Slowdowns {
		modes[s.Mode] = true
		if s.Mode == ModeWindows && (s.WindowMs != 30_000 || s.PeriodMs != 300_000) {
			t.Fatalf("окна: %+v", s)
		}
	}
	if !modes[ModeWindows] || !modes[ModeBandwidth] || !modes[ModeLatency] {
		t.Fatal(modes)
	}
}

// testdata/controls_device_slowdown_from_java.json — то же для конфигурации с device_slowdowns (ADR-021): время в мс, отрезки
// парами. Проверяется тем же файлом в JVM-тесте deviceSlowdownControlsMatchGoldenFile.
func TestJavaGoldenDeviceSlowdown(t *testing.T) {
	data, err := os.ReadFile("testdata/controls_device_slowdown_from_java.json")
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := ParseConfig(data)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.DeviceSlowdowns) != 1 || cfg.DeviceSlowdowns[0].Kbps != 256 || len(cfg.DeviceSlowdowns[0].Intervals) != 5 {
		t.Fatalf("%+v", cfg.DeviceSlowdowns)
	}
	iv := cfg.DeviceSlowdowns[0].Intervals[0]
	if iv.ToMs-iv.FromMs != 12*3_600_000 {
		t.Fatalf("ночь 20:00-08:00 длится 12 часов: %+v", iv)
	}
}
