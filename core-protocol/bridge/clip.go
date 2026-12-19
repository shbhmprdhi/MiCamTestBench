package bridge

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"time"
)

// ClipSink returns false when the user cancels or local storage fails.
type ClipSink interface{ WriteChunk(data []byte) bool }

func (s *Session) DownloadClip(stamp int64, sink ClipSink) (string, error) {
	return s.transfer(1, stamp, sink)
}
func (s *Session) Thumbnail(stamp int64, sink ClipSink) (string, error) {
	return s.transfer(5, stamp, sink)
}
func (s *Session) transfer(cmd uint32, stamp int64, sink ClipSink) (string, error) {
	limit := 64 << 20
	if cmd == 5 {
		limit = 2 << 20
	}
	if (cmd != 1 && cmd != 5) || stamp <= 0 || stamp > 0xffffffff || sink == nil {
		return "", fmt.Errorf("invalid recording request")
	}
	s.rdt.Lock()
	defer s.rdt.Unlock()
	req := le.AppendUint32(nil, cmd)
	req = le.AppendUint32(req, 4)
	req = le.AppendUint32(req, uint32(stamp))
	start := time.Now()
	var first int64
	if e := s.conn.WriteRDT(seal(req, s.key)); e != nil {
		return "", e
	}
	end := time.Now().Add(2 * time.Minute)
	hash := sha256.New()
	total, written := 0, 0
	header := []byte{}
	for chunks := 1; time.Now().Before(end); chunks++ {
		packet, e := s.conn.ReadRDT(time.After(5 * time.Second))
		if e != nil {
			return "", e
		}
		if chunks == 1 {
			first = time.Since(start).Microseconds()
		}
		part, e := unseal(packet, s.key)
		if e != nil || len(part) == 0 || len(part) > 2048 {
			return "", fmt.Errorf("bad RDT clip chunk")
		}
		if total == 0 {
			header = append(header, part...)
			if len(header) < 12 {
				continue
			}
			total = int(le.Uint32(header[4:]))
			if le.Uint32(header) != cmd || le.Uint32(header[8:]) != 0 || total < 8 || total > limit {
				return "", fmt.Errorf("invalid recording header size=%d status=%d", total, le.Uint32(header[8:]))
			}
			part = header[12:]
		}
		if written+len(part) > total {
			return "", fmt.Errorf("clip length mismatch")
		}
		if !sink.WriteChunk(part) {
			return "", fmt.Errorf("clip write stopped after %d bytes", written)
		}
		hash.Write(part)
		written += len(part)
		if written == total {
			return encode(object{"command": cmd, "first_chunk_us": first, "total_us": time.Since(start).Microseconds(), "bytes_per_sec": int(float64(written) / time.Since(start).Seconds()), "bytes": written, "chunks": chunks, "sha256": hex.EncodeToString(hash.Sum(nil))}), nil
		}
	}
	return "", fmt.Errorf("clip timeout after %d bytes", written)
}
