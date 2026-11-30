package netbridge

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/briqt/moke/netbridge/internal/codes"
)

const testNodeUUID = "b831381d-6324-4d53-ad4f-8cda48b30811"

func TestNodeProxyLifecycle(t *testing.T) {
	tb := newTestBridge(t)
	for _, config := range []string{
		`{"id":"v.r1","type":"vless","host":"v.example","port":443,"uuid":"` + testNodeUUID + `","tls":true,"transport":"ws","path":"/ws"}`,
		`{"id":"h.r1","type":"hysteria2","host":"h.example","port":443,"password":"pw","ports":"20000-30000","obfsPassword":"o"}`,
		`{"id":"t.r1","type":"trojan","host":"t.example","port":443,"password":"pw","tls":true,"transport":"grpc","serviceName":"svc"}`,
	} {
		if err := tb.startProxy(config); err != nil {
			t.Fatalf("%s: %v", config, err)
		}
	}
	info, err := tb.openDial("v.r1")
	if err != nil {
		t.Fatal(err)
	}
	if codeOf(t, tb.stop("v.r1")) != codes.Busy {
		t.Fatal("a node with a pending dial must not stop")
	}
	tb.cancelDial(info.Username)
	for _, id := range []string{"v.r1", "h.r1", "t.r1"} {
		if err := tb.stop(id); err != nil {
			t.Fatalf("stop %s: %v", id, err)
		}
	}
	if _, err := tb.openDial("v.r1"); codeOf(t, err) != codes.NotStarted {
		t.Fatalf("stopped node still dials: %v", err)
	}
}

func TestNodeProxyRejectsInvalidConfigWithoutSecrets(t *testing.T) {
	tb := newTestBridge(t)
	for _, config := range []string{
		`{"id":"v.r1","type":"vless","host":"v.example","port":443}`,
		`{"id":"v.r1","type":"vless","host":"v.example","port":443,"uuid":"` + testNodeUUID + `","flow":"xtls-rprx-vision"}`,
		`{"id":"t.r1","type":"trojan","host":"t.example","port":0,"password":"hunter22"}`,
		`{"id":"bad id","type":"trojan","host":"t.example","port":443,"password":"hunter22"}`,
	} {
		err := tb.startProxy(config)
		if codeOf(t, err) != codes.InvalidArgument || strings.Contains(err.Error(), "hunter22") || strings.Contains(err.Error(), testNodeUUID) {
			t.Fatalf("%s: %v", config, err)
		}
	}
}

func TestParseNodesBoundary(t *testing.T) {
	out, err := ParseNodes("trojan://pw@t.example:443#T\nvmess://eyJ2IjoiMiJ9")
	if err != nil {
		t.Fatal(err)
	}
	var result struct {
		Nodes []struct {
			Name, Type, Host, Password string
			Port                       int
		} `json:"nodes"`
		Skipped int `json:"skipped"`
	}
	if err := json.Unmarshal([]byte(out), &result); err != nil {
		t.Fatal(err)
	}
	if len(result.Nodes) != 1 || result.Nodes[0].Name != "T" || result.Nodes[0].Type != "trojan" || result.Nodes[0].Port != 443 || result.Skipped != 1 {
		t.Fatalf("parsed %s", out)
	}
	if _, err := ParseNodes("secret-token-not-a-subscription"); codeOf(t, err) != codes.InvalidArgument || strings.Contains(err.Error(), "secret-token") {
		t.Fatalf("garbage: %v", err)
	}
}

func TestLatencyRejectsInvalidConfig(t *testing.T) {
	if _, err := MeasureLatency(`{"type":"socks5","host":"a.example","port":1080}`, 5000); codeOf(t, err) != codes.InvalidArgument {
		t.Fatalf("non-node type: %v", err)
	}
}
