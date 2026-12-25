package xray

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"testing"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
)

func g2rayEcho(t *testing.T, id byte) string {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				c.SetDeadline(time.Now().Add(10 * time.Second))
				var b [1]byte
				for {
					if _, err := io.ReadFull(c, b[:]); err != nil {
						return
					}
					if _, err := c.Write([]byte{id}); err != nil {
						return
					}
				}
			}(conn)
		}
	}()
	return listener.Addr().String()
}

func TestG2RayRouteOverrideRetainsOpenConnections(t *testing.T) {
	if SelectG2RayStandby(true) == nil {
		t.Fatal("stopped core accepted an override")
	}
	if _, err := G2RaySignsOfLife(); err == nil {
		t.Fatal("stopped core reported signs of life")
	}
	config := fmt.Sprintf(`{
		"stats":{},
		"policy":{"system":{"statsOutboundDownlink":true,"statsOutboundUplink":true}},
		"outbounds":[
			{"tag":"proxy-0","protocol":"freedom","settings":{"redirect":%q}},
			{"tag":"g2ray-standby","protocol":"freedom","settings":{"redirect":%q}},
			{"tag":"g2ray-alt-1","protocol":"freedom","settings":{"redirect":%q}}
		],
		"routing":{
			"balancers":[{"tag":"proxy-balancer","selector":["proxy-"],"strategy":{"type":"random"}}],
			"rules":[{"type":"field","network":"tcp","balancerTag":"proxy-balancer"}]
		}}`, g2rayEcho(t, 'P'), g2rayEcho(t, 'S'), g2rayEcho(t, 'A'))
	if err := RunXrayFromJSON(config); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { StopXray() })
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	t.Cleanup(cancel)
	dest := xnet.TCPDestination(xnet.LocalHostIP, 1)
	dial := func() net.Conn {
		c, err := core.Dial(ctx, coreServer, dest)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	check := func(conn net.Conn, want byte) {
		t.Helper()
		stop := context.AfterFunc(ctx, func() { conn.Close() })
		defer stop()
		if _, err := conn.Write([]byte{1}); err != nil {
			t.Fatal(err)
		}
		var got [1]byte
		if _, err := io.ReadFull(conn, got[:]); err != nil || got[0] != want {
			t.Fatalf("got %q, want %c: %v", got, want, err)
		}
	}
	alive := func() int64 {
		n, err := G2RaySignsOfLife()
		if err != nil {
			t.Fatal(err)
		}
		return n
	}
	quiet := alive()
	primary := dial()
	if alive() != quiet {
		t.Fatal("an unanswered connection is no sign of life")
	}
	check(primary, 'P')
	if alive() != quiet+1 {
		t.Fatal("one byte of payload was not counted once")
	}
	preflight, err := dialG2RayRoute(ctx, g2rayStandby, dest)
	if err != nil {
		t.Fatal(err)
	}
	check(preflight, 'S')
	preflight.Close()
	check(dial(), 'P')
	if err := SelectG2RayStandby(true); err != nil {
		t.Fatal(err)
	}
	if SelectG2RayStandby(true) == nil {
		t.Fatal("stale switch was accepted")
	}
	retiring := func() int64 {
		n, err := G2RayRetiringBytes()
		if err != nil {
			t.Fatal(err)
		}
		return n
	}
	before := retiring()
	backup := dial()
	check(backup, 'S')
	if retiring() != before {
		t.Fatal("new traffic counted against retiring primary")
	}
	check(primary, 'P')
	if retiring() <= before {
		t.Fatal("retained primary traffic was not observed")
	}
	if err := SelectG2RayStandby(false); err != nil {
		t.Fatal(err)
	}
	before = retiring()
	check(dial(), 'P')
	if retiring() != before {
		t.Fatal("new traffic counted against retiring backup")
	}
	check(backup, 'S')
	if retiring() <= before {
		t.Fatal("retained backup traffic was not observed")
	}
	check(primary, 'P')
	if SelectG2RayEdge(2) == nil || SelectG2RayEdge(-1) == nil || SelectG2RayEdge(3) == nil {
		t.Fatal("missing or invalid edge was selected")
	}
	if _, err := dialG2RayRoute(ctx, standbyTags[2], dest); err == nil {
		t.Fatal("absent route fell through to primary")
	}
	if err := SelectG2RayEdge(1); err != nil {
		t.Fatal(err)
	}
	alternate := dial()
	check(alternate, 'A')
	if SelectG2RayEdge(0) == nil {
		t.Fatal("stale alternate switch accepted")
	}
	if err := SelectG2RayStandby(false); err != nil {
		t.Fatal(err)
	}
	check(dial(), 'P')
	check(alternate, 'A')
}

func TestG2RayRouteSampleRequiresCompleteBody(t *testing.T) {
	for _, test := range []struct {
		status, declared, size int
		valid                  bool
	}{
		{200, g2raySample, g2raySample, true},
		{200, -1, g2raySample, true},
		{200, g2raySample, g2raySample - 1, false},
		{200, -1, g2raySample + 1, false},
		{200, g2raySample + 1, g2raySample, false},
		{302, g2raySample, g2raySample, false},
		{503, g2raySample, g2raySample, false},
	} {
		body := io.NopCloser(bytes.NewReader(make([]byte, test.size)))
		response := &http.Response{StatusCode: test.status, ContentLength: int64(test.declared), Body: body}
		if validG2RaySample(response) != test.valid {
			t.Fatalf("incorrect probe result: %+v", test)
		}
	}
}

func TestG2RayRouteRaceCancelsSlowEdges(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	stopped := make(chan struct{}, 2)
	edge, err := firstCompleteEdge(ctx, func(ctx context.Context, tag string) bool {
		if tag == standbyTags[1] {
			return true
		}
		<-ctx.Done()
		stopped <- struct{}{}
		return false
	})
	if edge != 1 || err != nil {
		t.Fatalf("got edge %d, err %v", edge, err)
	}
	for range 2 {
		select {
		case <-stopped:
		case <-ctx.Done():
			t.Fatal("probe did not stop")
		}
	}
	if _, err := firstCompleteEdge(ctx, func(context.Context, string) bool { return false }); err == nil {
		t.Fatal("selected an edge without a complete sample")
	}
	cancel()
	if _, err := firstCompleteEdge(ctx, func(context.Context, string) bool { return true }); err == nil {
		t.Fatal("selected an edge after cancellation")
	}
}

func TestG2RayRouteRejectsUnpairedCore(t *testing.T) {
	if err := RunXrayFromJSON(`{"outbounds":[{"protocol":"freedom","tag":"proxy-0"}]}`); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { StopXray() })
	if SelectG2RayStandby(true) == nil || WarmG2RayRoute(true) == nil {
		t.Fatal("missing standby accepted")
	}
}
