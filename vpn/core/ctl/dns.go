package ctl

import "errors"

// DNS-запросы идут в туннель (ответ настоящий, без подмены сетью). Для заблокированных имён обработчик отвечает сам:
// NXDOMAIN. Это дополнение к закрытию по SNI/Host: имя в запросе видно всегда, даже когда ClientHello зашифрован (ECH).

var errDNS = errors.New("dns: bad packet")

// DNSQueryName возвращает имя первого вопроса обычного запроса (QR=0, QDCOUNT=1, без сжатия в вопросе) и тип записи.
func DNSQueryName(p []byte) (name string, qtype uint16, err error) {
	if len(p) < 17 || p[2]&0x80 != 0 || (p[4] == 0 && p[5] == 0) {
		return "", 0, errDNS
	}
	i := 12
	var out []byte
	for {
		if i >= len(p) {
			return "", 0, errDNS
		}
		l := int(p[i])
		if l == 0 {
			i++
			break
		}
		if l&0xC0 != 0 || i+1+l > len(p) { // указатели в вопросе не бывают; обрыв
			return "", 0, errDNS
		}
		if len(out) > 0 {
			out = append(out, '.')
		}
		out = append(out, p[i+1:i+1+l]...)
		i += 1 + l
		if len(out) > 253 {
			return "", 0, errDNS
		}
	}
	if i+4 > len(p) {
		return "", 0, errDNS
	}
	return NormalizeName(string(out)), uint16(p[i])<<8 | uint16(p[i+1]), nil
}

// DNSNXDomain собирает ответ NXDOMAIN на запрос: тот же id и вопрос, RA=1, RCODE=3, без записей.
func DNSNXDomain(q []byte) ([]byte, error) {
	if _, _, err := DNSQueryName(q); err != nil {
		return nil, err
	}
	i := 12
	for q[i] != 0 {
		i += int(q[i]) + 1
	}
	end := i + 1 + 4
	r := make([]byte, end)
	copy(r, q[:end])
	r[2] = 0x80 | (q[2] & 0x01) // QR=1, RD как в запросе
	r[3] = 0x80 | 0x03          // RA=1, RCODE=NXDOMAIN
	r[4], r[5] = 0, 1
	r[6], r[7], r[8], r[9], r[10], r[11] = 0, 0, 0, 0, 0, 0
	return r, nil
}
