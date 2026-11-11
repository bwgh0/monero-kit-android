package io.horizontalsystems.monerokit.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Date

/**
 * The roots wallet2 checks *.node.monero.one against (assets/tls-roots.pem, a byte copy of the iOS kit's
 * bundle). Same fixtures and cases as the iOS kit's TLSRootsTests (2f63208).
 *
 * Fixtures in resources/tls-chains are the certificates the servers sent (openssl s_client -showcerts,
 * 2026-11-10): chain-ye and chain-yr are Let's Encrypt's valid.ye / valid.yr test sites, which send the
 * short chain (leaf, YE2 or YR1) that ends at Root YE or Root YR with no cross-sign; chain-x1 and chain-x2
 * are the valid.x1 / valid.x2 sites (through a cross-sign by X1 or X2); chain-us-node and chain-eu-node are
 * our nodes as served; self-signed-node and chain-impostor (a self-made CA named "Root YE") were generated
 * for the iOS test. The test sites' leaves live 6 days, so every check runs at a fixed date.
 */
class TlsRootsTest {

    /** SHA-256 of each root's DER, from letsencrypt.org/certificates, checked against crt.sh. */
    private val pinnedRoots = mapOf(
        "ISRG Root X1" to "96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6",
        "ISRG Root X2" to "69729b8e15a86efc177a57afb7171dfc64add28c2fca8cf1507e34453ccb1470",
        "Root YE" to "e14ffcad5b0025731006caa43a121a22d8e9700f4fb9cf852f02a708aa5d5666",
        "Root YR" to "e57b7e6f150c419102e8d5c055729ff967b9d1a829bf00cec89ca604ebf4a86f",
    )

    /** 2026-11-11 12:00 UTC: inside every fixture's validity window. */
    private val verifyDate = Date(1_794_398_400_000L)

    @Test
    fun `the bundle holds exactly the four pinned ISRG roots`() {
        val roots = bundledRoots()
        assertEquals(4, roots.size)
        assertEquals(pinnedRoots, roots.associate { commonName(it) to sha256(it) })
        for (root in roots) assertEquals("self-signed", root.subjectX500Principal, root.issuerX500Principal)
    }

    @Test
    fun `a chain that ends at Root YE verifies, and X1 and X2 alone do not carry it`() {
        val chain = fixture("chain-ye")
        assertEquals("the short chain: leaf, YE2", 2, chain.size)
        assertTrue(verifies(chain, bundledRoots(), "valid.ye.test-certs.letsencrypt.org"))
        assertFalse(verifies(chain, bundledRoots("ISRG Root X1", "ISRG Root X2"), "valid.ye.test-certs.letsencrypt.org"))
    }

    @Test
    fun `a chain that ends at Root YR verifies, and X1 and X2 alone do not carry it`() {
        val chain = fixture("chain-yr")
        assertEquals("the short chain: leaf, YR1", 2, chain.size)
        assertTrue(verifies(chain, bundledRoots(), "valid.yr.test-certs.letsencrypt.org"))
        assertFalse(verifies(chain, bundledRoots("ISRG Root X1", "ISRG Root X2"), "valid.yr.test-certs.letsencrypt.org"))
    }

    @Test
    fun `chains that end at ISRG Root X1 and X2 verify`() {
        val x1 = fixture("chain-x1")
        assertTrue(verifies(x1, bundledRoots("ISRG Root X1"), "valid.x1.test-certs.letsencrypt.org"))
        assertTrue(verifies(x1, bundledRoots(), "valid.x1.test-certs.letsencrypt.org"))
        val x2 = fixture("chain-x2")
        assertTrue(verifies(x2, bundledRoots("ISRG Root X2"), "valid.x2.test-certs.letsencrypt.org"))
        assertTrue(verifies(x2, bundledRoots(), "valid.x2.test-certs.letsencrypt.org"))
    }

    @Test
    fun `our nodes still verify`() {
        val roots = bundledRoots()
        val us = fixture("chain-us-node")
        val eu = fixture("chain-eu-node")
        assertTrue(verifies(us, roots, "us.node.monero.one"))
        assertTrue(verifies(us, roots, "node.monero.one"))
        assertTrue(verifies(eu, roots, "eu.node.monero.one"))
        assertTrue(verifies(eu, roots, "node.monero.one"))
        // Each node also verifies at its generation Y root, without the cross-sign above it.
        assertTrue(verifies(us.take(2), bundledRoots("Root YR"), "us.node.monero.one"))
        assertTrue(verifies(eu.take(2), bundledRoots("Root YE"), "eu.node.monero.one"))
    }

    @Test
    fun `a self-signed node certificate is refused`() {
        val cert = fixture("self-signed-node")
        assertEquals(1, cert.size)
        assertFalse(verifies(cert, bundledRoots(), "node.monero.one"))
    }

    @Test
    fun `an impostor CA named Root YE is refused`() {
        val chain = fixture("chain-impostor")
        assertEquals(2, chain.size)
        assertFalse(verifies(chain, bundledRoots(), "node.monero.one"))
        assertFalse(verifies(chain.take(1), bundledRoots(), "node.monero.one"))
    }

    @Test
    fun `a name the leaf does not carry is refused`() {
        assertFalse(verifies(fixture("chain-us-node"), bundledRoots(), "example.org"))
    }

    // --- Helpers ---

    /**
     * PKIX path validation of [chain] (leaf first, as the server sent it) against [anchors] only, at
     * [verifyDate], with no revocation lookups; then the leaf must name [host] and allow server auth.
     * A chain may carry the anchor's own cross-signed copy: the path ends at the first certificate an
     * anchor issued.
     */
    private fun verifies(chain: List<X509Certificate>, anchors: List<X509Certificate>, host: String): Boolean {
        val path = chain.takeWhile { cert -> anchors.none { it == cert } }
            .let { certs ->
                val end = certs.indexOfFirst { cert -> anchors.any { it.subjectX500Principal == cert.issuerX500Principal } }
                if (end < 0) certs else certs.take(end + 1)
            }
        if (path.isEmpty()) return false
        val params = PKIXParameters(anchors.map { TrustAnchor(it, null) }.toSet()).apply {
            isRevocationEnabled = false
            date = verifyDate
        }
        val pathOk = try {
            CertPathValidator.getInstance("PKIX").validate(certs.generateCertPath(path), params)
            true
        } catch (e: Exception) {
            false
        }
        return pathOk && namesHost(path.first(), host) && allowsServerAuth(path.first())
    }

    private fun namesHost(leaf: X509Certificate, host: String): Boolean =
        leaf.subjectAlternativeNames.orEmpty()
            .filter { it[0] == 2 }
            .map { (it[1] as String).lowercase() }
            .any { name ->
                name == host || name.startsWith("*.") && host.substringAfter('.', "") == name.removePrefix("*.")
            }

    // id-kp-serverAuth (RFC 5280), built from its arcs.
    private val serverAuthOid = listOf(1, 3, 6, 1, 5, 5, 7, 3, 1).joinToString(".")

    private fun allowsServerAuth(leaf: X509Certificate): Boolean =
        leaf.extendedKeyUsage?.contains(serverAuthOid) ?: true

    private val certs = CertificateFactory.getInstance("X.509")

    private fun parse(pem: ByteArray): List<X509Certificate> =
        certs.generateCertificates(pem.inputStream()).map { it as X509Certificate }

    private fun bundledRoots(vararg names: String): List<X509Certificate> {
        // Unit tests run in the module directory.
        val roots = parse(File("src/main/assets/tls-roots.pem").readBytes())
        if (names.isEmpty()) return roots
        return roots.filter { commonName(it) in names }.also { assertEquals(names.size, it.size) }
    }

    private fun fixture(name: String): List<X509Certificate> {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("tls-chains/$name.pem")) { "fixture $name.pem missing" }
        return parse(stream.use { it.readBytes() })
    }

    private fun commonName(cert: X509Certificate): String =
        cert.subjectX500Principal.name.split(",").first { it.startsWith("CN=") }.removePrefix("CN=")

    private fun sha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
}
