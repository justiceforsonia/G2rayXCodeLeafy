package splithttp

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/tls"
)

type warmTestConn struct {
	ready, closed atomic.Bool
	warmed        atomic.Int32
	traffic       atomic.Int64
}

func (c *warmTestConn) IsClosed() bool  { return c.closed.Load() }
func (c *warmTestConn) IsReady() bool   { return c.ready.Load() }
func (c *warmTestConn) Warm()           { c.warmed.Add(1) }
func (c *warmTestConn) Traffic() int64  { return c.traffic.Load() }
func (c *warmTestConn) IsWarming() bool { return c.warmed.Load() > 0 && !c.ready.Load() }

func newG2RayWarmPool(requests int32) (*XmuxManager, *[]*warmTestConn) {
	conns := &[]*warmTestConn{}
	return NewXmuxManager(XmuxConfig{
		MaxConnections:   &RangeConfig{From: 3, To: 3},
		HMaxRequestTimes: &RangeConfig{From: requests, To: requests},
	}, func() XmuxConn {
		c := &warmTestConn{}
		*conns = append(*conns, c)
		return c
	}), conns
}

func TestG2RayXHTTPPoolWarmsMissingConnections(t *testing.T) {
	ctx := context.Background()
	pool, conns := newG2RayWarmPool(800)
	first := pool.GetXmuxClient(ctx)
	if second := pool.GetXmuxClient(ctx); second == first || len(*conns) != 2 {
		t.Fatal("concurrent cold requests must not all depend on one handshake")
	}
	(*conns)[0].ready.Store(true)
	for i := 0; i < 10; i++ {
		if pool.GetXmuxClient(ctx) != first {
			t.Fatal("a request was sent to a connection that is still dialing")
		}
	}
	if len(*conns) != 3 || (*conns)[1].warmed.Load() == 0 || (*conns)[2].warmed.Load() == 0 {
		t.Fatalf("missing slots were not warmed: %d connections", len(*conns))
	}
	(*conns)[1].ready.Store(true)
	first.AddRunning()
	if got := pool.GetXmuxClient(ctx); got.XmuxConn != XmuxConn((*conns)[1]) {
		t.Fatal("the busier connection was preferred")
	}
}

func TestG2RayXHTTPPoolReplacesBeforeExhaustion(t *testing.T) {
	ctx := context.Background()
	pool, conns := newG2RayWarmPool(80)
	old := pool.GetXmuxClient(ctx)
	(*conns)[0].ready.Store(true)
	pool.GetXmuxClient(ctx)
	for _, c := range *conns {
		c.ready.Store(true)
	}
	old.LeftRequests.Store(10)
	pool.GetXmuxClient(ctx)
	if len(*conns) != 4 || (*conns)[3].warmed.Load() != 1 {
		t.Fatalf("no replacement was prepared: %d connections", len(*conns))
	}
	if old.NotUsed.Load() {
		t.Fatal("the old connection was retired before its replacement connected")
	}
	(*conns)[3].ready.Store(true)
	for i := 0; i < 20; i++ {
		if pool.GetXmuxClient(ctx) == old {
			t.Fatal("an expiring connection was reused after its replacement connected")
		}
	}
	if !old.NotUsed.Load() || len(pool.xmuxClients) != 3 {
		t.Fatal("the replaced connection was not retired")
	}
}

func TestG2RayXHTTPPoolRewarmsLostConnection(t *testing.T) {
	ctx := context.Background()
	pool, conns := newG2RayWarmPool(800)
	pool.GetXmuxClient(ctx)
	(*conns)[0].ready.Store(true)
	pool.GetXmuxClient(ctx)
	for _, c := range *conns {
		c.ready.Store(true)
	}
	before := (*conns)[2].warmed.Load()
	(*conns)[2].ready.Store(false)
	for i := 0; i < 20; i++ {
		if pool.GetXmuxClient(ctx).XmuxConn == XmuxConn((*conns)[2]) {
			t.Fatal("a request waited for a lost connection")
		}
	}
	if (*conns)[2].warmed.Load() == before {
		t.Fatal("the lost connection was not reopened")
	}
}

// g2rayEdge is a TLS HTTP/2 proxy that ends a download after idle silence,
// like the 100 second limit measured on GitHub's tunnel edge.
func g2rayEdge(t *testing.T, backend string, idle time.Duration, stripOffer bool) (net.Destination, *internet.MemoryStreamConfig, *atomic.Int32) {
	target, _ := url.Parse(backend)
	proxy := httputil.NewSingleHostReverseProxy(target)
	proxy.FlushInterval = -1
	proxy.ErrorHandler = func(http.ResponseWriter, *http.Request, error) {}
	proxy.ModifyResponse = func(r *http.Response) error {
		if r.Request.Method == http.MethodGet {
			raw := r.Body
			r.Body = &idleCutBody{ReadCloser: raw, idle: idle, timer: time.AfterFunc(idle, func() { _ = raw.Close() })}
		}
		return nil
	}
	accepted := &atomic.Int32{}
	edge := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if stripOffer {
			r.Header.Del(downlinkFramesHeader)
		}
		defer func() { _ = recover() }()
		proxy.ServeHTTP(w, r)
	}))
	edge.Config.ConnState = func(_ net.Conn, s http.ConnState) {
		if s == http.StateNew {
			accepted.Add(1)
		}
	}
	edge.EnableHTTP2 = true
	edge.StartTLS()
	t.Cleanup(edge.Close)
	resumableServers.Clear() // every test calls its server example.com
	security := &tls.Config{ServerName: "example.com", PinnedPeerCertSha256: [][]byte{tls.GenerateCertHash(edge.Certificate())}}
	return net.DestinationFromAddr(edge.Listener.Addr()), &internet.MemoryStreamConfig{
		ProtocolName: "splithttp",
		ProtocolSettings: &Config{Path: "/", Host: "example.com", Xmux: &XmuxConfig{
			MaxConnections: &RangeConfig{From: 3, To: 3}, HMaxRequestTimes: &RangeConfig{From: 600, To: 600}}},
		SecurityType: "tls", SecuritySettings: security,
	}, accepted
}

type idleCutBody struct {
	io.ReadCloser
	idle  time.Duration
	timer *time.Timer
}

func (b *idleCutBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	b.timer.Reset(b.idle)
	return n, err
}

func TestG2RayXHTTPIdleStreamSurvivesEdgeCutoff(t *testing.T) {
	setG2RayDuration(t, downlinkHeartbeat, 200*time.Millisecond)
	for name, oldServer := range map[string]bool{"framed": false, "old server": true} {
		t.Run(name, func(t *testing.T) {
			backend, conns := startG2RayXHTTPServer(t)
			dest, settings, _ := g2rayEdge(t, backend, time.Second, oldServer)
			client, err := Dial(context.Background(), dest, settings)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			if _, err := client.Write([]byte("up")); err != nil {
				t.Fatal(err)
			}
			server := <-conns
			defer server.Close()
			up := make([]byte, 2)
			if _, err := io.ReadFull(server, up); err != nil || string(up) != "up" {
				t.Fatalf("uplink %q %v", up, err)
			}
			time.Sleep(2500 * time.Millisecond)
			_, _ = server.Write([]byte("down"))
			down := make([]byte, 4)
			_, err = io.ReadFull(client, down)
			if oldServer {
				if err == nil {
					t.Fatal("the simulated edge did not end the silent raw stream")
				}
				return
			}
			if err != nil || string(down) != "down" {
				t.Fatalf("idle stream was lost: %q %v", down, err)
			}
		})
	}
}

func TestG2RayXHTTPWarmConnectionsAreReal(t *testing.T) {
	backend, conns := startG2RayXHTTPServer(t)
	dest, settings, accepted := g2rayEdge(t, backend, time.Minute, false)
	go func() {
		for c := range conns {
			_, _ = c.Write([]byte("k"))
		}
	}()
	open := func() {
		c, err := Dial(context.Background(), dest, settings)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		if _, err := io.ReadFull(c, make([]byte, 1)); err != nil {
			t.Fatal(err)
		}
	}
	open()
	open()
	for deadline := time.Now().Add(3 * time.Second); accepted.Load() < 3 && time.Now().Before(deadline); {
		time.Sleep(10 * time.Millisecond)
	}
	for i := 0; i < 12; i++ {
		open()
	}
	if got := accepted.Load(); got != 3 {
		t.Fatalf("pool used %d connections, want 3", got)
	}
}

// A page must not wait behind a video or a photo that is being uploaded, unless
// every connection carries one.
func TestG2RayXHTTPPoolAvoidsBulkTransfers(t *testing.T) {
	ctx := context.Background()
	pool, conns := newG2RayWarmPool(1000)
	pool.GetXmuxClient(ctx)
	(*conns)[0].ready.Store(true)
	pool.GetXmuxClient(ctx) // fills the pool
	for i, c := range *conns {
		c.ready.Store(true)
		c.traffic.Store(int64(i) << 20)
	}
	for range 20 {
		picked := pool.GetXmuxClient(ctx)
		if picked.XmuxConn != XmuxConn((*conns)[0]) {
			t.Fatal("a new stream joined a transfer")
		}
		picked.AddRunning() // open streams alone cost little
	}
	(*conns)[0].traffic.Store(8 << 20)
	if picked := pool.GetXmuxClient(ctx); picked.XmuxConn != XmuxConn((*conns)[1]) {
		t.Fatal("among transfers the smallest must win")
	}
}

func TestG2RayXHTTPPoolGrowsWhileTransfersOccupyIt(t *testing.T) {
	ctx := context.Background()
	pool, conns := newG2RayWarmPool(1000)
	pool.GetXmuxClient(ctx)
	settle := func(traffic int64) {
		for range 10 { // more would come if there was no limit
			pool.GetXmuxClient(ctx)
			for _, c := range *conns {
				if !c.ready.Swap(true) {
					c.traffic.Store(traffic)
				}
			}
		}
	}
	(*conns)[0].ready.Store(true)
	settle(0)
	if len(*conns) != 3 {
		t.Fatalf("a quiet pool has %d connections", len(*conns))
	}
	(*conns)[0].traffic.Store(1 << 20)
	(*conns)[1].traffic.Store(1 << 20)
	settle(0)
	if len(*conns) != 4 {
		t.Fatalf("two transfers led to %d connections", len(*conns))
	}
	for _, c := range *conns {
		c.traffic.Store(1 << 20)
	}
	settle(1 << 20)
	if len(*conns) != 6 {
		t.Fatalf("many transfers led to %d connections", len(*conns))
	}
	// Later the idle ones end. Only the configured number comes back.
	for _, c := range *conns {
		c.traffic.Store(0)
		c.warmed.Store(0)
	}
	for _, c := range (*conns)[1:] {
		c.ready.Store(false)
	}
	pool.GetXmuxClient(ctx)
	if len(pool.xmuxClients) != 3 || len(*conns) != 6 {
		t.Fatalf("%d connections remain, %d were made", len(pool.xmuxClients), len(*conns))
	}
}

func TestG2RayXHTTPConnectionsKnowTheirTraffic(t *testing.T) {
	var w pathWatch
	start := time.Now()
	w.countRead(1000, start)
	w.countRead(500, start.Add(trafficWindow/2))
	w.countRead(100, start.Add(trafficWindow+time.Millisecond))
	if w.before != 1500 || w.fresh != 100 {
		t.Fatalf("before %d, fresh %d", w.before, w.fresh)
	}
	w.countRead(0, start.Add(5*trafficWindow))
	if w.before != 0 || w.fresh != 0 {
		t.Fatal("an old transfer still counts")
	}
}
