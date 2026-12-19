package bridge

import "time"

// The observed 029b06 index has candidate 8-byte records. Select the oldest
// and newest distinct, plausible past starts. These remain candidates until
// the operator checks them against historical playback.
func recordingSamples(data []byte, now time.Time) []uint32 {
	if len(data) < 16 || len(data)%8 != 0 {
		return nil
	}
	const earliest = uint32(1577836800)
	latest := now.Add(-5 * time.Minute).Unix()
	var first, last uint32
	for i := 0; i < len(data); i += 8 {
		stamp := le.Uint32(data[i:])
		if stamp < earliest || int64(stamp) > latest {
			continue
		}
		if first == 0 || stamp < first {
			first = stamp
		}
		if stamp > last {
			last = stamp
		}
	}
	if first == 0 || last-first < 60 {
		return nil
	}
	return []uint32{first, last}
}
