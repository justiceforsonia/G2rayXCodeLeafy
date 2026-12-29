import importlib.util
import ipaddress
import struct
import unittest
from pathlib import Path
from unittest import mock

PATH = Path(__file__).resolve().parents[1] / "scripts" / "check-pc-leaks.py"
SPEC = importlib.util.spec_from_file_location("check_pc_leaks", PATH)
leaks = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(leaks)

SERVER, HOME = "203.0.113.7", "198.51.100.9"  # documentation addresses
TRACE = f"fl=1\nip={SERVER}\nloc=US\n"


def stun_reply(address, kind=0x0020):
    number = int(ipaddress.IPv4Address(address)) ^ (leaks.MAGIC if kind == 0x0020 else 0)
    unknown = struct.pack("!HH", 0x8022, 3) + b"abc\0"  # padded, comes first
    return b"\0" * 20 + unknown + struct.pack("!HHBBHI", kind, 8, 0, 1, 1234, number)


def dns_reply(subnet):
    return b"\0" * 12 + b"\x20edns0-client-subnet " + subnet.encode() + b"\0"


class LeakCheckTest(unittest.TestCase):
    def run_main(self, stun, dns, trace=TRACE, by_proxy=False):
        page = mock.MagicMock()
        page.__enter__.return_value.read.return_value = trace.encode()
        lines = []
        with mock.patch.object(leaks.urllib.request, "urlopen", return_value=page), \
                mock.patch.object(leaks, "ask_udp", return_value=stun), \
                mock.patch.object(leaks, "ask_names", return_value=(by_proxy, dns)), \
                mock.patch("builtins.print", side_effect=lambda text: lines.append(text)):
            return leaks.main(), "\n".join(lines)

    def test_reads_both_stun_forms_and_survives_damaged_replies(self):
        self.assertEqual(HOME, leaks.stun_address(stun_reply(HOME)))
        self.assertEqual(HOME, leaks.stun_address(stun_reply(HOME, 0x0001)))
        for reply in (b"", b"\0" * 22, stun_reply(HOME)[:-4]):
            self.assertIsNone(leaks.stun_address(reply))

    def test_dns_that_passes_the_home_network_on_is_a_leak(self):
        code, text = self.run_main(None, dns_reply("198.51.100.0/24"))
        self.assertEqual(1, code)
        self.assertIn("Names (DNS): LEAK", text)
        self.assertNotIn("198.51.100", text)

    def test_webrtc_that_shows_another_address_is_a_leak(self):
        code, text = self.run_main(stun_reply(HOME), None)
        self.assertEqual(1, code)
        self.assertIn("WebRTC (UDP): LEAK", text)
        self.assertNotIn(HOME, text)

    def test_placeholder_addresses_mean_that_the_proxy_resolves_names(self):
        with mock.patch.object(leaks.socket, "gethostbyname", return_value="127.8.0.1"), \
                mock.patch.object(leaks.subprocess, "run", side_effect=AssertionError("asked although not needed")):
            self.assertEqual((True, None), leaks.ask_names())
        self.assertEqual(0, self.run_main(None, None, by_proxy=True)[0])

    def test_everything_through_the_server_or_blocked_is_clean(self):
        self.assertEqual(0, self.run_main(stun_reply(SERVER), dns_reply("203.0.113.0/24"))[0])
        self.assertEqual(0, self.run_main(None, None)[0])

    def test_a_direct_connection_is_never_called_clean(self):
        self.assertEqual(2, self.run_main(None, None, TRACE.replace("US", "IR"))[0])
        self.assertEqual(2, self.run_main(None, None, "blocked page")[0])


if __name__ == "__main__":
    unittest.main()
