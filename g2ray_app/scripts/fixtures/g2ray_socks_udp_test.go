package socks

import (
	"context"
	"encoding/binary"
	"io"
	gonet "net"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/features/policy"
	"github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/pipe"
)

type udpArrival struct{ flow, packet net.Port }

// echoDispatcher sends every packet back and records which connection it came through.
type echoDispatcher struct {
	flows   chan net.Port
	packets chan udpArrival
}

func (*echoDispatcher) Type() interface{} { return routing.DispatcherType() }
func (*echoDispatcher) Start() error      { return nil }
func (*echoDispatcher) Close() error      { return nil }

func (*echoDispatcher) DispatchLink(context.Context, net.Destination, *transport.Link) error {
	return io.ErrUnexpectedEOF
}

func (d *echoDispatcher) Dispatch(ctx context.Context, dest net.Destination) (*transport.Link, error) {
	d.flows <- dest.Port
	fromApp, toServer := pipe.New(pipe.WithoutSizeLimit())
	fromServer, toApp := pipe.New(pipe.WithoutSizeLimit())
	go func() {
		for {
			mb, err := fromApp.ReadMultiBuffer()
			if err != nil {
				return
			}
			for _, b := range mb {
				d.packets <- udpArrival{dest.Port, b.UDP.Port}
			}
			_ = toApp.WriteMultiBuffer(mb)
		}
	}()
	return &transport.Link{Reader: fromServer, Writer: toServer}, nil
}

// associate asks a local SOCKS server for a UDP relay, the way the second engine does.
func associate(t *testing.T, dispatcher routing.Dispatcher) *gonet.UDPConn {
	t.Helper()
	listener, err := gonet.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	server := &Server{config: &ServerConfig{UdpEnabled: true}, policyManager: policy.DefaultManager{}, cone: true}
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		ctx := session.ContextWithInbound(context.Background(), &session.Inbound{
			Source:  net.DestinationFromAddr(conn.RemoteAddr()),
			Local:   net.DestinationFromAddr(conn.LocalAddr()),
			Gateway: net.DestinationFromAddr(listener.Addr()),
		})
		_ = server.Process(ctx, net.Network_TCP, conn, dispatcher)
	}()
	control, err := gonet.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = control.Close() })
	_ = control.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := control.Write([]byte{5, 1, 0, 5, 3, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		t.Fatal(err)
	}
	reply := make([]byte, 12)
	if _, err := io.ReadFull(control, reply); err != nil || reply[3] != 0 {
		t.Fatalf("UDP associate: %v %v", reply, err)
	}
	relay, err := gonet.DialUDP("udp", nil, &gonet.UDPAddr{IP: reply[6:10], Port: int(binary.BigEndian.Uint16(reply[10:]))})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = relay.Close() })
	return relay
}

func TestG2RaySocksKeepsNameQuestionsApart(t *testing.T) {
	for _, order := range [][]uint16{{53, 3478, 5000, 53}, {3478, 53, 53, 5000}} {
		dispatcher := &echoDispatcher{flows: make(chan net.Port, 8), packets: make(chan udpArrival, 8)}
		relay := associate(t, dispatcher)
		for _, port := range order {
			packet := append([]byte{0, 0, 0, 1, 192, 0, 2, 1, byte(port >> 8), byte(port)}, "hello"...)
			if _, err := relay.Write(packet); err != nil {
				t.Fatal(err)
			}
			select {
			case got := <-dispatcher.packets:
				if got.packet != net.Port(port) || (got.flow == 53) != (port == 53) {
					t.Fatalf("order %v: a packet for port %d arrived as %+v", order, port, got)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("order %v: nobody received the packet for port %d", order, port)
			}
			answer := make([]byte, 64)
			_ = relay.SetReadDeadline(time.Now().Add(2 * time.Second))
			n, err := relay.Read(answer)
			if err != nil || string(answer[:n]) != string(packet) {
				t.Fatalf("order %v: answer from port %d: %q %v", order, port, answer[:n], err)
			}
		}
		// One connection for the name questions and one, as before, for all other destinations.
		if len(dispatcher.flows) != 2 {
			t.Fatalf("order %v: %d connections, want 2", order, len(dispatcher.flows))
		}
	}
}

// hangsUp is a program that asks for a UDP relay and is gone before the answer.
type hangsUp struct {
	gonet.Conn
	writes int
}

func (c *hangsUp) Write(b []byte) (int, error) {
	if c.writes++; c.writes > 1 { // The first one answers the greeting.
		return 0, io.ErrClosedPipe
	}
	return c.Conn.Write(b)
}

// This used to end the whole app, and with it the VPN.
func TestG2RaySocksSurvivesAHangUpBeforeTheUDPAnswer(t *testing.T) {
	listener, err := gonet.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	control, err := gonet.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	accepted, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer accepted.Close()
	if _, err := control.Write([]byte{5, 1, 0, 5, 3, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		t.Fatal(err)
	}
	ctx := session.ContextWithInbound(context.Background(), &session.Inbound{
		Source:  net.DestinationFromAddr(accepted.RemoteAddr()),
		Local:   net.DestinationFromAddr(accepted.LocalAddr()),
		Gateway: net.DestinationFromAddr(listener.Addr()),
	})
	server := &Server{config: &ServerConfig{UdpEnabled: true}, policyManager: policy.DefaultManager{}, cone: true}
	conn := &hangsUp{Conn: accepted}
	if err := server.Process(ctx, net.Network_TCP, conn, &echoDispatcher{}); err == nil || conn.writes != 2 {
		t.Fatalf("The relay request must fail at its answer: %v after %d writes", err, conn.writes)
	}
}
