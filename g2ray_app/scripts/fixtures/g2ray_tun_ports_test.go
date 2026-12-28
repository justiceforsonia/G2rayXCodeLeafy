package tun

import (
	"context"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/transport"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
)

// The other side handles a close in its own goroutine. No kernel takes a port again faster than this.
const portTestPause = 50 * time.Millisecond

type portTestDispatcher struct {
	testDispatcher
	dispatch func(dest xnet.Destination, link *transport.Link)
}

func (d *portTestDispatcher) DispatchLink(_ context.Context, dest xnet.Destination, link *transport.Link) error {
	d.dispatch(dest, link)
	return nil
}

func startPortTestTun(t *testing.T, dispatcher routing.Dispatcher) *channel.Endpoint {
	t.Helper()
	endpoint := channel.New(256, 1500, "")
	handler := &Handler{ctx: context.Background(), config: &Config{}, dispatcher: dispatcher}
	s, err := NewStack(context.Background(), StackOptions{Tun: quicTestTun{endpoint}, IdleTimeout: time.Minute}, handler)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return endpoint
}

// connectFromPort returns a function that opens a connection the way the phone does, always from the same port.
func connectFromPort(t *testing.T, tunEnd *channel.Endpoint) func() (*gonet.TCPConn, error) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	phoneEnd := channel.New(256, 1500, "")
	phone := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol},
	})
	t.Cleanup(phone.Close)
	if err := phone.CreateNIC(1, phoneEnd); err != nil {
		t.Fatal(err)
	}
	local := tcpip.AddrFrom4([4]byte{10, 0, 0, 2})
	if err := phone.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: local.WithPrefix()},
		stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}
	phone.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}})
	pump := func(from, to *channel.Endpoint) {
		for {
			packet := from.ReadContext(ctx)
			if packet == nil {
				return
			}
			to.InjectInbound(header.IPv4ProtocolNumber, stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: packet.ToBuffer()}))
			packet.DecRef()
		}
	}
	go pump(tunEnd, phoneEnd)
	go pump(phoneEnd, tunEnd)
	return func() (*gonet.TCPConn, error) {
		dialCtx, stop := context.WithTimeout(context.Background(), 3*time.Second)
		defer stop()
		for {
			conn, err := gonet.DialTCPWithBind(dialCtx, phone, tcpip.FullAddress{NIC: 1, Addr: local, Port: 40000},
				tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{142, 250, 1, 1}), Port: 443}, ipv4.ProtocolNumber)
			if err == nil || dialCtx.Err() != nil || !strings.Contains(err.Error(), "in use") {
				return conn, err
			}
			time.Sleep(5 * time.Millisecond) // the phone itself is still closing the last one
		}
	}
}

func TestG2RayTunAcceptsAPortAgainAfterTheWebsiteClosed(t *testing.T) {
	connect := connectFromPort(t, startPortTestTun(t, &portTestDispatcher{dispatch: func(_ xnet.Destination, link *transport.Link) {
		mb, _ := link.Reader.ReadMultiBuffer()
		buf.ReleaseMulti(mb)
		_ = link.Writer.WriteMultiBuffer(buf.MergeBytes(nil, []byte("answer")))
	}}))
	for i := 1; i <= 3; i++ {
		conn, err := connect()
		if err != nil {
			t.Fatalf("connection %d from the same port: %v", i, err)
		}
		if _, err := conn.Write([]byte("question")); err != nil {
			t.Fatal(err)
		}
		_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		if answer, err := io.ReadAll(conn); err != nil || string(answer) != "answer" {
			t.Fatalf("connection %d: %q %v", i, answer, err)
		}
		_ = conn.Close()
		time.Sleep(portTestPause)
	}
}

func TestG2RayTunAcceptsAPortAgainAfterThePhoneGaveUp(t *testing.T) {
	release, started := make(chan struct{}), make(chan struct{}, 2)
	defer close(release)
	connect := connectFromPort(t, startPortTestTun(t, &portTestDispatcher{dispatch: func(_ xnet.Destination, link *transport.Link) {
		_ = link.Writer.WriteMultiBuffer(buf.MergeBytes(nil, []byte("unread")))
		started <- struct{}{}
		<-release // still busy with the server when the app has long gone
	}}))
	for i := 1; i <= 2; i++ {
		conn, err := connect()
		if err != nil {
			t.Fatalf("connection %d from the same port: %v", i, err)
		}
		<-started
		time.Sleep(portTestPause)
		_ = conn.Close() // unread data: the phone resets the connection
		time.Sleep(portTestPause)
	}
}

func TestG2RayTunKeepsNameQuestionsApart(t *testing.T) {
	type arrival struct{ flow, packet xnet.Port }
	for _, order := range [][]uint16{{53, 3478, 5000, 53}, {3478, 53, 53, 5000}} {
		flows, packets := make(chan xnet.Port, 8), make(chan arrival, 8)
		endpoint := startPortTestTun(t, &portTestDispatcher{dispatch: func(dest xnet.Destination, link *transport.Link) {
			flows <- dest.Port
			for {
				mb, err := link.Reader.ReadMultiBuffer()
				if err != nil {
					return
				}
				for _, b := range mb {
					packets <- arrival{dest.Port, b.UDP.Port}
				}
				_ = link.Writer.WriteMultiBuffer(mb)
			}
		}})
		for _, port := range order {
			endpoint.InjectInbound(header.IPv4ProtocolNumber, udpTestPacket(port))
			select {
			case got := <-packets:
				if got.packet != xnet.Port(port) || (got.flow == 53) != (port == 53) {
					t.Fatalf("order %v: a packet for port %d arrived as %+v", order, port, got)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("order %v: nobody received the packet for port %d", order, port)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			reply := endpoint.ReadContext(ctx)
			cancel()
			if reply == nil {
				t.Fatalf("order %v: no answer from port %d", order, port)
			}
			answer := header.UDP(header.IPv4(reply.ToView().AsSlice()).Payload())
			if answer.SourcePort() != port || answer.DestinationPort() != 40000 {
				t.Fatalf("order %v: answer from %d to %d, want %d", order, answer.SourcePort(), answer.DestinationPort(), port)
			}
			reply.DecRef()
		}
		// One flow for the name questions and one, as before, for all other destinations.
		if len(flows) != 2 {
			t.Fatalf("order %v: %d flows, want 2", order, len(flows))
		}
	}
}
