package bridge

import (
	"crypto/ecdh"
	"crypto/rand"
	"crypto/rc4"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

type object = map[string]any

var b64 = base64.StdEncoding
var be = binary.BigEndian
var le = binary.LittleEndian

func encode(x any) string { b, _ := json.Marshal(x); return string(b) }
func parse(s string) (object, error) {
	var o object
	d := json.NewDecoder(strings.NewReader(s))
	d.UseNumber()
	err := d.Decode(&o)
	if o == nil || err != nil {
		return nil, fmt.Errorf("invalid JSON object")
	}
	return o, nil
}
func str(o object, k string) string {
	if o[k] == nil {
		return ""
	}
	return fmt.Sprint(o[k])
}

func rc(key, src []byte) []byte {
	c, _ := rc4.NewCipher(key)
	pad := make([]byte, 1024)
	c.XORKeyStream(pad, pad)
	out := make([]byte, len(src))
	c.XORKeyStream(out, src)
	return out
}
func signed(path, data string, key []byte) url.Values {
	digest := func(body string) string {
		h := sha1.Sum([]byte("POST&" + path + "&" + body + "&" + b64.EncodeToString(key)))
		return b64.EncodeToString(h[:])
	}
	enc := func(s string) string { return b64.EncodeToString(rc(key, []byte(s))) }
	h := enc(digest("data=" + data))
	d := enc(data)
	return url.Values{"rc4_hash__": {h}, "data": {d}, "signature": {digest("data=" + d + "&rc4_hash__=" + h)}}
}
func get(req *http.Request) ([]byte, *http.Response, error) {
	c := http.Client{Timeout: 15 * time.Second, CheckRedirect: func(r *http.Request, v []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := c.Do(req)
	if err != nil {
		return nil, nil, fmt.Errorf("HTTPS unavailable for %s (%T)", req.Host, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 400 {
		return nil, nil, fmt.Errorf("Xiaomi HTTP %d (401/421 require sign-in)", resp.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	return b, resp, err
}

// Exchange trades the user's Xiaomi login cookies for a service session.
func Exchange(user, pass string) (string, error) {
	if user == "" || pass == "" {
		return "", fmt.Errorf("missing userId/passToken")
	}
	req, _ := http.NewRequest("GET", "https://account.xiaomi.com/pass/serviceLogin?_json=true&sid=xiaomiio", nil)
	req.AddCookie(&http.Cookie{Name: "userId", Value: user})
	req.AddCookie(&http.Cookie{Name: "passToken", Value: pass})
	b, _, e := get(req)
	if e != nil {
		return "", e
	}
	o, e := parse(strings.TrimPrefix(string(b), "&&&START&&&"))
	if e != nil {
		return "", e
	}
	loc := str(o, "location")
	if v := str(o, "passToken"); v != "" {
		pass = v
	}
	for i := 0; i < 5; i++ {
		u, e := url.Parse(loc)
		if e != nil || u.Scheme != "https" || u.User != nil || !(strings.HasSuffix(u.Hostname(), ".mi.com") || strings.HasSuffix(u.Hostname(), ".xiaomi.com")) {
			break
		}
		r, _ := http.NewRequest("GET", u.String(), nil)
		_, resp, e := get(r)
		if e != nil {
			return "", e
		}
		for _, c := range resp.Cookies() {
			if c.Name == "serviceToken" && c.Value != "" && str(o, "ssecurity") != "" {
				return encode(object{"userId": user, "passToken": pass, "serviceToken": c.Value, "ssecurity": o["ssecurity"]}), nil
			}
		}
		next, e := resp.Location()
		if e != nil {
			break
		}
		loc = next.String()
	}
	return "", fmt.Errorf("sign in again or import service credentials (code %s)", str(o, "code"))
}

func cloud(auth, host, path string, body object) (object, error) {
	o, e := parse(auth)
	if e != nil {
		return nil, e
	}
	secret, e := b64.DecodeString(str(o, "ssecurity"))
	if e != nil || len(secret) == 0 || str(o, "serviceToken") == "" || str(o, "userId") == "" {
		return nil, fmt.Errorf("i2 sign-in required")
	}
	nonce := make([]byte, 12)
	rand.Read(nonce[:8])
	be.PutUint32(nonce[8:], uint32(time.Now().Unix()/60))
	key := sha256.Sum256(append(secret, nonce...))
	f := signed(path, encode(body), key[:])
	f.Set("_nonce", b64.EncodeToString(nonce))
	req, _ := http.NewRequest("POST", "https://"+host+"/app"+path, strings.NewReader(f.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
	req.Header.Set("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
	for _, k := range []string{"userId", "serviceToken", "cUserId"} {
		if v := str(o, k); v != "" {
			req.AddCookie(&http.Cookie{Name: k, Value: v})
		}
	}
	b, _, e := get(req)
	if e != nil {
		return nil, e
	}
	if raw, e := b64.DecodeString(strings.TrimSpace(string(b))); e == nil {
		b = rc(key[:], raw)
	}
	res, e := parse(string(b))
	if e != nil {
		return nil, fmt.Errorf("unreadable i2 response for %s", path)
	}
	if str(res, "code") != "0" {
		return nil, fmt.Errorf("i2 %s code %s: reauthenticate on 401/421", path, str(res, "code"))
	}
	v, ok := res["result"].(object)
	if !ok {
		return nil, fmt.Errorf("i2 missing result for %s", path)
	}
	return v, nil
}

const api = "i2.api.io.mi.com"

func Devices(auth string) (string, error) {
	v, e := cloud(auth, api, "/v2/home/device_list_page", object{"getVirtualModel": true, "getHuamiDevices": 0, "limit": 200})
	if e != nil {
		return "", e
	}
	return encode(v), nil
}

func Ticket(auth, did string) (string, error) {
	k, e := ecdh.X25519().GenerateKey(rand.Reader)
	if e != nil {
		return "", e
	}
	pub := hex.EncodeToString(k.PublicKey().Bytes())
	body := object{"did": did, "client_public": pub, "app_pubkey": pub, "support_vendors": "TUTK_CS2_MTP"}
	v, e := cloud(auth, api, "/v2/device/miss_get_vendor", body)
	if e != nil && !strings.Contains(e.Error(), "421") && !strings.Contains(e.Error(), "401") {
		v, e = cloud(auth, "i2.business.smartcamera.api.io.mi.com", "/v2/device/miss_get_vendor", body)
	}
	if e != nil {
		return "", e
	}
	id, uid := str(v, "vendor"), str(v, "p2p_id")
	if vendor, ok := v["vendor"].(object); ok {
		id = str(vendor, "vendor")
		if p, ok := vendor["vendor_params"].(object); ok {
			uid = str(p, "p2p_id")
		}
	}
	if id == "4" {
		id = "cs2"
	}
	device := str(v, "device_public")
	if device == "" {
		device = str(v, "public_key")
	}
	return encode(object{"did": did, "issued_ms": time.Now().UnixMilli(), "raw": v, "client_public": pub, "client_private": hex.EncodeToString(k.Bytes()), "sign": v["sign"], "device_public": device, "p2p_id": uid, "vendor": id}), nil
}
