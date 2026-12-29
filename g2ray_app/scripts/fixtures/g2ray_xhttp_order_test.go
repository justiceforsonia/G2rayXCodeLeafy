package splithttp

import (
	"context"
	"errors"
	"net/http"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/common/net"
)

// carrierPaths plays a carrier that spoils the order on some of its paths.
type carrierPaths struct {
	mu   sync.Mutex
	seen map[string]*[2]uint32
	bad  func(port int) bool
}

func (p *carrierPaths) order(c net.Conn) (packets, early uint32) {
	p.mu.Lock()
	defer p.mu.Unlock()
	local := c.LocalAddr().(*net.TCPAddr)
	count := p.seen[local.String()]
	if count == nil {
		count = new([2]uint32)
		p.seen[local.String()] = count
	}
	count[0] += 30
	if p.bad(local.Port) {
		count[1] += 10
	}
	return count[0], count[1]
}

func useG2RayPaths(t *testing.T, bad func(port int) bool) *carrierPaths {
	p := &carrierPaths{seen: make(map[string]*[2]uint32), bad: bad}
	previous := socketOrder.Swap(packetOrder(p.order))
	raceLoopback.Store(true)
	setG2RayDuration(t, returnTime, time.Millisecond) // whatever earlier tests left behind
	t.Cleanup(func() { socketOrder.Store(previous); raceLoopback.Store(false) })
	return p
}

type portConn struct {
	raceConn
	addr net.TCPAddr
}

func (c *portConn) LocalAddr() net.Addr { return &c.addr }

func orderConn(record *connectRecord, ip string, port int) *trackedConn {
	raw := &portConn{addr: net.TCPAddr{IP: net.ParseIP(ip), Port: port}}
	return &trackedConn{Conn: raw, raw: raw, live: new(atomic.Int32), path: new(pathWatch), dialed: dialedSocket{conn: raw, record: record}}
}

func TestG2RayXHTTPPacketsInTheWrongOrderAreNoticed(t *testing.T) {
	type look struct{ packets, early uint32 } // so far, every three seconds
	for name, c := range map[string]struct {
		looks  []look
		crawls bool
	}{
		"good path":                     {[]look{{30, 0}, {80, 1}, {130, 3}}, false},
		"bad path":                      {[]look{{30, 5}}, true},
		"too few packets":               {[]look{{20, 9}}, false},
		"lost packets now and then":     {[]look{{30, 0}, {60, 14}, {90, 14}, {120, 30}, {150, 45}, {180, 45}}, false},
		"the path became a bad one":     {[]look{{30, 0}, {60, 9}, {90, 18}, {120, 27}}, true},
		"the system tells nothing":      {[]look{{0, 0}, {0, 0}}, false},
		"small shares on a long stream": {[]look{{1000, 40}, {2000, 90}, {3000, 130}, {4000, 200}}, false},
		"losses on a fast line":         {[]look{{30, 0}, {6000, 1500}, {12000, 3000}, {18000, 5000}, {24000, 7000}}, false},
	} {
		t.Run(name, func(t *testing.T) {
			var now look
			previous := socketOrder.Swap(packetOrder(func(net.Conn) (uint32, uint32) { return now.packets, now.early }))
			defer socketOrder.Store(previous)
			record := new(connectRecord)
			conn := orderConn(record, "10.0.0.1", 41008)
			for _, now = range c.looks {
				conn.noteRead(orderBytes)
				conn.order.since = conn.order.since.Add(-3 * time.Second)
			}
			if got := conn.order.crawls.Load(); got != c.crawls {
				t.Fatalf("crawls = %v", got)
			}
			if good, known := record.ports.blocks[41008/portBlock]; known && good == c.crawls {
				t.Fatalf("the ports were remembered as good = %v", good)
			}
		})
	}
}

func TestG2RayXHTTPGoodPortsAreUsedAgain(t *testing.T) {
	addr := func(ip string, port int) net.Addr { return &net.TCPAddr{IP: net.ParseIP(ip), Port: port} }
	record := new(connectRecord)
	blocks := func() map[int]int {
		found := make(map[int]int)
		for _, port := range record.choosePorts() {
			if port < firstPort || port > lastPort {
				t.Fatalf("port %d", port)
			}
			found[port/portBlock]++
		}
		return found
	}
	if got := blocks(); len(got) != 3*raceSockets {
		t.Fatalf("unknown paths: only %d different ones were tried", len(got))
	}
	record.learnPort(addr("10.0.0.1", 41017), false)
	record.learnPort(addr("10.0.0.1", 41010), true)
	for range 50 {
		got, ports := blocks(), record.choosePorts()
		if got[41010/portBlock] != portBlock || got[41017/portBlock] != 0 || len(got) != 3*raceSockets-portBlock+1 {
			t.Fatalf("known paths: %v", got)
		}
		for i, port := range ports { // good ones at once and for a later try, others in between
			if good := i < raceSockets || (i >= 2*raceSockets && i < portBlock+raceSockets); good != (port/portBlock == 41010/portBlock) {
				t.Fatalf("socket %d: %v", i, ports)
			}
			if slices.Contains(ports[:i], port) {
				t.Fatalf("port %d twice", port)
			}
		}
	}
	record.learnPort(addr("10.9.9.9", 50000), false) // Wi-Fi instead of mobile data
	if got := blocks(); len(got) != 3*raceSockets || len(record.ports.blocks) != 1 {
		t.Fatalf("another network kept the old paths: %v", got)
	}
	for i := range 10 * knownBadLimit {
		record.learnPort(addr("10.9.9.9", firstPort+portBlock*(i%3000)), false)
		record.learnPort(addr("10.9.9.9", 50000), true)
	}
	if len(record.ports.blocks) > knownBadLimit+1 || !record.ports.blocks[50000/portBlock] {
		t.Fatalf("%d paths are remembered", len(record.ports.blocks))
	}
}

func TestG2RayXHTTPABadLineIsNotChangedForever(t *testing.T) {
	setG2RayDuration(t, badLinePause, 50*time.Millisecond)
	useG2RayPaths(t, func(int) bool { return true })
	record := new(connectRecord)
	conn := orderConn(record, "10.0.0.1", 41008)
	conn.path.add(conn)
	conn.noteRead(orderBytes)
	if !conn.path.onSlowPath() {
		t.Fatal("a crawling connection would stay")
	}
	for i := 1; i < allBad; i++ {
		orderConn(record, "10.0.0.1", 41008+portBlock*i).noteRead(orderBytes)
	}
	if conn.path.onSlowPath() {
		t.Fatal("connections are replaced although none is better")
	}
	time.Sleep(100 * time.Millisecond)
	if !conn.path.onSlowPath() {
		t.Fatal("a better connection is never looked for again")
	}
}

// The whole way: the first connections are bad, the running download leaves them
// without losing a byte, and in the end the pool has good ones only.
func TestG2RayXHTTPDownloadLeavesACrawlingConnection(t *testing.T) {
	var dialed atomic.Int32
	verdicts := make(map[int]bool)
	useG2RayPaths(t, func(port int) bool {
		bad, known := verdicts[port/portBlock]
		if !known {
			bad = dialed.Add(1) <= 2
			verdicts[port/portBlock] = bad
		}
		return bad
	})
	backend, conns := startG2RayXHTTPServer(t)
	dest, settings, accepted := g2rayEdge(t, backend, time.Minute, false)
	client, err := Dial(context.Background(), dest, settings)
	if err != nil {
		t.Fatal(err)
	}
	server := <-conns
	for i := range 12 {
		exchangeG2Ray(t, client, server, g2rayRandom(2<<20, int64(i)), g2rayRandom(1000, int64(i)), 0)
		time.Sleep(50 * time.Millisecond)
	}
	_ = client.Close()
	waitG2RayClosed(t, server, 5*time.Second) // later tests change the global dialer

	globalDialerAccess.Lock()
	pool := globalDialerMap[dialerConf{dest, settings}]
	good := 0
	for _, c := range pool.xmuxClients {
		if c.onSlowPath() {
			t.Error("a crawling connection is still in the pool")
		} else if c.isReady() && !c.isUnproven() {
			good++
		}
	}
	globalDialerAccess.Unlock()
	if good < 3 {
		t.Errorf("%d good connections, want 3", good)
	}
	t.Logf("%d connections were accepted, %d paths judged", accepted.Load(), dialed.Load())
	record := connectRecordOf(dest)
	record.Lock()
	defer record.Unlock()
	if record.ports.bad != 0 || len(record.ports.blocks) < 2 {
		t.Errorf("what was learned: %+v", record.ports)
	}
}

// A wanted port that is taken must not cost the connection.
func TestG2RayXHTTPTakenPortsAreNoObstacle(t *testing.T) {
	useG2RayPaths(t, func(int) bool { return false })
	backend, conns := startG2RayXHTTPServer(t)
	dest, settings, _ := g2rayEdge(t, backend, time.Minute, false)
	record := connectRecordOf(dest)
	record.ports.local, record.ports.blocks = "127.0.0.1", map[int]bool{}
	var taken []net.Listener
	block := 0
	for try := 5000; len(taken) < portBlock; try++ { // eight neighbours that are free now
		for _, l := range taken {
			_ = l.Close()
		}
		taken = nil
		for i := range portBlock {
			if l, err := net.Listen("tcp4", (&net.TCPAddr{IP: net.ParseIP("0.0.0.0"), Port: try*portBlock + i}).String()); err == nil {
				taken = append(taken, l)
			}
		}
		block = try
	}
	record.ports.blocks[block] = true
	for _, l := range taken {
		defer l.Close()
	}
	client, err := Dial(context.Background(), dest, settings)
	if err != nil {
		t.Fatal(err)
	}
	server := <-conns
	exchangeG2Ray(t, client, server, []byte("down"), []byte("up"), 0)
	_ = client.Close()
	waitG2RayClosed(t, server, 5*time.Second)
}

// After an outage the examinations of all the new connections would take the place
// of the requests that waited. They come later, and only where they are still needed.
func TestG2RayXHTTPExaminationsWaitAfterAnOutage(t *testing.T) {
	useG2RayPaths(t, func(int) bool { return false })
	setG2RayDuration(t, downlinkRetryDelay, 5*time.Millisecond)
	origin, conns := startG2RayXHTTPServer(t)
	edge := startG2RayHostileEdge(t, origin)
	asked := func(least int32) {
		t.Helper()
		for deadline := time.Now().Add(10 * time.Second); edge.asked.Load() < least; time.Sleep(5 * time.Millisecond) {
			if time.Now().After(deadline) {
				t.Fatalf("only %d questions", edge.asked.Load())
			}
		}
	}
	client, server := edge.connect(t, conns)
	asked(examAnswers) // an ordinary start

	setG2RayDuration(t, returnTime, time.Second)
	edge.down.Store(true)
	edge.cutAll()
	waiting := edge.dial(t)
	writeG2RayBytes(t, waiting, "hello")
	time.Sleep(200 * time.Millisecond)
	edge.asked.Store(0)
	edge.down.Store(false)
	second := <-conns
	readG2RayBytes(t, second, "hello")
	exchangeG2Ray(t, client, server, []byte("down"), []byte("up"), 0)
	time.Sleep(200 * time.Millisecond)
	if n := edge.asked.Load(); n >= examAnswers {
		t.Fatalf("%d questions while others waited", n)
	}
	asked(examAnswers) // nothing else has shown the order of the packets
	_ = client.Close()
	_ = waiting.Close()
	waitG2RayClosed(t, server, 5*time.Second)
	waitG2RayClosed(t, second, 5*time.Second)
}

// Connections that already carried enough are not asked at all.
func TestG2RayXHTTPJudgedConnectionsNeedNoExamination(t *testing.T) {
	setG2RayDuration(t, returnTime, 20*time.Millisecond)
	now := time.Now()
	outageOver.Store(&now)
	t.Cleanup(func() { outageOver.Store(nil) })
	for name, c := range map[string]struct{ fine, crawls, alive bool }{
		"good path": {true, false, true}, "bad path": {false, true, true}, "closed": {false, false, false},
	} {
		t.Run(name, func(t *testing.T) {
			client := &DefaultDialerClient{httpVersion: "2", client: &http.Client{Transport: answeringTransport(func(*http.Request) *http.Response {
				t.Error("a question was sent")
				return &http.Response{StatusCode: http.StatusOK, Body: http.NoBody}
			})}}
			if c.alive {
				client.liveConns.Store(1)
			}
			conn := orderConn(new(connectRecord), "10.0.0.1", 41008)
			conn.order.fine = c.fine
			conn.order.crawls.Store(c.crawls)
			now := time.Now()
			outageOver.Store(&now)
			client.examining.Add(1)
			client.examine(conn)
			if client.IsUnproven() {
				t.Error("the examination never ends")
			}
		})
	}
}

// A connection that ends during its examination must not lead to another one.
func TestG2RayXHTTPExaminationNeverDials(t *testing.T) {
	backend, conns := startG2RayXHTTPServer(t)
	dest, settings, accepted := g2rayEdge(t, backend, time.Minute, false)
	client := createHTTPClient(dest, settings).(*DefaultDialerClient)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if err := client.askServer(context.WithValue(ctx, examKey{}, cancel)); !errors.Is(err, context.Canceled) || ctx.Err() == nil {
		t.Fatalf("the question went on: %v", err)
	}
	if client.IsReady() || accepted.Load() != 0 {
		t.Fatal("a question opened a connection")
	}

	// A real request that waits for the same dial must not fail with it.
	for range 20 {
		ctx, cancel := context.WithCancel(context.Background())
		go func() { _ = client.askServer(context.WithValue(ctx, examKey{}, cancel)) }()
		if err := client.askServer(context.Background()); err != nil {
			t.Fatal(err)
		}
		cancel()
		client.client.CloseIdleConnections()
	}
	select {
	case <-conns:
		t.Fatal("a question created a session")
	default:
	}
}
