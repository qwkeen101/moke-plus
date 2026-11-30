package nodenet

import (
	"context"
	"net"
	"os"

	"github.com/briqt/moke/netbridge/internal/codes"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// systemDialer reaches the node itself over the device's default network. The
// node's name is resolved by the system resolver (it is infrastructure, like a
// proxy host); targets never pass through here.
type systemDialer struct{}

func (systemDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	dialer := &net.Dialer{
		Timeout: handshakeTimeout,
		KeepAliveConfig: net.KeepAliveConfig{
			Enable:   true,
			Idle:     keepAliveIdle,
			Interval: keepAliveInterval,
			Count:    keepAliveCount,
		},
	}
	var conn net.Conn
	var err error
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		conn, err = dialer.DialContext(ctx, "tcp", destination.String())
	case N.NetworkUDP:
		conn, err = dialer.DialContext(ctx, "udp", destination.String())
	default:
		return nil, os.ErrInvalid
	}
	if err != nil {
		code := codes.ProxyUnreachable
		switch codes.Classify(err, code) {
		case codes.Timeout:
			code = codes.Timeout
		case codes.NameNotFound:
			code = codes.ProxyUnreachable
		}
		return nil, codes.New(code, "connect to node: "+err.Error())
	}
	return conn, nil
}

func (systemDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	var config net.ListenConfig
	conn, err := config.ListenPacket(ctx, "udp", "")
	if err != nil {
		return nil, codes.New(codes.ProxyUnreachable, "open UDP socket: "+err.Error())
	}
	return conn, nil
}
