package ai.closepaw.adb

import com.google.common.truth.Truth.assertThat
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import org.junit.Test

class AdbTrustProbeTest {

    @Test
    fun `conscrypt certificate unknown alert means the key was rejected`() {
        val error = SSLHandshakeException(
            "SSL handshake aborted: ssl=0x123: Failure in SSL library, usually a protocol error\n" +
                "error:1000009a:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN",
        )
        assertThat(classifyAdbTlsFailure(error)).isEqualTo(AdbTlsTrust.CERT_REJECTED)
    }

    @Test
    fun `alert carried by a cause is still classified`() {
        val error = IOException(
            "handshake failed",
            SSLHandshakeException("sslv3 alert certificate unknown"),
        )
        assertThat(classifyAdbTlsFailure(error)).isEqualTo(AdbTlsTrust.CERT_REJECTED)
    }

    @Test
    fun `plain wording of the alert is classified`() {
        val error = SSLHandshakeException("Received fatal alert: certificate_unknown")
        assertThat(classifyAdbTlsFailure(error)).isEqualTo(AdbTlsTrust.CERT_REJECTED)
    }

    @Test
    fun `unrelated failures stay inconclusive`() {
        assertThat(classifyAdbTlsFailure(IOException("Connection refused")))
            .isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(classifyAdbTlsFailure(SSLHandshakeException("Remote host terminated the handshake")))
            .isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(classifyAdbTlsFailure(IOException("Read timed out")))
            .isEqualTo(AdbTlsTrust.INCONCLUSIVE)
    }

    @Test
    fun `other certificate problems are not read as trust loss`() {
        // An expired or untrusted *server* certificate says nothing about
        // whether adbd trusts *our* key; only the certificate_unknown alert
        // (adbd rejecting the client certificate) may trigger a re-pair.
        val error = SSLHandshakeException("CertPathValidatorException: Trust anchor for certification path not found")
        assertThat(classifyAdbTlsFailure(error)).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
    }

    @Test
    fun `null error is inconclusive`() {
        assertThat(classifyAdbTlsFailure(null)).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
    }
}
