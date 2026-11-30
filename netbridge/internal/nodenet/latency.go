package nodenet

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/briqt/moke/netbridge/internal/codes"
)

const (
	// MaxConcurrentTests bounds latency tests across the whole process.
	MaxConcurrentTests = 10
	latencyHost        = "cp.cloudflare.com"
	latencyTarget      = latencyHost + ":80"
	latencyRequest     = "GET /generate_204 HTTP/1.1\r\nHost: " + latencyHost +
		"\r\nUser-Agent: moke\r\nAccept: */*\r\nConnection: close\r\n\r\n"
)

var testSlots = make(chan struct{}, MaxConcurrentTests)

// MeasureLatency is a real end-to-end test: it connects through the node to
// cp.cloudflare.com and waits for its HTTP 204, rather than pinging the node.
// The time covers the node handshake, the request and the response status.
// At most MaxConcurrentTests run at once; waiting for a slot is not timed.
func MeasureLatency(ctx context.Context, config Config, timeout time.Duration) (time.Duration, error) {
	select {
	case testSlots <- struct{}{}:
	case <-ctx.Done():
		return 0, codes.New(codes.Timeout, "latency test cancelled")
	}
	defer func() { <-testSlots }()
	client, err := New(config)
	if err != nil {
		return 0, err
	}
	defer client.Close()
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	start := time.Now()
	conn, err := client.DialTCP(ctx, latencyTarget)
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	conn.SetDeadline(deadline)
	stop := context.AfterFunc(ctx, func() { conn.SetDeadline(time.Unix(1, 0)) })
	defer stop()
	if _, err := io.WriteString(conn, latencyRequest); err != nil {
		return 0, latencyError(ctx, client, err)
	}
	line, err := bufio.NewReaderSize(conn, 512).ReadString('\n')
	if err != nil {
		return 0, latencyError(ctx, client, err)
	}
	elapsed := time.Since(start)
	fields := strings.Fields(line)
	if len(fields) < 2 || !strings.HasPrefix(fields[0], "HTTP/") {
		return 0, codes.New(codes.ProxyRefused, "latency test: invalid HTTP response")
	}
	if status, err := strconv.Atoi(fields[1]); err != nil || status != http.StatusNoContent {
		return 0, codes.New(codes.ProxyRefused, "latency test: unexpected HTTP status "+fields[1])
	}
	return elapsed, nil
}

func latencyError(ctx context.Context, client *Client, err error) error {
	if ctx.Err() != nil {
		return codes.New(codes.Timeout, "latency test timed out")
	}
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		// VLESS and Trojan servers close the stream on bad credentials or a refused target.
		return codes.New(codes.ProxyRefused, "latency test: connection closed by the node")
	}
	return client.classify(err)
}
