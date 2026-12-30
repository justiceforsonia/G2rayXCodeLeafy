package splithttp

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
)

// This file must sort after the fixtures that replace the global dialer: closing
// connections still say goodbye in the background when a test here has ended.

// g2rayFreezer sits inside the hostile edge. It stops single downloads without
// ending them, while their connection and all other streams go on.
type g2rayFreezer struct {
	http.RoundTripper
	after  atomic.Int64 // bytes of a download that still pass
	times  atomic.Int32 // downloads still to be frozen
	frozen atomic.Int32
	gets   atomic.Int32
}

func (f *g2rayFreezer) RoundTrip(r *http.Request) (*http.Response, error) {
	resp, err := f.RoundTripper.RoundTrip(r)
	if err == nil && r.Method == http.MethodGet {
		f.gets.Add(1)
		resp.Body = &g2rayFrozenBody{ReadCloser: resp.Body, edge: f, ctx: r.Context()}
	}
	return resp, err
}

type g2rayFrozenBody struct {
	io.ReadCloser
	edge   *g2rayFreezer
	ctx    context.Context
	passed int64
	frozen bool
}

func (b *g2rayFrozenBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if !b.frozen && b.passed >= b.edge.after.Load() && b.edge.times.Add(-1) >= 0 {
		b.frozen = true
		b.edge.frozen.Add(1)
	}
	if b.frozen {
		<-b.ctx.Done()
		return 0, b.ctx.Err()
	}
	b.passed += int64(n)
	return n, err
}

func freezeG2RayEdge(e *g2rayHostileEdge) *g2rayFreezer {
	f := &g2rayFreezer{RoundTripper: e.proxy.Transport}
	e.proxy.Transport = f
	return f
}

func TestG2RayXHTTPFrozenDownloadContinuesElsewhere(t *testing.T) {
	setG2RayDuration(t, frozenQuiet, 200*time.Millisecond)
	setG2RayDuration(t, pathQuiet, 50*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	freezer := freezeG2RayEdge(edge)
	client, server := edge.connect(t, conns)
	freezer.after.Store(1 << 20)
	freezer.times.Store(3)
	start := time.Now()
	exchangeG2Ray(t, client, server, g2rayRandom(12<<20, 1), g2rayRandom(1<<20, 2), 0)
	if freezer.frozen.Load() != 3 {
		t.Fatalf("%d downloads froze", freezer.frozen.Load())
	}
	t.Logf("three freezes cost %v", time.Since(start))
	_ = client.Close()
	waitG2RayClosed(t, server, 5*time.Second)
}

func TestG2RayXHTTPFrozenHandoverIsNoticed(t *testing.T) {
	setG2RayDuration(t, frozenQuiet, 200*time.Millisecond)
	setG2RayDuration(t, pathQuiet, 50*time.Millisecond)
	setG2RayDuration(t, downlinkRotateAge, 100*time.Millisecond)
	setG2RayDuration(t, downlinkHeartbeat, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	freezer := freezeG2RayEdge(edge)
	client, server := edge.connect(t, conns)
	freezer.times.Store(1) // the quiet stream itself, so not even its end arrives
	time.Sleep(400 * time.Millisecond)
	start := time.Now()
	exchangeG2Ray(t, client, server, []byte("still here"), []byte("me too"), 0)
	if took := time.Since(start); took > 3*time.Second || freezer.frozen.Load() != 1 {
		t.Fatalf("took %v with %d freezes", took, freezer.frozen.Load())
	}
	_ = client.Close()
}

func TestG2RayXHTTPMissingKeepAlivesMoveAQuietDownload(t *testing.T) {
	setG2RayDuration(t, frozenQuiet, 100*time.Millisecond)
	setG2RayDuration(t, frozenBeats, 400*time.Millisecond)
	setG2RayDuration(t, downlinkHeartbeat, 100*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	freezer := freezeG2RayEdge(edge)
	client, server := edge.connect(t, conns)
	time.Sleep(time.Second)
	if got := freezer.gets.Load(); got != 1 {
		t.Fatalf("a healthy quiet download used %d requests", got)
	}
	freezer.times.Store(1)
	time.Sleep(150 * time.Millisecond)
	start := time.Now()
	exchangeG2Ray(t, client, server, []byte("a late message"), []byte("an answer"), 0)
	if took := time.Since(start); took > 3*time.Second || freezer.frozen.Load() != 1 {
		t.Fatalf("took %v with %d freezes", took, freezer.frozen.Load())
	}
	_ = client.Close()
}

func TestG2RayXHTTPQuietDownloadsCostLittle(t *testing.T) {
	setG2RayDuration(t, frozenQuiet, 50*time.Millisecond)
	setG2RayDuration(t, pathQuiet, 20*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	freezer := freezeG2RayEdge(edge)
	client, server := edge.connect(t, conns)

	// Small answers now and then ask nothing.
	for i := 0; i < 20; i++ {
		exchangeG2Ray(t, client, server, g2rayRandom(1000, int64(i)), []byte("next"), 0)
		time.Sleep(60 * time.Millisecond)
	}
	if got := freezer.gets.Load(); got != 1 {
		t.Fatalf("small answers used %d requests", got)
	}
	// The end of a transfer asks at most once.
	exchangeG2Ray(t, client, server, g2rayRandom(1<<20, 50), []byte("x"), 0)
	time.Sleep(600 * time.Millisecond)
	if got := freezer.gets.Load(); got > 2 {
		t.Fatalf("a finished transfer led to %d requests", got-1)
	}
	// A paused app has a full buffer, so silence is right and nothing is asked.
	setG2RayDuration(t, frozenQuiet, 400*time.Millisecond)
	before := freezer.gets.Load()
	data := g2rayRandom(24<<20, 51)
	go func() { _, _ = server.Write(data) }()
	r := (*client.(*splitConn).reader.(*WaitReadCloser).reader.Load()).(*resumableDownlinkReader)
	for deadline := time.Now().Add(20 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		r.mu.Lock()
		full := r.received-r.consumed >= downlinkWindow-downlinkAckEvery
		r.mu.Unlock()
		if full {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("the buffer never filled")
		}
	}
	time.Sleep(1200 * time.Millisecond)
	if got := freezer.gets.Load(); got != before {
		t.Fatalf("a paused app led to %d requests", got-before)
	}
	got := make([]byte, len(data))
	if _, err := io.ReadFull(client, got); err != nil || string(got) != string(data) {
		t.Fatalf("the data changed after the pause: %v", err)
	}
	_ = client.Close()
}

// A video app takes nothing while its buffer is full. If the connection of the download
// dies in that pause, the confirmation afterwards may travel over another one that works.
func TestG2RayXHTTPPausedDownloadLeavesItsDeadConnection(t *testing.T) {
	setG2RayDuration(t, pathQuiet, 200*time.Millisecond)
	setG2RayDuration(t, pathAnswer, 400*time.Millisecond)
	setG2RayDuration(t, pathSuspicious, 100*time.Millisecond)
	setG2RayDuration(t, frozenQuiet, 200*time.Millisecond)
	setG2RayDuration(t, frozenBeats, 20*time.Second)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	relay := startG2RaySilentRelay(t, edge.dest.NetAddr())
	edge.dest = net.DestinationFromAddr(relay.listener.Addr())
	setPathStrikes(0)
	client, server := edge.connect(t, conns)
	defer client.Close()

	down := g2rayRandom(20<<20, 1)
	go func() { _, _ = server.Write(down) }()
	r := (*client.(*splitConn).reader.(*WaitReadCloser).reader.Load()).(*resumableDownlinkReader)
	got := make([]byte, len(down))
	if _, err := io.ReadFull(client, got[:1<<20]); err != nil {
		t.Fatal(err)
	}
	for limit := time.Now().Add(20 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		r.mu.Lock()
		full := r.waitsForApp()
		r.mu.Unlock()
		if full {
			break
		}
		if time.Now().After(limit) {
			t.Fatal("the buffer never became full")
		}
	}
	time.Sleep(time.Second)
	r.mu.Lock()
	carrier := r.watch.carrier.path
	r.mu.Unlock()
	carrier.mu.Lock()
	for c := range carrier.conns {
		relay.silenceOnly(c.raw.LocalAddr().String())
	}
	carrier.mu.Unlock()
	// The pool replaces its connections from time to time. The download stays on the old one.
	globalDialerAccess.Lock()
	pool := globalDialerMap[dialerConf{edge.dest, edge.settings}]
	pool.xmuxClients = slices.DeleteFunc(pool.xmuxClients, func(c *XmuxClient) bool {
		return &c.XmuxConn.(*DefaultDialerClient).path == carrier
	})
	globalDialerAccess.Unlock()
	start := time.Now()
	if _, err := io.ReadFull(client, got[1<<20:]); err != nil {
		t.Fatal(err)
	}
	took := time.Since(start)
	t.Logf("the rest took %v", took)
	if !bytes.Equal(got, down) {
		t.Fatal("wrong bytes")
	}
	if took > 6*time.Second {
		t.Fatalf("the app waited %v", took)
	}
}
