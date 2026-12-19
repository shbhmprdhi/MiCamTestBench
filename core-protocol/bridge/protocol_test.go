package bridge

import (
	"bytes"
	"encoding/hex"
	"testing"
	"time"
)

func TestMiio(t *testing.T) {
	token := bytes.Repeat([]byte{3}, 16)
	p := pack(hello(), token, []byte("abcdefghijklmnop"))
	out, e := unpack(p, token)
	if e != nil || string(out) != "abcdefghijklmnop" || len(p) != 64 {
		t.Fatal(e)
	}
	p[len(p)-1] ^= 1
	if _, e = unpack(p, token); e == nil {
		t.Fatal("tampered packet")
	}
}
func TestRoute(t *testing.T) {
	r, e := lan("192.168.79.129/25", "")
	if e != nil || r.broadcast.String() != "192.168.79.255" {
		t.Fatal(r, e)
	}
	for _, s := range []string{"192.168.79.10", "192.168.79.129", "10.0.0.1", "example.org"} {
		if _, e = lan("192.168.79.129/25", s); e == nil {
			t.Fatal(s)
		}
	}
}
func TestCipher(t *testing.T) {
	// RFC 6229, 40-bit key, offset 1024
	if hex.EncodeToString(rc([]byte{1, 2, 3, 4, 5}, make([]byte, 16))) != "30abbcc7c20b01609f23ee2d5f6bb7df" {
		t.Fatal("RC4 drop")
	}
	key := make([]byte, 32)
	data := []byte("fixture")
	if p, e := unseal(seal(data, key), key); e != nil || !bytes.Equal(p, data) {
		t.Fatal("MISS encryption")
	}
	if _, e := unseal([]byte{1}, key); e == nil {
		t.Fatal("short nonce")
	}
}
func TestMedia(t *testing.T) {
	now := time.Now()
	m := media{start: now}
	for i := 0; i <= 40; i++ {
		f := byte(2)
		if i%40 == 0 {
			f = 38
		}
		m.video([]byte{0, 0, 0, 1, f, 1}, uint32(i), now.Add(time.Duration(i)*50*time.Millisecond))
		m.audio(make([]byte, 320), 1027, now.Add(time.Duration(i)*20*time.Millisecond))
	}
	o := m.snapshot(now.Add(2 * time.Second))
	if m.gopMS != 2000 || m.interval != 40 || o["fps"] != 20.0 || o["audio"] != "PCMA16" || opusDuration([]byte{0xf8}) != 20 {
		t.Fatal(o)
	}
}
func FuzzSPS(f *testing.F) {
	f.Add([]byte{0x42, 1})
	f.Fuzz(func(t *testing.T, p []byte) { sps(p) })
}
