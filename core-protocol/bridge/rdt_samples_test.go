package bridge

import (
	"encoding/binary"
	"reflect"
	"testing"
	"time"
)

func TestRDTAllowlist(t *testing.T) {
	for _, cmd := range []int{0, 1, 2, 3, 4, 5, 7, 8, 9, 10, 12, 99} {
		if _, err := rdtProbeBody(cmd, ""); err == nil {
			t.Fatalf("accepted %d", cmd)
		}
	}
	for _, tc := range []struct {
		cmd  int
		body string
		ok   bool
	}{
		{6, "", true}, {6, "{}", false}, {11, "{}", true}, {11, `{"time":"other"}`, false}, {11, "", false},
	} {
		_, err := rdtProbeBody(tc.cmd, tc.body)
		if (err == nil) != tc.ok {
			t.Fatalf("%+v: %v", tc, err)
		}
	}
}

func TestRecordingSamples(t *testing.T) {
	now := time.Unix(1800000000, 0)
	var data []byte
	for _, ts := range []uint32{1700000000, 1690000000, 1700000000, 1799999999, 1, 1750000000} {
		data = binary.LittleEndian.AppendUint32(data, ts)
		data = binary.LittleEndian.AppendUint32(data, 0)
	}
	if got := recordingSamples(data, now); !reflect.DeepEqual(got, []uint32{1690000000, 1750000000}) {
		t.Fatal(got)
	}
	if recordingSamples(data[:len(data)-1], now) != nil || recordingSamples(data[:8], now) != nil {
		t.Fatal("invalid index")
	}
}
