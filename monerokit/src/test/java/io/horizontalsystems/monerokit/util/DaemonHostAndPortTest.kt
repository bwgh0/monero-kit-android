package io.horizontalsystems.monerokit.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonHostAndPortTest {

    @Test
    fun hostAndPort() {
        assertEquals("node.example" to 18089, daemonHostAndPort("node.example:18089"))
    }

    @Test
    fun schemePrefix() {
        assertEquals("node.example" to 443, daemonHostAndPort("https://node.example:443"))
        assertEquals("node.example" to 18081, daemonHostAndPort("http://node.example:18081/"))
    }

    @Test
    fun bracketedHost() {
        assertEquals("node.example" to 18081, daemonHostAndPort("[node.example]:18081"))
    }

    @Test
    fun loginIsIgnored() {
        assertEquals("node.example" to 18089, daemonHostAndPort("user:pass@node.example:18089"))
    }

    @Test
    fun rejectsAddressesWithoutAUsablePort() {
        assertNull(daemonHostAndPort("node.example"))
        assertNull(daemonHostAndPort("node.example:0"))
        assertNull(daemonHostAndPort("node.example:70000"))
        assertNull(daemonHostAndPort(":18081"))
        assertNull(daemonHostAndPort("[node.example"))
        assertNull(daemonHostAndPort(""))
    }

    // A node that requires verified TLS goes to wallet2 by name; its peer for socket cuts is resolved at the
    // start, so a cut at a stop (Tor may be on by then) makes no DNS query.
    @Test
    fun directPeerResolvesTheNameOnce() {
        val asked = mutableListOf<String>()
        assertEquals("peer.example:443", directPeer("https://node.example:443") { asked += it; "peer.example" })
        assertEquals(listOf("node.example"), asked)
    }

    @Test
    fun directPeerKeepsTheAddressWhenTheNameDoesNotResolve() {
        assertEquals("https://node.example:443", directPeer("https://node.example:443") { null })
        assertEquals("https://node.example:443", directPeer("https://node.example:443") { throw java.net.UnknownHostException(it) })
    }

    @Test
    fun directPeerBracketsAnIpv6Answer() {
        assertEquals("[a:b]:18081", directPeer("node.example:18081") { "a:b" })
    }

    @Test
    fun directPeerLeavesAnUnusableAddressAlone() {
        var asked = false
        assertEquals("node.example", directPeer("node.example") { asked = true; "peer.example" })
        assertEquals(false, asked)
    }
}
