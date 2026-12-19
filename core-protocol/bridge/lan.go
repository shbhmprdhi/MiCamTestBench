package bridge

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/md5"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"time"
)

type route struct {
	local, peer, broadcast net.IP
	network                *net.IPNet
}

func lan(cidr, target string) (route, error) {
	ip, n, e := net.ParseCIDR(cidr)
	if e != nil || ip.To4() == nil || !ip.IsPrivate() {
		return route{}, fmt.Errorf("invalid SoftAP address")
	}
	bc := bytes.Clone(ip.To4())
	for i := range bc {
		bc[i] |= ^n.Mask[i]
	}
	dst := net.ParseIP(target).To4()
	if target == "" {
		dst = bc
	} else if dst == nil || !n.Contains(dst) || dst.Equal(ip) || dst.Equal(bc) || dst.Equal(n.IP) {
		return route{}, fmt.Errorf("target outside SoftAP")
	}
	return route{ip, dst, bc, n}, nil
}

func punchID(p []byte) string {
	if len(p) != 24 || !bytes.Equal(p[:4], []byte{241, 65, 0, 20}) {
		return ""
	}
	return fmt.Sprintf("%s-%06d-%s", bytes.TrimRight(p[4:12], "\x00"), be.Uint32(p[12:16]), bytes.TrimRight(p[16:], "\x00"))
}
func sameID(a, b string) bool {
	clean := func(s string) string { return strings.ToUpper(strings.ReplaceAll(s, "-", "")) }
	return a != "" && clean(a) == clean(b)
}
func hello() []byte { return append([]byte{0x21, 0x31, 0, 32}, bytes.Repeat([]byte{255}, 28)...) }
func (r route) socket() (*net.UDPConn, error) {
	return net.ListenUDP("udp4", &net.UDPAddr{IP: r.local})
}
func Discover(cidr, target, kind string, timeoutMs int) (string, error) {
	r, e := lan(cidr, target)
	if e != nil {
		return "", e
	}
	c, e := r.socket()
	if e != nil {
		return "", e
	}
	defer c.Close()
	port, req := 32108, []byte{241, 48, 0, 0}
	if kind == "miio" {
		port, req = 54321, hello()
	}
	start := time.Now()
	c.SetDeadline(start.Add(time.Duration(min(5000, max(100, timeoutMs))) * time.Millisecond))
	dst := &net.UDPAddr{IP: r.peer, Port: port}
	if _, e = c.WriteToUDP(req, dst); e != nil {
		return "", e
	}
	found := []object{}
	buf := make([]byte, 2048)
	for len(found) < 64 {
		n, a, e := c.ReadFromUDP(buf)
		if e != nil {
			if x, ok := e.(net.Error); ok && x.Timeout() {
				break
			}
			return "", e
		}
		if !r.network.Contains(a.IP) || a.IP.Equal(r.local) || (target != "" && !a.IP.Equal(r.peer)) {
			continue
		}
		item := object{"ip": a.IP.String(), "port": a.Port, "rtt_us": time.Since(start).Microseconds(), "bytes": n}
		if kind == "miio" {
			if a.Port != 54321 || n != 32 || !bytes.Equal(buf[:4], req[:4]) {
				continue
			}
			item["did"] = fmt.Sprint(be.Uint32(buf[8:]))
			item["stamp"] = be.Uint32(buf[12:])
			item["header"] = hex.EncodeToString(buf[:16])
		} else {
			uid := punchID(buf[:n])
			if uid == "" {
				continue
			}
			item["p2p_id"] = uid
			item["header"] = hex.EncodeToString(buf[:n])
		}
		found = append(found, item)
	}
	return encode(object{"from": c.LocalAddr().String(), "to": dst.String(), "tx": hex.EncodeToString(req[:min(len(req), 16)]), "replies": found}), nil
}

func checksum(h, t, p []byte) []byte {
	m := md5.New()
	m.Write(h[:16])
	m.Write(t)
	m.Write(p)
	return m.Sum(nil)
}
func block(token []byte) (cipher.Block, []byte) {
	k := md5.Sum(token)
	iv := md5.Sum(append(k[:], token...))
	b, _ := aes.NewCipher(k[:])
	return b, iv[:]
}
func pack(h, t, p []byte) []byte {
	b, iv := block(t)
	d := 16 - len(p)%16
	data := append(bytes.Clone(p), bytes.Repeat([]byte{byte(d)}, d)...)
	cipher.NewCBCEncrypter(b, iv).CryptBlocks(data, data)
	msg := append(bytes.Clone(h[:32]), data...)
	be.PutUint16(msg[2:], uint16(len(msg)))
	copy(msg[16:], checksum(msg, t, data))
	return msg
}
func unpack(m, t []byte) ([]byte, error) {
	if len(m) < 48 || len(m)%16 != 0 || int(be.Uint16(m[2:])) != len(m) || be.Uint16(m) != 0x2131 || subtle.ConstantTimeCompare(m[16:32], checksum(m, t, m[32:])) != 1 {
		return nil, fmt.Errorf("invalid miIO frame or token")
	}
	b, iv := block(t)
	p := bytes.Clone(m[32:])
	cipher.NewCBCDecrypter(b, iv).CryptBlocks(p, p)
	n := int(p[len(p)-1])
	if n == 0 || n > 16 || !bytes.Equal(p[len(p)-n:], bytes.Repeat([]byte{byte(n)}, n)) {
		return nil, fmt.Errorf("invalid miIO padding")
	}
	return bytes.TrimRight(p[:len(p)-n], "\x00"), nil
}
func Miio(cidr, host, did, token, method, params string) (string, error) {
	r, e := lan(cidr, host)
	if e != nil || host == "" {
		return "", fmt.Errorf("no verified local route")
	}
	t, e := hex.DecodeString(token)
	if e != nil || len(t) != 16 {
		return "", fmt.Errorf("need 16 byte camera token")
	}
	if !json.Valid([]byte(params)) || len(params) > 8192 {
		return "", fmt.Errorf("bad params")
	}
	c, e := r.socket()
	if e != nil {
		return "", e
	}
	defer c.Close()
	addr := &net.UDPAddr{IP: r.peer, Port: 54321}
	roundtrip := func(p []byte) ([]byte, error) {
		c.SetDeadline(time.Now().Add(2500 * time.Millisecond))
		if _, e := c.WriteToUDP(p, addr); e != nil {
			return nil, e
		}
		b := make([]byte, 65536)
		for {
			n, a, e := c.ReadFromUDP(b)
			if e != nil {
				return nil, e
			}
			if n >= 32 && a.IP.Equal(r.peer) && a.Port == addr.Port && be.Uint16(b) == 0x2131 && fmt.Sprint(be.Uint32(b[8:])) == did {
				return b[:n], nil
			}
		}
	}
	h, e := roundtrip(hello())
	if e != nil {
		return "", e
	}
	if len(h) != 32 {
		return "", fmt.Errorf("unexpected miIO hello")
	}
	var random [4]byte
	rand.Read(random[:])
	id := be.Uint32(random[:])%999999 + 1
	p := pack(h, t, []byte(encode(object{"id": id, "method": method, "params": json.RawMessage(params)})))
	start := time.Now()
	reply, e := roundtrip(p)
	if e != nil {
		return "", e
	}
	raw, e := unpack(reply, t)
	if e != nil {
		return "", e
	}
	o, e := parse(string(raw))
	if e != nil || str(o, "id") != fmt.Sprint(id) {
		return "", fmt.Errorf("unmatched miIO id")
	}
	return encode(object{"method": method, "peer": addr.String(), "rtt_us": time.Since(start).Microseconds(), "tx": hex.EncodeToString(p[:16]), "rx": hex.EncodeToString(reply[:16]), "reply": o}), nil
}
