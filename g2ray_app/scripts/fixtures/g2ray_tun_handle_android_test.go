package tun

import (
	"context"
	"os"
	"path/filepath"
	"strconv"
	"testing"

	"github.com/xtls/xray-core/common/platform"
	"github.com/xtls/xray-core/features/policy"
	"golang.org/x/sys/unix"
)

// Runs on a device only (go test -c with the NDK): the number of a closed TUN handle goes
// to the app's settings file, then a late answer arrives. The file must stay as it is.
func TestG2RayTunHandleIsNotTheNextFile(t *testing.T) {
	for name, appClosesFirst := range map[string]bool{"core stops first": false, "app closes first": true} {
		t.Run(name, func(t *testing.T) {
			var pipe [2]int // The writing end stands for the TUN.
			if err := unix.Pipe2(pipe[:], unix.O_CLOEXEC|unix.O_NONBLOCK); err != nil {
				t.Fatal(err)
			}
			defer unix.Close(pipe[0])
			t.Setenv(platform.NewEnvFlag(platform.TunFdKey).Name, strconv.Itoa(pipe[1]))
			handler := &Handler{ctx: context.Background(), config: &Config{MTU: 1500}, policyManager: policy.DefaultManager{}}
			if err := handler.Start(); err != nil {
				t.Fatal(err)
			}
			if err := lateAnswer(handler.stack); err != nil {
				t.Fatal(err)
			}
			if n, err := unix.Read(pipe[0], make([]byte, 1500)); n <= 0 {
				t.Fatalf("the open tunnel got no packet: %v", err)
			}

			path := filepath.Join(t.TempDir(), "settings.xml")
			var settings *os.File
			appCloses := func() {
				var err error
				if settings, err = os.Create(path); err != nil {
					t.Fatal(err)
				}
				// Closes the app's handle and gives its number to the file, as Android does.
				if err := unix.Dup3(int(settings.Fd()), pipe[1], unix.O_CLOEXEC); err != nil {
					t.Fatal(err)
				}
			}
			if appClosesFirst {
				appCloses()
				_ = lateAnswer(handler.stack)
			}
			if err := handler.Close(); err != nil {
				t.Fatal(err)
			}
			if !appClosesFirst {
				appCloses()
			}
			_ = lateAnswer(handler.stack)
			defer unix.Close(pipe[1])
			defer settings.Close()
			if content, err := os.ReadFile(path); err != nil || len(content) != 0 {
				t.Fatalf("a packet was written into the settings file: %x %v", content, err)
			}

			// Nothing of the core may keep the TUN, or Android would keep the VPN up.
			for n := 1; n > 0; {
				n, _ = unix.Read(pipe[0], make([]byte, 1500))
			}
			if n, err := unix.Read(pipe[0], make([]byte, 1)); n != 0 || err != nil {
				t.Fatalf("the core still holds the tunnel: %d %v", n, err)
			}
		})
	}
}
