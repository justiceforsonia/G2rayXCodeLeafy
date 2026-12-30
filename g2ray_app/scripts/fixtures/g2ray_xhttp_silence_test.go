package splithttp

import (
	"context"
	"io"
	stdnet "net"
	"net/http"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// g2raySilentRelay forwards TCP until told to swallow everything without closing,
// like a mobile network or a censor does. Later connections work again.
type g2raySilentRelay struct {
	listener stdnet.Listener
	target   string
	accepted atomic.Int32
	ended    atomic.Int32 // silenced connections that the client closed
	resets   atomic.Int32 // and how many of them without delivering what waited
	pace     atomic.Int64 // time for each started KB of upload
	moved    atomic.Uint64
	mu       sync.Mutex
	silenced []*atomic.Bool
	byClient map[string]*atomic.Bool
}

func startG2RaySilentRelay(t *testing.T, target string) *g2raySilentRelay {
	listener, err := stdnet.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	r := &g2raySilentRelay{listener: listener, target: target}
	t.Cleanup(func() { _ = r.listener.Close() })
	r.serve()
	return r
}

func (r *g2raySilentRelay) serve() {
	listener := r.listener
	go func() {
		for {
			near, err := listener.Accept()
			if err != nil {
				return
			}
			far, err := stdnet.Dial("tcp", r.target)
			if err != nil {
				_ = near.Close()
				continue
			}
			r.accepted.Add(1)
			silent := &atomic.Bool{}
			r.mu.Lock()
			r.silenced = append(r.silenced, silent)
			if r.byClient == nil {
				r.byClient = make(map[string]*atomic.Bool)
			}
			r.byClient[near.RemoteAddr().String()] = silent
			r.mu.Unlock()
			forward := func(to, from stdnet.Conn) {
				buffer := make([]byte, 32<<10)
				for {
					n, err := from.Read(buffer)
					if err != nil {
						if from == near && silent.Load() {
							if err != io.EOF {
								r.resets.Add(1)
							}
							r.ended.Add(1)
						}
						break
					}
					if from == near && !silent.Load() {
						for left := n; left > 0; left -= 1 << 10 { // a queue that moves
							time.Sleep(time.Duration(r.pace.Load()))
							r.moved.Add(1)
						}
					}
					if !silent.Load() {
						if _, err := to.Write(buffer[:n]); err != nil {
							break
						}
					}
				}
				if !silent.Load() {
					_ = to.Close()
				}
			}
			go forward(near, far)
			go forward(far, near)
		}
	}()
}

func (r *g2raySilentRelay) silence() {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, s := range r.silenced {
		s.Store(true)
	}
	r.silenced = nil
}

// silenceOnly does that to the one connection that a client opened from this address.
func (r *g2raySilentRelay) silenceOnly(client string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.byClient[client].Store(true)
}

func TestG2RayXHTTPSilentlyDeadPathIsReplaced(t *testing.T) {
	setG2RayDuration(t, pathQuiet, 200*time.Millisecond)
	setG2RayDuration(t, pathAnswer, 400*time.Millisecond)
	setG2RayDuration(t, pathSuspicious, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	relay := startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(relay.listener.Addr())

	t.Run("a request without an answer", func(t *testing.T) {
		setPathStrikes(0)
		client, server := edge.connect(t, conns)
		defer client.Close()
		time.Sleep(700 * time.Millisecond)
		relay.silence()
		start := time.Now()
		writeG2RayBytes(t, client, "question")
		readG2RayBytes(t, server, "question")
		writeG2RayBytes(t, server, "answer")
		readG2RayBytes(t, client, "answer")
		if took := time.Since(start); took > 4*time.Second {
			t.Fatalf("the app waited %v", took)
		}
	})
	t.Run("a transfer that stops", func(t *testing.T) {
		setPathStrikes(0)
		client, server := edge.connect(t, conns)
		defer client.Close()
		go func() {
			time.Sleep(300 * time.Millisecond)
			relay.silence()
		}()
		start := time.Now()
		exchangeG2Ray(t, client, server, g2rayRandom(6<<20, 1), g2rayRandom(1<<20, 2), time.Millisecond)
		if took := time.Since(start); took > 15*time.Second {
			t.Fatalf("the transfer took %v", took)
		}
	})
	t.Run("a new connection", func(t *testing.T) {
		setPathStrikes(0)
		time.Sleep(700 * time.Millisecond)
		relay.silence()
		client, _ := edge.connect(t, conns)
		_ = client.Close()
	})
	t.Run("a slow website is not a dead path", func(t *testing.T) {
		setG2RayDuration(t, pathAnswer, 1500*time.Millisecond) // a busy test machine is not a dead path either
		setPathStrikes(0)
		client, server := edge.connect(t, conns)
		defer client.Close()
		time.Sleep(700 * time.Millisecond)
		before := relay.accepted.Load()
		sent := make(chan error, 1)
		up := g2rayRandom(8<<20, 3)
		go func() { _, err := client.Write(up); sent <- err }()
		time.Sleep(2500 * time.Millisecond) // nothing reads the upload
		got := make([]byte, len(up))
		if _, err := io.ReadFull(server, got); err != nil {
			t.Fatal(err)
		}
		if err := <-sent; err != nil {
			t.Fatal(err)
		}
		if now := relay.accepted.Load(); now != before {
			t.Fatalf("%d healthy connections were replaced", now-before)
		}
	})
}

// startG2RayDeadSpot returns a session whose connections have just gone silent. New
// ones work.
func startG2RayDeadSpot(t *testing.T) (client, server stat.Connection, relay *g2raySilentRelay, edge *g2rayHostileEdge) {
	setG2RayDuration(t, pathQuiet, 600*time.Millisecond)
	setG2RayDuration(t, pathAnswer, 400*time.Millisecond)
	setG2RayDuration(t, pathSuspicious, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge = startG2RayHostileEdge(t, origin)
	relay = startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(relay.listener.Addr())
	setPathStrikes(0)
	client, server = edge.connect(t, conns)
	t.Cleanup(func() { _ = client.Close() })
	time.Sleep(700 * time.Millisecond)
	relay.silence()
	return client, server, relay, edge
}

// The system would deliver what waits in a closed socket as soon as the line is back,
// although all of it was sent again.
func TestG2RayXHTTPDeadConnectionsDeliverNothing(t *testing.T) {
	client, server, relay, _ := startG2RayDeadSpot(t)
	writeG2RayBytes(t, client, "question")
	readG2RayBytes(t, server, "question")
	for limit := time.Now().Add(5 * time.Second); relay.ended.Load() == 0 && time.Now().Before(limit); {
		time.Sleep(5 * time.Millisecond)
	}
	if ended, resets := relay.ended.Load(), relay.resets.Load(); ended == 0 || resets < ended {
		t.Fatalf("%d dead connections, %d of them reset", ended, resets)
	}
}

// A client that lost its connection would open one of its own for a stream that still
// uploads through it, next to those of the pool.
func TestG2RayXHTTPUploadsLeaveADeadClient(t *testing.T) {
	client, server, _, edge := startG2RayDeadSpot(t)
	for range 20 {
		writeG2RayBytes(t, client, "question")
		readG2RayBytes(t, server, "question")
	}
	globalDialerAccess.Lock()
	defer globalDialerAccess.Unlock()
	pool := make(map[any]bool)
	for _, c := range globalDialerMap[dialerConf{edge.dest, edge.settings}].xmuxClients {
		pool[&c.XmuxConn.(*DefaultDialerClient).path] = true
	}
	pathWatches.Range(func(watch, name any) bool {
		if name == serverName(edge.dest, edge.settings) && !pool[watch] {
			t.Error("an upload has a connection of its own")
		}
		return true
	})
}

func TestG2RayXHTTPOldServerKeepsItsPatience(t *testing.T) {
	setG2RayDuration(t, pathQuiet, 20*time.Millisecond)
	asked := &atomic.Int32{}
	w := &pathWatch{server: new(int), lost: func() { t.Error("a connection to an old server was given up") },
		probe: func(context.Context) error { asked.Add(1); return nil }}
	near, far := stdnet.Pipe()
	defer far.Close()
	c := &trackedConn{Conn: near, live: &atomic.Int32{}, path: w}
	w.add(c)
	w.read(pathDataSize)
	time.Sleep(100 * time.Millisecond)
	if asked.Load() != 0 {
		t.Fatal("an old server was asked")
	}
	resumableServers.Store(w.server, true)
	defer resumableServers.Delete(w.server)
	w.read(pathDataSize)
	for limit := time.Now().Add(10 * time.Second); asked.Load() == 0 && time.Now().Before(limit); {
		time.Sleep(5 * time.Millisecond)
	}
	time.Sleep(100 * time.Millisecond)
	if n := asked.Load(); n != 1 {
		t.Fatalf("one finished transfer caused %d questions", n)
	}
	_ = c.Close()
	if _, listed := pathWatches.Load(w); listed {
		t.Fatal("a closed connection is still watched")
	}
}

// While the network is away, a new connection finds no line at all. The caller
// must get it back at once, and it must work when the network returns, even after a
// time in which a server that answers others would have been given up.
func TestG2RayXHTTPNewConnectionWithoutANetwork(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 5*time.Millisecond)
	setG2RayDuration(t, downlinkStartLimit, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	relay := startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest.Port = net.Port(relay.listener.Addr().(*stdnet.TCPAddr).Port)
	first, _ := edge.connect(t, conns)
	defer first.Close()

	_ = relay.listener.Close()
	edge.cutAll()
	time.Sleep(50 * time.Millisecond)
	dialed := make(chan stat.Connection, 1)
	go func() {
		if conn, err := Dial(context.Background(), edge.dest, edge.settings); err == nil {
			dialed <- conn
		}
	}()
	var client stat.Connection
	select {
	case client = <-dialed:
	case <-time.After(5 * time.Second):
		t.Fatal("the caller is still waiting")
	}
	defer client.Close()
	if client.RemoteAddr() == nil || client.LocalAddr() == nil {
		t.Fatal("the connection has no addresses")
	}
	writeG2RayBytes(t, client, "hello")
	time.Sleep(300 * time.Millisecond)

	listener, err := stdnet.Listen("tcp", relay.listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	relay.listener = listener
	relay.serve()
	select {
	case server := <-conns:
		readG2RayBytes(t, server, "hello")
		writeG2RayBytes(t, server, "world")
		readG2RayBytes(t, client, "world")
	case <-time.After(10 * time.Second):
		t.Fatal("the connection never reached the server")
	}
}

// When the line is fine and only the server is missing, the app must know it soon.
func TestG2RayXHTTPNewConnectionToAMissingServerEndsSoon(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 5*time.Millisecond)
	setG2RayDuration(t, downlinkStartLimit, 300*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	first, _ := edge.connect(t, conns)
	defer first.Close()
	edge.badGate.Store(true)
	client := edge.dial(t)
	defer client.Close()
	start := time.Now()
	_, err := client.Read(make([]byte, 1))
	if took := time.Since(start); err == nil || took < 200*time.Millisecond || took > 3*time.Second {
		t.Fatalf("the app was told %v after %v", err, took)
	}
}

func TestG2RayXHTTPLastChance(t *testing.T) {
	setG2RayDuration(t, downlinkStartLimit, 8*time.Second)
	setG2RayDuration(t, downlinkResumeLimit, 45*time.Second)
	heard, back := lineHeard.Load(), lineBack.Load()
	t.Cleanup(func() { lineHeard.Store(heard); lineBack.Store(back) })
	start := time.Now()
	for name, c := range map[string]struct {
		heard []time.Duration // from the start of the request
		limit time.Duration
		want  time.Duration
	}{
		"nobody hears anything":       {[]time.Duration{-time.Second}, 8 * time.Second, 45 * time.Second},
		"others are answered":         {[]time.Duration{-time.Second, time.Second, 7 * time.Second}, 8 * time.Second, 8 * time.Second},
		"the line returns":            {[]time.Duration{-time.Second, 20 * time.Second, 21 * time.Second}, 8 * time.Second, 28 * time.Second},
		"the line returns very late":  {[]time.Duration{-time.Second, 43 * time.Second}, 8 * time.Second, 45 * time.Second},
		"a running download":          {[]time.Duration{-time.Second, time.Second}, 45 * time.Second, 45 * time.Second},
		"a running download, silence": {[]time.Duration{-time.Second, 20 * time.Second}, 45 * time.Second, 45 * time.Second},
	} {
		lineHeard.Store(int64(start.Add(-2 * time.Second).Sub(processStart)))
		lineBack.Store(0)
		for _, at := range c.heard {
			noteHeard(start.Add(at))
		}
		if got := lastChance(start, c.limit).Sub(start); got != c.want {
			t.Errorf("%s: %v instead of %v", name, got, c.want)
		}
	}
}

// On a weak signal the question waits behind the upload for longer than a dead
// path may stay silent. Giving up the connection then would send everything again,
// forever.
func TestG2RayXHTTPSlowUploadIsNotADeadPath(t *testing.T) {
	setG2RayDuration(t, pathQuiet, 100*time.Millisecond)
	setG2RayDuration(t, pathAnswer, 400*time.Millisecond)
	setG2RayDuration(t, pathSuspicious, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	relay := startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(relay.listener.Addr())
	previous := ackedBytes.Swap(ackCounter(func(net.Conn) uint64 { return relay.moved.Load() }))
	t.Cleanup(func() { ackedBytes.Store(previous) })
	client, server := edge.connect(t, conns)
	defer client.Close()
	setPathStrikes(0)
	before := relay.accepted.Load()
	relay.pace.Store(int64(35 * time.Millisecond)) // each 32 KB take over a second
	up := g2rayRandom(100<<10, 1)
	go func() { _, _ = client.Write(up) }()
	readG2RayBytes(t, server, string(up))
	if now := relay.accepted.Load(); now != before {
		t.Fatalf("%d slow connections were given up", now-before)
	}

	// The same line, but now nothing arrives any more.
	relay.pace.Store(0)
	relay.silence()
	start := time.Now()
	writeG2RayBytes(t, client, "question")
	readG2RayBytes(t, server, "question")
	if took := time.Since(start); took > 4*time.Second {
		t.Fatalf("the app waited %v", took)
	}
}

// Sockets that close take their confirmed bytes out of the sum. That is no sign
// of life and must not extend the wait for an answer.
func TestG2RayXHTTPClosedSocketsAreNoSignOfLife(t *testing.T) {
	var left atomic.Uint64
	left.Store(1 << 40)
	previous := ackedBytes.Swap(ackCounter(func(net.Conn) uint64 { return left.Add(^uint64(0)) }))
	t.Cleanup(func() { ackedBytes.Store(previous) })
	w := &pathWatch{
		conns: map[*trackedConn]struct{}{{}: {}},
		probe: func(ctx context.Context) error { <-ctx.Done(); return ctx.Err() },
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	start := time.Now()
	if w.awaitAnswer(ctx, 200*time.Millisecond) {
		t.Fatal("nobody answered")
	}
	if took := time.Since(start); took > time.Second {
		t.Fatalf("a dead path was given up only after %v", took)
	}
}

type answeringTransport func(*http.Request) *http.Response

func (f answeringTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r), nil }

func TestG2RayXHTTPOnlyAcceptedUploadsProveALivingServer(t *testing.T) {
	answer := func(status int, header http.Header, r *http.Request) *http.Response {
		if header == nil {
			header = http.Header{}
		}
		return &http.Response{StatusCode: status, Header: header, Body: http.NoBody, Request: r}
	}
	for _, c := range []struct {
		name  string
		reply func(*http.Request) *http.Response
		want  int64
	}{
		{"accepted", func(r *http.Request) *http.Response { return answer(200, nil, r) }, 5},
		{"gateway error", func(r *http.Request) *http.Response { return answer(404, nil, r) }, 0},
		{"login page", func(r *http.Request) *http.Response {
			if r.Method == http.MethodPost {
				return answer(302, http.Header{"Location": {"http://example.invalid/login"}}, r)
			}
			return answer(200, nil, r)
		}, 0},
	} {
		client := &DefaultDialerClient{transportConfig: &Config{}, httpVersion: "2",
			client: &http.Client{Transport: answeringTransport(c.reply)}}
		before := G2RayAcceptedUploads()
		_ = client.PostPacket(context.Background(), "http://example.invalid/", "s", "0", buf.MergeBytes(nil, []byte("bytes")))
		if got := G2RayAcceptedUploads() - before; got != c.want {
			t.Errorf("%s: counted %d, want %d", c.name, got, c.want)
		}
	}
}
