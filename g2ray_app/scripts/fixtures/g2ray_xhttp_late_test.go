package splithttp

import (
	"context"
	"io"
	stdnet "net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// g2rayJam forwards TCP. Downloads of a jammed connection trickle in like on a bad path.
type g2rayJam struct {
	listener stdnet.Listener
	rates    sync.Map // of the client's port to *atomic.Int64, bytes per second
}

func startG2RayJam(t *testing.T, target string) *g2rayJam {
	listener, err := stdnet.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	j := &g2rayJam{listener: listener}
	go func() {
		for {
			near, err := listener.Accept()
			if err != nil {
				return
			}
			far, err := stdnet.Dial("tcp", target)
			if err != nil {
				_ = near.Close()
				continue
			}
			rate := new(atomic.Int64)
			j.rates.Store(near.RemoteAddr().(*stdnet.TCPAddr).Port, rate)
			go func() {
				_, _ = io.Copy(far, near)
				_ = far.Close()
			}()
			go func() {
				defer near.Close()
				buffer := make([]byte, 1<<10)
				for {
					n, err := far.Read(buffer)
					if err != nil {
						return
					}
					if limit := rate.Load(); limit > 0 {
						time.Sleep(time.Duration(n) * time.Second / time.Duration(limit))
					}
					if _, err := near.Write(buffer[:n]); err != nil {
						return
					}
				}
			}()
		}
	}()
	return j
}

func (j *g2rayJam) slow(t *testing.T, client stat.Connection, bytesPerSecond int64) {
	t.Helper()
	rate, ok := j.rates.Load(client.LocalAddr().(*net.TCPAddr).Port)
	if !ok {
		t.Fatal("the connection is unknown")
	}
	rate.(*atomic.Int64).Store(bytesPerSecond)
}

// Three connections carry idle streams, then one of them gets jammed.
func TestG2RayXHTTPEverythingLeavesAJammedConnection(t *testing.T) {
	setG2RayDuration(t, lateMargin, 100*time.Millisecond)
	setG2RayDuration(t, worseMargin, 100*time.Millisecond)
	setG2RayDuration(t, leaveEvery, 10*time.Millisecond)
	setG2RayDuration(t, recentPayload, time.Millisecond) // all of them count as idle
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	jam := startG2RayJam(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(jam.listener.Addr())
	type stream struct{ client, server stat.Connection }
	open := func() stream {
		client, server := edge.connect(t, conns)
		t.Cleanup(func() { _ = client.Close() })
		return stream{client, server}
	}
	open()
	time.Sleep(200 * time.Millisecond) // the others are being connected
	byConn := make(map[string][]stream)
	for range 24 {
		s := open()
		byConn[s.client.LocalAddr().String()] = append(byConn[s.client.LocalAddr().String()], s)
	}
	if len(byConn) < 3 {
		t.Fatalf("only %d connections", len(byConn))
	}
	var bad string
	for addr := range byConn {
		if len(byConn[addr]) > len(byConn[bad]) {
			bad = addr
		}
	}
	jammed := byConn[bad]
	jam.slow(t, jammed[0].client, 300)
	start := time.Now()
	asking, quiet := jammed[:len(jammed)/2], jammed[len(jammed)/2:]
	for _, s := range asking {
		writeG2RayBytes(t, s.client, "question")
	}
	for range 6 { // a page opens more
		if s := open(); time.Since(start) > 300*time.Millisecond && s.client.LocalAddr().String() == bad {
			t.Error("a new stream was put on the jammed connection")
		}
	}
	for _, s := range asking {
		readG2RayBytes(t, s.server, "question")
		writeG2RayBytes(t, s.server, "answer")
	}
	for _, s := range asking {
		readG2RayBytes(t, s.client, "answer")
	}
	if took := time.Since(start); took > 2*time.Second {
		t.Errorf("the answers took %v", took)
	}
	time.Sleep(200 * time.Millisecond)
	start = time.Now()
	for _, s := range quiet { // their websites say something later
		writeG2RayBytes(t, s.server, strings.Repeat("news", 100))
	}
	for _, s := range quiet {
		readG2RayBytes(t, s.client, strings.Repeat("news", 100))
	}
	if took := time.Since(start); took > time.Second {
		t.Errorf("idle streams stayed on the jammed connection, their data took %v", took)
	}
	exchangeG2Ray(t, jammed[0].client, jammed[0].server, g2rayRandom(1<<20, 1), g2rayRandom(1<<20, 2), 0)
}

// g2rayTwoPaths is a connection to be judged and another one, without a network.
type g2rayTwoPaths struct {
	own, other *DefaultDialerClient
	asked      atomic.Int32
	left       atomic.Int32
}

func newG2RayTwoPaths(t *testing.T, ownAnswer, otherAnswer time.Duration, otherStatus int) *g2rayTwoPaths {
	setG2RayDuration(t, lateMargin, 100*time.Millisecond)
	setG2RayDuration(t, worseMargin, 100*time.Millisecond)
	setG2RayDuration(t, comparePause, 50*time.Millisecond)
	setG2RayDuration(t, leaveLimit, 10*time.Millisecond)
	p := new(g2rayTwoPaths)
	client := func(answer time.Duration, status int) *DefaultDialerClient {
		return &DefaultDialerClient{httpVersion: "2", warmURL: "https://example.com/", client: &http.Client{Transport: blockingTransport(func(r *http.Request) (*http.Response, error) {
			wait := answer
			if r.Method == http.MethodOptions {
				p.asked.Add(1)
			} else {
				wait = time.Hour
			}
			select {
			case <-time.After(wait):
				return &http.Response{StatusCode: status, Body: http.NoBody, Request: r}, nil
			case <-r.Context().Done():
				return nil, r.Context().Err()
			}
		})}}
	}
	p.own, p.other = client(ownAnswer, http.StatusOK), client(otherAnswer, otherStatus)
	record := &connectRecord{usual: time.Millisecond}
	resumableServers.Store(t.Name(), true)
	t.Cleanup(func() { resumableServers.Delete(t.Name()) })
	w := &p.own.path
	w.server, w.record, w.probe = t.Name(), record, p.own.askServer
	w.lost = func() { p.left.Add(1); p.own.closed.Store(true) }
	w.another = func() *DefaultDialerClient { return p.other }
	conn := orderConn(record, "10.0.0.1", 41008)
	conn.path = w
	w.conns = map[*trackedConn]struct{}{conn: {}}
	return p
}

type blockingTransport func(*http.Request) (*http.Response, error)

func (f blockingTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// ask sends a request whose website takes forever, for the given time.
func (p *g2rayTwoPaths) ask(t *testing.T, size int64, limit time.Duration) error {
	ctx, cancel := context.WithTimeout(context.Background(), limit)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, "https://example.com/", nil)
	req.ContentLength = size
	_, err := p.own.path.do(p.own.client, req)
	return err
}

func TestG2RayXHTTPOnlyAConnectionWorseThanOthersIsLeft(t *testing.T) {
	const never = time.Hour
	for name, c := range map[string]struct {
		own, other time.Duration
		status     int
		size       int64
		downloaded int64
		uploading  bool
		left       bool
	}{
		"jammed":                       {own: never, status: 200, left: true},
		"much slower":                  {own: 400 * time.Millisecond, other: 20 * time.Millisecond, status: 200, left: true},
		"the website is slow":          {status: 200},
		"the whole line is slow":       {own: 350 * time.Millisecond, other: 300 * time.Millisecond, status: 200},
		"nothing answers":              {own: never, other: never, status: 200},
		"the edge refuses the other":   {own: never, status: 429},
		"behind a download":            {own: never, status: 200, downloaded: bulkTraffic},
		"behind an upload":             {own: never, status: 200, uploading: true},
		"a large request takes longer": {own: never, status: 200, size: smallRequest + 1},
	} {
		t.Run(name, func(t *testing.T) {
			p := newG2RayTwoPaths(t, c.own, c.other, c.status)
			w := &p.own.path
			if c.uploading {
				w.large = 1
			}
			w.countRead(int(c.downloaded), time.Now())
			err := p.ask(t, c.size, 700*time.Millisecond)
			if left := p.left.Load() > 0; left != c.left || (err == errLeft) != c.left {
				t.Fatalf("left = %v, the request ended with %v", left, err)
			}
			if c.left == w.onSlowPath() != true {
				t.Fatalf("on a slow path: %v", w.onSlowPath())
			}
			if len(w.sent) != 0 || w.waiting != 0 || w.isLate() {
				t.Fatalf("%d requests are still noted", len(w.sent))
			}
			if asked := p.asked.Load(); asked > 2*700/50 || (asked > 0) != (c.size == 0 && c.downloaded == 0 && !c.uploading) {
				t.Fatalf("%d questions", asked)
			}
		})
	}
}

// An answer to a later request proves the connection, and nobody is asked.
func TestG2RayXHTTPLaterAnswersProveAConnection(t *testing.T) {
	p := newG2RayTwoPaths(t, 0, 0, http.StatusOK)
	w := &p.own.path
	ended := make(chan error, 1)
	go func() { ended <- p.ask(t, 0, 300*time.Millisecond) }()
	time.Sleep(20 * time.Millisecond)
	req, _ := http.NewRequest(http.MethodOptions, "https://example.com/", nil)
	resp, err := w.do(p.own.client, req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	time.Sleep(150 * time.Millisecond)
	if w.isLate() || p.asked.Load() != 1 {
		t.Fatalf("late: %v, %d questions", w.isLate(), p.asked.Load())
	}
	if err := <-ended; err == nil || err == errLeft {
		t.Fatal(err)
	}
}

func TestG2RayXHTTPUsualAnswerTime(t *testing.T) {
	r := new(connectRecord)
	if r.patience() != 0 {
		t.Fatal("an unknown address has a limit")
	}
	for range 50 {
		r.learnAnswer(400 * time.Millisecond)
	}
	if got := r.patience(); got != 800*time.Millisecond {
		t.Fatalf("patience %v", got)
	}
	for range 3 {
		r.learnAnswer(9 * time.Second)
	}
	if r.usual > 500*time.Millisecond {
		t.Fatalf("three slow answers changed it to %v", r.usual)
	}
	for range 60 { // another network
		r.learnAnswer(1200 * time.Millisecond)
	}
	if r.usual != 1200*time.Millisecond {
		t.Fatalf("a slower line stays unknown: %v", r.usual)
	}
	for range 30 {
		r.learnAnswer(200 * time.Millisecond)
	}
	if r.usual > 230*time.Millisecond {
		t.Fatalf("a quicker line stays unknown: %v", r.usual)
	}
}

func TestG2RayXHTTPConnectionsAreNotLeftAllTheTime(t *testing.T) {
	setG2RayDuration(t, comparePause, 0)
	r := new(connectRecord)
	var pauses []time.Duration
	for i := range 10 {
		if !r.mayCompare() {
			t.Fatal("no comparison")
		}
		r.noteLeft()
		pauses = append(pauses, r.pause)
		if i >= quickLeaves && r.mayCompare() {
			t.Fatal("no pause")
		}
		r.calm = time.Time{}
	}
	if pauses[2] != 0 || pauses[3] != 2*time.Second || pauses[4] != 4*time.Second || pauses[9] != longLeavePause {
		t.Fatalf("pauses: %v", pauses)
	}
	r.left = time.Now().Add(-3 * longLeavePause)
	if r.noteLeft(); r.pause != 0 {
		t.Fatalf("an old one still counts: %v", r.pause)
	}
	r.calm, r.ports.paused = time.Time{}, time.Now().Add(time.Second)
	if r.mayCompare() {
		t.Fatal("a line that is bad as a whole is examined")
	}
}

type lateTestConn struct {
	warmTestConn
	late atomic.Bool
}

func (c *lateTestConn) IsLate() bool { return c.late.Load() }

func TestG2RayXHTTPPoolAvoidsALateConnection(t *testing.T) {
	var conns []*lateTestConn
	pool := NewXmuxManager(XmuxConfig{MaxConnections: &RangeConfig{From: 3, To: 3}}, func() XmuxConn {
		c := new(lateTestConn)
		c.ready.Store(true)
		conns = append(conns, c)
		return c
	})
	for range 10 {
		pool.GetXmuxClient(context.Background())
	}
	conns[1].late.Store(true)
	pool.xmuxClients[0].Running.Store(40)
	pool.xmuxClients[2].Running.Store(40)
	for range 50 {
		if pool.GetXmuxClient(context.Background()).XmuxConn == XmuxConn(conns[1]) {
			t.Fatal("a request waits behind late answers")
		}
	}
	conns[0].late.Store(true)
	conns[2].late.Store(true)
	if pool.GetXmuxClient(context.Background()).XmuxConn != XmuxConn(conns[1]) {
		t.Fatal("among late connections the emptiest is the best")
	}
}

// A long upload must not stay on a slow path for thousands of requests.
func TestG2RayXHTTPUploadsLeaveASlowPath(t *testing.T) {
	var bad atomic.Int32
	useG2RayPaths(t, func(port int) bool { return int(bad.Load()) == port })
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	time.Sleep(200 * time.Millisecond)
	exchangeG2Ray(t, client, server, nil, g2rayRandom(200<<10, 1), 0)

	globalDialerAccess.Lock()
	var used *XmuxClient
	for _, c := range globalDialerMap[dialerConf{edge.dest, edge.settings}].xmuxClients {
		if c.Running.Load() > 0 {
			used = c
		}
	}
	globalDialerAccess.Unlock()
	path := &used.XmuxConn.(*DefaultDialerClient).path
	path.mu.Lock()
	for c := range path.conns {
		c.order.crawls.Store(true)
	}
	path.mu.Unlock()
	exchangeG2Ray(t, client, server, nil, g2rayRandom(100<<10, 2), 0)
	for limit := time.Now().Add(10 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		others := 0
		globalDialerAccess.Lock()
		for _, c := range globalDialerMap[dialerConf{edge.dest, edge.settings}].xmuxClients {
			if c != used && c.XmuxConn.(*DefaultDialerClient).IsReady() {
				others++
			}
		}
		globalDialerAccess.Unlock()
		if others > 0 {
			break
		}
		if time.Now().After(limit) {
			t.Fatal("no other connection")
		}
	}
	exchangeG2Ray(t, client, server, nil, g2rayRandom(100<<10, 4), 0)
	left := used.LeftRequests.Load()
	exchangeG2Ray(t, client, server, nil, g2rayRandom(2<<20, 3), 0)
	if used.LeftRequests.Load() != left {
		t.Fatalf("%d more requests went over the slow path", left-used.LeftRequests.Load())
	}
	_ = client.Close()
	waitG2RayClosed(t, server, 5*time.Second)
}

// On a very slow line the other connection may need most of the time limit. This one
// has twice as long then, and must not be cut off before.
func TestG2RayXHTTPComparisonWaitsForBothAnswers(t *testing.T) {
	setG2RayDuration(t, examTimeout, 400*time.Millisecond)
	setG2RayDuration(t, worseMargin, 30*time.Millisecond)
	answer := func(after time.Duration) *DefaultDialerClient {
		return &DefaultDialerClient{httpVersion: "2", warmURL: "https://example.com/", client: &http.Client{Transport: blockingTransport(func(r *http.Request) (*http.Response, error) {
			select {
			case <-time.After(after):
				return &http.Response{StatusCode: http.StatusOK, Header: http.Header{}, Body: http.NoBody, Request: r}, nil
			case <-r.Context().Done():
				return nil, r.Context().Err()
			}
		})}}
	}
	for _, c := range []struct {
		name       string
		own, other time.Duration
		slower     bool
	}{
		{"both are slow", 500 * time.Millisecond, 350 * time.Millisecond, false},
		{"only this one is slow", 900 * time.Millisecond, 150 * time.Millisecond, true},
		{"the other one does not answer", 100 * time.Millisecond, time.Second, false},
	} {
		w := &pathWatch{probe: answer(c.own).askServer}
		if got := w.isSlowerThan(answer(c.other)); got != c.slower {
			t.Errorf("%s: slower = %v", c.name, got)
		}
	}
}
