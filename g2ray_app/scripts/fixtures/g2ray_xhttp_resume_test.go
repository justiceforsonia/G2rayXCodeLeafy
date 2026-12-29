package splithttp

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"log"
	"math/rand"
	gonet "net"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
	"github.com/xtls/xray-core/transport/internet/tls"
)

// g2rayHostileEdge stands in for GitHub's tunnel: HTTP/2 over TLS outside, plain HTTP
// inside. It can end downloads early, lose uploads and lose answers to uploads.
type g2rayHostileEdge struct {
	proxy    *httputil.ReverseProxy
	target   string
	settings *internet.MemoryStreamConfig
	dest     net.Destination
	cutAfter atomic.Pointer[func() time.Duration] // nil disturbs nothing
	down     atomic.Bool                          // refuses everything
	refuse   atomic.Int32                         // percentage answered with 429, like GitHub's request limit
	badGate  atomic.Bool                          // answers 502, as if the server were restarting
	halved   atomic.Int32                         // uploads still to be cut on their way to the server
	older    atomic.Bool                          // hides the resumable protocol from the server
	mute     atomic.Bool                          // removes the empty first frame, like a server without it
	refused  atomic.Int32
	cuts     atomic.Int32
	asked    atomic.Int32 // questions that no app waits for
	goodbyes atomic.Int32
	mu       sync.Mutex
	open     map[gonet.Conn]struct{}
}

func startG2RayHostileEdge(t *testing.T, serverURL string) *g2rayHostileEdge {
	target, err := url.Parse(serverURL)
	if err != nil {
		t.Fatal(err)
	}
	e := &g2rayHostileEdge{target: target.Host, open: map[gonet.Conn]struct{}{}}
	e.proxy = &httputil.ReverseProxy{
		Rewrite:       func(r *httputil.ProxyRequest) { r.SetURL(target) },
		Transport:     &http.Transport{MaxIdleConnsPerHost: 64},
		FlushInterval: -1,
		ErrorLog:      log.New(io.Discard, "", 0),
		ErrorHandler:  func(http.ResponseWriter, *http.Request, error) { panic(http.ErrAbortHandler) },
	}
	server := httptest.NewUnstartedServer(e)
	server.EnableHTTP2 = true
	server.Config.ErrorLog = log.New(io.Discard, "", 0)
	server.Config.ConnState = func(conn gonet.Conn, state http.ConnState) {
		e.mu.Lock()
		defer e.mu.Unlock()
		if state == http.StateNew {
			e.open[conn] = struct{}{}
		} else if state == http.StateClosed {
			delete(e.open, conn)
		}
	}
	server.StartTLS()
	t.Cleanup(func() { e.down.Store(true); e.cutAll(); server.Close() })
	resumableServers.Clear() // every test calls its server example.com
	hash := sha256.Sum256(server.Certificate().Raw)
	e.dest = net.TCPDestination(net.LocalHostIP, net.Port(server.Listener.Addr().(*gonet.TCPAddr).Port))
	e.settings = &internet.MemoryStreamConfig{ProtocolName: "splithttp", ProtocolSettings: &Config{
		Path: "/", Mode: "packet-up", Host: "example.com",
		ScMinPostsIntervalMs: &RangeConfig{From: 1, To: 1}, ScMaxEachPostBytes: &RangeConfig{From: 60000, To: 60000},
		Xmux: &XmuxConfig{MaxConnections: &RangeConfig{From: 3, To: 3}},
	}, SecurityType: "tls", SecuritySettings: &tls.Config{ServerName: "example.com", PinnedPeerCertSha256: [][]byte{hash[:]}, NextProtocol: []string{"h2"}}}
	return e
}

// cutAll ends every connection at once, like a change of network.
func (e *g2rayHostileEdge) cutAll() {
	e.mu.Lock()
	defer e.mu.Unlock()
	for conn := range e.open {
		_ = conn.Close()
	}
}

// g2rayHeldAnswer keeps an answer back until its first byte of content or its
// end, as GitHub's edge does.
type g2rayHeldAnswer struct {
	http.ResponseWriter
	code int // not passed on yet
	mute int // bytes still to be removed
}

func (h *g2rayHeldAnswer) WriteHeader(code int) { h.code = code }

func (h *g2rayHeldAnswer) release() {
	if h.code != 0 {
		h.ResponseWriter.WriteHeader(h.code)
		h.code = 0
	}
}

func (h *g2rayHeldAnswer) Write(b []byte) (int, error) {
	cut := min(h.mute, len(b))
	h.mute -= cut
	if len(b) > cut {
		h.release()
		if n, err := h.ResponseWriter.Write(b[cut:]); err != nil {
			return cut + n, err
		}
	}
	return len(b), nil
}

func (h *g2rayHeldAnswer) Flush() {
	if h.code == 0 {
		h.ResponseWriter.(http.Flusher).Flush()
	}
}

func (e *g2rayHostileEdge) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	held := &g2rayHeldAnswer{ResponseWriter: w}
	if e.mute.Load() && r.Method == http.MethodGet && !e.older.Load() {
		held.mute = 4
	}
	w = held
	defer func() {
		if r.Context().Err() == nil {
			held.release()
		}
	}()
	if e.down.Load() {
		panic(http.ErrAbortHandler)
	}
	if r.Method == http.MethodOptions {
		e.asked.Add(1)
	}
	if r.Header.Get(downlinkCloseHeader) != "" {
		e.goodbyes.Add(1)
	}
	if rand.Intn(100) < int(e.refuse.Load()) {
		e.refused.Add(1)
		w.WriteHeader(http.StatusTooManyRequests)
		return
	}
	if e.badGate.Load() {
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	if r.ContentLength > 1 && e.halved.Add(-1) >= 0 {
		e.halve(w, r)
		return
	}
	if e.older.Load() {
		r.Header.Del(downlinkFramesHeader)
	}
	cutAfter := e.cutAfter.Load()
	if cutAfter == nil {
		e.proxy.ServeHTTP(w, r)
		return
	}
	if r.Method == http.MethodGet {
		ctx, cancel := context.WithTimeout(r.Context(), (*cutAfter)())
		defer cancel()
		defer func() {
			if ctx.Err() == context.DeadlineExceeded {
				e.cuts.Add(1)
			}
		}()
		e.proxy.ServeHTTP(w, r.WithContext(ctx))
		return
	}
	switch rand.Intn(8) {
	case 0: // lost on the way in
		e.cuts.Add(1)
		_, _ = io.CopyN(io.Discard, r.Body, r.ContentLength/2)
		panic(http.ErrAbortHandler)
	case 1: // delivered, but the answer is lost
		e.cuts.Add(1)
		e.proxy.ServeHTTP(httptest.NewRecorder(), r)
		panic(http.ErrAbortHandler)
	}
	e.proxy.ServeHTTP(w, r)
}

// halve ends an upload in the middle and passes the server's complaint on.
func (e *g2rayHostileEdge) halve(w http.ResponseWriter, r *http.Request) {
	conn, err := gonet.Dial("tcp", e.target)
	if err != nil {
		panic(http.ErrAbortHandler)
	}
	defer conn.Close()
	_, _ = fmt.Fprintf(conn, "%s %s HTTP/1.1\r\nHost: example.com\r\nReferer: %s\r\nContent-Length: %d\r\n\r\n",
		r.Method, r.URL.RequestURI(), r.Referer(), r.ContentLength)
	_, _ = io.CopyN(conn, r.Body, r.ContentLength/2)
	_ = conn.(*gonet.TCPConn).CloseWrite()
	answer, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		panic(http.ErrAbortHandler)
	}
	_ = answer.Body.Close()
	e.cuts.Add(1)
	w.WriteHeader(answer.StatusCode)
}

func (e *g2rayHostileEdge) dial(t *testing.T) stat.Connection {
	t.Helper()
	conn, err := Dial(context.Background(), e.dest, e.settings)
	if err != nil {
		t.Fatal(err)
	}
	return conn
}

// connect returns both ends after a first exchange on a quiet line. An upload
// can only be resent once the server has accepted the resumable protocol.
func (e *g2rayHostileEdge) connect(t *testing.T, conns <-chan stat.Connection) (client, server stat.Connection) {
	t.Helper()
	client = e.dial(t)
	writeG2RayBytes(t, client, "hello")
	server = <-conns
	readG2RayBytes(t, server, "hello")
	writeG2RayBytes(t, server, "world")
	readG2RayBytes(t, client, "world")
	return client, server
}

func g2rayRandom(size int, seed int64) []byte {
	data := make([]byte, size)
	_, _ = rand.New(rand.NewSource(seed)).Read(data)
	return data
}

// exchangeG2Ray moves different data in both directions and checks every byte.
func exchangeG2Ray(t *testing.T, client, server stat.Connection, down, up []byte, pace time.Duration) {
	t.Helper()
	errs := make(chan error, 4)
	send := func(w io.Writer, data []byte, chunk int) {
		var err error
		for len(data) > 0 && err == nil {
			n := min(chunk, len(data))
			_, err = w.Write(data[:n])
			data = data[n:]
			if pace > 0 {
				time.Sleep(pace)
			}
		}
		errs <- err
	}
	receive := func(r io.Reader, want []byte) {
		got := make([]byte, len(want))
		n, err := io.ReadFull(r, got)
		if err == nil && sha256.Sum256(got) != sha256.Sum256(want) {
			err = io.ErrNoProgress
			for i := range got {
				if got[i] != want[i] {
					t.Errorf("first wrong byte at %d of %d", i, len(want))
					break
				}
			}
		}
		if err != nil {
			t.Errorf("received %d of %d: %v", n, len(want), err)
		}
		errs <- err
	}
	go send(server, down, 7000)
	go send(client, up, 5000)
	go receive(client, down)
	go receive(server, up)
	timeout := time.After(50 * time.Second)
	for i := 0; i < 4; i++ {
		select {
		case err := <-errs:
			if err != nil {
				t.Fatal(err)
			}
		case <-timeout:
			buf := make([]byte, 1<<20)
			t.Fatalf("stalled\n%s", buf[:runtime.Stack(buf, true)])
		}
	}
}

func TestG2RayXHTTPSurvivesRandomCuts(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 2*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	cut := func() time.Duration { return time.Duration(20+rand.Intn(150)) * time.Millisecond }

	var wait sync.WaitGroup
	for i := int64(0); i < 4; i++ {
		if i == 0 { // until the server is known, a lost first request cannot be repeated
			edge.cutAfter.Store(nil)
		}
		client, server := edge.connect(t, conns)
		edge.cutAfter.Store(&cut)
		wait.Add(1)
		go func() {
			defer wait.Done()
			exchangeG2Ray(t, client, server, g2rayRandom(6<<20, i), g2rayRandom(1<<20, i+100), time.Millisecond)
			_ = client.Close()
			waitG2RayClosed(t, server, 20*time.Second)
		}()
		edge.cutAll()
	}
	wait.Wait()
	if edge.cuts.Load() < 20 {
		t.Fatalf("only %d cuts happened", edge.cuts.Load())
	}
	t.Logf("%d connections were cut", edge.cuts.Load())
}

// The edge answers 429 itself, so the server never saw such a request.
func TestG2RayXHTTPRepeatsRequestsTheEdgeRefused(t *testing.T) {
	for name, older := range map[string]bool{"resumable server": false, "older server": true} {
		t.Run(name, func(t *testing.T) {
			setG2RayDuration(t, downlinkRetryDelay, 2*time.Millisecond)
			origin, conns := startG2RayXHTTPServer(t)
			edge := startG2RayHostileEdge(t, origin)
			edge.older.Store(older)
			edge.refuse.Store(30)
			for i := int64(0); i < 25; i++ {
				client := edge.dial(t)
				writeG2RayBytes(t, client, "hello")
				var server stat.Connection
				select {
				case server = <-conns:
				case <-time.After(10 * time.Second):
					t.Fatalf("connection %d never reached the server", i)
				}
				readG2RayBytes(t, server, "hello")
				exchangeG2Ray(t, client, server, g2rayRandom(100<<10, i), g2rayRandom(100<<10, i+100), 0)
				_ = client.Close()
			}
			if edge.refused.Load() < 20 {
				t.Fatalf("only %d requests were refused", edge.refused.Load())
			}
		})
	}
}

// The server answers 400 to a packet that arrived incomplete. It did not take any
// of it, so the packet must simply be sent again.
func TestG2RayXHTTPRepeatsUploadsThatArrivedIncomplete(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 2*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	defer client.Close()
	edge.halved.Store(5)
	exchangeG2Ray(t, client, server, g2rayRandom(200<<10, 1), g2rayRandom(600<<10, 2), 0)
	if edge.cuts.Load() != 5 {
		t.Fatalf("%d uploads were cut", edge.cuts.Load())
	}
}

func TestG2RayXHTTPNewConnectionWaitsForAnUnreachableServer(t *testing.T) {
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	first, _ := edge.connect(t, conns)
	defer first.Close()
	edge.badGate.Store(true)
	client := edge.dial(t)
	defer client.Close()
	writeG2RayBytes(t, client, "hello")
	time.Sleep(500 * time.Millisecond)
	edge.badGate.Store(false)
	select {
	case server := <-conns:
		readG2RayBytes(t, server, "hello")
		writeG2RayBytes(t, server, "world")
		readG2RayBytes(t, client, "world")
	case <-time.After(5 * time.Second):
		t.Fatal("the connection never reached the server")
	}
}

func TestG2RayXHTTPNewConnectionsSurviveANetworkChange(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 2*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	first, _ := edge.connect(t, conns)
	defer first.Close()
	for i := 0; i < 60; i++ {
		client := edge.dial(t)
		go edge.cutAll()
		writeG2RayBytes(t, client, "hello")
		var server stat.Connection
		select {
		case server = <-conns:
		case <-time.After(10 * time.Second):
			t.Fatalf("connection %d never reached the server", i)
		}
		readG2RayBytes(t, server, "hello")
		writeG2RayBytes(t, server, "world")
		readG2RayBytes(t, client, "world")
		_ = client.Close()
	}
}

func TestG2RayXHTTPMovesBeforeTheEdgeLimit(t *testing.T) {
	setG2RayDuration(t, downlinkRotateAge, 20*time.Millisecond)
	setG2RayDuration(t, downlinkHeartbeat, 20*time.Millisecond)
	// An unplanned cut would now stall for longer than the test allows.
	setG2RayDuration(t, downlinkRetryDelay, time.Hour)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	exchangeG2Ray(t, client, server, g2rayRandom(20<<20, 1), g2rayRandom(1<<20, 2), 0)
	time.Sleep(200 * time.Millisecond) // idle moves
	exchangeG2Ray(t, client, server, g2rayRandom(1<<20, 3), g2rayRandom(1<<20, 4), time.Millisecond)
	_ = server.Close()
	if rest, err := io.ReadAll(client); len(rest) != 0 || err != nil {
		t.Fatalf("the end arrived as %d bytes and %v", len(rest), err)
	}
	_ = client.Close()
}

// The edge answers a GET only with its first byte of content. A connection on
// which nobody speaks must still survive every move and every cut.
func TestG2RayXHTTPSilentDownloadSurvivesHeldAnswers(t *testing.T) {
	for name, mute := range map[string]bool{"server": false, "server without the empty first frame": true} {
		t.Run(name, func(t *testing.T) {
			setG2RayDuration(t, downlinkRotateAge, 100*time.Millisecond)
			setG2RayDuration(t, downlinkHeartbeat, 300*time.Millisecond)
			setG2RayDuration(t, downlinkResumeLimit, 100*time.Millisecond)
			origin, conns := startG2RayXHTTPServer(t)
			edge := startG2RayHostileEdge(t, origin)
			gets := countG2RayGets(edge)
			client, server := edge.connect(t, conns)
			edge.mute.Store(mute)
			for i := 0; i < 3; i++ {
				moved := gets.Load() + 2
				for deadline := time.Now().Add(20 * time.Second); gets.Load() < moved; time.Sleep(5 * time.Millisecond) {
					if time.Now().After(deadline) {
						t.Fatal("a silent download stopped moving")
					}
				}
				exchangeG2Ray(t, client, server, []byte("a late message"), []byte("an answer"), 0)
				edge.cutAll()
			}
			_ = client.Close()
			waitG2RayClosed(t, server, 5*time.Second)
		})
	}
}

type g2rayGetCounter struct {
	http.RoundTripper
	gets atomic.Int32
}

func (c *g2rayGetCounter) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.Method == http.MethodGet {
		c.gets.Add(1)
	}
	return c.RoundTripper.RoundTrip(r)
}

func countG2RayGets(e *g2rayHostileEdge) *atomic.Int32 {
	c := &g2rayGetCounter{RoundTripper: e.proxy.Transport}
	e.proxy.Transport = c
	return &c.gets
}

func TestG2RayXHTTPOutageAndRestart(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 5*time.Millisecond)
	setG2RayDuration(t, downlinkResumeLimit, 400*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	edge.down.Store(true)
	edge.cutAll()
	writeG2RayBytes(t, server, "sent into the outage")
	writeG2RayBytes(t, client, "typed in the outage")
	time.Sleep(150 * time.Millisecond)
	edge.down.Store(false)
	readG2RayBytes(t, client, "sent into the outage")
	readG2RayBytes(t, server, "typed in the outage")

	edge.down.Store(true)
	edge.cutAll()
	start := time.Now()
	if _, err := io.ReadAll(client); err == nil {
		t.Fatal("a lost connection looked like a normal end")
	}
	if took := time.Since(start); took < 200*time.Millisecond || took > 3*time.Second {
		t.Fatalf("the app was told after %v", took)
	}
	_ = client.Close()
	edge.down.Store(false)

	// A server that no longer knows the session must say so without a long wait.
	setG2RayDuration(t, downlinkResumeLimit, time.Minute)
	setG2RayDuration(t, downlinkGrace, 20*time.Millisecond)
	client, _ = edge.connect(t, conns)
	edge.down.Store(true)
	edge.cutAll()
	time.Sleep(150 * time.Millisecond)
	edge.down.Store(false)
	start = time.Now()
	if _, err := io.ReadAll(client); err == nil || time.Since(start) > 5*time.Second {
		t.Fatalf("a forgotten session ended with %v after %v", err, time.Since(start))
	}
	_ = client.Close()
}

// After a while without a line the app restarts the core, usually with another
// gateway. What is opened then must wait for the return as well as before.
func TestG2RayXHTTPARestartedCoreKnowsItsServer(t *testing.T) {
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	before, _ := edge.connect(t, conns)
	defer before.Close()
	gateway := startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(gateway.listener.Addr())
	restarted := *edge.settings
	edge.settings = &restarted
	edge.down.Store(true)
	edge.cutAll()
	client := edge.dial(t)
	defer client.Close()
	writeG2RayBytes(t, client, "hello")
	time.Sleep(500 * time.Millisecond)
	edge.down.Store(false)
	select {
	case server := <-conns:
		readG2RayBytes(t, server, "hello")
		writeG2RayBytes(t, server, "world")
		readG2RayBytes(t, client, "world")
	case <-time.After(5 * time.Second):
		t.Fatal("the connection never reached the server")
	}
}

func TestG2RayXHTTPServersAreToldApart(t *testing.T) {
	gateway, other := net.TCPDestination(net.ParseAddress("192.0.2.1"), 443), net.TCPDestination(net.ParseAddress("192.0.2.2"), 443)
	name := func(dest net.Destination, config *Config, sni string) string {
		return serverName(dest, &internet.MemoryStreamConfig{ProtocolSettings: config, SecurityType: "tls", SecuritySettings: &tls.Config{ServerName: sni}})
	}
	host := &Config{Host: "one.example", Path: "/a"}
	if name(gateway, host, "one.example") != name(other, host, "front.example") {
		t.Error("two gateways of one server look like two servers")
	}
	if name(gateway, &Config{Path: "/a"}, "one.example") != name(gateway, host, "") {
		t.Error("a server without a host setting is not recognized by its name")
	}
	for i, c := range []string{name(gateway, &Config{Host: "two.example", Path: "/a"}, ""), name(gateway, &Config{Host: "one.example", Path: "/b"}, ""),
		name(gateway, &Config{Path: "/a"}, ""), name(other, &Config{Path: "/a"}, "")} {
		if c == name(gateway, host, "") || (i == 3 && c == name(gateway, &Config{Path: "/a"}, "")) {
			t.Errorf("different servers share the name %s", c)
		}
	}
}

// The server never saw what was opened and given up during an outage. Goodbyes for
// all that would only be in the way of the pages that still wait.
func TestG2RayXHTTPOnlyKnownDownloadsSayGoodbye(t *testing.T) {
	setG2RayDuration(t, downlinkRetryDelay, 5*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	late, lateServer := edge.connect(t, conns)
	edge.down.Store(true)
	edge.cutAll()
	for range 20 {
		lost := edge.dial(t)
		writeG2RayBytes(t, lost, "hello")
		time.Sleep(20 * time.Millisecond)
		_ = lost.Close()
	}
	waiting := edge.dial(t)
	writeG2RayBytes(t, waiting, "hello")
	time.Sleep(50 * time.Millisecond)
	_ = client.Close()
	edge.down.Store(false)
	waitG2RayClosed(t, server, 2*time.Second)
	select {
	case server = <-conns:
		readG2RayBytes(t, server, "hello")
	case <-time.After(5 * time.Second):
		t.Fatal("the waiting connection never reached the server")
	}
	_ = late.Close()
	waitG2RayClosed(t, lateServer, 2*time.Second)
	writeG2RayBytes(t, server, "world") // known since the return
	readG2RayBytes(t, waiting, "world")
	_ = waiting.Close()
	waitG2RayClosed(t, server, 2*time.Second)
	time.Sleep(200 * time.Millisecond)
	if n := edge.goodbyes.Load(); n != 3 {
		t.Fatalf("%d goodbyes for 3 known downloads", n)
	}
}

func TestG2RayXHTTPPausedAppNeverBlocksTheEdge(t *testing.T) {
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	client, server := edge.connect(t, conns)
	data := g2rayRandom(24<<20, 5)
	go func() { _, _ = server.Write(data) }()
	reader := client.(*splitConn).reader.(*WaitReadCloser)
	deadline := time.Now().Add(20 * time.Second)
	for {
		if p := reader.reader.Load(); p != nil {
			r := (*p).(*resumableDownlinkReader)
			r.mu.Lock()
			held := r.received - r.consumed
			r.mu.Unlock()
			if held > downlinkWindow {
				t.Fatalf("a paused app holds %d bytes", held)
			}
			if held == downlinkWindow {
				break // everything the server may send has left the network
			}
		}
		if time.Now().After(deadline) {
			t.Fatal("a paused app left data in the network")
		}
		time.Sleep(5 * time.Millisecond)
	}
	got := make([]byte, len(data))
	if _, err := io.ReadFull(client, got); err != nil || !bytes.Equal(got, data) {
		t.Fatalf("the data changed after a pause: %v", err)
	}
	_ = client.Close()
	waitG2RayClosed(t, server, 2*time.Second)
}

// The website ends the connection while the next carrier is still being opened.
func TestG2RayXHTTPFinishedDownloadStopsItsHandover(t *testing.T) {
	setG2RayDuration(t, downlinkRotateAge, time.Millisecond)
	setG2RayDuration(t, downlinkHeartbeat, time.Millisecond)
	asked, stopped := make(chan struct{}), make(chan struct{})
	hooks := &downlinkHooks{answered: make(chan struct{}), server: new(int), open: func(ctx context.Context, from string) (*downlinkCarrier, error) {
		close(asked)
		<-ctx.Done()
		close(stopped)
		return nil, ctx.Err()
	}}
	body, website := io.Pipe()
	r := newResumableDownlinkReader(&downlinkCarrier{body: body}, hooks)
	<-asked
	_, _ = website.Write([]byte("last words"))
	_ = website.Close()
	if got, err := io.ReadAll(r); err != nil || string(got) != "last words" {
		t.Fatalf("got %q, %v", got, err)
	}
	select {
	case <-stopped:
	case <-time.After(2 * time.Second):
		t.Fatal("the request for the next carrier was left behind")
	}
}
