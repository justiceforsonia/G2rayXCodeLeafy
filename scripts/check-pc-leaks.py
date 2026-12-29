#!/usr/bin/env python3
"""Compare what websites see over each way out of this PC. Sends a few small requests.

Exit code: 0 no leak seen, 1 leak, 2 not decided. Addresses are shortened in the output.
A program can have its own rule in a proxy tool, so this speaks for Python, not for each app.
"""
import ipaddress
import os
import re
import socket
import struct
import subprocess
import sys
import urllib.request

TRACE = "https://www.cloudflare.com/cdn-cgi/trace"
WHOAMI = "o-o.myaddr.l.google.com"  # answers with the address and subnet its DNS server was shown
STUN_SERVERS = (("stun.cloudflare.com", 3478), ("stun.l.google.com", 19302))
MAGIC = 0x2112A442


def short(address):
    ip = ipaddress.ip_address(address)
    return ".".join(str(ip).split(".")[:2]) + ".x.x" if ip.version == 4 else str(ip).split(":")[0] + ":..."


def exit_address(trace):
    return str(ipaddress.ip_address(re.search(r"^ip=(\S+)$", trace, re.M)[1]))


def stun_address(reply):
    """The IPv4 address in a STUN reply, or None."""
    at = 20
    while at + 4 <= len(reply):
        kind, size = struct.unpack("!HH", reply[at:at + 4])
        value = reply[at + 4:at + 4 + size]
        if kind in (0x0001, 0x0020) and len(value) >= 8 and value[1] == 1:
            number = struct.unpack("!I", value[4:8])[0]
            return str(ipaddress.IPv4Address(number ^ MAGIC if kind == 0x0020 else number))
        at += 4 + size + (-size % 4)
    return None


def dns_question(name, kind=16):
    labels = b"".join(bytes([len(part)]) + part.encode() for part in name.split("."))
    return os.urandom(2) + struct.pack("!HHHHH", 0x0100, 1, 0, 0, 0) + labels + b"\0" + struct.pack("!HH", kind, 1)


def client_subnet(reply):
    """The part of the asker's address that a public DNS server passed on, or None."""
    found = re.search(rb"edns0-client-subnet ([0-9a-fA-F.:]+/\d+)", reply)
    return ipaddress.ip_network(found[1].decode(), strict=False) if found else None


def ask_names():
    """Ask the way normal programs do: (answered by a proxy tool itself, text of the reply or None)."""
    try:
        # A proxy tool that resolves names at its far end hands out placeholder addresses.
        if not ipaddress.ip_address(socket.gethostbyname("www.gstatic.com")).is_global:
            return True, None
    except OSError:
        return False, None
    if sys.platform != "win32":
        return False, ask_udp("8.8.8.8", 53, dns_question(WHOAMI))
    command = f"(Resolve-DnsName -Type TXT -DnsOnly {WHOAMI} -ErrorAction Stop).Strings"
    try:
        done = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", command],
                              capture_output=True, timeout=25, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return False, None
    return False, done.stdout if done.returncode == 0 and done.stdout.strip() else None


def ask_udp(host, port, payload, timeout=4):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(timeout)
        try:
            sock.sendto(payload, (host, port))
            return sock.recvfrom(4096)[0]
        except OSError:
            return None


def judge_webrtc(address, exits):
    if address is None:
        return None, "WebRTC (UDP): no answer; blocked or lost"
    if address in exits:
        return False, "WebRTC (UDP): shows the server"
    return True, f"WebRTC (UDP): LEAK, websites can see {short(address)}"


def judge_dns(by_proxy, reply, exits):
    if by_proxy:
        return False, "Names (DNS): resolved through the proxy"
    if reply is None:
        return None, "Names (DNS): no answer; blocked or lost"
    subnet = client_subnet(reply)
    if subnet is None:
        return None, "Names (DNS): your DNS server passes no address on, but your provider can see the names"
    if any(ipaddress.ip_address(item) in subnet for item in exits):
        return False, "Names (DNS): show the server"
    return True, f"Names (DNS): LEAK, websites' DNS servers see {short(subnet.network_address)}"


def main():
    try:
        with urllib.request.urlopen(TRACE, timeout=20) as answer:
            trace = answer.read(4096).decode()
        seen = exit_address(trace)
    except (OSError, TypeError, ValueError):
        print("Web pages: could not be checked")
        return 2
    country = re.search(r"^loc=(\w+)$", trace, re.M)
    print(f"Web pages (TCP): show {short(seen)}, country {country[1] if country else 'unknown'}")
    exits = {seen}
    stun = None
    for host, port in STUN_SERVERS:
        reply = ask_udp(host, port, struct.pack("!HHI", 1, 0, MAGIC) + os.urandom(12))
        stun = stun_address(reply) if reply else None
        if stun:
            break
    results = [judge_webrtc(stun, exits), judge_dns(*ask_names(), exits)]
    for _, text in results:
        print(text)
    if any(leak for leak, _ in results):
        return 1
    return 0 if country and country[1] != "IR" else 2


if __name__ == "__main__":
    sys.exit(main())
