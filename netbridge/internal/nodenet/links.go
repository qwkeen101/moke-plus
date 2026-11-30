package nodenet

import (
	"errors"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"
)

// ErrUnsupported marks a node of another protocol, or a feature this client
// cannot carry (for example XHTTP). Such nodes are skipped, not reported as errors.
var ErrUnsupported = errors.New("unsupported node")

// ParseLink parses one vless://, trojan://, hy2:// or hysteria2:// share link.
func ParseLink(raw string) (Config, error) {
	l, err := splitLink(strings.TrimSpace(raw))
	if err != nil {
		return Config{}, err
	}
	var c Config
	switch l.scheme {
	case "vless":
		c, err = parseVLESSLink(l)
	case "trojan":
		c, err = parseTrojanLink(l)
	case "hy2", "hysteria2":
		c, err = parseHysteria2Link(l)
	default:
		return Config{}, ErrUnsupported
	}
	if err != nil {
		return Config{}, err
	}
	return finishParsed(c)
}

// finishParsed names, clamps and validates a node read from a link or subscription.
func finishParsed(c Config) (Config, error) {
	c.Name = cleanName(c.Name)
	if c.HopInterval > 0 {
		c.HopInterval = max(5, min(c.HopInterval, 3600))
	}
	if err := c.Normalize(); err != nil {
		return Config{}, err
	}
	if c.Name == "" {
		c.Name = defaultName(c)
	}
	return c, nil
}

type link struct {
	scheme string
	user   string
	host   string
	port   string
	query  url.Values
	name   string
}

// splitLink splits by hand: Hysteria2 links may carry a port list
// ("host:443,20000-30000") that net/url rejects.
func splitLink(raw string) (link, error) {
	scheme, rest, ok := strings.Cut(raw, "://")
	if !ok || scheme == "" {
		return link{}, errors.New("not a share link")
	}
	l := link{scheme: strings.ToLower(scheme)}
	if i := strings.IndexByte(rest, '#'); i >= 0 {
		l.name = cleanName(unescape(rest[i+1:]))
		rest = rest[:i]
	}
	query := ""
	if i := strings.IndexByte(rest, '?'); i >= 0 {
		query, rest = rest[i+1:], rest[:i]
	}
	if i := strings.IndexByte(rest, '/'); i >= 0 {
		rest = rest[:i]
	}
	if i := strings.LastIndexByte(rest, '@'); i >= 0 {
		l.user = unescape(rest[:i])
		rest = rest[i+1:]
	}
	if strings.HasPrefix(rest, "[") {
		end := strings.IndexByte(rest, ']')
		if end < 0 {
			return link{}, errors.New("invalid IPv6 address in link")
		}
		l.host = rest[1:end]
		l.port = strings.TrimPrefix(rest[end+1:], ":")
	} else if i := strings.LastIndexByte(rest, ':'); i >= 0 {
		l.host, l.port = rest[:i], rest[i+1:]
	} else {
		l.host = rest
	}
	l.host = unescape(l.host)
	values, err := url.ParseQuery(query)
	if err != nil {
		// Keep what parsed; links in the wild often carry stray '%' characters.
		values = lenientQuery(query)
	}
	l.query = lowerKeys(values)
	return l, nil
}

func parseVLESSLink(l link) (Config, error) {
	q := l.query
	c := Config{Type: TypeVLESS, Name: l.name, Host: l.host, UUID: l.user}
	c.Port, _ = strconv.Atoi(l.port)
	if enc := strings.ToLower(q.Get("encryption")); enc != "" && enc != "none" {
		return Config{}, ErrUnsupported
	}
	switch strings.ToLower(q.Get("security")) {
	case "", "none":
	case "tls", "xtls":
		c.TLS = true
	case "reality":
		c.TLS = true
		c.RealityPublicKey = q.Get("pbk")
		c.RealityShortID = q.Get("sid")
	default:
		return Config{}, ErrUnsupported
	}
	c.Flow = q.Get("flow")
	applyLinkTLS(q, &c)
	if err := applyLinkTransport(q, &c); err != nil {
		return Config{}, err
	}
	return c, nil
}

func parseTrojanLink(l link) (Config, error) {
	q := l.query
	c := Config{Type: TypeTrojan, Name: l.name, Host: l.host, Password: l.user, TLS: true}
	c.Port, _ = strconv.Atoi(l.port)
	if c.Port == 0 {
		c.Port = 443
	}
	switch strings.ToLower(q.Get("security")) {
	case "", "tls", "xtls":
	case "none":
		c.TLS = false
	default:
		return Config{}, ErrUnsupported
	}
	applyLinkTLS(q, &c)
	if err := applyLinkTransport(q, &c); err != nil {
		return Config{}, err
	}
	return c, nil
}

func parseHysteria2Link(l link) (Config, error) {
	q := l.query
	c := Config{Type: TypeHysteria2, Name: l.name, Host: l.host, Password: l.user, TLS: true}
	switch {
	case l.port == "":
		c.Port = 443
	case strings.ContainsAny(l.port, ",-"):
		c.Ports = l.port // Port list in the authority: hop across all of them.
	default:
		c.Port, _ = strconv.Atoi(l.port)
	}
	if c.Ports == "" {
		c.Ports = first(q.Get("mport"), q.Get("ports"))
	}
	c.Obfs = q.Get("obfs")
	c.ObfsPassword = first(q.Get("obfs-password"), q.Get("obfs_password"), q.Get("obfspassword"))
	c.SNI = first(q.Get("sni"), q.Get("peer"))
	c.Insecure = truthy(q.Get("insecure")) || truthy(q.Get("allowinsecure"))
	c.PinSHA256 = first(q.Get("pinsha256"), q.Get("pin"))
	c.ALPN = splitList(q.Get("alpn"))
	c.UpMbps = parseMbps(first(q.Get("up"), q.Get("upmbps")))
	c.DownMbps = parseMbps(first(q.Get("down"), q.Get("downmbps")))
	c.HopInterval = parseSeconds(first(q.Get("hop_interval"), q.Get("hopinterval"), q.Get("hop-interval")))
	return c, nil
}

func applyLinkTLS(q url.Values, c *Config) {
	c.SNI = first(q.Get("sni"), q.Get("peer"), q.Get("servername"))
	c.Fingerprint = knownFingerprint(q.Get("fp"))
	c.ALPN = splitList(q.Get("alpn"))
	c.Insecure = truthy(q.Get("allowinsecure")) || truthy(q.Get("insecure"))
}

func applyLinkTransport(q url.Values, c *Config) error {
	network := strings.ToLower(first(q.Get("type"), q.Get("network")))
	switch network {
	case "", "tcp", "raw":
		if strings.EqualFold(q.Get("headertype"), "http") {
			return ErrUnsupported // HTTP/1.1 header obfuscation over TCP.
		}
		network = TransportTCP
	case "ws", "websocket", "grpc", "gun", "httpupgrade", "http", "h2":
	default:
		return ErrUnsupported // xhttp/splithttp, kcp, quic, …
	}
	c.Transport = network
	c.Path = q.Get("path")
	c.TransportHost = q.Get("host")
	c.ServiceName = first(q.Get("servicename"), q.Get("service_name"))
	if (network == "grpc" || network == "gun") && c.ServiceName == "" {
		c.ServiceName = c.Path
	}
	return nil
}

func knownFingerprint(fp string) string {
	fp = strings.ToLower(strings.TrimSpace(fp))
	if fingerprints[fp] {
		return fp
	}
	return "" // "none", empty, or a fingerprint uTLS here does not offer.
}

// --- small parsing helpers -------------------------------------------------------

func first(values ...string) string {
	for _, v := range values {
		if v = strings.TrimSpace(v); v != "" {
			return v
		}
	}
	return ""
}

func truthy(v string) bool {
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "1", "true", "yes", "on":
		return true
	}
	return false
}

func splitList(v string) []string {
	var out []string
	for _, p := range strings.Split(v, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

func unescape(s string) string {
	if u, err := url.PathUnescape(s); err == nil {
		return u
	}
	return s
}

func lenientQuery(query string) url.Values {
	values := url.Values{}
	for _, part := range strings.Split(query, "&") {
		key, value, _ := strings.Cut(part, "=")
		if key != "" {
			values.Add(unescape(key), unescape(strings.ReplaceAll(value, "+", " ")))
		}
	}
	return values
}

func lowerKeys(values url.Values) url.Values {
	out := url.Values{}
	for k, v := range values {
		out[strings.ToLower(k)] = append(out[strings.ToLower(k)], v...)
	}
	return out
}

// cleanName drops control characters and bounds the length of a node name.
func cleanName(name string) string {
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return -1
		}
		return r
	}, name)
	name = strings.TrimSpace(name)
	if r := []rune(name); len(r) > 64 {
		name = strings.TrimSpace(string(r[:64]))
	}
	return name
}

func defaultName(c Config) string {
	host := c.Host
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	port := strconv.Itoa(c.Port)
	if c.Port == 0 && c.Ports != "" {
		port = strings.Split(c.Ports, ",")[0]
	}
	return host + ":" + port
}

// parseMbps reads "100", "100 Mbps", "1 Gbps" or "500 kbps" as whole Mbps.
func parseMbps(v string) int {
	v = strings.ToLower(strings.TrimSpace(v))
	if v == "" {
		return 0
	}
	end := 0
	for end < len(v) && (v[end] >= '0' && v[end] <= '9' || v[end] == '.') {
		end++
	}
	number, err := strconv.ParseFloat(v[:end], 64)
	if err != nil || number < 0 {
		return 0
	}
	switch unit := strings.TrimSpace(v[end:]); {
	case strings.HasPrefix(unit, "g"):
		number *= 1000
	case strings.HasPrefix(unit, "k"):
		number /= 1000
	case unit == "bps":
		number /= 1_000_000
	}
	if number > 100000 {
		return 100000
	}
	return int(number + 0.5)
}

// parseSeconds reads "30", "30s" or "1m" as whole seconds.
func parseSeconds(v string) int {
	v = strings.TrimSpace(v)
	if v == "" {
		return 0
	}
	if n, err := strconv.Atoi(v); err == nil {
		return n
	}
	if d, err := time.ParseDuration(v); err == nil {
		return int(d / time.Second)
	}
	return 0
}
