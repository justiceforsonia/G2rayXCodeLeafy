package internet

import (
	"context"
	"net"
	"runtime"
	"testing"
)

// A socket that asks for any free port must not get one that is still in use. Linux allows it
// when both sockets share ports, and then hands packets to the wrong one of the two.
func TestG2RayFreePortsAreNotShared(t *testing.T) {
	open := func(port int) *net.UDPAddr {
		t.Helper()
		conn, err := ListenSystemPacket(context.Background(), &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}, nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = conn.Close() })
		return conn.LocalAddr().(*net.UDPAddr)
	}
	used := map[int]int{}
	for i := 1; i <= 1000; i++ {
		port := open(0).Port
		if first, found := used[port]; found {
			t.Fatalf("socket %d got port %d of socket %d", i, port, first)
		}
		used[port] = i
	}
	if runtime.GOOS == "linux" {
		// A port that was asked for by its number can be shared as before.
		probe, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		port := probe.LocalAddr().(*net.UDPAddr).Port
		_ = probe.Close()
		open(port)
		open(port)
	}
}
