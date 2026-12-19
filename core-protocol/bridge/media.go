package bridge

import (
	"bytes"
	"time"
)

type bits struct {
	b   []byte
	i   int
	bad bool
}

func (r *bits) take(n int) int {
	if n > len(r.b)*8-r.i {
		r.bad = true
		return 0
	}
	v := 0
	for ; n > 0; n-- {
		v = v<<1 | int(r.b[r.i/8]>>(7-r.i%8)&1)
		r.i++
	}
	return v
}
func (r *bits) ue() int {
	z := 0
	for r.take(1) == 0 {
		z++
		if z > 24 || r.bad {
			r.bad = true
			return 0
		}
	}
	return (1 << z) - 1 + r.take(z)
}
func sps(b []byte) (w, h, profile, level int) {
	if len(b) < 15 {
		return
	}
	r := bits{b: bytes.ReplaceAll(b[2:], []byte{0, 0, 3}, []byte{0, 0})}
	r.take(4)
	layers := r.take(3)
	r.take(1)
	r.take(3)
	profile = r.take(5)
	r.take(80)
	level = r.take(8)
	var flags [8]int
	for i := 0; i < layers; i++ {
		flags[i] = r.take(2)
	}
	if layers != 0 {
		r.take(2 * (8 - layers))
	}
	for _, f := range flags {
		if f&2 != 0 {
			r.take(88)
		}
		if f&1 != 0 {
			r.take(8)
		}
	}
	r.ue()
	format := r.ue()
	if format == 3 {
		r.take(1)
	}
	w = r.ue()
	h = r.ue()
	if r.take(1) != 0 {
		x, y := 1, 1
		if format == 1 || format == 2 {
			x = 2
		}
		if format == 1 {
			y = 2
		}
		w -= (r.ue() + r.ue()) * x
		h -= (r.ue() + r.ue()) * y
	}
	if r.bad || w <= 0 || h <= 0 || w > 16384 || h > 16384 {
		return 0, 0, 0, 0
	}
	return
}

type media struct {
	start, last, first, idr, firstAudio, lastAudio                                                   time.Time
	frames, totalBytes, lastIDR, interval, gopMS, stalls, lost, codec, audios, audioSize, audioBytes int
	lastSeq                                                                                          uint32
	width, height, profile, level, videoCodec                                                        int
	vps, pps                                                                                         bool
	opusMS                                                                                           float64
}

func (m *media) video(b []byte, seq uint32, now time.Time) {
	idr, frame := false, false
	for _, unit := range bytes.Split(b, []byte{0, 0, 1})[1:] {
		if len(unit) < 2 {
			continue
		}
		kind := (unit[0] >> 1) & 63
		if kind <= 31 {
			frame = true
		}
		switch kind {
		case 32:
			m.vps = true
		case 33:
			m.width, m.height, m.profile, m.level = sps(unit)
		case 34:
			m.pps = true
		case 19, 20:
			idr = true
		}
	}
	m.totalBytes += len(b)
	if !frame {
		return
	}
	if m.frames == 0 {
		m.first = now
	} else {
		if now.Sub(m.last) > 2*time.Second {
			m.stalls++
		}
		if diff := seq - m.lastSeq; diff > 1 && diff < 10000 {
			m.lost += int(diff - 1)
		}
	}
	m.frames++
	m.last = now
	m.lastSeq = seq
	if idr {
		if m.lastIDR != 0 {
			m.interval = m.frames - m.lastIDR
			m.gopMS = int(now.Sub(m.idr).Milliseconds())
		}
		m.lastIDR = m.frames
		m.idr = now
	}
}
func opusDuration(p []byte) float64 {
	if len(p) == 0 {
		return 0
	}
	cfg := p[0] >> 3
	n := 1
	switch p[0] & 3 {
	case 1, 2:
		n = 2
	case 3:
		if len(p) < 2 {
			return 0
		}
		n = int(p[1] & 63)
	}
	ms := []float64{10, 20, 40, 60}[cfg%4]
	if cfg >= 16 {
		ms = []float64{2.5, 5, 10, 20}[cfg%4]
	} else if cfg >= 12 {
		ms = []float64{10, 20}[cfg%2]
	}
	if float64(n)*ms > 120 {
		return 0
	}
	return float64(n) * ms
}
func (m *media) audio(p []byte, id int, now time.Time) {
	if m.audios == 0 {
		m.firstAudio = now
	} else {
		m.audioBytes += len(p)
	}
	m.codec = id
	m.audios++
	m.audioSize = len(p)
	m.lastAudio = now
	if id == 1032 {
		m.opusMS = opusDuration(p)
	}
}
func (m *media) snapshot(now time.Time) object {
	v := object{"frames": m.frames, "video_codec_id": m.videoCodec, "width": m.width, "height": m.height, "profile_idc": m.profile, "level_idc": m.level, "vps": m.vps, "sps": m.width != 0, "pps": m.pps, "idr_seen": m.lastIDR != 0, "gop_frames": m.interval, "gop_ms": m.gopMS, "sequence_gaps": m.lost, "stalls": m.stalls, "audio_frames": m.audios, "codec_id": m.codec, "audio_frame_bytes": m.audioSize, "audio": "unknown", "opus_ms": m.opusMS}
	if m.frames > 0 {
		v["ttff_ms"] = m.first.Sub(m.start).Milliseconds()
		v["age_ms"] = now.Sub(m.last).Milliseconds()
	}
	if d := m.last.Sub(m.first).Seconds(); d > 0 {
		v["fps"] = float64(m.frames-1) / d
		v["kbps"] = float64(m.totalBytes) * 0.008 / d
	}
	if d := m.lastAudio.Sub(m.firstAudio).Seconds(); d > 0 && m.audios > 1 {
		v["audio_interval_ms"] = d * 1000 / float64(m.audios-1)
		rate := float64(m.audioBytes) / d
		if m.audios >= 15 && m.codec == 1027 {
			if rate >= 6800 && rate <= 9200 {
				v["audio"] = "PCMA8"
			} else if rate >= 13600 && rate <= 18400 {
				v["audio"] = "PCMA16"
			}
		} else if m.codec == 1032 && m.opusMS == 40 {
			v["audio"] = "opus_40ms"
		} else if m.codec == 1032 && m.opusMS == 20 {
			v["audio"] = "Opus20"
		}
	}
	return v
}
