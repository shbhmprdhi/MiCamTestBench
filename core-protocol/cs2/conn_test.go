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
