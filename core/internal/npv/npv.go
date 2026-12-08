// Package npv reads NapsternetV config exports for the Xray mode:
// ".npvt" files (NPVT1, AES-CTR with the key in white-box tables, wb.bin)
// and plain NPVO1 exports. Only unlocked configs are imported: a config
// whose author locked it (hidden details, password, device binding) is
// refused, as are expired ones.
//
// The table layout and cipher follow the NpvtCodec.kt and NpvoCodec.kt
// readers of Aether (github.com/QW-AI-Code/Aether, AGPL-3.0); wb.bin is
// taken from it unchanged.
package npv

import (
	_ "embed"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/xray"
)

//go:embed wb.bin
var tableFile []byte

const block = 16

var shift = [block]int{0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11}

type tables struct {
	rounds  int
	xor     []byte
	ty, mb  []uint32
	lastBox []byte
}

var (
	tabOnce sync.Once
	tab     *tables
	tabErr  error
)

func load() (*tables, error) {
	tabOnce.Do(func() { tab, tabErr = parseTables(tableFile) })
	return tab, tabErr
}

func parseTables(b []byte) (*tables, error) {
	if len(b) < 5 || string(b[:4]) != "AWB1" {
		return nil, errors.New("npv: not a table file")
	}
	rounds := int(b[4]) - 1
	xorLen, boxLen := rounds*96*256, rounds*16*256
	if rounds < 1 || len(b) != 5+xorLen+boxLen*8+16*256 {
		return nil, errors.New("npv: table file has the wrong size")
	}
	p := 5
	t := &tables{rounds: rounds, xor: b[p : p+xorLen]}
	p += xorLen
	u32s := func() []uint32 {
		out := make([]uint32, boxLen)
		for i := range out {
			out[i] = binary.BigEndian.Uint32(b[p+i*4:])
		}
		p += boxLen * 4
		return out
	}
	t.ty = u32s()
	t.mb = u32s()
	t.lastBox = b[p : p+16*256]
	return t, nil
}

func (t *tables) x(r, i int, a, b uint32) uint32 {
	return uint32(t.xor[((r*96+i)*16+int(a&15))*16+int(b&15)])
}

func shiftRows(b [block]uint32) (o [block]uint32) {
	for i := range o {
		o[i] = b[shift[i]]
	}
	return o
}

func (t *tables) encrypt(in [block]uint32) [block]byte {
	b := in
	for r := 0; r < t.rounds; r++ {
		b = shiftRows(b)
		for c := 0; c < 4; c++ {
			o := c * 4
			for pass := 0; pass < 2; pass++ {
				box := t.ty
				if pass == 1 {
					box = t.mb
				}
				var v [4]uint32
				for j := 0; j < 4; j++ {
					v[j] = box[(r*16+o+j)*256+int(b[o+j]&0xff)]
				}
				for j := 0; j < 4; j++ {
					k := c*24 + j*6
					s1, s2 := uint(28-j*8), uint(24-j*8)
					e0 := t.x(r, k, v[0]>>s1, v[1]>>s1)
					e1 := t.x(r, k+1, v[2]>>s1, v[3]>>s1)
					e2 := t.x(r, k+2, v[0]>>s2, v[1]>>s2)
					e3 := t.x(r, k+3, v[2]>>s2, v[3]>>s2)
					b[o+j] = (t.x(r, k+4, e0, e1)<<4 | t.x(r, k+5, e2, e3)) & 0xff
				}
			}
		}
	}
	b = shiftRows(b)
	var out [block]byte
	for i := range out {
		out[i] = t.lastBox[i*256+int(b[i])]
	}
	return out
}

func (t *tables) ctr(data []byte) ([]byte, error) {
	if len(data) < block {
		return nil, errors.New("npv: truncated part")
	}
	var counter [block]uint32
	for i := range counter {
		counter[i] = uint32(data[i])
	}
	out := make([]byte, len(data)-block)
	var stream [block]byte
	for i := range out {
		pos := i & 15
		if pos == 0 {
			stream = t.encrypt(counter)
			for k := 15; k >= 0; k-- {
				counter[k] = (counter[k] + 1) & 0xff
				if counter[k] != 0 {
					break
				}
			}
		}
		out[i] = stream[pos] ^ data[block+i]
	}
	return out, nil
}

func b64(s string) ([]byte, error) {
	s = strings.Join(strings.Fields(s), "")
	for _, enc := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if b, err := enc.DecodeString(s); err == nil {
			return b, nil
		}
	}
	return nil, errors.New("not base64")
}

// LooksLike reports a NapsternetV export.
func LooksLike(text string) bool {
	t := strings.TrimLeft(text, "\ufeff \r\n\t")
	return strings.HasPrefix(t, "NPVT1") || strings.HasPrefix(t, "NPVTSUB1") || strings.HasPrefix(t, "NPVO1")
}

// Decrypt returns an .npvt file's version, servers JSON and lock JSON.
func Decrypt(text string) (int, string, string, error) {
	t, err := load()
	if err != nil {
		return 0, "", "", err
	}
	body := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(text), "\ufeff"))
	switch {
	case strings.HasPrefix(body, "NPVTSUB1"):
		body = body[len("NPVTSUB1"):]
	case strings.HasPrefix(body, "NPVT1"):
		body = body[len("NPVT1"):]
	default:
		return 0, "", "", errors.New("not an NPVT1 file")
	}
	var parts []string
	for _, p := range strings.Split(body, ",") {
		if p = strings.TrimSpace(p); p != "" {
			parts = append(parts, p)
		}
	}
	if len(parts) != 3 {
		return 0, "", "", fmt.Errorf("unexpected npvt layout (%d parts)", len(parts))
	}
	var plain [3]string
	for i, p := range parts {
		bin, err := b64(p)
		if err != nil {
			return 0, "", "", errors.New("an npvt part is not base64")
		}
		dec, err := t.ctr(bin)
		if err != nil {
			return 0, "", "", err
		}
		plain[i] = strings.TrimSpace(string(dec))
	}
	v, err := strconv.Atoi(plain[0])
	if err != nil {
		return 0, "", "", errors.New("the npvt file could not be decrypted")
	}
	if v > 1 {
		return 0, "", "", fmt.Errorf("this npvt file is a newer format (version %d)", v)
	}
	return v, plain[1], plain[2], nil
}

// npvoValue decodes the "npvs1:" encoding NPVO1 uses for strings.
func npvoValue(v any, depth int) any {
	if depth > 48 {
		return v
	}
	switch x := v.(type) {
	case string:
		if s, ok := strings.CutPrefix(x, "npvs1:"); ok {
			if b, err := b64(s); err == nil {
				return string(b)
			}
		}
	case map[string]any:
		for k, e := range x {
			x[k] = npvoValue(e, depth+1)
		}
	case []any:
		for i, e := range x {
			x[i] = npvoValue(e, depth+1)
		}
	}
	return v
}

// ErrLocked is returned for configs their author locked.
var ErrLocked = errors.New("this config is locked by its author; only unlocked NapsternetV configs can be imported")

func str(m map[string]any, k string) string {
	switch v := m[k].(type) {
	case string:
		return strings.TrimSpace(v)
	case float64:
		return strconv.FormatFloat(v, 'f', -1, 64)
	case bool:
		return strconv.FormatBool(v)
	}
	return ""
}

func lockOf(m map[string]any) error {
	if m == nil {
		return nil
	}
	if str(m, "isLocked") == "true" || str(m, "password") != "" || str(m, "deviceIds") != "" {
		return ErrLocked
	}
	if exp := expiry(str(m, "expiryDate")); !exp.IsZero() && exp.Before(time.Now()) {
		return errors.New("this config has expired")
	}
	return nil
}

func expiry(s string) time.Time {
	if s == "" {
		return time.Time{}
	}
	if n, err := strconv.ParseInt(s, 10, 64); err == nil {
		if n < 100_000_000_000 {
			return time.Unix(n, 0)
		}
		return time.UnixMilli(n)
	}
	for _, f := range []string{"2006-01-02T15:04:05", "2006-01-02 15:04:05", "2006-01-02 15:04", "2006-01-02", "2006/01/02"} {
		if len(s) >= len(f) {
			if t, err := time.Parse(f, s[:len(f)]); err == nil {
				return t
			}
		}
	}
	return time.Time{}
}

// Parse reads an export into Xray configs.
func Parse(text string) ([]xray.Config, error) {
	t := strings.TrimLeft(text, "\ufeff \r\n\t")
	var servers []any
	var global map[string]any
	if strings.HasPrefix(t, "NPVO1") {
		var root map[string]any
		if err := json.Unmarshal([]byte(strings.TrimSpace(t[len("NPVO1"):])), &root); err != nil {
			return nil, errors.New("the NPVO1 file is not JSON")
		}
		for _, k := range []string{"lockConfig", "policy", "lock", "isLocked"} {
			if _, ok := root[k]; ok {
				return nil, ErrLocked
			}
		}
		root = npvoValue(root, 0).(map[string]any)
		servers, _ = root["configs"].([]any)
	} else {
		_, sv, lk, err := Decrypt(t)
		if err != nil {
			return nil, err
		}
		if err := json.Unmarshal([]byte(sv), &servers); err != nil {
			return nil, errors.New("the npvt file could not be decrypted")
		}
		_ = json.Unmarshal([]byte(lk), &global)
	}
	var out []xray.Config
	var firstErr error
	for i, el := range servers {
		s, ok := el.(map[string]any)
		if !ok {
			continue
		}
		lock := global
		if l, ok := s["lockConfig"].(map[string]any); ok {
			lock = l
		}
		if err := lockOf(lock); err != nil {
			return nil, err
		}
		if typ := strings.ToUpper(str(s, "type")); typ != "" && typ != "V2RAY" {
			if firstErr == nil {
				firstErr = fmt.Errorf("NapsternetV %s servers are not supported", typ)
			}
			continue
		}
		p, _ := s["v2rayProfile"].(map[string]any)
		if p == nil {
			continue
		}
		c, err := fromProfile(p)
		if err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		name := str(s, "name")
		if name == "" {
			name = str(p, "remarks")
		}
		if name == "" {
			name = "NapsternetV"
		}
		if len(servers) > 1 {
			name = fmt.Sprintf("%s #%d", name, i+1)
		}
		c.Name = name
		out = append(out, c)
	}
	if len(out) == 0 {
		if firstErr == nil {
			firstErr = errors.New("the file holds no usable server")
		}
		return nil, firstErr
	}
	return out, nil
}

// fromProfile turns a V2Ray profile into a share link (or takes its
// embedded Xray JSON) and reads it.
func fromProfile(p map[string]any) (xray.Config, error) {
	if emb := str(p, "v2rayJson"); emb != "" {
		if c, err := xray.Parse(emb); err == nil {
			if c.Raw == "" {
				c.Raw = emb
			}
			return c, nil
		}
	}
	host, port := str(p, "server"), str(p, "serverPort")
	if host == "" || port == "" {
		return xray.Config{}, errors.New("a NapsternetV server has no address")
	}
	hp := net.JoinHostPort(host, port)
	q := url.Values{}
	set := func(k, v string) {
		if v != "" {
			q.Set(k, v)
		}
	}
	network := str(p, "network")
	if network == "" {
		network = "tcp"
	}
	set("type", network)
	set("security", str(p, "security"))
	set("host", str(p, "host"))
	set("path", str(p, "path"))
	set("sni", str(p, "sni"))
	set("fp", str(p, "fingerPrint"))
	set("alpn", str(p, "alpn"))
	set("flow", str(p, "flow"))
	set("pbk", str(p, "publicKey"))
	set("sid", str(p, "shortId"))
	set("spx", str(p, "spiderX"))
	set("headerType", str(p, "headerType"))
	set("serviceName", str(p, "serviceName"))
	mode := str(p, "xhttpMode")
	if mode == "" {
		mode = str(p, "mode")
	}
	set("mode", mode)
	if str(p, "tlsAllowInsecure") == "true" || str(p, "insecure") == "true" {
		q.Set("allowInsecure", "1")
	}
	id, method := str(p, "password"), str(p, "method")
	var link string
	switch str(p, "configType") {
	case "1":
		aid := str(p, "alterId")
		if aid == "" {
			aid = "0"
		}
		if method == "" {
			method = "auto"
		}
		v := map[string]string{"v": "2", "add": host, "port": port, "id": id, "aid": aid, "scy": method,
			"net": network, "type": str(p, "headerType"), "host": str(p, "host"), "path": str(p, "path"),
			"tls": str(p, "security"), "sni": str(p, "sni"), "fp": str(p, "fingerPrint"), "alpn": str(p, "alpn")}
		if network == "grpc" {
			v["path"] = str(p, "serviceName")
		}
		b, _ := json.Marshal(v)
		link = "vmess://" + base64.StdEncoding.EncodeToString(b)
	case "3":
		link = "ss://" + base64.RawURLEncoding.EncodeToString([]byte(method+":"+id)) + "@" + hp
	case "5":
		if method == "" {
			method = "none"
		}
		q.Set("encryption", method)
		link = "vless://" + url.PathEscape(id) + "@" + hp + "?" + q.Encode()
	case "6":
		link = "trojan://" + url.PathEscape(id) + "@" + hp + "?" + q.Encode()
	default:
		return xray.Config{}, fmt.Errorf("NapsternetV config type %s is not supported", str(p, "configType"))
	}
	c, err := xray.Parse(link)
	c.Raw = link
	return c, err
}
