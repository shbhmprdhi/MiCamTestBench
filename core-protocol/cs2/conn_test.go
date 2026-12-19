package cs2

import (
	"bytes"
	"net"
	"testing"
	"time"
)

func TestWritePacket(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	c := &Conn{Conn: a}
	payload := bytes.Repeat([]byte{7}, 320)
	go c.WritePacket(make([]byte, 32), payload)
	b.SetDeadline(time.Now().Add(time.Second))
	buf := make([]byte, 512)
	n, e := b.Read(buf)
	if e != nil || n != 364 || !bytes.Equal(buf[44:n], payload) {
		t.Fatal("talkback payload corrupted")
	}
}
func TestReassembly(t *testing.T) {
	ch := newDataChannel(256, 256)
	ch.PushSeq(1, []byte("bc"))
	ch.PushSeq(0, []byte{0, 0, 0, 3, 'a'})
	select {
	case b := <-ch.popBuf:
		if string(b) != "abc" {
			t.Fatal(b)
		}
	default:
		t.Fatal("missing frame")
	}
	if e := ch.Push([]byte{255, 255, 255, 255}); e == nil {
		t.Fatal("unbounded allocation")
	}
}

func TestEphemeralPort(t *testing.T) {
	loop := net.IPv4(127, 0, 0, 1)
	listener, err := net.ListenUDP("udp4", &net.UDPAddr{IP: loop, Port: 32108})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	peer, err := net.ListenUDP("udp4", &net.UDPAddr{IP: loop})
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	listener.SetDeadline(time.Now().Add(3 * time.Second))
	peer.SetDeadline(time.Now().Add(3 * time.Second))
	go func() {
		b := make([]byte, 256)
		n, remote, e := listener.ReadFromUDP(b)
		if e != nil || n != 4 || b[1] != msgLanSearch {
			return
		}
		punch := make([]byte, 24)
		copy(punch, []byte{magic, msgPunchPkt, 0, 20})
		peer.WriteToUDP(punch, remote)
		n, remote, e = peer.ReadFromUDP(b)
		if e != nil || !bytes.Equal(b[:n], punch) {
			return
		}
		peer.WriteToUDP([]byte{magic, msgP2PRdyUDP, 0, 0}, remote)
	}()
	c, err := Dial("127.0.0.1", "127.0.0.1", "127.0.0.1", "udp", func(p []byte) bool { return len(p) == 24 })
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if c.RemoteAddr().String() != peer.LocalAddr().String() {
		t.Fatal("wrong reply port")
	}
}
