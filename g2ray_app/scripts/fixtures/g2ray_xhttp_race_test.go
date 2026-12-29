package splithttp

import (
	"context"
	"errors"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/xtls/xray-core/common/net"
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
