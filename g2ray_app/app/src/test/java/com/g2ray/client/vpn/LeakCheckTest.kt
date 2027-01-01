package com.g2ray.client.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LeakCheckTest {
    private val clean = LeakFindings(
        website = SeenAddress("203.0.113.7", "US"), ipv6 = null, callAddress = "203.0.113.7",
        ownAddresses = setOf("10.20.30.40", "2001:db8:0:0:0:0:0:9"), blocking = true, policy = RoutingPolicy(),
        timeZone = "America/New_York", timeZoneCountry = "US", simCountries = setOf("IR"), locationOn = false, vpnTakesIpv6 = true
    )
    private fun report(found: LeakFindings) = LeakCheck.report(found)
    private fun lines(found: LeakFindings, mark: String) = report(found).lines().filter { it.startsWith(mark) }

    @Test fun aProtectedPhoneAbroadGetsFourGoodAnswersAndLearnsWhatAVpnCannotHide() {
        val found = clean.copy(timeZone = "Asia/Tehran", timeZoneCountry = "IR", simCountries = setOf("IR"), locationOn = true)
        assertEquals(4, lines(found, "OK").size)
        assertEquals(3, lines(found, "NOTE").size)
        assertTrue(lines(found, "LEAK").isEmpty() && lines(found, "CHECK").isEmpty() && lines(found, "OPEN").isEmpty())
        assertTrue(report(found).contains("Asia/Tehran"))
    }

    @Test fun thePhonesOwnAddressIsCalledALeakOnEveryPath() {
        assertEquals(1, lines(clean.copy(website = SeenAddress("10.20.30.40", "US")), "LEAK").size)
        assertEquals("Another spelling of the same IPv6 address", 1,
            lines(clean.copy(ipv6 = SeenAddress("2001:db8::9", "IR")), "LEAK").size)
        assertEquals(1, lines(clean.copy(callAddress = "10.20.30.40"), "LEAK").size)
    }

    @Test fun anAddressInThePhonesCountryIsNeverCalledGood() {
        val found = clean.copy(website = SeenAddress("198.51.100.4", "IR"), callAddress = null, simCountries = setOf("IR"))
        assertTrue(lines(found, "CHECK").single().contains("IR"))
        assertFalse(lines(found, "OK").any { it.contains("Websites") })
    }

    /** The phone's public address is unknown behind a carrier's NAT, so only the country could tell. */
    @Test fun anAddressWithoutACountryIsNotCalledGood() {
        val found = clean.copy(website = SeenAddress("198.51.100.4", null), ipv6 = SeenAddress("2001:db8::1", null))
        assertEquals(listOf("Websites", "IPv6"), lines(found, "CHECK").take(2).map { it.split(' ').filter(String::isNotEmpty)[1] })
    }

    /** A tablet without a SIM card whose clock is set to UTC. Its own address would be "another country" as well. */
    @Test fun withoutACountryOfItsOwnNothingIsCalledGood() {
        val nowhere = clean.copy(simCountries = emptySet(), timeZone = "UTC", timeZoneCountry = null,
            ipv6 = SeenAddress("2001:db8::1", "US"))
        assertEquals(report(nowhere), 2, lines(nowhere, "CHECK").size)
        assertTrue(lines(nowhere, "OK").none { "Websites" in it || "IPv6" in it })
    }

    @Test fun aTimeZoneSetToTheServersCountryIsNoFalseAlarm() {
        assertEquals(4, lines(clean, "OK").size)
        assertTrue(lines(clean, "CHECK").isEmpty())
        val noSim = clean.copy(simCountries = emptySet(), timeZone = "Asia/Tehran", timeZoneCountry = "IR")
        assertEquals(1, lines(noSim.copy(website = SeenAddress("198.51.100.4", "IR"), callAddress = null), "CHECK").size)
    }

    @Test fun aMissingAnswerIsNotTakenForProtection() {
        val silent = lines(clean.copy(website = null), "NOT TESTED")
        assertTrue(silent.toString(), silent.size == 2 && silent[0].contains("Websites") && silent[1].contains("IPv6"))
        assertTrue(lines(clean.copy(callAddress = null), "NOT TESTED").single().contains("Calls"))
        // Silence means "blocked" only if Android hands all of IPv6 to the VPN.
        assertTrue(lines(clean.copy(vpnTakesIpv6 = false), "NOT TESTED").single().contains("IPv6"))
        assertTrue(lines(clean.copy(ipv6Replied = true), "CHECK").single().contains("IPv6"))
        assertEquals(1, lines(clean.copy(callAddress = "198.51.100.9"), "CHECK").size)
    }

    @Test fun missingBlockingAndBypassRulesAreOpenPoints() {
        assertTrue(lines(clean.copy(blocking = false), "OPEN").single().contains("does not block"))
        assertEquals(1, lines(clean.copy(blocking = null), "CHECK").size)
        assertEquals(1, lines(clean.copy(policy = RoutingPolicy(excludedPackages = setOf("a.b"))), "OPEN").size)
        assertEquals(1, lines(clean.copy(policy = RoutingPolicy(bypassIranianDomains = true)), "OPEN").size)
    }

    @Test fun aCopiedReportHoldsNoFullAddress() {
        val text = report(clean.copy(website = SeenAddress("198.51.100.4", "US"),
            ipv6 = SeenAddress("2001:db8:1:2::3", "US"), callAddress = "192.0.2.55"))
        for (address in listOf("198.51.100.4", "2001:db8:1:2::3", "192.0.2.55", "10.20.30.40")) assertFalse(text, address in text)
    }

    @Test fun traceAnswersAreRead() {
        assertEquals(SeenAddress("203.0.113.7", "US"), LeakCheck.parseTrace("fl=1\nip=203.0.113.7\nloc=US\nts=1\n"))
        assertEquals("Tor and unknown places have no country", SeenAddress("203.0.113.7", null),
            LeakCheck.parseTrace("ip=203.0.113.7\nloc=XX"))
        assertEquals(SeenAddress("104.28.0.9", "US", cloudflare = true),
            LeakCheck.parseTrace("ip=104.28.0.9\nloc=US\nwarp=on\n"))
        assertNull(LeakCheck.parseTrace("<html>blocked</html>"))
    }

    @Test fun stunAnswersAreReadAndForeignOrBrokenOnesIgnored() {
        val id = ByteArray(12) { it.toByte() }
        fun answer(vararg attribute: Int, type: Int = 0x0101, from: ByteArray = id): ByteArray =
            byteArrayOf((type shr 8).toByte(), type.toByte(), 0, attribute.size.toByte(), 0x21, 0x12, 0xA4.toByte(), 0x42) +
                from + attribute.map(Int::toByte).toByteArray()
        // 198.51.100.77 hidden with the STUN cookie, behind an unknown attribute of three bytes plus padding.
        val hidden = intArrayOf(0x80, 0x22, 0, 3, 1, 2, 3, 0, 0, 0x20, 0, 8, 0, 1, 0, 0, 198 xor 0x21, 51 xor 0x12, 100 xor 0xA4, 77 xor 0x42)
        answer(*hidden).let { assertEquals("198.51.100.77", LeakCheck.parseStun(it, it.size, id)) }
        answer(0, 1, 0, 8, 0, 1, 0, 0, 198, 51, 100, 77).let { assertEquals("198.51.100.77", LeakCheck.parseStun(it, it.size, id)) }
        answer(*hidden, from = ByteArray(12)).let { assertNull("Another question", LeakCheck.parseStun(it, it.size, id)) }
        answer(*hidden, type = 0x0111).let { assertNull("An error answer", LeakCheck.parseStun(it, it.size, id)) }
        answer(0, 0x20, 0, 60, 0, 1).let { assertNull("Cut off", LeakCheck.parseStun(it, it.size, id)) }
        assertNull(LeakCheck.parseStun(ByteArray(5), 5, id))
        assertEquals(20, LeakCheck.stunRequest(id).size)
    }
}
