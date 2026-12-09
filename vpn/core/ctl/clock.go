package ctl

import (
	"sync"
	"time"
)

// ServerClock — «сейчас» по серверу: якорь (серверное время из последней проверенной конфигурации) плюс монотонные часы
// процесса. Часы телефона не читаются (правило проекта: время решает сервер). Нет якоря — Now() = 0, «неизвестно».
type ServerClock struct {
	mu     sync.Mutex
	anchor int64
	since  time.Time
	mono   func() time.Time // подмена в тестах
}

func NewServerClock() *ServerClock { return &ServerClock{mono: time.Now} }

// NewTestClock — часы с управляемым монотонным временем (для тестов и стенда).
func NewTestClock(mono func() time.Time) *ServerClock { return &ServerClock{mono: mono} }

// SetAnchor принимает серверное время (мс). Назад не двигает: подменённый старый ответ не откатит часы.
func (c *ServerClock) SetAnchor(serverMs int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.nowLocked()
	if now != 0 && serverMs < now {
		return
	}
	c.anchor, c.since = serverMs, c.mono()
}

func (c *ServerClock) nowLocked() int64 {
	if c.anchor == 0 {
		return 0
	}
	return c.anchor + c.mono().Sub(c.since).Milliseconds()
}

// Now — серверное время в мс или 0, если якоря нет.
func (c *ServerClock) Now() int64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.nowLocked()
}
