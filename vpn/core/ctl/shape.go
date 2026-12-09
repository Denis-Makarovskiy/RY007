package ctl

import (
	"sync"
	"time"
)

// Bucket — ведро жетонов-байтов для режима bandwidth. Reserve не отбрасывает, а говорит, сколько ждать, чтобы средняя
// скорость не превысила заданную. Одно ведро на приложение и направление: все соединения приложения делят канал.
type Bucket struct {
	mu         sync.Mutex
	bytesPerMs float64
	burst      float64
	tokens     float64
	last       int64
	started    bool
	Kbps       int
}

func NewBucket(kbps int) *Bucket {
	rate := float64(kbps) * 125 // кбит/с -> байт/с
	burst := rate / 2
	if burst < 3000 {
		burst = 3000
	}
	return &Bucket{bytesPerMs: rate / 1000, burst: burst, tokens: burst, Kbps: kbps}
}

// Reserve занимает n байт в момент nowMs (монотонные мс) и возвращает, сколько мс ждать (0 — сразу).
func (b *Bucket) Reserve(nowMs int64, n int) time.Duration {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.started {
		b.started, b.last = true, nowMs
	}
	if el := nowMs - b.last; el > 0 {
		b.tokens += float64(el) * b.bytesPerMs
		if b.tokens > b.burst {
			b.tokens = b.burst
		}
		b.last = nowMs
	}
	b.tokens -= float64(n)
	if b.tokens >= 0 {
		return 0
	}
	return time.Duration(-b.tokens/b.bytesPerMs*float64(time.Millisecond)) + 1
}

// Shaper — то, что обработчик применяет к данным одного соединения: задержка ответа (latency) и лимит скорости
// (bandwidth). Один Shaper на соединение; ведра общие для приложения.
type Shaper struct {
	Up, Down *Bucket       // могут быть nil
	Delay    time.Duration // добавка к «началу» каждого обмена
	IdleGap  time.Duration // пауза в потоке, после которой начинается новый «обмен»
	Mono     func() int64  // монотонные мс
	Sleep    func(time.Duration)

	mu       sync.Mutex
	lastData [2]int64
	seen     [2]bool
}

const (
	DirUp   = 0 // приложение -> сеть
	DirDown = 1 // сеть -> приложение
)

// Wait вызывается перед тем, как пропустить n байт в направлении dir. Блокируется на нужное время.
// Задержка latency добавляется, если поток молчал дольше IdleGap: так «каждый запрос» получает лишние DelayMs, а
// непрерывная загрузка не замедляется на каждом чанке (для неё есть bandwidth).
func (s *Shaper) Wait(dir, n int) time.Duration {
	now := s.Mono()
	var d time.Duration
	if s.Delay > 0 {
		s.mu.Lock()
		first := !s.seen[dir] || now-s.lastData[dir] >= s.IdleGap.Milliseconds()
		s.seen[dir], s.lastData[dir] = true, now
		s.mu.Unlock()
		if first {
			d += s.Delay
		}
	}
	b := s.Up
	if dir == DirDown {
		b = s.Down
	}
	if b != nil {
		d += b.Reserve(now, n)
	}
	if d > 0 && s.Sleep != nil {
		s.Sleep(d)
	}
	return d
}
