package tun

import (
	"context"
	"sync/atomic"
	"testing"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport"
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

// A UDP flow has no end that the app could tell. Without a cancel it kept asking the
// server for minutes after the VPN was off.
func TestG2RayTunCloseEndsWhatStillWaits(t *testing.T) {
	var waiting atomic.Int32
	dispatcher := &closeTestDispatcher{waiting: &waiting}
	tun := &closeTestTun{guard: guardedEndpoint{LinkEndpoint: channel.New(256, 1500, "")}}
	handler := &Handler{config: &Config{}, dispatcher: dispatcher}
	handler.ctx, handler.cancel = context.WithCancel(context.Background())
	s, err := NewStack(handler.ctx, StackOptions{Tun: tun, IdleTimeout: time.Minute}, handler)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Start(); err != nil {
		t.Fatal(err)
	}
	handler.stack, handler.tun = s, tun
	flows := newUdpConnectionHandler(handler.HandleConnection, nil)
	for port := range 5 {
		flows.HandlePacket(xnet.UDPDestination(xnet.ParseAddress("10.0.0.2"), xnet.Port(5000+port)),
			xnet.UDPDestination(xnet.ParseAddress("203.0.113.1"), 443), []byte("question"))
	}
	until := func(want int32) {
		t.Helper()
		for end := time.Now().Add(5 * time.Second); waiting.Load() != want; time.Sleep(time.Millisecond) {
			if time.Now().After(end) {
				t.Fatalf("%d flows are waiting, want %d", waiting.Load(), want)
			}
		}
	}
	until(5)
	if err := handler.Close(); err != nil {
		t.Fatal(err)
	}
	until(0)
}

type closeTestDispatcher struct {
	testDispatcher
	waiting *atomic.Int32
}

func (d *closeTestDispatcher) DispatchLink(ctx context.Context, _ xnet.Destination, _ *transport.Link) error {
	d.waiting.Add(1)
	defer d.waiting.Add(-1)
	<-ctx.Done()
	return ctx.Err()
}
