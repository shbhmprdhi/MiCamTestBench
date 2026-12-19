package bridge

import (
	"archive/zip"
	"bytes"
	"strings"
	"testing"
	"time"
)

func TestOpus40(t *testing.T) {
	var m media
	for i := 0; i < 20; i++ {
		m.audio([]byte{0x10, 0, 0}, 1032, time.UnixMilli(int64(i*40)))
	}
	if m.snapshot(time.Now())["audio"] != "opus_40ms" {
		t.Fatal(m)
	}
}
func TestPluginScan(t *testing.T) {
	var b bytes.Buffer
	z := zip.NewWriter(&b)
	f, _ := z.Create("main.js")
	f.Write([]byte("sendRDTJSONCommandToDevice({token:'sampleSecret'}) playback 16x"))
	z.Close()
	s, e := scanPackage(b.Bytes())
	if e != nil || !strings.Contains(s, "sendRDTJSON") || strings.Contains(s, "sampleSecret") {
		t.Fatal(e, s)
	}
}
