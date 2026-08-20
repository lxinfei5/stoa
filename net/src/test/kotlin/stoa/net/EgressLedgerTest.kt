package stoa.net

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class EgressLedgerTest {

    private val ledger = EgressLedger<String, String>()

    @Test
    fun `starts with no egress`() {
        assertNull(ledger.currentNetwork)
        assertFalse(ledger.register("vpn1", "s1"))
    }

    @Test
    fun `available network becomes current`() {
        assertEquals(emptySet(), ledger.networkAvailable("vpn1"))
        assertEquals("vpn1", ledger.currentNetwork)
        assertTrue(ledger.register("vpn1", "s1"))
    }

    @Test
    fun `newer network wins and stale sockets are surrendered`() {
        ledger.networkAvailable("vpn1")
        ledger.register("vpn1", "s1")
        ledger.register("vpn1", "s2")

        val stale = ledger.networkAvailable("vpn2")

        assertEquals(setOf("s1", "s2"), stale)
        assertEquals("vpn2", ledger.currentNetwork)
        assertFalse(ledger.register("vpn1", "s3"), "stale epoch must reject registrations")
        assertTrue(ledger.register("vpn2", "s4"))
    }

    @Test
    fun `re-announcing the current network closes nothing`() {
        ledger.networkAvailable("vpn1")
        ledger.register("vpn1", "s1")
        assertEquals(emptySet(), ledger.networkAvailable("vpn1"))
        // s1 must still be tracked: losing the network surrenders it.
        assertEquals(setOf("s1"), ledger.networkLost("vpn1"))
    }

    @Test
    fun `losing the current network fails closed`() {
        ledger.networkAvailable("vpn1")
        ledger.register("vpn1", "s1")

        val stale = ledger.networkLost("vpn1")

        assertEquals(setOf("s1"), stale)
        assertNull(ledger.currentNetwork)
        assertFalse(ledger.register("vpn1", "s2"))
    }

    @Test
    fun `losing the current network falls back to the most recent remaining`() {
        ledger.networkAvailable("vpn1")
        ledger.networkAvailable("vpn2")
        ledger.register("vpn2", "s2")

        val stale = ledger.networkLost("vpn2")

        assertEquals(setOf("s2"), stale)
        assertEquals("vpn1", ledger.currentNetwork)
        assertTrue(ledger.register("vpn1", "s1"))
    }

    @Test
    fun `losing a non-current network only surrenders its sockets`() {
        ledger.networkAvailable("vpn1")
        ledger.networkAvailable("vpn2")

        assertEquals(emptySet(), ledger.networkLost("vpn1"))
        assertEquals("vpn2", ledger.currentNetwork)
    }

    @Test
    fun `unregistered sockets are not surrendered later`() {
        ledger.networkAvailable("vpn1")
        ledger.register("vpn1", "s1")
        ledger.unregister("vpn1", "s1")

        assertEquals(emptySet(), ledger.networkAvailable("vpn2"))
    }

    @Test
    fun `clear surrenders everything and forgets networks`() {
        ledger.networkAvailable("vpn1")
        ledger.networkAvailable("vpn2")
        ledger.register("vpn2", "s1")
        ledger.register("vpn2", "s2")

        assertEquals(setOf("s1", "s2"), ledger.clear())
        assertNull(ledger.currentNetwork)
        assertFalse(ledger.register("vpn2", "s3"))
    }

    @Test
    fun `vpn flap storm keeps the ledger consistent`() {
        repeat(50) { i ->
            val network = "vpn$i"
            ledger.networkAvailable(network)
            assertTrue(ledger.register(network, "s$i"))
            val stale = ledger.networkLost(network)
            assertEquals(setOf("s$i"), stale)
            assertNull(ledger.currentNetwork)
        }
    }
}
