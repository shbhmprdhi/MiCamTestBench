package bridge

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"golang.org/x/crypto/chacha20"
	"golang.org/x/crypto/nacl/box"
	"micam.local/protocol/cs2"
	"sync"
	"time"
)

func crypt(src, key, nonce []byte) []byte {
	iv := make([]byte, 12)
	copy(iv[4:], nonce)
	c, _ := chacha20.NewUnauthenticatedCipher(key, iv)
	out := make([]byte, len(src))
	c.XORKeyStream(out, src)
	return out
}
func seal(b, k []byte) []byte {
	n := make([]byte, 8)
	rand.Read(n)
	return append(n, crypt(b, k, n)...)
}
func unseal(b, k []byte) ([]byte, error) {
	if len(b) < 8 {
		return nil, fmt.Errorf("truncated encrypted frame")
	}
	return crypt(b[8:], k, b[:8]), nil
}

type Session struct {
	probeReplies     []object
	conn             *cs2.Conn
	key              []byte
	ctrl, rdt, mu    sync.Mutex
	media            media
	reply            chan response
	want             uint32
	drained, skipped int
	video            chan []byte
	audioQ           chan []byte
	failure          string
	latency          int64
}
type response struct {
	id uint32
	b  []byte
}

// Open performs only a local handshake. It cannot renew a cached ticket.
func Open(cidr, host, transport, ticket string) (*Session, error) {
	r, e := lan(cidr, host)
	if e != nil || host == "" {
		return nil, fmt.Errorf("camera missing from SoftAP")
	}
	t, e := parse(ticket)
	if e != nil {
		return nil, e
	}
	if str(t, "vendor") != "cs2" || str(t, "sign") == "" {
		return nil, fmt.Errorf("missing CS2 ticket")
	}
	pri, e := hex.DecodeString(str(t, "client_private"))
	if e != nil || len(pri) != 32 {
		return nil, fmt.Errorf("invalid client key")
	}
	pub, e := hex.DecodeString(str(t, "device_public"))
	if e != nil || len(pub) != 32 {
		return nil, fmt.Errorf("invalid device key")
	}
	x, _ := ecdh.X25519().NewPrivateKey(pri)
	y, _ := ecdh.X25519().NewPublicKey(pub)
	if _, e = x.ECDH(y); e != nil {
		return nil, fmt.Errorf("invalid device public key")
	}
	var key [32]byte
	box.Precompute(&key, (*[32]byte)(pub), (*[32]byte)(pri))
	uid := str(t, "p2p_id")
	start := time.Now()
	c, e := cs2.Dial(r.local.String(), r.broadcast.String(), host, transport, func(p []byte) bool { return uid == "" || sameID(uid, punchID(p)) })
	if e != nil {
		return nil, e
	}
	c.SetDeadline(time.Now().Add(6 * time.Second))
	req := object{"public_key": t["client_public"], "sign": t["sign"], "uuid": "", "support_encrypt": 0}
	if e = c.WriteCommand(0x100, []byte(encode(req))); e != nil {
		c.Close()
		return nil, e
	}
	id, b, e := c.ReadCommand()
	if e != nil {
		c.Close()
		return nil, e
	}
	o, e := parse(string(bytes.TrimRight(b, "\x00")))
	if id != 0x101 || e != nil || str(o, "result") != "success" {
		c.Close()
		return nil, fmt.Errorf("MISS auth rejected opcode=%x ret=%s", id, str(o, "ret"))
	}
	c.SetDeadline(time.Time{})
	s := &Session{conn: c, key: key[:], latency: time.Since(start).Milliseconds()}
	go s.commands()
	go s.receive()
	return s, nil
}
func (s *Session) fail(e error) {
	s.mu.Lock()
	if s.failure == "" {
		s.failure = e.Error()
	}
	s.mu.Unlock()
}
func (s *Session) commands() {
	for {
		op, b, e := s.conn.ReadCommand()
		if e != nil {
			s.fail(e)
			return
		}
		if op == 0x1001 {
			b, e = unseal(b, s.key)
			if e != nil || len(b) < 4 {
				continue
			}
			op = be.Uint32(b)
			if op > 65535 {
				op = le.Uint32(b)
			}
			b = b[4:]
		}
		s.mu.Lock()
		s.drained++
		if s.probeReplies != nil && len(s.probeReplies) < 8 {
			msg := object{"opcode": op, "bytes": len(b)}
			raw := bytes.TrimRight(b, "\x00")
			if len(raw) <= 2048 && json.Valid(raw) {
				msg["json"] = json.RawMessage(bytes.Clone(raw))
			}
			s.probeReplies = append(s.probeReplies, msg)
		}
		if s.reply != nil && s.want == op {
			select {
			case s.reply <- response{op, b}:
			default:
			}
		}
		s.mu.Unlock()
	}
}
func (s *Session) receive() {
	for {
		hdr, p, e := s.conn.ReadPacket()
		if e != nil {
			s.fail(e)
			return
		}
		p, e = unseal(p, s.key)
		if e != nil {
			s.fail(e)
			return
		}
		now := time.Now()
		codec := int(le.Uint32(hdr[4:]))
		s.mu.Lock()
		if codec == 5 {
			s.media.videoCodec = codec
			s.media.video(p, le.Uint32(hdr[8:]), now)
			if s.video != nil {
				select {
				case s.video <- p:
				default:
					s.skipped++
				}
			}
		} else if codec == 4 {
			s.media.videoCodec = codec
		} else {
			s.media.audio(p, codec, now)
			if s.audioQ != nil {
				select {
				case s.audioQ <- append(le.AppendUint32(nil, uint32(codec)), p...):
				default:
				}
			}
		}
		s.mu.Unlock()
	}
}

func (s *Session) Command(op int, body string, expected int) (string, error) {
	s.ctrl.Lock()
	defer s.ctrl.Unlock()
	if body != "" && !json.Valid([]byte(body)) {
		return "", fmt.Errorf("invalid MISS arguments")
	}
	wait := make(chan response, 1)
	s.mu.Lock()
	s.reply = wait
	s.want = uint32(expected)
	s.mu.Unlock()
	defer func() { s.mu.Lock(); s.reply = nil; s.mu.Unlock() }()
	b := append(be.AppendUint32(nil, uint32(op)), body...)
	start := time.Now()
	s.conn.SetWriteDeadline(start.Add(4 * time.Second))
	defer s.conn.SetWriteDeadline(time.Time{})
	if e := s.conn.WriteCommand(0x1001, seal(b, s.key)); e != nil {
		return "", e
	}
	out := object{"opcode": op}
	if expected != 0 {
		select {
		case r := <-wait:
			out["response_opcode"] = r.id
			if op == 0x10B {
				out["format_hex"] = hex.EncodeToString(r.b)
				out["printable"] = printable(r.b)
			}
			raw := bytes.TrimRight(r.b, "\x00")
			if json.Valid(raw) {
				out["reply"] = json.RawMessage(raw)
			} else if len(raw) > 0 {
				out["non_json_bytes"] = len(raw)
			}
		case <-time.After(4 * time.Second):
			return "", fmt.Errorf("timeout waiting for MISS 0x%x", expected)
		}
	}
	out["rtt_us"] = time.Since(start).Microseconds()
	return encode(out), nil
}
func (s *Session) Start(quality int, decode bool) error {
	if quality < 0 || quality > 5 {
		return fmt.Errorf("bad quality")
	}
	s.mu.Lock()
	s.media = media{start: time.Now()}
	s.video = nil
	if decode {
		s.video = make(chan []byte, 12)
	}
	s.mu.Unlock()
	_, e := s.Command(0x102, encode(object{"videoquality": quality, "subtype": quality, "enableaudio": 1}), 0)
	return e
}
func (s *Session) Video() []byte {
	s.mu.Lock()
	ch := s.video
	s.mu.Unlock()
	select {
	case b := <-ch:
		return b
	case <-time.After(120 * time.Millisecond):
		return nil
	}
}
func printable(b []byte) string {
	p := bytes.Clone(b)
	for i, c := range p {
		if c < 32 || c > 126 {
			p[i] = '.'
		}
	}
	return string(p)
}
func (s *Session) Listen(enabled bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.audioQ = nil
	if enabled {
		s.audioQ = make(chan []byte, 10)
	}
}
func (s *Session) AudioPacket() []byte {
	s.mu.Lock()
	q := s.audioQ
	s.mu.Unlock()
	select {
	case p := <-q:
		return p
	case <-time.After(120 * time.Millisecond):
		return nil
	}
}

// ProbeStart records command traffic during an isolated video start. Some
// firmware sends no application response even when CS2 acknowledges delivery.
func (s *Session) ProbeStart(body string) error {
	s.mu.Lock()
	s.probeReplies = []object{}
	s.media = media{start: time.Now()}
	s.mu.Unlock()
	_, e := s.Command(0x102, body, 0)
	return e
}
func (s *Session) Stats() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	o := s.media.snapshot(time.Now())
	if s.probeReplies != nil {
		o["commands_during_start"] = s.probeReplies
	}
	c := s.conn
	o["peer"] = c.RemoteAddr().String()
	o["local"] = c.LocalAddr().String()
	o["transport"] = c.Protocol()
	o["handshake_ms"] = s.latency
	o["drained"] = s.drained
	o["pop_high"] = c.High.Load()
	o["reordered"] = c.Reordered.Load()
	o["discarded"] = c.Dropped.Load()
	o["decode_queue_drops"] = s.skipped
	o["rx_packets"] = c.Received.Load()
	o["tx_packets"] = c.Sent.Load()
	o["rx_header"] = c.Header.Load()
	o["tx_header"] = c.WriteHeader.Load()
	o["error"] = s.failure
	return encode(o)
}
func (s *Session) SendAudio(codec int, data []byte) error {
	if len(data) == 0 || len(data) > 2048 || !(codec == 1027 || codec == 1032) {
		return fmt.Errorf("unexpected speaker frame")
	}
	if codec == 1032 && opusDuration(data) != 20 {
		return fmt.Errorf("expected one 20 ms Opus packet")
	}
	if codec == 1027 && len(data) != 160 && len(data) != 320 {
		return fmt.Errorf("expected 20 ms of PCMA")
	}
	s.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	defer s.conn.SetWriteDeadline(time.Time{})
	p := seal(data, s.key)
	hdr := make([]byte, 32)
	le.PutUint32(hdr, uint32(len(p)))
	le.PutUint32(hdr[4:], uint32(codec))
	le.PutUint64(hdr[16:], uint64(time.Now().UnixMilli()))
	return s.conn.WritePacket(hdr, p)
}

// ProbeRDT limits exploratory traffic to recording list and event queries.
// No recording content or event details leave the protocol layer.
func (s *Session) ProbeRDT(command int, body string) (string, error) {
	s.rdt.Lock()
	defer s.rdt.Unlock()
	if command == 1 {
		var stamp uint32
		if json.Unmarshal([]byte(body), &stamp) != nil || stamp == 0 {
			return "", fmt.Errorf("record start required")
		}
		body = string(le.AppendUint32(nil, stamp))
	} else if (command != 6 && command != 11) || len(body)+8 > 1024 || body != "" && !json.Valid([]byte(body)) {
		return "", fmt.Errorf("RDT requires read query 6/11 and <=1016 bytes of JSON")
	}
	p := le.AppendUint32(nil, uint32(command))
	p = le.AppendUint32(p, uint32(len(body)))
	started := time.Now()
	var first int64
	if e := s.conn.WriteRDT(seal(append(p, body...), s.key)); e != nil {
		return "", e
	}
	deadline := time.After(6 * time.Second)
	var result []byte
	for count := 1; count <= 2048; count++ {
		chunk, e := s.conn.ReadRDT(deadline)
		if e != nil {
			return "", e
		}
		if count == 1 {
			first = time.Since(started).Microseconds()
		}
		plain, e := unseal(chunk, s.key)
		if e != nil || len(plain) > 2048 {
			return "", fmt.Errorf("invalid RDT chunk")
		}
		result = append(result, plain...)
		if len(result) < 12 {
			continue
		}
		if int(le.Uint32(result)) != command {
			return "", fmt.Errorf("unmatched RDT command")
		}
		size := int(le.Uint32(result[4:]))
		if command == 1 {
			if len(result) < 20 && size > 0 {
				continue
			}
			return encode(object{"first_chunk_us": first, "total_us": time.Since(started).Microseconds(), "command": 1, "status": le.Uint32(result[8:]), "bytes": size, "sampled": len(result) - 12, "mp4": bytes.Contains(result[12:], []byte("ftyp")), "partial_read": true}), nil
		}
		if size > 4<<20 || len(result) > size+12 {
			return "", fmt.Errorf("inconsistent RDT size")
		}
		if len(result) == size+12 {
			if command == 6 {
				data := result[12:]
				sample := data[:min(512, len(data))]
				out := object{"first_chunk_us": first, "total_us": time.Since(started).Microseconds(), "command": 6, "bytes": size, "chunks": count, "status": le.Uint32(result[8:]), "header_hex": hex.EncodeToString(result[:12]), "preview_hex": hex.EncodeToString(sample), "preview_ascii": printable(sample)}
				if size >= 8 && size%8 == 0 {
					out["candidate_records"] = size / 8
					out["first_start_le"] = le.Uint32(data)
				}
				return encode(out), nil
			}
			return encode(object{"first_chunk_us": first, "total_us": time.Since(started).Microseconds(), "command": command, "bytes": size, "chunks": count, "status": le.Uint32(result[8:]), "json": json.Valid(result[12:])}), nil
		}
	}
	return "", fmt.Errorf("RDT response exceeded limit")
}
func (s *Session) Close() { s.conn.Close() }
