package fakedns

import (
	"fmt"
	"sync"
	"testing"

	"github.com/xtls/xray-core/common/net"
)

func startedHolder(t *testing.T, pool string, size int64) *Holder {
	t.Helper()
	holder, err := NewFakeDNSHolderConfigOnly(&FakeDnsPool{IpPool: pool, LruSize: size})
	if err != nil {
		t.Fatal(err)
	}
	if err := holder.Start(); err != nil {
		t.Fatal(err)
	}
	return holder
}

// The app keeps its VPN interface while it restarts the core, so nothing tells a
// browser to forget the addresses that it got from the previous core.
func TestG2RayAddressesSurviveACoreRestart(t *testing.T) {
	before := startedHolder(t, "240.0.0.0/12", 1000)
	google := before.GetFakeIPForDomain("restart.google.test")[0]
	if err := before.Close(); err != nil {
		t.Fatal(err)
	}

	after := startedHolder(t, "240.0.0.0/12", 1000)
	if got := after.GetDomainFromFakeDNS(google); got != "restart.google.test" {
		t.Fatalf("the restarted core does not know %v any more, got %q", google, got)
	}
	if again := after.GetFakeIPForDomain("restart.google.test")[0]; again != google {
		t.Fatalf("the name got another address: %v, then %v", google, again)
	}

	other := startedHolder(t, "240.16.0.0/12", 1000)
	if got := other.GetDomainFromFakeDNS(google); got != "" {
		t.Fatalf("another pool answered for %v: %q", google, got)
	}
	if ip := other.GetFakeIPForDomain("restart.google.test")[0]; !other.IsIPInIPPool(ip) {
		t.Fatalf("%v is outside its pool", ip)
	}
}

// During a restart the old and the new core can hand out addresses at the same time.
func TestG2RayTwoCoresNeverShareAnAddress(t *testing.T) {
	cores := []*Holder{startedHolder(t, "240.32.0.0/16", 5000), startedHolder(t, "240.32.0.0/16", 5000)}
	var mu sync.Mutex
	owner := map[net.Address]string{}
	var wg sync.WaitGroup
	for worker := range 8 {
		wg.Go(func() {
			for i := range 300 {
				name := fmt.Sprintf("site-%d.test", (i*7+worker)%600)
				ip := cores[(worker+i)%2].GetFakeIPForDomain(name)[0]
				mu.Lock()
				if first, known := owner[ip]; known && first != name {
					t.Errorf("%v stands for %s and %s", ip, first, name)
				}
				owner[ip] = name
				mu.Unlock()
			}
		})
	}
	wg.Wait()
	if len(owner) != 600 {
		t.Fatalf("600 names got %d addresses", len(owner))
	}
}
