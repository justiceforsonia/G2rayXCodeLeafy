package tun

import (
	"context"
	"testing"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

type closeTestTun struct{ guard guardedEndpoint }

func (*closeTestTun) Start() error                               { return nil }
func (*closeTestTun) Name() (string, error)                      { return "", nil }
func (*closeTestTun) Index() (int, error)                        { return 0, nil }
func (t *closeTestTun) Close() error                             { return t.guard.release(func() error { return nil }) }
func (t *closeTestTun) newEndpoint() (stack.LinkEndpoint, error) { return &t.guard, nil }

func lateAnswer(s Stack) error {
	return s.(*stackGVisor).writeRawUDPPacket([]byte("late answer"),
		xnet.UDPDestination(xnet.ParseAddress("203.0.113.1"), 443), xnet.UDPDestination(xnet.ParseAddress("10.0.0.2"), 5000))
}

// A server's answer can arrive after the tunnel has stopped. It must not be written any
// more: the handle's number may already belong to the app's settings file.
func TestG2RayTunWritesNothingAfterClose(t *testing.T) {
	tunEnd := channel.New(256, 1500, "")
	tun := &closeTestTun{guard: guardedEndpoint{LinkEndpoint: tunEnd}}
	handler := &Handler{ctx: context.Background(), config: &Config{}}
	s, err := NewStack(context.Background(), StackOptions{Tun: tun, IdleTimeout: time.Minute}, handler)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Start(); err != nil {
		t.Fatal(err)
	}
	if err := lateAnswer(s); err != nil {
		t.Fatal(err)
	}
	if n := tunEnd.Drain(); n != 1 {
		t.Fatalf("%d packets reached the open tunnel, want 1", n)
	}
	handler.stack, handler.tun = s, tun
	if err := handler.Close(); err != nil {
		t.Fatal(err)
	}
	tunEnd.Drain()
	_ = lateAnswer(s)
	if n := tunEnd.Drain(); n != 0 {
		t.Fatalf("%d packets were written after the tunnel was closed", n)
	}
	if err := handler.Close(); err != nil {
		t.Fatalf("closing again: %v", err)
	}
}
