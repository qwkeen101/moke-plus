package nodenet

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	stdtls "crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"net"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/briqt/moke/netbridge/internal/codes"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/trojan"
	"github.com/sagernet/sing-box/transport/v2ray"
	"github.com/sagernet/sing-quic/hysteria"
	"github.com/sagernet/sing-quic/hysteria2"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	aTLS "github.com/sagernet/sing/common/tls"
	"github.com/sagernet/sing/service"
)

const (
	handshakeTimeout  = 15 * time.Second
	keepAliveIdle     = 15 * time.Second
	keepAliveInterval = 10 * time.Second
	keepAliveCount    = 3
)

// Client is one started node. It is safe for concurrent use; Close ends every
// connection and packet session made through it.
type Client struct {
	config Config
	ctx    context.Context
	cancel context.CancelFunc
	server M.Socksaddr
	dialer N.Dialer

	tlsConfig tls.Config
	tlsDialer tls.Dialer
	transport adapter.V2RayClientTransport
	vless     *vless.Client
	trojanKey [trojan.KeyLength]byte
	hy2       *hysteria2.Client

	closeOnce sync.Once
}

// New builds a client for a normalized configuration. It does no network I/O:
// the node is contacted by the first dial (Hysteria2 then keeps one QUIC
// connection for every stream and packet session).
func New(config Config) (*Client, error) {
	if err := config.Normalize(); err != nil {
		return nil, codes.New(codes.InvalidArgument, err.Error())
	}
	ctx, cancel := context.WithCancel(context.Background())
	if config.Roots != nil {
		ctx = service.ContextWith[adapter.CertificateStore](ctx, rootStore{config.Roots})
	}
	c := &Client{
		config: config,
		ctx:    ctx,
		cancel: cancel,
		server: M.ParseSocksaddrHostPort(config.Host, uint16(config.Port)),
		dialer: systemDialer{},
	}
	var err error
	if config.Type == TypeHysteria2 {
		err = c.initHysteria2()
	} else {
		err = c.initStream()
	}
	if err != nil {
		c.Close()
		return nil, codes.New(codes.InvalidArgument, "configure node: "+codes.Redact(err.Error(), config.Secrets()...))
	}
	return c, nil
}

func (c *Client) initStream() error {
	if tlsOptions := c.config.tlsOptions(); tlsOptions != nil {
		config, err := tls.NewClientWithOptions(tls.ClientOptions{
			Context:       c.ctx,
			Logger:        logger.NOP(),
			ServerAddress: c.config.Host,
			Options:       *tlsOptions,
		})
		if err != nil {
			return err
		}
		c.tlsConfig = config
		c.tlsDialer = tls.NewDialer(c.dialer, config)
	}
	if transportOptions := c.config.transportOptions(); transportOptions != nil {
		transport, err := v2ray.NewClientTransport(c.ctx, c.dialer, c.server, *transportOptions, c.tlsConfig)
		if err != nil {
			return err
		}
		c.transport = transport
	}
	switch c.config.Type {
	case TypeVLESS:
		client, err := vless.NewClient(c.config.UUID, c.config.Flow, logger.NOP())
		if err != nil {
			return err
		}
		c.vless = client
	case TypeTrojan:
		c.trojanKey = trojan.Key(c.config.Password)
	}
	return nil
}

func (c *Client) initHysteria2() error {
	tlsConfig, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:       c.ctx,
		Logger:        logger.NOP(),
		ServerAddress: c.config.Host,
		Options: option.OutboundTLSOptions{
			Enabled:    true,
			ServerName: c.config.SNI,
			Insecure:   c.config.Insecure,
			ALPN:       c.config.ALPN,
		},
	})
	if err != nil {
		return err
	}
	if c.config.PinSHA256 != "" {
		pin, _ := hex.DecodeString(c.config.PinSHA256)
		tlsConfig = &pinnedConfig{Config: tlsConfig, pin: pin}
	}
	var salamander string
	if c.config.Obfs == ObfsSalamander {
		salamander = c.config.ObfsPassword
	}
	client, err := hysteria2.NewClient(hysteria2.ClientOptions{
		Context:            c.ctx,
		Dialer:             c.dialer,
		Logger:             logger.NOP(),
		ServerAddress:      c.server,
		ServerPorts:        hopRanges(c.config.Ports),
		HopInterval:        time.Duration(c.config.HopInterval) * time.Second,
		SendBPS:            uint64(c.config.UpMbps) * hysteria.MbpsToBps,
		ReceiveBPS:         uint64(c.config.DownMbps) * hysteria.MbpsToBps,
		SalamanderPassword: salamander,
		Password:           c.config.Password,
		TLSConfig:          tlsConfig,
		ChromeParrot:       true,
	})
	if err != nil {
		return err
	}
	c.hy2 = client
	return nil
}

func (c Config) tlsOptions() *option.OutboundTLSOptions {
	if !c.TLS {
		return nil
	}
	alpn := c.ALPN
	if c.Transport == TransportWebSocket || c.Transport == TransportHTTPUpgrade {
		// Both upgrade an HTTP/1.1 request; a negotiated h2 would break them.
		alpn = nil
		for _, p := range c.ALPN {
			if p != "h2" {
				alpn = append(alpn, p)
			}
		}
	}
	o := &option.OutboundTLSOptions{Enabled: true, ServerName: c.SNI, Insecure: c.Insecure, ALPN: alpn}
	fingerprint := c.Fingerprint
	if c.RealityPublicKey != "" {
		o.Reality = &option.OutboundRealityOptions{Enabled: true, PublicKey: c.RealityPublicKey, ShortID: c.RealityShortID}
		if fingerprint == "" {
			fingerprint = "chrome" // Reality needs a uTLS ClientHello.
		}
	}
	if fingerprint != "" {
		o.UTLS = &option.OutboundUTLSOptions{Enabled: true, Fingerprint: fingerprint}
	}
	return o
}

func (c Config) transportOptions() *option.V2RayTransportOptions {
	switch c.Transport {
	case TransportWebSocket:
		path, earlyData := splitEarlyData(c.Path)
		ws := option.V2RayWebsocketOptions{Path: path}
		if host := firstHost(c.TransportHost); host != "" {
			ws.Headers = badoption.HTTPHeader{"Host": {host}}
		}
		if earlyData > 0 {
			ws.MaxEarlyData = uint32(earlyData)
			ws.EarlyDataHeaderName = "Sec-WebSocket-Protocol"
		}
		return &option.V2RayTransportOptions{Type: C.V2RayTransportTypeWebsocket, WebsocketOptions: ws}
	case TransportHTTPUpgrade:
		return &option.V2RayTransportOptions{Type: C.V2RayTransportTypeHTTPUpgrade,
			HTTPUpgradeOptions: option.V2RayHTTPUpgradeOptions{Host: firstHost(c.TransportHost), Path: c.Path}}
	case TransportHTTP2:
		var hosts badoption.Listable[string]
		for _, h := range strings.Split(c.TransportHost, ",") {
			if h = strings.TrimSpace(h); h != "" {
				hosts = append(hosts, h)
			}
		}
		return &option.V2RayTransportOptions{Type: C.V2RayTransportTypeHTTP,
			HTTPOptions: option.V2RayHTTPOptions{Host: hosts, Path: c.Path}}
	case TransportGRPC:
		return &option.V2RayTransportOptions{Type: C.V2RayTransportTypeGRPC,
			GRPCOptions: option.V2RayGRPCOptions{ServiceName: c.ServiceName}}
	}
	return nil
}

// splitEarlyData takes Xray's "?ed=2048" WebSocket early-data hint out of the path.
func splitEarlyData(path string) (string, int) {
	base, query, ok := strings.Cut(path, "?")
	if !ok {
		return path, 0
	}
	values, err := url.ParseQuery(query)
	if err != nil {
		return path, 0
	}
	ed, err := strconv.Atoi(values.Get("ed"))
	if err != nil || ed <= 0 {
		return path, 0
	}
	values.Del("ed")
	if rest := values.Encode(); rest != "" {
		base += "?" + rest
	}
	return base, min(ed, 8192)
}

// DialTCP opens a stream to target ("host:port") through the node; the host is sent unresolved.
func (c *Client) DialTCP(ctx context.Context, target string) (net.Conn, error) {
	destination, err := parseTarget(target)
	if err != nil {
		return nil, err
	}
	var conn net.Conn
	cancel, err := c.withDialContext(ctx, func(ctx context.Context) error {
		var err error
		conn, err = c.dial(ctx, destination)
		return err
	})
	if err != nil {
		return nil, c.classify(err)
	}
	return &ctxConn{Conn: conn, cancel: cancel}, nil
}

func (c *Client) dial(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	if c.hy2 != nil {
		return c.hy2.DialConn(ctx, destination)
	}
	conn, err := c.dialStream(ctx)
	if err != nil {
		return nil, err
	}
	switch c.config.Type {
	case TypeVLESS:
		vlessConn, err := c.vless.DialEarlyConn(conn, destination)
		if err != nil {
			conn.Close()
			return nil, err
		}
		return vlessConn, nil
	default:
		return trojan.NewClientConn(conn, c.trojanKey, destination), nil
	}
}

func (c *Client) dialStream(ctx context.Context) (net.Conn, error) {
	switch {
	case c.transport != nil:
		return c.transport.DialContext(ctx)
	case c.tlsDialer != nil:
		return c.tlsDialer.DialTLSContext(ctx, c.server)
	default:
		return c.dialer.DialContext(ctx, N.NetworkTCP, c.server)
	}
}

// ListenPacket opens a UDP session through the node (Hysteria2 datagrams,
// VLESS XUDP or Trojan UDP). Each datagram carries its own destination.
func (c *Client) ListenPacket(ctx context.Context) (net.PacketConn, error) {
	var conn net.PacketConn
	cancel, err := c.withDialContext(ctx, func(ctx context.Context) error {
		var err error
		conn, err = c.listenPacket(ctx)
		return err
	})
	if err != nil {
		return nil, c.classify(err)
	}
	return &packetConn{PacketConn: conn, cancel: cancel}, nil
}

// packetPlaceholder labels a VLESS XUDP session; mux requests carry no address on the wire.
var packetPlaceholder = M.Socksaddr{Fqdn: "udp.moke.invalid", Port: 9}

func (c *Client) listenPacket(ctx context.Context) (net.PacketConn, error) {
	if c.hy2 != nil {
		return c.hy2.ListenPacket(ctx)
	}
	conn, err := c.dialStream(ctx)
	if err != nil {
		return nil, err
	}
	if c.config.Type == TypeVLESS {
		packet, err := c.vless.DialEarlyXUDPPacketConn(conn, packetPlaceholder)
		if err != nil {
			conn.Close()
			return nil, err
		}
		return packet, nil
	}
	return trojan.NewClientPacketConn(conn, c.trojanKey), nil
}

// withDialContext bounds a dial by the caller's context and the handshake
// timeout, but hands the connection a context that lives until it is closed
// (or the client is): transports such as gRPC keep using their dial context.
func (c *Client) withDialContext(ctx context.Context, dial func(context.Context) error) (context.CancelFunc, error) {
	connCtx, cancel := context.WithCancel(c.ctx)
	timedOut := false
	var mu sync.Mutex
	timer := time.AfterFunc(handshakeTimeout, func() {
		mu.Lock()
		timedOut = true
		mu.Unlock()
		cancel()
	})
	stopCaller := context.AfterFunc(ctx, cancel)
	err := dial(connCtx)
	callerActive := stopCaller()
	timerActive := timer.Stop()
	if err == nil && (!callerActive || !timerActive) {
		// Cancellation won the race with a successful dial: the connection's
		// context is already cancelled, so it cannot be handed out.
		err = context.Canceled
	}
	if err != nil {
		cancel()
		mu.Lock()
		expired := timedOut
		mu.Unlock()
		if expired || errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, codes.New(codes.Timeout, "node handshake timed out")
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, err
	}
	return cancel, nil
}

// classify keeps codes from the dialer and labels everything else as a failure
// at the node (TLS, transport or protocol), with secrets removed.
func (c *Client) classify(err error) error {
	var e *codes.Error
	if errors.As(err, &e) {
		return &codes.Error{Code: e.Code, Detail: codes.Redact(e.Detail, c.config.Secrets()...)}
	}
	code := codes.Classify(err, codes.ProxyRefused)
	if code == codes.ProxyRefused && isTLSError(err) {
		code = codes.ProxyTLS
	}
	message := err.Error()
	if strings.Contains(strings.ToLower(message), "authentication failed") {
		code = codes.ProxyAuth
	}
	return codes.New(code, "node: "+codes.Redact(message, c.config.Secrets()...))
}

func isTLSError(err error) bool {
	var unknown x509.UnknownAuthorityError
	var hostname x509.HostnameError
	var invalid x509.CertificateInvalidError
	if errors.As(err, &unknown) || errors.As(err, &hostname) || errors.As(err, &invalid) {
		return true
	}
	message := strings.ToLower(err.Error())
	return strings.Contains(message, "tls:") || strings.Contains(message, "x509:") || strings.Contains(message, "reality") ||
		strings.Contains(message, "certificate")
}

// Close ends the node and everything opened through it.
func (c *Client) Close() error {
	c.closeOnce.Do(func() {
		if c.hy2 != nil {
			c.hy2.CloseWithError(os.ErrClosed)
		}
		if c.transport != nil {
			c.transport.Close()
		}
		c.cancel()
	})
	return nil
}

func parseTarget(target string) (M.Socksaddr, error) {
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return M.Socksaddr{}, codes.New(codes.InvalidArgument, "target must be host:port")
	}
	port, err := strconv.Atoi(portText)
	if err != nil || port < 1 || port > 65535 || host == "" || len(host) > 255 || strings.ContainsRune(host, 0) {
		return M.Socksaddr{}, codes.New(codes.InvalidArgument, "invalid target")
	}
	return M.ParseSocksaddrHostPort(host, uint16(port)), nil
}

// ctxConn releases the connection's dial context when it is closed.
type ctxConn struct {
	net.Conn
	cancel context.CancelFunc
	once   sync.Once
}

func (c *ctxConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(c.cancel)
	return err
}

// --- TLS helpers -------------------------------------------------------------

// rootStore gives sing-box's TLS clients the app's trust anchors.
type rootStore struct{ pool *x509.CertPool }

func (s rootStore) Name() string                                   { return "moke-roots" }
func (s rootStore) Start(adapter.StartStage, *adapter.Scope) error { return nil }
func (s rootStore) Pool() *x509.CertPool                           { return s.pool }
func (s rootStore) ExclusiveAnchors() bool                         { return false }

// pinnedConfig replaces chain verification by a pinned SHA-256 of the server
// certificate (Hysteria's pinSHA256) or of its public key (SPKI).
type pinnedConfig struct {
	aTLS.Config
	pin []byte
}

func (p *pinnedConfig) STDConfig() (*aTLS.STDConfig, error) {
	config, err := p.Config.STDConfig()
	if err != nil {
		return nil, err
	}
	config = config.Clone()
	config.InsecureSkipVerify = true
	config.VerifyConnection = nil
	config.VerifyPeerCertificate = func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
		return verifyPin(p.pin, rawCerts)
	}
	return config, nil
}

func (p *pinnedConfig) Client(conn net.Conn) (aTLS.Conn, error) {
	config, err := p.STDConfig()
	if err != nil {
		return nil, err
	}
	return stdtls.Client(conn, config), nil
}

func (p *pinnedConfig) Clone() aTLS.Config {
	return &pinnedConfig{Config: p.Config.Clone(), pin: p.pin}
}

func verifyPin(pin []byte, rawCerts [][]byte) error {
	for _, raw := range rawCerts {
		sum := sha256.Sum256(raw)
		if subtle.ConstantTimeCompare(sum[:], pin) == 1 {
			return nil
		}
		if cert, err := x509.ParseCertificate(raw); err == nil {
			sum = sha256.Sum256(cert.RawSubjectPublicKeyInfo)
			if subtle.ConstantTimeCompare(sum[:], pin) == 1 {
				return nil
			}
		}
	}
	return codes.New(codes.ProxyTLS, "server certificate does not match the pinned fingerprint")
}
