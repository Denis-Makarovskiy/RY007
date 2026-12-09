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
