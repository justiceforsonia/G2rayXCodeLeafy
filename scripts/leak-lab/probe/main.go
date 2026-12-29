// Sends traffic to marker addresses that nothing else uses. Seen at the
// virtual network card, a marker means that traffic went past the VPN.
package main

import (
	"context"
	"encoding/binary"
	"flag"
	"fmt"
	"net"
	"os"
	"syscall"
	"time"
)

func dnsQuery(name string, qtype uint16) []byte {
	b := make([]byte, 12)
	binary.BigEndian.PutUint16(b, uint16(time.Now().UnixNano()))
	b[2] = 1
	b[5] = 1
	start := 0
	for i := 0; i <= len(name); i++ {
		if i == len(name) || name[i] == '.' {
			b = append(b, byte(i-start))
			b = append(b, name[start:i]...)
			start = i + 1
		}
	}
	b = append(b, 0, byte(qtype>>8), byte(qtype), 0, 1)
	return b
}

func short(err error) string {
	if err == nil {
		return "ok"
	}
	s := err.Error()
	if len(s) > 90 {
		s = s[len(s)-90:]
	}
	return s
}

func main() {
	secs := flag.Int("s", 20, "seconds")
	gap := flag.Int("ms", 200, "ms between rounds")
	dev := flag.String("dev", "", "try to leave through this network card")
	src := flag.String("src", "", "try to use this source address")
	uni := flag.String("uni", "", "ask for this network card per packet (IP_UNICAST_IF, works without rights on old kernels)")
	verbose := flag.Bool("v", false, "report each kind once")
	flag.Parse()
	control := func(network, _ string, c syscall.RawConn) error {
		var e error
		c.Control(func(fd uintptr) {
			if *uni != "" {
				i, err := net.InterfaceByName(*uni)
				if err != nil {
					e = err
					return
				}
				n := i.Index
				be := int(int32(uint32(n)<<24 | uint32(n)<<8&0xff0000 | uint32(n)>>8&0xff00 | uint32(n)>>24))
				if len(network) > 0 && network[len(network)-1] == '6' {
					e = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IPV6, 76, be)
				} else {
					e = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, 50, be)
				}
			}
			if *dev != "" {
				e = syscall.SetsockoptString(int(fd), syscall.SOL_SOCKET, syscall.SO_BINDTODEVICE, *dev)
			}
		})
		return e
	}
	mk := func(udp bool) *net.Dialer {
		d := &net.Dialer{Timeout: 1500 * time.Millisecond, Control: control}
		if *src != "" {
			if udp {
				d.LocalAddr = &net.UDPAddr{IP: net.ParseIP(*src)}
			} else {
				d.LocalAddr = &net.TCPAddr{IP: net.ParseIP(*src)}
			}
		}
		return d
	}
	seen := map[string]bool{}
	say := func(kind string, err error) {
		if *verbose && !seen[kind] {
			seen[kind] = true
			fmt.Println(kind, short(err))
		}
	}
	udp := func(kind, network, addr string, payload []byte) {
		c, err := mk(true).DialContext(context.Background(), network, addr)
		if err == nil {
			_, err = c.Write(payload)
			c.Close()
		}
		say(kind, err)
	}
	end := time.Now().Add(time.Duration(*secs) * time.Second)
	n := 0
	for time.Now().Before(end) {
		n++
		go func() {
			c, err := mk(false).DialContext(context.Background(), "tcp4", "203.0.113.7:80")
			if err == nil {
				c.Close()
			}
			if n < 3 {
				say("tcp4", err)
			}
		}()
		go func() {
			c, err := mk(false).DialContext(context.Background(), "tcp6", "[2001:db8:7::7]:80")
			if err == nil {
				c.Close()
			}
		}()
		udp("udp4", "udp4", "203.0.113.8:9999", []byte(fmt.Sprintf("marker %d", time.Now().UnixMicro())))
		udp("quic", "udp4", "203.0.113.9:443", []byte("marker-quic"))
		udp("stun", "udp4", "203.0.113.10:3478", append([]byte{0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42}, make([]byte, 12)...))
		udp("udp6", "udp6", "[2001:db8:7::8]:9999", []byte("marker"))
		udp("dns-a", "udp4", "203.0.113.11:53", dnsQuery(fmt.Sprintf("a%d.leakmarker.example", n), 1))
		udp("dns-https", "udp4", "203.0.113.11:53", dnsQuery(fmt.Sprintf("h%d.leakmarker.example", n), 65))
		udp("dns-txt", "udp4", "203.0.113.11:53", dnsQuery(fmt.Sprintf("t%d.leakmarker.example", n), 16))
		time.Sleep(time.Duration(*gap) * time.Millisecond)
	}
	fmt.Println("rounds", n)
	os.Exit(0)
}
