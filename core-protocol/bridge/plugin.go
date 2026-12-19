package bridge

import (
	"archive/zip"
	"bytes"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

const modelID = "chuangmi.camera.029b06"

func downloadLink(v any) string {
	switch x := v.(type) {
	case object:
		if model := str(x, "model"); model != "" && model != modelID {
			return ""
		}
		if u, ok := x["download_url"].(string); ok {
			return u
		}
		for _, item := range x {
			if u := downloadLink(item); u != "" {
				return u
			}
		}
	case []any:
		for _, item := range x {
			if u := downloadLink(item); u != "" {
				return u
			}
		}
	}
	return ""
}
func trusted(u *url.URL) bool {
	if u.Scheme != "https" || u.User != nil || u.Port() != "" {
		return false
	}
	for _, domain := range []string{"mi.com", "mi-img.com", "xiaomi.com", "xiaomi.net", "miui.com", "mijia.tech", "mi.com.cn"} {
		if strings.HasSuffix(u.Hostname(), "."+domain) || u.Hostname() == domain {
			return true
		}
	}
	return false
}
func Plugin(auth string, version int, india bool) (string, error) {
	body := object{"latest_req": object{"api_version": version, "plugins": []object{{"model": modelID}}}, "app_platform": "Android"}
	if india {
		body["region"] = "IN"
	}
	resp, err := cloud(auth, api, "/v2/plugin/fetch_plugin", body)
	if err != nil {
		return "", err
	}
	link := downloadLink(resp)
	if link == "" {
		return "", fmt.Errorf("no download_url")
	}
	u, err := url.Parse(link)
	if err != nil || !trusted(u) {
		return "", fmt.Errorf("untrusted plugin URL")
	}
	client := http.Client{Timeout: 35 * time.Second, CheckRedirect: func(req *http.Request, prev []*http.Request) error {
		if !trusted(req.URL) || len(prev) > 4 {
			return http.ErrUseLastResponse
		}
		return nil
	}}
	res, err := client.Get(link)
	if err != nil {
		return "", fmt.Errorf("plugin download failed")
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return "", fmt.Errorf("plugin HTTP %d", res.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, (32<<20)+1))
	if err != nil || len(data) > 32<<20 {
		return "", fmt.Errorf("plugin download incomplete or too large")
	}
	return scanPackage(data)
}

var terms = regexp.MustCompile(`(?i)sendRDTJSONCommandToDevice|sendRDTCommandToDevice|MISS_CMD_\w*|playback|timeline|rdt|(?:1|4|16)x\b`)
var secrets = regexp.MustCompile(`(?i)https?://[^\s"']+|[a-z0-9_+/=-]{40,}|(?:token|secret|password|sign|ssecurity|cookie|authorization|private_key)["'\s:=]+[^,;\s}]+`)

func scanPackage(data []byte) (string, error) {
	z, e := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if e != nil {
		return "", fmt.Errorf("not a plugin ZIP")
	}
	budget := int64(48 << 20)
	hits := []string{}
	counts := map[string]int{}
	files := 0
	for i, f := range z.File {
		if i >= 2048 || budget <= 0 {
			break
		}
		if !regexp.MustCompile(`(?i)\.(js|jsbundle|bundle|json|txt|mjs|html|ts)$`).MatchString(f.Name) {
			continue
		}
		rd, e := f.Open()
		if e != nil {
			continue
		}
		b, e := io.ReadAll(io.LimitReader(rd, budget))
		rd.Close()
		budget -= int64(len(b))
		if e != nil {
			continue
		}
		files++
		for _, m := range terms.FindAllIndex(b, 5000) {
			key := strings.ToLower(string(b[m[0]:m[1]]))
			if counts[key] >= 8 || len(hits) >= 100 {
				continue
			}
			counts[key]++
			sample := b[max(0, m[0]-90):min(len(b), m[1]+110)]
			hits = append(hits, fmt.Sprintf("file %d @%d  %s", i, m[0], secrets.ReplaceAllString(printable(sample), "<redacted>")))
		}
	}
	return encode(object{"files": files, "snippets": hits, "hits": len(hits), "budget_reached": budget == 0 || len(z.File) > 2048}), nil
}
