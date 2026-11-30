package nodenet

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

const (
	maxSubscriptionBytes = 8 << 20
	maxNodes             = 5000
)

// ParseResult lists the VLESS, Hysteria2 and Trojan nodes found. Skipped
// counts nodes of other protocols, or with features this client cannot carry.
type ParseResult struct {
	Nodes   []Config `json:"nodes"`
	Skipped int      `json:"skipped"`
}

var (
	ErrEmpty         = errors.New("no content")
	ErrTooLarge      = errors.New("subscription is too large")
	ErrUnknownFormat = errors.New("unrecognized subscription format")
	clashProxies     = regexp.MustCompile(`(?m)^proxies:`)
)

// ParseNodes reads a subscription body or pasted text: Base64, a plain list of
// share links, Clash YAML, or sing-box JSON.
func ParseNodes(text string) (ParseResult, error) {
	if len(text) > maxSubscriptionBytes {
		return ParseResult{}, ErrTooLarge
	}
	return parseNodes(text, true)
}

func parseNodes(text string, allowBase64 bool) (ParseResult, error) {
	text = strings.TrimSpace(strings.TrimPrefix(text, "\ufeff"))
	if text == "" {
		return ParseResult{}, ErrEmpty
	}
	switch {
	case text[0] == '{' || text[0] == '[':
		return parseSingBox([]byte(text))
	case clashProxies.MatchString(text):
		return parseClash([]byte(text))
	case strings.Contains(text, "://"):
		return parseLinkList(text), nil
	}
	if allowBase64 {
		if decoded, ok := decodeBase64(text); ok {
			return parseNodes(decoded, false)
		}
	}
	return ParseResult{}, ErrUnknownFormat
}

func (r *ParseResult) add(c Config, err error) {
	if err != nil || len(r.Nodes) >= maxNodes {
		r.Skipped++
		return
	}
	r.Nodes = append(r.Nodes, c)
}

func parseLinkList(text string) ParseResult {
	result := ParseResult{Nodes: []Config{}}
	for _, line := range strings.FieldsFunc(text, func(r rune) bool { return r == '\n' || r == '\r' || r == ' ' || r == '\t' }) {
		if !strings.Contains(line, "://") {
			continue
		}
		result.add(ParseLink(line))
	}
	return result
}

func decodeBase64(text string) (string, bool) {
	compact := strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == ' ' || r == '\t' {
			return -1
		}
		return r
	}, text)
	for _, encoding := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		decoded, err := encoding.DecodeString(compact)
		if err != nil || !utf8.Valid(decoded) {
			continue
		}
		s := string(decoded)
		if strings.Contains(s, "://") || clashProxies.MatchString(s) || strings.HasPrefix(strings.TrimSpace(s), "{") {
			return s, true
		}
	}
	return "", false
}

// --- Clash / mihomo YAML -----------------------------------------------------

func parseClash(data []byte) (ParseResult, error) {
	var doc struct {
		Proxies []map[string]any `yaml:"proxies"`
	}
	if err := yaml.Unmarshal(data, &doc); err != nil {
		return ParseResult{}, ErrUnknownFormat
	}
	result := ParseResult{Nodes: []Config{}}
	for _, proxy := range doc.Proxies {
		result.add(clashNode(proxy))
	}
	return result, nil
}

func clashNode(m map[string]any) (Config, error) {
	kind := strings.ToLower(str(m, "type"))
	c := Config{Name: str(m, "name"), Host: str(m, "server"), Port: intOf(m["port"])}
	switch kind {
	case "vless":
		c.Type = TypeVLESS
		c.UUID = str(m, "uuid")
		c.Flow = str(m, "flow")
		c.TLS = boolOf(m["tls"])
		if enc := strings.ToLower(str(m, "encryption")); enc != "" && enc != "none" {
			return Config{}, ErrUnsupported
		}
		if reality := mapOf(m["reality-opts"]); reality != nil {
			c.TLS = true
			c.RealityPublicKey = str(reality, "public-key")
			c.RealityShortID = str(reality, "short-id")
		}
	case "trojan":
		c.Type = TypeTrojan
		c.Password = str(m, "password")
		c.TLS = true
		if mapOf(m["reality-opts"]) != nil {
			return Config{}, ErrUnsupported
		}
	case "hysteria2", "hy2":
		c.Type = TypeHysteria2
		c.Password = first(str(m, "password"), str(m, "auth"))
		c.Ports = first(str(m, "ports"), str(m, "mport"))
		c.HopInterval = parseSeconds(str(m, "hop-interval"))
		c.Obfs = str(m, "obfs")
		c.ObfsPassword = str(m, "obfs-password")
		c.PinSHA256 = str(m, "fingerprint")
		c.UpMbps = parseMbps(str(m, "up"))
		c.DownMbps = parseMbps(str(m, "down"))
	default:
		return Config{}, ErrUnsupported
	}
	c.SNI = first(str(m, "servername"), str(m, "sni"))
	c.Insecure = boolOf(m["skip-cert-verify"])
	c.ALPN = strList(m["alpn"])
	if c.Type != TypeHysteria2 {
		c.Fingerprint = knownFingerprint(str(m, "client-fingerprint"))
		switch network := strings.ToLower(str(m, "network")); network {
		case "", "tcp":
		case "ws":
			c.Transport = TransportWebSocket
			opts := mapOf(m["ws-opts"])
			c.Path = str(opts, "path")
			headers := mapOf(opts["headers"])
			c.TransportHost = first(str(headers, "Host"), str(headers, "host"))
			if boolOf(opts["v2ray-http-upgrade"]) {
				c.Transport = TransportHTTPUpgrade
			} else if ed := intOf(opts["max-early-data"]); ed > 0 && !strings.Contains(c.Path, "ed=") {
				separator := "?"
				if strings.Contains(c.Path, "?") {
					separator = "&"
				}
				c.Path += separator + "ed=" + strconv.Itoa(ed)
			}
		case "grpc":
			c.Transport = TransportGRPC
			c.ServiceName = str(mapOf(m["grpc-opts"]), "grpc-service-name")
		case "h2":
			c.Transport = TransportHTTP2
			opts := mapOf(m["h2-opts"])
			c.Path = str(opts, "path")
			c.TransportHost = strings.Join(strList(opts["host"]), ",")
		default:
			return Config{}, ErrUnsupported // http (HTTP/1.1 obfuscation), xhttp, …
		}
	}
	return finishParsed(c)
}

func str(m map[string]any, key string) string {
	if m == nil {
		return ""
	}
	switch v := m[key].(type) {
	case string:
		return strings.TrimSpace(v)
	case int, int64, uint64, float64, bool:
		return strings.TrimSpace(strings.Trim(jsonText(v), "\""))
	}
	return ""
}

func jsonText(v any) string {
	data, _ := json.Marshal(v)
	return string(data)
}

func intOf(v any) int {
	switch n := v.(type) {
	case int:
		return n
	case int64:
		return int(n)
	case uint64:
		return int(n)
	case float64:
		return int(n)
	case string:
		i, _ := strconv.Atoi(strings.TrimSpace(n))
		return i
	}
	return 0
}

func boolOf(v any) bool {
	switch b := v.(type) {
	case bool:
		return b
	case string:
		return truthy(b)
	case int:
		return b != 0
	}
	return false
}

func mapOf(v any) map[string]any {
	switch m := v.(type) {
	case map[string]any:
		return m
	case map[any]any:
		out := make(map[string]any, len(m))
		for k, value := range m {
			if key, ok := k.(string); ok {
				out[key] = value
			}
		}
		return out
	}
	return nil
}

func strList(v any) []string {
	switch l := v.(type) {
	case string:
		return splitList(l)
	case []any:
		var out []string
		for _, item := range l {
			if s, ok := item.(string); ok && strings.TrimSpace(s) != "" {
				out = append(out, strings.TrimSpace(s))
			}
		}
		return out
	}
	return nil
}

// --- sing-box JSON -------------------------------------------------------------

// listable accepts a JSON string or an array of strings (sing-box's Listable).
type listable []string

func (l *listable) UnmarshalJSON(data []byte) error {
	var one string
	if json.Unmarshal(data, &one) == nil {
		*l = splitList(one)
		return nil
	}
	var many []string
	if err := json.Unmarshal(data, &many); err != nil {
		return err
	}
	*l = many
	return nil
}

type singBoxOutbound struct {
	Type        string   `json:"type"`
	Tag         string   `json:"tag"`
	Server      string   `json:"server"`
	ServerPort  int      `json:"server_port"`
	ServerPorts listable `json:"server_ports"`
	HopInterval string   `json:"hop_interval"`
	UUID        string   `json:"uuid"`
	Flow        string   `json:"flow"`
	Password    string   `json:"password"`
	UpMbps      int      `json:"up_mbps"`
	DownMbps    int      `json:"down_mbps"`
	Obfs        *struct {
		Type     string `json:"type"`
		Password string `json:"password"`
	} `json:"obfs"`
	TLS *struct {
		Enabled    bool     `json:"enabled"`
		ServerName string   `json:"server_name"`
		Insecure   bool     `json:"insecure"`
		ALPN       listable `json:"alpn"`
		UTLS       *struct {
			Enabled     bool   `json:"enabled"`
			Fingerprint string `json:"fingerprint"`
		} `json:"utls"`
		Reality *struct {
			Enabled   bool   `json:"enabled"`
			PublicKey string `json:"public_key"`
			ShortID   string `json:"short_id"`
		} `json:"reality"`
	} `json:"tls"`
	Transport *struct {
		Type         string              `json:"type"`
		Path         string              `json:"path"`
		Headers      map[string]listable `json:"headers"`
		Host         listable            `json:"host"`
		ServiceName  string              `json:"service_name"`
		MaxEarlyData int                 `json:"max_early_data"`
	} `json:"transport"`
}

// Entries that only route or group nodes are neither nodes nor skipped nodes.
var singBoxNonNodes = map[string]bool{"selector": true, "urltest": true, "direct": true, "block": true, "dns": true}

func parseSingBox(data []byte) (ParseResult, error) {
	var outbounds []json.RawMessage
	data = bytes.TrimSpace(data)
	if data[0] == '[' {
		if json.Unmarshal(data, &outbounds) != nil {
			return ParseResult{}, ErrUnknownFormat
		}
	} else {
		var doc struct {
			Outbounds []json.RawMessage `json:"outbounds"`
			Endpoints []json.RawMessage `json:"endpoints"`
		}
		if json.Unmarshal(data, &doc) != nil {
			return ParseResult{}, ErrUnknownFormat
		}
		outbounds = append(doc.Outbounds, doc.Endpoints...)
	}
	result := ParseResult{Nodes: []Config{}}
	for _, raw := range outbounds {
		var o singBoxOutbound
		if json.Unmarshal(raw, &o) != nil {
			result.Skipped++
			continue
		}
		if singBoxNonNodes[strings.ToLower(o.Type)] {
			continue
		}
		result.add(singBoxNode(o))
	}
	return result, nil
}

func singBoxNode(o singBoxOutbound) (Config, error) {
	c := Config{Name: o.Tag, Host: o.Server, Port: o.ServerPort}
	switch strings.ToLower(o.Type) {
	case TypeVLESS:
		c.Type, c.UUID, c.Flow = TypeVLESS, o.UUID, o.Flow
	case TypeTrojan:
		c.Type, c.Password = TypeTrojan, o.Password
	case TypeHysteria2:
		c.Type, c.Password = TypeHysteria2, o.Password
		var ranges []string
		for _, r := range o.ServerPorts {
			ranges = append(ranges, strings.ReplaceAll(r, ":", "-"))
		}
		c.Ports = strings.Join(ranges, ",")
		if d, err := time.ParseDuration(o.HopInterval); err == nil {
			c.HopInterval = int(d / time.Second)
		}
		c.UpMbps, c.DownMbps = o.UpMbps, o.DownMbps
		if o.Obfs != nil {
			c.Obfs, c.ObfsPassword = o.Obfs.Type, o.Obfs.Password
		}
	default:
		return Config{}, ErrUnsupported
	}
	if t := o.TLS; t != nil && t.Enabled {
		c.TLS, c.SNI, c.Insecure, c.ALPN = true, t.ServerName, t.Insecure, t.ALPN
		if t.UTLS != nil && t.UTLS.Enabled {
			c.Fingerprint = knownFingerprint(t.UTLS.Fingerprint)
		}
		if t.Reality != nil && t.Reality.Enabled {
			if c.Type != TypeVLESS {
				return Config{}, ErrUnsupported
			}
			c.RealityPublicKey, c.RealityShortID = t.Reality.PublicKey, t.Reality.ShortID
		}
	}
	if t := o.Transport; t != nil && c.Type != TypeHysteria2 {
		c.Transport = t.Type
		switch t.Type {
		case TransportWebSocket:
			c.Path = t.Path
			if host := t.Headers["Host"]; len(host) > 0 {
				c.TransportHost = host[0]
			}
			if t.MaxEarlyData > 0 && !strings.Contains(c.Path, "ed=") {
				separator := "?"
				if strings.Contains(c.Path, "?") {
					separator = "&"
				}
				c.Path += separator + "ed=" + strconv.Itoa(t.MaxEarlyData)
			}
		case TransportHTTPUpgrade:
			c.Path = t.Path
			c.TransportHost = first(strings.Join(t.Host, ","), strings.Join(t.Headers["Host"], ","))
		case TransportHTTP2:
			c.Path = t.Path
			c.TransportHost = strings.Join(t.Host, ",")
		case TransportGRPC:
			c.ServiceName = t.ServiceName
		default:
			return Config{}, ErrUnsupported // quic and future transports.
		}
	}
	return finishParsed(c)
}
