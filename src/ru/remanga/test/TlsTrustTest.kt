package eu.kanade.tachiyomi.extension.ru.remanga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStore
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class TlsTrustTest {
    private fun manager(store: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(store) }.trustManagers.filterIsInstance<X509TrustManager>().single()

    private fun store(vararg roots: X509Certificate) = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        roots.forEachIndexed { index, root -> setCertificateEntry("root_$index", root) }
    }

    private val roots = manager(null).acceptedIssuers.filter {
        it.publicKey.algorithm == "RSA" && "GlobalSign" !in it.subjectX500Principal.name
    }

    @Test
    fun onlyAddsR46ToLegacyRootsAndRejectsAnUntrustedChain() {
        val known = roots.first()
        val unknown = roots.first { it.subjectX500Principal != known.subjectX500Principal }
        val updated = withGlobalSignR46(manager(store(known)))
        val extra = updated.acceptedIssuers.single { it != known }
        assertTrue("GlobalSign Root R46" in extra.subjectX500Principal.name)
        assertEquals(setOf(known, extra), updated.acceptedIssuers.toSet())
        updated.checkServerTrusted(arrayOf(known), "RSA")
        updated.checkServerTrusted(arrayOf(extra), "RSA")
        assertThrows(CertificateException::class.java) {
            updated.checkServerTrusted(arrayOf(unknown), "RSA")
        }
        assertSame(updated, withGlobalSignR46(updated))
    }

    @Test
    fun emptyTrustStoreIsLeftAlone() {
        val empty = manager(store())
        assertSame(empty, withGlobalSignR46(empty))
    }

    @Test
    fun diagnosticsUseOnlyTheCertificatePathFromTheException() {
        val cert = roots.first()
        val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(cert))
        val failure = SSLHandshakeException("handshake").apply {
            initCause(CertPathValidatorException("failed", null, path, 0))
        }
        val details = requireNotNull(certificateDetails(failure))
        assertTrue(cert.subjectX500Principal.name in details)
        assertTrue(cert.issuerX500Principal.name in details)
        assertNull(certificateDetails(CertPathValidatorException("no path")))
        assertNull(certificateDetails(null))
    }
}
