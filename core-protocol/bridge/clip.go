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
	if stamp <= 0 || stamp > 0xffffffff || sink == nil {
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

// InspectRDT sends exactly one empty TLV to the selected paired camera.
// No application-level retries, custom payloads, or raw response persistence.
func (s *Session) InspectRDT(command int) (string, error) {
	switch command {
	case 2, 3, 4, 7, 8, 9, 10:
	default:
		return "", fmt.Errorf("use dedicated command handler")
	}
	s.rdt.Lock()
	defer s.rdt.Unlock()
	p := le.AppendUint32(nil, uint32(command))
	p = le.AppendUint32(p, 0)
	started := time.Now()
	result := object{"command": command, "request_bytes": 8, "body_bytes": 0, "chunks": 0, "received": 0}
	finish := func(state string) (string, error) {
		result["state"] = state
		result["total_us"] = time.Since(started).Microseconds()
		return encode(result), nil
	}
	if e := s.conn.WriteRDT(seal(p, s.key)); e != nil {
		return finish(e.Error())
	}
	deadline := time.After(6 * time.Second)
	var buf []byte
	for i := 1; i <= 512; i++ {
		packet, e := s.conn.ReadRDT(deadline)
		if e != nil {
			return finish(e.Error())
		}
		if i == 1 {
			result["first_chunk_us"] = time.Since(started).Microseconds()
		}
		chunk, e := unseal(packet, s.key)
		if e != nil || len(chunk) > 2048 || len(chunk) == 0 {
			return finish("invalid chunk")
		}
		buf = append(buf, chunk...)
		result["chunks"] = i
		result["received"] = len(buf)
		if len(buf) < 12 {
			continue
		}
		id, size, status := le.Uint32(buf), int(le.Uint32(buf[4:])), le.Uint32(buf[8:])
		result["response_id"] = id
		result["bytes"] = size
		result["status"] = status
		if int(id) != command {
			return finish("mismatched command")
		}
		if size > 1048564 || len(buf) > size+12 {
			return finish("unexpected response length")
		}
		if len(buf) == size+12 {
			hash := sha256.Sum256(buf[12:])
			result["sha256"] = hex.EncodeToString(hash[:])
			result["bytes_per_sec"] = int(float64(size) / time.Since(started).Seconds())
			return finish("complete")
		}
	}
	return finish("limit reached")
}
