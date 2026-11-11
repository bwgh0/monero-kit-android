package io.horizontalsystems.monerokit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** B1: the kit reads an address's keys and refuses a burn key in every form, on every network. */
class MoneroAddressTest {

    private val zero = ByteArray(32)
    private val identity = TestAddresses.SMALL_ORDER_KEYS[0]
    private val realKeys = TestAddresses.keysOf(TestAddresses.VELVET)
    private val realSpend = realKeys.first
    private val realView = realKeys.second

    private val expectedForm = mapOf(
        TestAddresses.MAINNET to (MoneroAddress.Network.MAINNET to MoneroAddress.Kind.STANDARD),
        TestAddresses.MAINNET_INTEGRATED to (MoneroAddress.Network.MAINNET to MoneroAddress.Kind.INTEGRATED),
        TestAddresses.MAINNET_SUBADDRESS to (MoneroAddress.Network.MAINNET to MoneroAddress.Kind.SUBADDRESS),
        TestAddresses.TESTNET to (MoneroAddress.Network.TESTNET to MoneroAddress.Kind.STANDARD),
        TestAddresses.TESTNET_INTEGRATED to (MoneroAddress.Network.TESTNET to MoneroAddress.Kind.INTEGRATED),
        TestAddresses.TESTNET_SUBADDRESS to (MoneroAddress.Network.TESTNET to MoneroAddress.Kind.SUBADDRESS),
        TestAddresses.STAGENET to (MoneroAddress.Network.STAGENET to MoneroAddress.Kind.STANDARD),
        TestAddresses.STAGENET_INTEGRATED to (MoneroAddress.Network.STAGENET to MoneroAddress.Kind.INTEGRATED),
        TestAddresses.STAGENET_SUBADDRESS to (MoneroAddress.Network.STAGENET to MoneroAddress.Kind.SUBADDRESS),
    )

    @Test
    fun `the canonical burn address is base58 of tag 0x12 and 64 zero bytes`() {
        assertEquals(TestAddresses.CANONICAL_BURN, TestAddresses.address(TestAddresses.MAINNET, zero, zero))
        assertTrue(MoneroAddress.isBurnAddress(TestAddresses.CANONICAL_BURN))
        assertTrue(MoneroAddress.isBurnAddress(TestAddresses.ABBEY))
        assertFalse(MoneroAddress.hasSpendableKeys(TestAddresses.CANONICAL_BURN))
        assertFalse(MoneroAddress.hasSpendableKeys(TestAddresses.ABBEY))
    }

    @Test
    fun `the abbey address has the identity as its spend key`() {
        val decoded = MoneroAddress.decode(TestAddresses.ABBEY)!!
        assertArrayEquals(identity, decoded.spendKey)
        assertFalse(MoneroAddress.isSmallOrder(decoded.viewKey))
    }

    @Test
    fun `every form on every network decodes to its keys`() {
        for ((tag, form) in expectedForm) {
            val address = TestAddresses.address(tag, realSpend, realView)
            assertEquals("tag $tag", if (TestAddresses.isIntegrated(tag)) 106 else 95, address.length)
            val decoded = MoneroAddress.decode(address)
            assertNotNull("tag $tag", decoded)
            assertEquals("tag $tag", form.first, decoded!!.network)
            assertEquals("tag $tag", form.second, decoded.kind)
            assertArrayEquals(realSpend, decoded.spendKey)
            assertArrayEquals(realView, decoded.viewKey)
            assertFalse("tag $tag", decoded.hasBurnKey)
            assertTrue("tag $tag", MoneroAddress.hasSpendableKeys(address))
        }
    }

    @Test
    fun `a burn key is refused in every form on every network`() {
        for (tag in TestAddresses.ALL_TAGS) {
            for ((label, spend, view) in listOf(
                Triple("zero keys", zero, zero),
                Triple("zero spend", zero, realView),
                Triple("zero view", realSpend, zero),
                Triple("identity spend", identity, realView),
                Triple("identity view", realSpend, identity),
            )) {
                val address = TestAddresses.address(tag, spend, view)
                assertTrue("tag $tag $label", MoneroAddress.isBurnAddress(address))
                assertFalse("tag $tag $label", MoneroAddress.hasSpendableKeys(address))
                assertThrows("tag $tag $label", BurnAddressException::class.java) { SendChecks.checkDestination(address) }
            }
        }
    }

    @Test
    fun `each small-order point is refused as the spend key and as the view key`() {
        assertEquals(8, TestAddresses.SMALL_ORDER_KEYS.size)
        for ((i, key) in TestAddresses.SMALL_ORDER_KEYS.withIndex()) {
            assertTrue("point $i", MoneroAddress.isSmallOrder(key))
            assertTrue("spend $i", MoneroAddress.isBurnAddress(TestAddresses.address(TestAddresses.MAINNET, key, realView)))
            assertTrue("view $i", MoneroAddress.isBurnAddress(TestAddresses.address(TestAddresses.MAINNET_SUBADDRESS, realSpend, key)))
        }
    }

    /** Each listed point P has 8P = identity, by plain curve math (the constant set is right). */
    @Test
    fun `the small-order list is the 8 points of order dividing 8`() {
        val orders = TestAddresses.SMALL_ORDER_KEYS.map { Curve.order(it) }
        assertEquals(listOf(1, 2, 4, 4, 8, 8, 8, 8), orders)
        // Real keys have the prime order: 8P is not the identity.
        assertNull(Curve.order(realSpend))
        assertNull(Curve.order(realView))
    }

    @Test
    fun `non-canonical encodings of a small-order point are refused too`() {
        val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        // y = p + 1 (the identity's y, not reduced) and the identity with the x sign bit set.
        val yPlusP = littleEndian(p.add(BigInteger.ONE))
        val signedIdentity = identity.copyOf().also { it[31] = 0x80.toByte() }
        assertTrue(MoneroAddress.isSmallOrder(yPlusP))
        assertTrue(MoneroAddress.isSmallOrder(signedIdentity))
    }

    @Test
    fun `real addresses pass`() {
        val goldens = listOf(
            TestAddresses.VELVET,
            "43Xuqb8woKbELkxbc4U8ZEMk87rx8VingbtWmxXpFiJK6mKHJuK8bGGTrndC4y6DmGPdwQDyJaWgu6ZXCKNfeoRSVMTUBCX",
            "4BCmqSJ5GVJ7cqoxcu5wXURMDfhgvw596Dp7mjtVoD8fcpuYR3gad8VHBgLBwC11HZ3eWM3DJqWk7UrSKDZ26RtBKwJccRo",
            "42XUmA3CVuJ4of3wV6LoYJgXgHracWu3Sc9qwyPnrCQL9VB58nf4Vrtc3Z1aMZuAVaY8PNhYPwwemaCzz27W9eH2EWRdQFX",
            "43Gm3jx3JZU7Wi5D9PTNGhLeRp1GoCtqDRxW9TuT4Niid542C2t3AU5LBkj6jdBSf6h6WjEx79AuxYAALM3bk6b9CxMcvGS",
        )
        for (address in goldens) {
            assertTrue(address, MoneroAddress.hasSpendableKeys(address))
            assertFalse(address, MoneroAddress.isBurnAddress(address))
            SendChecks.checkDestination(address)
            // The checksum the builder writes is the one these addresses carry.
            val (spend, view) = TestAddresses.keysOf(address)
            assertEquals(address, TestAddresses.address(TestAddresses.MAINNET, spend, view))
        }
    }

    @Test
    fun `text that is not an address does not decode, and a send refuses it`() {
        val bad = listOf(
            "",
            "4",
            TestAddresses.VELVET.dropLast(1),
            TestAddresses.VELVET + "1",
            TestAddresses.VELVET.replaceRange(10, 11, "0"), // '0' is not base58
            TestAddresses.VELVET.replaceRange(10, 11, "l"),
            // A full block over 2^64.
            "zzzzzzzzzzz" + TestAddresses.VELVET.drop(11),
            // Unknown tag.
            TestAddresses.address(0x11, realSpend, realView),
        )
        for (text in bad) {
            assertNull(text, MoneroAddress.decode(text))
            assertFalse(text, MoneroAddress.isBurnAddress(text))
            assertFalse(text, MoneroAddress.hasSpendableKeys(text))
            assertThrows(text, IllegalArgumentException::class.java) { SendChecks.checkDestination(text) }
        }
    }

    @Test
    fun `zero never means send all`() {
        assertThrows(IllegalArgumentException::class.java) { SendChecks.checkAmount(0, sweepAll = false) }
        assertThrows(IllegalArgumentException::class.java) { SendChecks.checkAmount(-1, sweepAll = false) }
        assertThrows(IllegalArgumentException::class.java) { SendChecks.checkAmount(Long.MIN_VALUE, sweepAll = false) }
        // The sweep marker as an amount would turn a transfer into a sweep.
        assertThrows(IllegalArgumentException::class.java) { SendChecks.checkAmount(Long.MAX_VALUE, sweepAll = false) }
        SendChecks.checkAmount(1, sweepAll = false)
        SendChecks.checkAmount(Long.MAX_VALUE - 1, sweepAll = false)
        // Only sweepAll sends all; its amount is ignored.
        SendChecks.checkAmount(0, sweepAll = true)
        SendChecks.check(1, TestAddresses.VELVET, sweepAll = false)
        assertThrows(IllegalArgumentException::class.java) { SendChecks.check(0, TestAddresses.VELVET, sweepAll = false) }
        assertThrows(BurnAddressException::class.java) { SendChecks.check(0, TestAddresses.CANONICAL_BURN, sweepAll = true) }
    }

    private fun littleEndian(n: BigInteger): ByteArray {
        val bigEndian = n.toByteArray()
        val out = ByteArray(32)
        for (i in bigEndian.indices) {
            val position = bigEndian.size - 1 - i
            if (position < 32) out[position] = bigEndian[i]
        }
        return out
    }

    /** ed25519 point math (BigInteger, test only). */
    private object Curve {
        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        private data class Point(val x: BigInteger, val y: BigInteger)

        private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

        /** The order of the point (1..8), or null when 8P is not the identity. */
        fun order(key: ByteArray): Int? {
            val point = decompress(key) ?: error("not on the curve")
            var q = point
            for (k in 1..8) {
                if (q == IDENTITY) return k
                q = add(q, point)
            }
            return null
        }

        private fun decompress(key: ByteArray): Point? {
            val n = BigInteger(1, key.reversedArray())
            val sign = n.testBit(255)
            val y = n.clearBit(255)
            val u = y.multiply(y).subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y).multiply(y).add(BigInteger.ONE).mod(P)
            val x2 = u.multiply(v.modInverse(P)).mod(P)
            if (x2.signum() == 0) return if (sign) null else Point(BigInteger.ZERO, y)
            var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) x = x.multiply(SQRT_M1).mod(P)
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
            if (x.testBit(0) != sign) x = P.subtract(x)
            return Point(x, y)
        }

        private fun add(p: Point, q: Point): Point {
            val t = D.multiply(p.x).multiply(q.x).multiply(p.y).multiply(q.y).mod(P)
            val x = p.x.multiply(q.y).add(p.y.multiply(q.x)).multiply(BigInteger.ONE.add(t).modInverse(P)).mod(P)
            val y = p.y.multiply(q.y).add(p.x.multiply(q.x)).multiply(BigInteger.ONE.subtract(t).mod(P).modInverse(P)).mod(P)
            return Point(x, y)
        }
    }
}
