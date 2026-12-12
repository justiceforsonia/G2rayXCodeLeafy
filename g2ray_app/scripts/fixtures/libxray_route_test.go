package xray

import (
	"context"
	"fmt"
	"io"
	"net"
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
	config := fmt.Sprintf(`{
		"outbounds":[
			{"tag":"proxy-0","protocol":"freedom","settings":{"redirect":%q}},
			{"tag":"g2ray-standby","protocol":"freedom","settings":{"redirect":%q}}
		],
		"routing":{
			"balancers":[{"tag":"proxy-balancer","selector":["proxy-"],"strategy":{"type":"random"}}],
			"rules":[{"type":"field","network":"tcp","balancerTag":"proxy-balancer"}]
		}}`, g2rayEcho(t, 'P'), g2rayEcho(t, 'S'))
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
	primary := dial()
	check(primary, 'P')
	preflight, err := dialG2RayRoute(ctx, true, dest)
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
	backup := dial()
	check(backup, 'S')
	check(primary, 'P')
	if err := SelectG2RayStandby(false); err != nil {
		t.Fatal(err)
	}
	check(dial(), 'P')
	check(backup, 'S')
	check(primary, 'P')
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
