package xraycore

import (
	"context"
	"reflect"
	"unsafe"

	xcore "github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/inbound"
	xproxy "github.com/xtls/xray-core/proxy"
	xtun "github.com/xtls/xray-core/proxy/tun"
)

// Остановка стека tun. В Xray-core 26.3.27 штатного способа нет (проверено по исходникам пакета proxy/tun): у tun.Handler нет
// Close, instance.Close() стек не трогает, а горутины gVisor продолжают читать дескриптор, и интерфейс остаётся в системе даже
// после закрытия ParcelFileDescriptor службой. Поэтому поле stack достаётся через reflect + unsafe, изолированно в этом файле.
// Страховки: версия Xray зафиксирована в go.mod; TestTunHandlerShape падает при сборке, если поле или метод Close пропадут;
// итог каждой остановки возвращает StopNote(), и Java-слой (TunnelRunner) при любом итоге, кроме "stack_closed" и "no_tun",
// завершает процесс службы: ядро Linux закроет дескриптор, интернет пойдёт напрямую.
// closeTunStack закрывает gVisor-стек входа tun. Поле tun.Handler.stack не экспортируется, поэтому через reflect + unsafe
// (версия Xray-core зафиксирована в go.mod, тест TestTunHandlerShape падает, если поле или метод Close пропадут).
func closeTunStack(inst *xcore.Instance) string {
	m, _ := inst.GetFeature(inbound.ManagerType()).(inbound.Manager)
	if m == nil {
		return "no_inbound_manager"
	}
	h, err := m.GetHandler(context.Background(), "tun-in")
	if err != nil || h == nil {
		return "no_tun"
	}
	return closeStackOf(h)
}

func closeStackOf(h interface{}) string {
	gi, ok := h.(xproxy.GetInbound)
	if !ok {
		return "handler_without_inbound"
	}
	th, ok := gi.GetInbound().(*xtun.Handler)
	if !ok || th == nil {
		return "inbound_not_tun"
	}
	f := reflect.ValueOf(th).Elem().FieldByName("stack")
	if !f.IsValid() || f.IsNil() {
		return "stack_missing"
	}
	st, ok := reflect.NewAt(f.Type(), unsafe.Pointer(f.UnsafeAddr())).Elem().Interface().(interface{ Close() error })
	if !ok {
		return "stack_without_close"
	}
	if err := st.Close(); err != nil {
		return "stack_close_error: " + err.Error()
	}
	return "stack_closed"
}
