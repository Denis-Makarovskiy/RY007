package xraycore

import (
	"context"
	"net/netip"
	"strings"
	"time"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/transport"

	"ry007.local/vpn/ctl"
)

// ctlHandler — наш исходящий обработчик (tag ry007ctl). Все соединения из tun приходят сюда, он решает по ctl.Controller:
// закрыть, пустить напрямую или через сервер, и замедлить ли. Следующий обработчик (proxy или direct) вызывается
// синхронно: Dispatch возвращается, когда соединение закрыто (так же ведёт себя исходящий обработчик Xray).
type ctlHandler struct {
	c   *ctl.Controller
	ohm outbound.Manager
	uid *uidCache
}

func (h *ctlHandler) Tag() string                          { return tagCtl }
func (h *ctlHandler) Start() error                         { return nil }
func (h *ctlHandler) Close() error                         { return nil }
func (h *ctlHandler) SenderSettings() *serial.TypedMessage { return nil }
func (h *ctlHandler) ProxySettings() *serial.TypedMessage  { return nil }

func (h *ctlHandler) next(tag string) outbound.Handler {
	if n := h.ohm.GetHandler(tag); n != nil {
		return n
	}
	return h.ohm.GetHandler(tagDirect)
}

// Dispatch. Любая паника — fail-open: соединение отдаётся прямому выходу, а не обрывается.
func (h *ctlHandler) Dispatch(ctx context.Context, link *transport.Link) {
	outs := session.OutboundsFromContext(ctx)
	if len(outs) == 0 {
		common.Close(link.Writer)
		common.Interrupt(link.Reader)
		return
	}
	ob := outs[len(outs)-1]
	defer func() {
		if r := recover(); r != nil {
			h.c.Stats.InternalErrors.Add(1)
			ob.Target = ob.OriginalTarget
			h.next(tagDirect).Dispatch(ctx, link)
		}
	}()

	conn := h.describe(ctx, ob)
	d := h.c.Decide(conn)
	if d.Exit == ctl.ExitClose {
		common.Close(link.Writer)
		common.Interrupt(link.Reader)
		return
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	untrack := h.c.Track(conn.Name, conn.Packages, func() {
		cancel()
		common.Interrupt(link.Reader)
		common.Close(link.Writer)
	})
	defer untrack()

	if d.DNSFilter {
		link = h.dnsFilter(link)
	}
	if d.Shaper != nil {
		link = &transport.Link{Reader: &shapedReader{r: link.Reader, s: d.Shaper}, Writer: &shapedWriter{w: link.Writer, s: d.Shaper}}
	}
	if nc := h.c.NetOpen(conn); nc != nil { // сбор сети по приложениям (ADR-017 п. 3); выключен — обёртки нет
		link = &transport.Link{Reader: &meterReader{r: link.Reader, n: nc}, Writer: &meterWriter{w: link.Writer, n: nc}}
	}
	if d.Exit == ctl.ExitDirect {
		ob.Target = ob.OriginalTarget // идём на тот адрес, который выбрало приложение, как без VPN
		h.next(tagDirect).Dispatch(ctx, link)
		return
	}
	h.next(tagProxy).Dispatch(ctx, link) // имя остаётся в Target: сервер резолвит сам
}

func (h *ctlHandler) describe(ctx context.Context, ob *session.Outbound) ctl.Conn {
	c := ctl.Conn{Network: "tcp", UID: -1}
	if ob.OriginalTarget.Network == xnet.Network_UDP {
		c.Network = "udp"
	}
	c.Port = uint16(ob.OriginalTarget.Port)
	if ip := ob.OriginalTarget.Address; ip != nil && ip.Family().IsIP() {
		if a, ok := netip.AddrFromSlice(ip.IP()); ok {
			c.Dst = a.Unmap()
		}
	}
	if t := ob.Target.Address; t != nil && t.Family().IsDomain() {
		c.Name = t.Domain() // имя из SNI или Host (сниффинг)
	}
	if in := session.InboundFromContext(ctx); in != nil && c.Dst.IsValid() {
		if uid, pkgs := h.uid.lookup(c.Network, in.Source, ob.OriginalTarget); uid >= 0 {
			c.UID, c.Packages = uid, pkgs
		}
	}
	return c
}

// dnsFilter разбирает UDP-запросы к порту 53: на заблокированные имена отвечает NXDOMAIN сам, остальное пересылает.
func (h *ctlHandler) dnsFilter(link *transport.Link) *transport.Link {
	return &transport.Link{Reader: &dnsReader{r: link.Reader, w: link.Writer, c: h.c}, Writer: link.Writer}
}

type dnsReader struct {
	r buf.Reader
	w buf.Writer
	c *ctl.Controller
}

func (d *dnsReader) ReadMultiBuffer() (buf.MultiBuffer, error) {
	for {
		mb, err := d.r.ReadMultiBuffer()
		if err != nil || mb.IsEmpty() {
			return mb, err
		}
		var keep buf.MultiBuffer
		for _, b := range mb {
			if reply := d.c.FilterDNS(b.Bytes()); reply != nil {
				rb := buf.New()
				_, _ = rb.Write(reply)
				_ = d.w.WriteMultiBuffer(buf.MultiBuffer{rb})
				b.Release()
				continue
			}
			keep = append(keep, b)
		}
		if !keep.IsEmpty() {
			return keep, nil
		}
	}
}

func (d *dnsReader) Interrupt()   { common.Interrupt(d.r) }
func (d *dnsReader) Close() error { return common.Close(d.r) }

// ---- замедление ----

type shapedReader struct {
	r buf.Reader
	s *ctl.Shaper
}

func (s *shapedReader) ReadMultiBuffer() (buf.MultiBuffer, error) {
	mb, err := s.r.ReadMultiBuffer()
	if !mb.IsEmpty() {
		s.s.Wait(ctl.DirUp, int(mb.Len()))
	}
	return mb, err
}

// ReadMultiBufferTimeout нужен Vision (ADR-036 Н10 Pipidaster): без него поток через замедление не заведётся.
func (s *shapedReader) ReadMultiBufferTimeout(d time.Duration) (buf.MultiBuffer, error) {
	tr, ok := s.r.(buf.TimeoutReader)
	if !ok {
		return s.ReadMultiBuffer()
	}
	mb, err := tr.ReadMultiBufferTimeout(d)
	if !mb.IsEmpty() {
		s.s.Wait(ctl.DirUp, int(mb.Len()))
	}
	return mb, err
}
func (s *shapedReader) Interrupt()   { common.Interrupt(s.r) }
func (s *shapedReader) Close() error { return common.Close(s.r) }

type shapedWriter struct {
	w buf.Writer
	s *ctl.Shaper
}

func (s *shapedWriter) WriteMultiBuffer(mb buf.MultiBuffer) error {
	if !mb.IsEmpty() {
		s.s.Wait(ctl.DirDown, int(mb.Len()))
	}
	return s.w.WriteMultiBuffer(mb)
}
func (s *shapedWriter) Interrupt()   { common.Interrupt(s.w) }
func (s *shapedWriter) Close() error { return common.Close(s.w) }

// ---- счёт байтов (ADR-017 п. 3) ----

// meterReader считает байты «приложение -> сеть»; считаются те, что действительно прошли (после замедления).
type meterReader struct {
	r buf.Reader
	n *ctl.NetConn
}

func (m *meterReader) ReadMultiBuffer() (buf.MultiBuffer, error) {
	mb, err := m.r.ReadMultiBuffer()
	if !mb.IsEmpty() {
		m.n.Add(ctl.DirUp, int(mb.Len()))
	}
	return mb, err
}

// ReadMultiBufferTimeout нужен Vision, как и у shapedReader.
func (m *meterReader) ReadMultiBufferTimeout(d time.Duration) (buf.MultiBuffer, error) {
	tr, ok := m.r.(buf.TimeoutReader)
	if !ok {
		return m.ReadMultiBuffer()
	}
	mb, err := tr.ReadMultiBufferTimeout(d)
	if !mb.IsEmpty() {
		m.n.Add(ctl.DirUp, int(mb.Len()))
	}
	return mb, err
}
func (m *meterReader) Interrupt()   { common.Interrupt(m.r) }
func (m *meterReader) Close() error { return common.Close(m.r) }

// meterWriter считает байты «сеть -> приложение».
type meterWriter struct {
	w buf.Writer
	n *ctl.NetConn
}

func (m *meterWriter) WriteMultiBuffer(mb buf.MultiBuffer) error {
	if !mb.IsEmpty() {
		m.n.Add(ctl.DirDown, int(mb.Len()))
	}
	return m.w.WriteMultiBuffer(mb)
}
func (m *meterWriter) Interrupt()   { common.Interrupt(m.w) }
func (m *meterWriter) Close() error { return common.Close(m.w) }

// ---- владелец соединения ----

// UidResolver реализует Java-слой: ConnectivityManager.getConnectionOwnerUid (разрешён активному VPN-приложению) и
// PackageManager.getPackagesForUid. Результат кэшируется на время жизни соединения.
type UidResolver interface {
	// OwnerUid: -1 — не определён.
	OwnerUid(proto string, srcIP string, srcPort int, dstIP string, dstPort int) int
	// PackagesOf возвращает имена пакетов через запятую; пусто — не определены.
	PackagesOf(uid int) string
}

type uidCache struct {
	r    UidResolver
	pkgs map[int][]string
	mu   chan struct{}
}

func newUIDCache() *uidCache { return &uidCache{pkgs: map[int][]string{}, mu: make(chan struct{}, 1)} }

func (u *uidCache) set(r UidResolver) {
	u.mu <- struct{}{}
	u.r = r
	u.pkgs = map[int][]string{}
	<-u.mu
}

// reset сбрасывает кэш пакетов (UID мог получить другие пакеты после установки или удаления).
func (u *uidCache) reset() {
	u.mu <- struct{}{}
	u.pkgs = map[int][]string{}
	<-u.mu
}

func (u *uidCache) lookup(network string, src, dst xnet.Destination) (int, []string) {
	u.mu <- struct{}{}
	r := u.r
	<-u.mu
	if r == nil || src.Address == nil || dst.Address == nil || !src.Address.Family().IsIP() || !dst.Address.Family().IsIP() {
		return -1, nil
	}
	uid := r.OwnerUid(network, src.Address.String(), int(src.Port), dst.Address.String(), int(dst.Port))
	if uid < 0 {
		return -1, nil
	}
	u.mu <- struct{}{}
	defer func() { <-u.mu }()
	if p, ok := u.pkgs[uid]; ok {
		return uid, p
	}
	var list []string
	for _, p := range strings.Split(r.PackagesOf(uid), ",") {
		if p = strings.TrimSpace(p); p != "" {
			list = append(list, p)
		}
	}
	u.pkgs[uid] = list // пакеты UID меняются при (де)установке: кэш сбрасывается при новой конфигурации (set)
	return uid, list
}
