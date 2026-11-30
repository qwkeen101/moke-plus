package nodenet

import (
	"context"
	"errors"
	"net"
	"os"
	"sync"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

// packetConn adapts a node's UDP session to the mosh relay: it accepts the
// relay's *net.UDPAddr and host-name destinations, reports IP sources as
// *net.UDPAddr, and labels replies that carry no usable source (a VLESS XUDP
// frame without an address) with the last destination written.
type packetConn struct {
	net.PacketConn
	cancel context.CancelFunc
	mu     sync.Mutex
	last   M.Socksaddr
	once   sync.Once
}

func (p *packetConn) WriteTo(b []byte, addr net.Addr) (int, error) {
	destination := M.SocksaddrFromNet(addr).Unwrap()
	if !destination.IsValid() || destination.Port == 0 {
		return 0, errors.New("invalid UDP destination")
	}
	p.mu.Lock()
	p.last = destination
	p.mu.Unlock()
	return p.PacketConn.WriteTo(b, destination)
}

// WriteToHost sends to a name the node resolves (relay.HostWriter).
func (p *packetConn) WriteToHost(b []byte, host string, port uint16) (int, error) {
	return p.WriteTo(b, M.ParseSocksaddrHostPort(host, port))
}

func (p *packetConn) ReadFrom(b []byte) (int, net.Addr, error) {
	n, addr, err := p.PacketConn.ReadFrom(b)
	if err != nil {
		return n, addr, err
	}
	source := M.SocksaddrFromNet(addr).Unwrap()
	if source == packetPlaceholder || !source.IsValid() || source.Port == 0 {
		p.mu.Lock()
		source = p.last
		p.mu.Unlock()
	}
	if source.IsIP() {
		return n, source.UDPAddr(), nil
	}
	return n, source, nil
}

// Deadlines are best effort: some node sessions (QUIC datagrams) have none.
func (p *packetConn) SetDeadline(t time.Time) error {
	return ignoreUnsupported(p.PacketConn.SetDeadline(t))
}

func (p *packetConn) SetReadDeadline(t time.Time) error {
	return ignoreUnsupported(p.PacketConn.SetReadDeadline(t))
}

func (p *packetConn) SetWriteDeadline(t time.Time) error {
	return ignoreUnsupported(p.PacketConn.SetWriteDeadline(t))
}

func ignoreUnsupported(err error) error {
	if errors.Is(err, os.ErrInvalid) || errors.Is(err, errors.ErrUnsupported) {
		return nil
	}
	return err
}

func (p *packetConn) LocalAddr() net.Addr {
	if addr := p.PacketConn.LocalAddr(); addr != nil {
		return addr
	}
	return &net.UDPAddr{}
}

func (p *packetConn) Close() error {
	err := p.PacketConn.Close()
	p.once.Do(p.cancel)
	return err
}
