package nodenet

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha224"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"math/big"
	"net"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/briqt/moke/netbridge/internal/codes"
)

const (
	testUUID = "b831381d-6324-4d53-ad4f-8cda48b30811"
	testPBK  = "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0"
)

func TestNormalizeDefaultsAndRejections(t *testing.T) {
	c := Config{Type: "VLESS", Host: "[2001:db8::1]", Port: 443, UUID: testUUID, RealityPublicKey: testPBK, RealityShortID: "6BA8", Transport: "raw"}
	if err := c.Normalize(); err != nil {
		t.Fatal(err)
	}
	if c.Type != TypeVLESS || c.Host != "2001:db8::1" || !c.TLS || c.Transport != TransportTCP || c.RealityShortID != "6ba8" {
		t.Fatalf("normalized %+v", c)
	}
	if o := c.tlsOptions(); o.Reality == nil || o.UTLS == nil || o.UTLS.Fingerprint != "chrome" {
		t.Fatalf("Reality must use a uTLS fingerprint: %+v", o)
	}
	for name, bad := range map[string]Config{
		"vision without TLS":  {Type: TypeVLESS, Host: "a.example", Port: 443, UUID: testUUID, Flow: FlowVision},
		"vision over ws":      {Type: TypeVLESS, Host: "a.example", Port: 443, UUID: testUUID, Flow: FlowVision, TLS: true, Transport: "ws"},
		"unknown flow":        {Type: TypeVLESS, Host: "a.example", Port: 443, UUID: testUUID, Flow: "xtls-rprx-direct"},
		"short reality key":   {Type: TypeVLESS, Host: "a.example", Port: 443, UUID: testUUID, RealityPublicKey: "abc"},
		"odd short ID":        {Type: TypeVLESS, Host: "a.example", Port: 443, UUID: testUUID, RealityPublicKey: testPBK, RealityShortID: "abc"},
		"no UUID":             {Type: TypeVLESS, Host: "a.example", Port: 443},
		"trojan no password":  {Type: TypeTrojan, Host: "a.example", Port: 443, TLS: true},
		"bad port":            {Type: TypeTrojan, Host: "a.example", Port: 70000, Password: "p"},
		"bad host":            {Type: TypeTrojan, Host: "a b", Port: 443, Password: "p"},
		"bad fingerprint":     {Type: TypeTrojan, Host: "a.example", Port: 443, Password: "p", TLS: true, Fingerprint: "netscape"},
		"xhttp":               {Type: TypeTrojan, Host: "a.example", Port: 443, Password: "p", Transport: "xhttp"},
		"salamander no pass":  {Type: TypeHysteria2, Host: "a.example", Port: 443, Obfs: "salamander"},
		"bad hop range":       {Type: TypeHysteria2, Host: "a.example", Port: 443, Ports: "3000-2000"},
		"short hop interval":  {Type: TypeHysteria2, Host: "a.example", Port: 443, Ports: "2000-3000", HopInterval: 1},
		"bad pin":             {Type: TypeHysteria2, Host: "a.example", Port: 443, PinSHA256: "abcd"},
		"unknown type":        {Type: "vmess", Host: "a.example", Port: 443},
		"control in password": {Type: TypeTrojan, Host: "a.example", Port: 443, Password: "a\nb"},
	} {
		if err := bad.Normalize(); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestNormalizeHysteria2(t *testing.T) {
	c := Config{Type: TypeHysteria2, Host: "hy.example", Ports: "20000:30000, 443", ObfsPassword: "obfs",
		PinSHA256: strings.ToUpper("AB:" + strings.Repeat("cd", 31)), HopInterval: 30, Fingerprint: "chrome", Transport: "ws"}
	if err := c.Normalize(); err != nil {
		t.Fatal(err)
	}
	if c.Port != 20000 || c.Ports != "20000-30000,443" || c.Obfs != ObfsSalamander || !c.TLS || c.Fingerprint != "" || c.Transport != "" {
		t.Fatalf("normalized %+v", c)
	}
	if c.PinSHA256 != "ab"+strings.Repeat("cd", 31) {
		t.Fatalf("pin %q", c.PinSHA256)
	}
	if got := hopRanges(c.Ports); strings.Join(got, " ") != "20000:30000 443:443" {
		t.Fatalf("hop ranges %v", got)
	}
}

func TestParseConfigDoesNotEchoValues(t *testing.T) {
	_, err := ParseConfig(`{"type":"trojan","host":"a.example","port":443,"password":"hunter2\n"}`)
	if err == nil || strings.Contains(err.Error(), "hunter2") {
		t.Fatalf("error %v", err)
	}
}

func TestParseVLESSRealityLink(t *testing.T) {
	c, err := ParseLink("vless://" + testUUID + "@203.0.113.7:443?encryption=none&security=reality&sni=www.microsoft.com&fp=firefox&pbk=" +
		testPBK + "&sid=6ba85179e30d4fc2&type=tcp&flow=xtls-rprx-vision#%E9%A6%99%E6%B8%AF%2001")
	if err != nil {
		t.Fatal(err)
	}
	want := Config{Name: "香港 01", Type: TypeVLESS, Host: "203.0.113.7", Port: 443, UUID: testUUID, Flow: FlowVision, TLS: true,
		SNI: "www.microsoft.com", Fingerprint: "firefox", RealityPublicKey: testPBK, RealityShortID: "6ba85179e30d4fc2", Transport: TransportTCP}
	if !sameConfig(c, want) {
		t.Fatalf("got %+v\nwant %+v", c, want)
	}
}

func TestParseVLESSTransports(t *testing.T) {
	for _, tc := range []struct {
		link string
		want func(Config) bool
	}{
		{"vless://" + testUUID + "@cdn.example:443?security=tls&type=ws&path=%2Fray%3Fed%3D2048&host=front.example&alpn=h2,http/1.1#ws",
			func(c Config) bool {
				return c.Transport == TransportWebSocket && c.Path == "/ray?ed=2048" && c.TransportHost == "front.example" && len(c.ALPN) == 2
			}},
		{"vless://" + testUUID + "@g.example:443?security=tls&type=grpc&serviceName=svc&mode=gun#grpc",
			func(c Config) bool { return c.Transport == TransportGRPC && c.ServiceName == "svc" }},
		{"vless://" + testUUID + "@h.example:80?type=httpupgrade&path=up&host=h.example#hu",
			func(c Config) bool { return c.Transport == TransportHTTPUpgrade && c.Path == "/up" && !c.TLS }},
		{"vless://" + testUUID + "@h2.example:443?security=tls&type=h2&path=/h2&host=a.example,b.example#h2",
			func(c Config) bool { return c.Transport == TransportHTTP2 && c.TransportHost == "a.example,b.example" }},
	} {
		c, err := ParseLink(tc.link)
		if err != nil || !tc.want(c) {
			t.Errorf("%s: %+v, %v", tc.link, c, err)
		}
	}
	for _, link := range []string{
		"vless://" + testUUID + "@x.example:443?type=xhttp&security=tls",
		"vless://" + testUUID + "@x.example:443?encryption=mlkem768x25519plus.native.0rtt.xyz",
		"vless://" + testUUID + "@x.example:443?type=tcp&headerType=http",
		"vmess://eyJ2IjoiMiJ9",
		"ss://YWVzLTEyOC1nY206cGFzcw@ss.example:8388#ss",
	} {
		if _, err := ParseLink(link); !errors.Is(err, ErrUnsupported) {
			t.Errorf("%s: %v, want ErrUnsupported", link, err)
		}
	}
}

func TestWebSocketEarlyData(t *testing.T) {
	c := Config{Type: TypeTrojan, Host: "a.example", Port: 443, Password: "p", TLS: true, Transport: "ws", Path: "/ws?ed=2048&x=1", ALPN: []string{"h2", "http/1.1"}}
	if err := c.Normalize(); err != nil {
		t.Fatal(err)
	}
	ws := c.transportOptions().WebsocketOptions
	if ws.Path != "/ws?x=1" || ws.MaxEarlyData != 2048 || ws.EarlyDataHeaderName != "Sec-WebSocket-Protocol" {
		t.Fatalf("websocket options %+v", ws)
	}
	if alpn := c.tlsOptions().ALPN; len(alpn) != 1 || alpn[0] != "http/1.1" {
		t.Fatalf("WebSocket over TLS must not offer h2: %v", alpn)
	}
}

func TestParseTrojanAndHysteria2Links(t *testing.T) {
	c, err := ParseLink("trojan://p%40ss@[2001:db8::2]:8443?sni=t.example&allowInsecure=1&type=ws&path=/t#Trojan")
	if err != nil {
		t.Fatal(err)
	}
	if c.Type != TypeTrojan || c.Password != "p@ss" || c.Host != "2001:db8::2" || c.Port != 8443 || !c.TLS || !c.Insecure ||
		c.SNI != "t.example" || c.Transport != TransportWebSocket || c.Name != "Trojan" {
		t.Fatalf("trojan %+v", c)
	}
	c, err = ParseLink("hy2://user:secret@hy.example:443,20000-30000/?obfs=salamander&obfs-password=o&sni=s.example&insecure=1&pinSHA256=" +
		strings.Repeat("ab", 32) + "&up=50%20Mbps&down=1%20Gbps")
	if err != nil {
		t.Fatal(err)
	}
	if c.Type != TypeHysteria2 || c.Password != "user:secret" || c.Port != 443 || c.Ports != "443,20000-30000" || c.Obfs != ObfsSalamander ||
		c.ObfsPassword != "o" || c.SNI != "s.example" || !c.Insecure || c.UpMbps != 50 || c.DownMbps != 1000 || c.Name != "hy.example:443" {
		t.Fatalf("hysteria2 %+v", c)
	}
	c, err = ParseLink("hysteria2://pw@hy.example:8443?mport=30000-40000&hop_interval=15s#HY")
	if err != nil || c.Port != 8443 || c.Ports != "30000-40000" || c.HopInterval != 15 {
		t.Fatalf("hysteria2 mport %+v, %v", c, err)
	}
	c, err = ParseLink("hy2://pw@hy.example")
	if err != nil || c.Port != 443 {
		t.Fatalf("default port %+v, %v", c, err)
	}
}

func TestParseNodesFormats(t *testing.T) {
	links := strings.Join([]string{
		"vless://" + testUUID + "@v.example:443?security=tls#V",
		"vmess://eyJ2IjoiMiJ9",
		"",
		"trojan://pw@t.example:443#T",
		"hy2://pw@h.example:443#H",
		"ss://YWVzLTEyOC1nY206cGFzcw@ss.example:8388#SS",
	}, "\r\n")
	for name, body := range map[string]string{
		"plain":      links,
		"base64":     base64.StdEncoding.EncodeToString([]byte(links)),
		"base64 raw": base64.RawURLEncoding.EncodeToString([]byte(links)),
		"wrapped":    wrap(base64.StdEncoding.EncodeToString([]byte(links)), 76),
	} {
		result, err := ParseNodes(body)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if names(result) != "V,T,H" || result.Skipped != 2 {
			t.Fatalf("%s: %s skipped %d", name, names(result), result.Skipped)
		}
	}
	for _, bad := range []string{"", "   ", "not a subscription", strings.Repeat("A", maxSubscriptionBytes+1)} {
		if _, err := ParseNodes(bad); err == nil {
			t.Errorf("%.20q accepted", bad)
		}
	}
}

func TestParseClash(t *testing.T) {
	result, err := ParseNodes(`
port: 7890
proxies:
  - name: "VLESS Reality"
    type: vless
    server: r.example
    port: 443
    uuid: ` + testUUID + `
    network: tcp
    tls: true
    flow: xtls-rprx-vision
    servername: www.apple.com
    client-fingerprint: safari
    reality-opts:
      public-key: ` + testPBK + `
      short-id: 0123abcd
  - {name: "Trojan WS", type: trojan, server: t.example, port: "443", password: pw, sni: s.example, skip-cert-verify: true,
     network: ws, ws-opts: {path: /ws, headers: {Host: cdn.example}, max-early-data: 2048}}
  - name: HY2
    type: hysteria2
    server: h.example
    port: 443
    ports: 20000-30000
    password: pw
    obfs: salamander
    obfs-password: o
    up: "30 Mbps"
    down: 200
    fingerprint: ` + strings.Repeat("AB:", 31) + `AB
  - {name: gRPC, type: vless, server: g.example, port: 443, uuid: ` + testUUID + `, tls: true, network: grpc, grpc-opts: {grpc-service-name: svc}}
  - {name: SS, type: ss, server: s.example, port: 8388, cipher: aes-128-gcm, password: x}
  - {name: Obfs, type: trojan, server: o.example, port: 443, password: pw, network: http}
proxy-groups: []
`)
	if err != nil {
		t.Fatal(err)
	}
	if names(result) != "VLESS Reality,Trojan WS,HY2,gRPC" || result.Skipped != 2 {
		t.Fatalf("%s skipped %d", names(result), result.Skipped)
	}
	v, tr, hy, g := result.Nodes[0], result.Nodes[1], result.Nodes[2], result.Nodes[3]
	if v.RealityPublicKey != testPBK || v.RealityShortID != "0123abcd" || v.Fingerprint != "safari" || v.SNI != "www.apple.com" || v.Flow != FlowVision {
		t.Fatalf("vless %+v", v)
	}
	if tr.Port != 443 || !tr.Insecure || tr.TransportHost != "cdn.example" || tr.Path != "/ws?ed=2048" {
		t.Fatalf("trojan %+v", tr)
	}
	if hy.Ports != "20000-30000" || hy.UpMbps != 30 || hy.DownMbps != 200 || hy.PinSHA256 != strings.Repeat("ab", 32) {
		t.Fatalf("hysteria2 %+v", hy)
	}
	if g.Transport != TransportGRPC || g.ServiceName != "svc" {
		t.Fatalf("grpc %+v", g)
	}
}

func TestParseSingBox(t *testing.T) {
	result, err := ParseNodes(`{"outbounds":[
		{"type":"selector","tag":"proxy","outbounds":["a"]},
		{"type":"direct","tag":"direct"},
		{"type":"vless","tag":"a","server":"a.example","server_port":443,"uuid":"` + testUUID + `",
		 "tls":{"enabled":true,"server_name":"sni.example","utls":{"enabled":true,"fingerprint":"edge"}},
		 "transport":{"type":"ws","path":"/x","headers":{"Host":"h.example"},"max_early_data":2048}},
		{"type":"hysteria2","tag":"b","server":"b.example","server_ports":["20000:30000"],"hop_interval":"20s",
		 "password":"pw","up_mbps":10,"down_mbps":100,"obfs":{"type":"salamander","password":"o"},"tls":{"enabled":true,"alpn":"h3"}},
		{"type":"trojan","tag":"c","server":"c.example","server_port":443,"password":"pw","tls":{"enabled":true,"alpn":["h2"]},
		 "transport":{"type":"grpc","service_name":"svc"}},
		{"type":"shadowsocks","tag":"d","server":"d.example","server_port":1,"method":"none"},
		{"type":"vless","tag":"e","server":"e.example","server_port":443,"uuid":"` + testUUID + `","transport":{"type":"quic"}}
	]}`)
	if err != nil {
		t.Fatal(err)
	}
	if names(result) != "a,b,c" || result.Skipped != 2 {
		t.Fatalf("%s skipped %d", names(result), result.Skipped)
	}
	a, b := result.Nodes[0], result.Nodes[1]
	if a.Fingerprint != "edge" || a.Path != "/x?ed=2048" || a.TransportHost != "h.example" || a.SNI != "sni.example" {
		t.Fatalf("vless %+v", a)
	}
	if b.Port != 20000 || b.Ports != "20000-30000" || b.HopInterval != 20 || b.DownMbps != 100 || b.ObfsPassword != "o" || len(b.ALPN) != 1 {
		t.Fatalf("hysteria2 %+v", b)
	}
	if _, err := json.Marshal(result); err != nil {
		t.Fatal(err)
	}
}

func TestVerifyPin(t *testing.T) {
	cert := selfSigned(t)
	raw := cert.Certificate[0]
	parsed, _ := x509.ParseCertificate(raw)
	certSum := sha256.Sum256(raw)
	keySum := sha256.Sum256(parsed.RawSubjectPublicKeyInfo)
	for _, pin := range [][]byte{certSum[:], keySum[:]} {
		if err := verifyPin(pin, [][]byte{raw}); err != nil {
			t.Fatal(err)
		}
	}
	wrong := sha256.Sum256([]byte("other"))
	if err := verifyPin(wrong[:], [][]byte{raw}); codes.Of(err, codes.Internal).Code != codes.ProxyTLS {
		t.Fatalf("wrong pin: %v", err)
	}
}

// TestTrojanEndToEnd runs the whole TLS + Trojan pipeline against a minimal
// local Trojan server, including the latency probe's HTTP 204 check.
func TestTrojanEndToEnd(t *testing.T) {
	for _, useTLS := range []bool{false, true} {
		t.Run("tls="+strconv.FormatBool(useTLS), func(t *testing.T) {
			addr := startTrojanServer(t, "secret", useTLS)
			host, port, _ := net.SplitHostPort(addr)
			p, _ := strconv.Atoi(port)
			config := Config{Type: TypeTrojan, Host: host, Port: p, Password: "secret", TLS: useTLS, Insecure: useTLS}
			client, err := New(config)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			conn, err := client.DialTCP(context.Background(), "echo.example:7")
			if err != nil {
				t.Fatal(err)
			}
			if _, err := conn.Write([]byte("ping")); err != nil {
				t.Fatal(err)
			}
			reply := make([]byte, len("echo.example:7 ping"))
			if _, err := io.ReadFull(conn, reply); err != nil || string(reply) != "echo.example:7 ping" {
				t.Fatalf("reply %q, %v", reply, err)
			}
			conn.Close()
			if elapsed, err := MeasureLatency(context.Background(), config, 5*time.Second); err != nil || elapsed <= 0 {
				t.Fatalf("latency %v, %v", elapsed, err)
			}
			bad := config
			bad.Password = "wrong"
			if _, err := MeasureLatency(context.Background(), bad, 5*time.Second); err == nil || strings.Contains(err.Error(), "wrong") {
				t.Fatalf("bad password: %v", err)
			}
		})
	}
}

func TestVLESSEndToEnd(t *testing.T) {
	addr := startVLESSServer(t, testUUID)
	host, port, _ := net.SplitHostPort(addr)
	p, _ := strconv.Atoi(port)
	client, err := New(Config{Type: TypeVLESS, Host: host, Port: p, UUID: testUUID})
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	conn, err := client.DialTCP(context.Background(), "[2001:db8::9]:22")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.Write([]byte("ping"))
	reply := make([]byte, len("[2001:db8::9]:22 ping"))
	if _, err := io.ReadFull(conn, reply); err != nil || string(reply) != "[2001:db8::9]:22 ping" {
		t.Fatalf("reply %q, %v", reply, err)
	}
}

func TestUnreachableNodeIsClassified(t *testing.T) {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	addr := ln.Addr().(*net.TCPAddr)
	ln.Close()
	client, err := New(Config{Type: TypeTrojan, Host: "127.0.0.1", Port: addr.Port, Password: "secret"})
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	_, err = client.DialTCP(context.Background(), "a.example:22")
	if code := codes.Of(err, codes.Internal).Code; code != codes.ProxyUnreachable {
		t.Fatalf("code %s (%v)", code, err)
	}
}

// --- helpers -------------------------------------------------------------------

func sameConfig(a, b Config) bool {
	x, _ := json.Marshal(a)
	y, _ := json.Marshal(b)
	return string(x) == string(y)
}

func names(r ParseResult) string {
	var out []string
	for _, n := range r.Nodes {
		out = append(out, n.Name)
	}
	return strings.Join(out, ",")
}

func wrap(s string, width int) string {
	var b strings.Builder
	for len(s) > width {
		b.WriteString(s[:width] + "\n")
		s = s[width:]
	}
	return b.String() + s
}

func selfSigned(t *testing.T) tls.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "node.test"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), DNSNames: []string{"node.test"}}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}

func listen(t *testing.T, useTLS bool) net.Listener {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	if useTLS {
		ln = tls.NewListener(ln, &tls.Config{Certificates: []tls.Certificate{selfSigned(t)}})
	}
	t.Cleanup(func() { ln.Close() })
	return ln
}

// startTrojanServer answers "<target> <payload>" for any target, and an HTTP
// 204 for the latency probe's target.
func startTrojanServer(t *testing.T, password string, useTLS bool) string {
	ln := listen(t, useTLS)
	sum := sha224.Sum224([]byte(password))
	key := hex.EncodeToString(sum[:])
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				r := bufio.NewReader(conn)
				head := make([]byte, 56+2+1)
				if _, err := io.ReadFull(r, head); err != nil || string(head[:56]) != key || head[58] != 1 {
					return
				}
				target, err := readSocksTarget(r)
				if err != nil {
					return
				}
				io.ReadFull(r, make([]byte, 2)) // CRLF
				serve(conn, r, target)
			}()
		}
	}()
	return ln.Addr().String()
}

func startVLESSServer(t *testing.T, id string) string {
	ln := listen(t, false)
	want, _ := hex.DecodeString(strings.ReplaceAll(id, "-", ""))
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				r := bufio.NewReader(conn)
				head := make([]byte, 1+16+1)
				if _, err := io.ReadFull(r, head); err != nil || head[0] != 0 || string(head[1:17]) != string(want) {
					return
				}
				io.ReadFull(r, make([]byte, head[17])) // addons
				var cmd [3]byte
				if _, err := io.ReadFull(r, cmd[:]); err != nil || cmd[0] != 1 {
					return
				}
				port := binary.BigEndian.Uint16(cmd[1:])
				atyp, _ := r.ReadByte()
				// VLESS address types: 1 IPv4, 2 domain, 3 IPv6.
				var host string
				switch atyp {
				case 1, 3:
					size := 4
					if atyp == 3 {
						size = 16
					}
					ip := make([]byte, size)
					io.ReadFull(r, ip)
					host = net.IP(ip).String()
				case 2:
					n, _ := r.ReadByte()
					name := make([]byte, n)
					io.ReadFull(r, name)
					host = string(name)
				default:
					return
				}
				conn.Write([]byte{0, 0})
				serve(conn, r, net.JoinHostPort(host, strconv.Itoa(int(port))))
			}()
		}
	}()
	return ln.Addr().String()
}

func readSocksTarget(r *bufio.Reader) (string, error) {
	atyp, err := r.ReadByte()
	if err != nil {
		return "", err
	}
	var host string
	switch atyp {
	case 1, 4:
		size := 4
		if atyp == 4 {
			size = 16
		}
		ip := make([]byte, size)
		if _, err := io.ReadFull(r, ip); err != nil {
			return "", err
		}
		host = net.IP(ip).String()
	case 3:
		n, err := r.ReadByte()
		if err != nil {
			return "", err
		}
		name := make([]byte, n)
		if _, err := io.ReadFull(r, name); err != nil {
			return "", err
		}
		host = string(name)
	default:
		return "", errors.New("bad address type")
	}
	var port [2]byte
	if _, err := io.ReadFull(r, port[:]); err != nil {
		return "", err
	}
	return net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(port[:])))), nil
}

func serve(conn net.Conn, r *bufio.Reader, target string) {
	if target == latencyTarget {
		line, _ := r.ReadString('\n')
		if strings.HasPrefix(line, "GET /generate_204 ") {
			io.WriteString(conn, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
		}
		return
	}
	payload := make([]byte, 4)
	if _, err := io.ReadFull(r, payload); err != nil {
		return
	}
	io.WriteString(conn, target+" "+string(payload))
}
