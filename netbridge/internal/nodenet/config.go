// Package nodenet dials TCP and UDP through one VLESS, Hysteria2 or Trojan node.
//
// It assembles sing-box's protocol clients (VLESS, Trojan, Hysteria2), TLS
// stack (standard TLS, uTLS fingerprints, Reality) and V2Ray transports (WS,
// gRPC, HTTPUpgrade, HTTP/2) directly, without a sing-box Box: no router, no
// DNS module, no interface monitor. The node's own address is resolved by the
// system resolver like any other proxy; targets are always sent unresolved.
//
// The configuration below is the app's schema, shared with the Kotlin side,
// and the result of parsing share links and subscriptions (see links.go).
package nodenet

import (
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/netip"
	"strconv"
	"strings"
)

const (
	TypeVLESS     = "vless"
	TypeHysteria2 = "hysteria2"
	TypeTrojan    = "trojan"

	TransportTCP         = "tcp"
	TransportWebSocket   = "ws"
	TransportGRPC        = "grpc"
	TransportHTTPUpgrade = "httpupgrade"
	TransportHTTP2       = "http"

	FlowVision     = "xtls-rprx-vision"
	ObfsSalamander = "salamander"

	maxConfigJSON = 65536
)

// Supports reports whether a proxy type is handled by this package.
func Supports(proxyType string) bool {
	switch proxyType {
	case TypeVLESS, TypeHysteria2, TypeTrojan:
		return true
	}
	return false
}

// Config is one node. Field names are shared with the app; zero values mean
// "not set". Name is only filled in for parsed links/subscriptions.
type Config struct {
	ID   string `json:"id,omitempty"`
	Name string `json:"name,omitempty"`
	Type string `json:"type"`
	Host string `json:"host"`
	Port int    `json:"port"`

	// VLESS
	UUID string `json:"uuid,omitempty"`
	Flow string `json:"flow,omitempty"`
	// Trojan and Hysteria2
	Password string `json:"password,omitempty"`

	// TLS: always on for Hysteria2; optional for VLESS (Reality implies it) and Trojan.
	TLS              bool     `json:"tls,omitempty"`
	SNI              string   `json:"sni,omitempty"`
	Insecure         bool     `json:"insecure,omitempty"`
	ALPN             []string `json:"alpn,omitempty"`
	Fingerprint      string   `json:"fingerprint,omitempty"` // uTLS ClientHello
	RealityPublicKey string   `json:"realityPublicKey,omitempty"`
	RealityShortID   string   `json:"realityShortId,omitempty"`

	// V2Ray transport (VLESS and Trojan).
	Transport     string `json:"transport,omitempty"`
	Path          string `json:"path,omitempty"`
	TransportHost string `json:"transportHost,omitempty"`
	ServiceName   string `json:"serviceName,omitempty"`

	// Hysteria2
	Obfs         string `json:"obfs,omitempty"`
	ObfsPassword string `json:"obfsPassword,omitempty"`
	// Ports is the port-hopping list, e.g. "20000-30000,40000".
	Ports       string `json:"ports,omitempty"`
	HopInterval int    `json:"hopInterval,omitempty"` // seconds
	// PinSHA256 is the hex SHA-256 of the server certificate (or its public key).
	PinSHA256 string `json:"pinSHA256,omitempty"`
	UpMbps    int    `json:"upMbps,omitempty"`
	DownMbps  int    `json:"downMbps,omitempty"`

	// Roots verifies TLS (the app supplies the platform anchors); nil = Go's system pool.
	Roots *x509.CertPool `json:"-"`
}

var fingerprints = map[string]bool{
	"chrome": true, "firefox": true, "edge": true, "safari": true, "360": true, "qq": true,
	"ios": true, "android": true, "random": true, "randomized": true,
}

// ParseConfig decodes and validates a node. Errors never echo configuration values.
func ParseConfig(data string) (Config, error) {
	var c Config
	if len(data) > maxConfigJSON || json.Unmarshal([]byte(data), &c) != nil {
		return Config{}, errors.New("invalid node configuration JSON")
	}
	if err := c.Normalize(); err != nil {
		return Config{}, err
	}
	return c, nil
}

// Secrets are removed from any error text that leaves the package's callers.
func (c Config) Secrets() []string {
	return []string{c.UUID, c.Password, c.ObfsPassword}
}

// Normalize validates c in place and fills in implied values (canonical
// transport, flow without a TLS-less transport, Hysteria2 port, pin format).
func (c *Config) Normalize() error {
	c.Type = strings.ToLower(strings.TrimSpace(c.Type))
	if !Supports(c.Type) {
		return errors.New("unsupported node type")
	}
	c.Host = strings.TrimSpace(c.Host)
	if strings.HasPrefix(c.Host, "[") && strings.HasSuffix(c.Host, "]") {
		c.Host = c.Host[1 : len(c.Host)-1]
	}
	if !validHost(c.Host) {
		return errors.New("invalid node address")
	}
	for _, s := range []string{c.UUID, c.Flow, c.Password, c.SNI, c.Fingerprint, c.RealityPublicKey, c.RealityShortID,
		c.Transport, c.Path, c.TransportHost, c.ServiceName, c.Obfs, c.ObfsPassword, c.Ports, c.PinSHA256} {
		if len(s) > 4096 || strings.ContainsAny(s, "\x00\r\n") {
			return errors.New("invalid node field")
		}
	}
	if len(c.ALPN) > 8 {
		return errors.New("too many ALPN values")
	}
	alpn := c.ALPN[:0:0]
	for _, p := range c.ALPN {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		if len(p) > 64 || strings.ContainsAny(p, " ,\x00\r\n") {
			return errors.New("invalid ALPN value")
		}
		alpn = append(alpn, p)
	}
	c.ALPN = alpn
	c.Fingerprint = strings.ToLower(strings.TrimSpace(c.Fingerprint))
	if c.Fingerprint != "" && !fingerprints[c.Fingerprint] {
		return errors.New("unsupported uTLS fingerprint")
	}
	c.SNI = strings.TrimSpace(c.SNI)
	if c.SNI != "" && !validHost(c.SNI) {
		return errors.New("invalid SNI")
	}

	switch c.Type {
	case TypeHysteria2:
		return c.normalizeHysteria2()
	case TypeVLESS:
		if strings.TrimSpace(c.UUID) == "" || len(c.UUID) > 64 {
			return errors.New("VLESS needs a UUID")
		}
		c.UUID = strings.TrimSpace(c.UUID)
		c.Password = ""
		c.Flow = strings.TrimSpace(c.Flow)
		if c.Flow == "xtls-rprx-vision-udp443" {
			c.Flow = FlowVision
		}
		if c.Flow != "" && c.Flow != FlowVision {
			return errors.New("unsupported VLESS flow")
		}
		c.RealityPublicKey = strings.TrimSpace(c.RealityPublicKey)
		c.RealityShortID = strings.ToLower(strings.TrimSpace(c.RealityShortID))
		if c.RealityPublicKey != "" {
			if len(c.RealityPublicKey) != 43 || strings.Trim(c.RealityPublicKey, base64URLAlphabet) != "" {
				return errors.New("invalid Reality public key")
			}
			if len(c.RealityShortID) > 16 || len(c.RealityShortID)%2 != 0 || strings.Trim(c.RealityShortID, "0123456789abcdef") != "" {
				return errors.New("invalid Reality short ID")
			}
			c.TLS = true
		} else {
			c.RealityShortID = ""
		}
	case TypeTrojan:
		if c.Password == "" {
			return errors.New("Trojan needs a password")
		}
		c.UUID, c.Flow, c.RealityPublicKey, c.RealityShortID = "", "", "", ""
	}
	if !c.TLS {
		c.SNI, c.Insecure, c.ALPN, c.Fingerprint = "", false, nil, ""
	}
	if c.Port < 1 || c.Port > 65535 {
		return errors.New("invalid node port")
	}
	c.Obfs, c.ObfsPassword, c.Ports, c.HopInterval, c.PinSHA256, c.UpMbps, c.DownMbps = "", "", "", 0, "", 0, 0
	return c.normalizeTransport()
}

const base64URLAlphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

func (c *Config) normalizeTransport() error {
	t := strings.ToLower(strings.TrimSpace(c.Transport))
	switch t {
	case "", "raw", TransportTCP:
		t = TransportTCP
	case "websocket":
		t = TransportWebSocket
	case "gun":
		t = TransportGRPC
	case "h2":
		t = TransportHTTP2
	case TransportWebSocket, TransportGRPC, TransportHTTPUpgrade, TransportHTTP2:
	default:
		return errors.New("unsupported transport")
	}
	c.Transport = t
	c.TransportHost = strings.TrimSpace(c.TransportHost)
	if c.TransportHost != "" && !validHostList(c.TransportHost) {
		return errors.New("invalid transport host")
	}
	switch t {
	case TransportTCP:
		c.Path, c.TransportHost, c.ServiceName = "", "", ""
	case TransportGRPC:
		c.Path, c.TransportHost = "", ""
		c.ServiceName = strings.Trim(strings.TrimSpace(c.ServiceName), "/")
		if strings.ContainsAny(c.ServiceName, " ?#") {
			return errors.New("invalid gRPC service name")
		}
	default:
		c.ServiceName = ""
		if c.Path != "" && !strings.HasPrefix(c.Path, "/") {
			c.Path = "/" + c.Path
		}
		if strings.ContainsAny(c.Path, " #") {
			return errors.New("invalid transport path")
		}
	}
	if c.Flow == FlowVision && (t != TransportTCP || !c.TLS) {
		return errors.New("XTLS Vision needs TLS or Reality over TCP")
	}
	return nil
}

func (c *Config) normalizeHysteria2() error {
	c.UUID, c.Flow, c.RealityPublicKey, c.RealityShortID = "", "", "", ""
	c.TLS = true
	c.Fingerprint = ""
	c.Transport, c.Path, c.TransportHost, c.ServiceName = "", "", "", ""
	c.Obfs = strings.ToLower(strings.TrimSpace(c.Obfs))
	switch {
	case c.Obfs == "" && c.ObfsPassword == "":
	case (c.Obfs == "" || c.Obfs == ObfsSalamander) && c.ObfsPassword != "":
		c.Obfs = ObfsSalamander
	case c.Obfs == ObfsSalamander:
		return errors.New("Salamander obfuscation needs a password")
	default:
		return errors.New("unsupported obfuscation")
	}
	ports, err := normalizePorts(c.Ports)
	if err != nil {
		return err
	}
	c.Ports = ports
	if c.Port == 0 && ports != "" {
		first := ports
		if i := strings.IndexAny(first, ",-"); i >= 0 {
			first = first[:i]
		}
		c.Port, _ = strconv.Atoi(first)
	}
	if c.Port < 1 || c.Port > 65535 {
		return errors.New("invalid node port")
	}
	if c.HopInterval != 0 && (c.HopInterval < 5 || c.HopInterval > 3600) {
		return errors.New("hop interval must be 5 to 3600 seconds")
	}
	if c.Ports == "" {
		c.HopInterval = 0
	}
	pin, err := normalizePin(c.PinSHA256)
	if err != nil {
		return err
	}
	c.PinSHA256 = pin
	if c.UpMbps < 0 || c.UpMbps > 100000 || c.DownMbps < 0 || c.DownMbps > 100000 {
		return errors.New("bandwidth must be 0 to 100000 Mbps")
	}
	return nil
}

// normalizePorts accepts "443", "20000-30000", "443,20000-30000" (also ':' ranges
// and spaces) and returns the canonical "a,b-c" form.
func normalizePorts(text string) (string, error) {
	text = strings.TrimSpace(text)
	if text == "" {
		return "", nil
	}
	var parts []string
	total := 0
	for _, part := range strings.FieldsFunc(text, func(r rune) bool { return r == ',' || r == '/' || r == ' ' }) {
		part = strings.ReplaceAll(part, ":", "-")
		lo, hi, ok := strings.Cut(part, "-")
		start, err1 := strconv.Atoi(lo)
		end := start
		var err2 error
		if ok {
			end, err2 = strconv.Atoi(hi)
		}
		if err1 != nil || err2 != nil || start < 1 || end > 65535 || end < start {
			return "", errors.New("invalid port-hopping range")
		}
		total += end - start + 1
		if total > 65535 || len(parts) >= 64 {
			return "", errors.New("too many port-hopping ranges")
		}
		if start == end {
			parts = append(parts, strconv.Itoa(start))
		} else {
			parts = append(parts, strconv.Itoa(start)+"-"+strconv.Itoa(end))
		}
	}
	return strings.Join(parts, ","), nil
}

// hopRanges converts the canonical list to sing-quic's "start:end" ranges.
func hopRanges(ports string) []string {
	if ports == "" {
		return nil
	}
	var out []string
	for _, part := range strings.Split(ports, ",") {
		lo, hi, ok := strings.Cut(part, "-")
		if !ok {
			hi = lo
		}
		out = append(out, lo+":"+hi)
	}
	return out
}

func normalizePin(text string) (string, error) {
	text = strings.ToLower(strings.NewReplacer(":", "", " ", "", "-", "").Replace(strings.TrimSpace(text)))
	if text == "" {
		return "", nil
	}
	if raw, err := hex.DecodeString(text); err != nil || len(raw) != 32 {
		return "", errors.New("certificate fingerprint must be a SHA-256 hex digest")
	}
	return text, nil
}

func validHost(host string) bool {
	if host == "" || len(host) > 253 || strings.ContainsAny(host, " /\\@?#[]\x00\r\n\t") {
		return false
	}
	if strings.Contains(host, ":") {
		_, err := netip.ParseAddr(host)
		return err == nil
	}
	return true
}

func validHostList(hosts string) bool {
	for _, h := range strings.Split(hosts, ",") {
		h = strings.TrimSpace(h)
		if h != "" && (!validHost(strings.Split(h, ":")[0]) || len(h) > 253) {
			return false
		}
	}
	return true
}

// firstHost returns the first entry of a comma-separated host list.
func firstHost(hosts string) string {
	return strings.TrimSpace(strings.Split(hosts, ",")[0])
}
