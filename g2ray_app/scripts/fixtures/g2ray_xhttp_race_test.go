package splithttp

import (
	"context"
	"errors"
	stdnet "net"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

type raceConn struct {
	net.Conn
	path   time.Duration
	closed atomic.Bool
}

func (c *raceConn) Close() error { c.closed.Store(true); return nil }

// raceNet answers the n-th dial after the n-th duration, 0 fails at once.
type raceNet struct {
	mu    sync.Mutex
	paths []time.Duration
	conns []*raceConn
	dials int
}

func (n *raceNet) dial(ctx context.Context) (net.Conn, error) {
	n.mu.Lock()
	path := n.paths[min(n.dials, len(n.paths)-1)]
	n.dials++
	n.mu.Unlock()
	if path == 0 {
		return nil, errors.New("refused")
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-time.After(path):
	}
	c := &raceConn{path: path}
	n.mu.Lock()
	n.conns = append(n.conns, c)
	n.mu.Unlock()
	return c, nil
}

func (n *raceNet) check(t *testing.T, winner net.Conn, dials int) {
	t.Helper()
	time.Sleep(time.Minute)
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.dials != dials {
		t.Fatalf("%d sockets started, want %d", n.dials, dials)
	}
	for _, c := range n.conns {
		if kept := net.Conn(c) == winner; kept == c.closed.Load() {
			t.Fatalf("connection of %v: winner %v closed %v", c.path, kept, c.closed.Load())
		}
	}
}

const good, bad = 220 * time.Millisecond, 340 * time.Millisecond

func ms(n int) time.Duration { return time.Duration(n) * time.Millisecond }

func TestG2RayXHTTPRaceKeepsTheQuickestSocket(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		n, record := &raceNet{paths: []time.Duration{bad, 0, bad, good, bad, bad}}, new(connectRecord)
		began := time.Now()
		won, err := dialQuickest(t.Context(), record, n.dial)
		if err != nil || won.took != good || time.Since(began) != good || record.best != good {
			t.Fatal(won.took, time.Since(began), record.best, err)
		}
		n.check(t, won.conn, raceSockets)
	})
}

func TestG2RayXHTTPRaceLooksAgainWhenOnlyTheSlowPathAnswered(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		record := &connectRecord{best: good}
		n := &raceNet{paths: []time.Duration{bad, bad, bad, bad, bad, bad, bad, good + ms(5), bad}}
		began := time.Now()
		won, err := dialQuickest(t.Context(), record, n.dial)
		if err != nil || won.took != good+ms(5) || record.best != good {
			t.Fatal(won.took, record.best, err)
		}
		if waited := time.Since(began); waited != record.limit()+good+ms(5) {
			t.Fatal("waited", waited)
		}
		n.check(t, won.conn, 2*raceSockets)
	})
}

func TestG2RayXHTTPRaceAcceptsAnotherNetworkAfterOneSearch(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		record := &connectRecord{best: ms(40)} // Wi-Fi before, now a mobile network
		n := &raceNet{paths: []time.Duration{good}}
		won, err := dialQuickest(t.Context(), record, n.dial)
		if err != nil || record.best != good {
			t.Fatal(record.best, err)
		}
		n.check(t, won.conn, 2*raceSockets)
		n = &raceNet{paths: []time.Duration{good + ms(10)}}
		if won, err = dialQuickest(t.Context(), record, n.dial); err != nil || record.best != good {
			t.Fatal(record.best, err)
		}
		n.check(t, won.conn, raceSockets)
	})
}

func TestG2RayXHTTPRaceReportsFailureAndCancellation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		n := &raceNet{paths: []time.Duration{0}}
		began := time.Now()
		if _, err := dialQuickest(t.Context(), &connectRecord{best: good}, n.dial); err == nil || time.Since(began) != 0 {
			t.Fatal("a refused address must fail at once", err, time.Since(began))
		}
		n = &raceNet{paths: []time.Duration{time.Hour}}
		ctx, cancel := context.WithTimeout(t.Context(), 7500*time.Millisecond)
		defer cancel()
		if _, err := dialQuickest(ctx, &connectRecord{best: good}, n.dial); !errors.Is(err, context.DeadlineExceeded) {
			t.Fatal(err)
		}
		n.check(t, nil, 2*raceSockets+7)
	})
}

// The first packets of these sockets went into a dead spot. The system repeats them
// at 7 s, but the line is back after 3.3 s.
func TestG2RayXHTTPRaceSharesAttemptsWhileRefused(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		n, gate, record := &raceNet{paths: []time.Duration{0}}, new(refusals), new(connectRecord)
		ctx, cancel := context.WithCancel(t.Context())
		connected := make(chan time.Duration, 80)
		began := time.Now()
		for i := range 80 { // requests of apps that all wait for the server
			go func() {
				time.Sleep(time.Duration(i) * 11 * time.Millisecond)
				for ctx.Err() == nil {
					conn, err := gate.connect(ctx, func() (net.Conn, error) {
						won, err := dialQuickest(ctx, record, n.dial)
						return won.conn, err
					})
					if err == nil && conn != nil {
						connected <- time.Since(began)
						return
					}
					time.Sleep(time.Second)
				}
			}()
		}
		time.Sleep(10 * time.Second)
		n.mu.Lock()
		if attempts := n.dials / raceSockets; attempts < 8 || attempts > 13 {
			t.Errorf("%d attempts in ten seconds, want about one per second", attempts)
		}
		n.paths = []time.Duration{good}
		n.mu.Unlock()
		if took := <-connected - 10*time.Second; took > refusedLimit+good+ms(20) {
			t.Error("found the returned server only after", took)
		}
		time.Sleep(3 * time.Second)
		if len(connected) != 79 {
			t.Error("requests that connected as well:", len(connected))
		}
		cancel()
	})
}

// brokenLine accepts every connection and ends it at once.
type brokenLine struct{ dials atomic.Int32 }

func (l *brokenLine) DestIpAddress() net.IP { return nil }

func (l *brokenLine) Dial(context.Context, net.Address, net.Destination, *internet.SocketConfig) (net.Conn, error) {
	l.dials.Add(1)
	conn, peer := stdnet.Pipe()
	_ = peer.Close()
	return conn, nil
}

func TestG2RayXHTTPRaceWaitingRequestsDoNotFloodABrokenServer(t *testing.T) {
	line := new(brokenLine)
	internet.UseAlternativeSystemDialer(line)
	defer internet.UseAlternativeSystemDialer(nil)
	settings := &internet.MemoryStreamConfig{ProtocolName: "splithttp", SecurityType: "tls",
		ProtocolSettings: &Config{Host: "broken.example", Mode: "packet-up", Path: "/", Xmux: &XmuxConfig{MaxConnections: &RangeConfig{From: 3, To: 3}}},
		SecuritySettings: &xtls.Config{ServerName: "broken.example", NextProtocol: []string{"h2"}}}
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	var requests sync.WaitGroup
	var failed atomic.Int32
	for range 40 {
		requests.Go(func() {
			for ctx.Err() == nil {
				if conn, err := Dial(ctx, net.TCPDestination(net.ParseAddress("203.0.113.7"), 443), settings); err == nil {
					_, _ = conn.Read(make([]byte, 1))
					_ = conn.Close()
				}
				failed.Add(1)
				time.Sleep(50 * time.Millisecond)
			}
		})
	}
	requests.Wait()
	t.Log(line.dials.Load(), "sockets for", failed.Load(), "requests")
	if most := int32(raceSockets * (3 + 6)); line.dials.Load() > most || failed.Load() < 100 {
		t.Fatalf("%d sockets for %d requests in three seconds, want at most %d", line.dials.Load(), failed.Load(), most)
	}
}

func TestG2RayXHTTPRaceASilentLineIsNoRefusal(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		gate, calls := new(refusals), 0
		slow := func() (net.Conn, error) { calls++; time.Sleep(8 * time.Second); return nil, errors.New("timeout") }
		for range 3 {
			_, _ = gate.connect(t.Context(), slow)
		}
		ctx, cancel := context.WithCancel(t.Context())
		cancel()
		_, _ = gate.connect(ctx, func() (net.Conn, error) { calls++; return nil, ctx.Err() })
		_, _ = gate.connect(t.Context(), slow)
		if calls != 5 {
			t.Fatalf("%d of 5 attempts were made", calls)
		}
	})
}

func TestG2RayXHTTPRaceFindsAReturnedLineSoon(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		record := &connectRecord{best: good}
		n := &raceNet{paths: slices.Concat(slices.Repeat([]time.Duration{7*time.Second + good}, 2*raceSockets+3), []time.Duration{good})}
		began := time.Now()
		won, err := dialQuickest(t.Context(), record, n.dial)
		if waited := time.Since(began); err != nil || waited != 4*time.Second+good || won.took != good || record.best != good {
			t.Fatal(waited, won.took, record.best, err)
		}
		n.check(t, won.conn, 2*raceSockets+4)
	})
}

func TestG2RayXHTTPConnectionOnTheSlowPathIsReplaced(t *testing.T) {
	record := &connectRecord{best: good}
	client := &DefaultDialerClient{}
	conn := &trackedConn{Conn: &raceConn{}, raw: &raceConn{}, live: &client.liveConns, path: &client.path,
		dialed: dialedSocket{conn: &raceConn{}, took: bad, record: record}}
	client.path.add(conn)
	pooled := &XmuxClient{XmuxConn: client}
	pooled.LeftRequests.Store(100)
	if !pooled.isExpiring(time.Now()) {
		t.Fatal("a connection on the slow path would stay in the pool")
	}
	record.learn(bad, true) // nothing better was found
	if pooled.isExpiring(time.Now()) {
		t.Fatal("the best connection there is would be replaced again and again")
	}
}
