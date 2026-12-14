package ai.closepaw.adb

import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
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

    // --- Bundle 2b: alert token extraction ---

    @Test
    fun `alert token normalizes the boringssl and plain spellings`() {
        assertThat(
            tlsAlertToken(SSLHandshakeException("error:1000009a:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN")),
        ).isEqualTo("certificate_unknown")
        assertThat(tlsAlertToken(SSLHandshakeException("Received fatal alert: handshake_failure")))
            .isEqualTo("handshake_failure")
        assertThat(tlsAlertToken(SSLHandshakeException("sslv3 alert bad certificate")))
            .isEqualTo("bad_certificate")
    }

    @Test
    fun `alert token is found in a cause chain and absent without an alert`() {
        val error = IOException("handshake failed", SSLHandshakeException("Received fatal alert: certificate_unknown"))
        assertThat(tlsAlertToken(error)).isEqualTo("certificate_unknown")
        assertThat(tlsAlertToken(IOException("Connection refused"))).isNull()
        assertThat(tlsAlertToken(null)).isNull()
    }

    // --- Bundle 2b: phase-aware classification ---

    private fun signals(
        tcpConnected: Boolean = true,
        certificatePresented: Boolean = false,
        handshakeCompleted: Boolean = false,
        postHandshakeTerminated: Boolean = false,
        error: Throwable? = null,
    ) = AdbProbeSignals(
        tcpConnected = tcpConnected,
        certificatePresented = certificatePresented,
        handshakeCompleted = handshakeCompleted,
        postHandshakeTerminated = postHandshakeTerminated,
        error = error,
    )

    @Test
    fun `post handshake termination means the key was rejected`() {
        // TLS 1.3: the client finishes before the server verifies its
        // certificate, so a rejecting adbd only shows up as an immediate
        // hangup after an otherwise clean handshake.
        val result = classifyProbe(
            signals(handshakeCompleted = true, certificatePresented = true, postHandshakeTerminated = true),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.POST_HANDSHAKE_TERMINATED)
        assertThat(result.observation.form).isEqualTo("post_handshake_terminated")
    }

    @Test
    fun `completed handshake with a waiting peer is trusted`() {
        val result = classifyProbe(signals(handshakeCompleted = true, certificatePresented = true))
        assertThat(result.trust).isEqualTo(AdbTlsTrust.TRUSTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.HANDSHAKE_COMPLETE)
    }

    @Test
    fun `abort after the certificate was presented means the key was rejected`() {
        val result = classifyProbe(
            signals(
                certificatePresented = true,
                error = SSLHandshakeException("Remote host terminated the handshake"),
            ),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.CERT_PRESENTED)
        assertThat(result.observation.form).isEqualTo("abort_after_cert")
    }

    @Test
    fun `reset after the certificate was presented means the key was rejected`() {
        val result = classifyProbe(
            signals(certificatePresented = true, error = SocketException("Connection reset")),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.CERT_PRESENTED)
    }

    @Test
    fun `the same abort before the certificate is presented stays inconclusive`() {
        val result = classifyProbe(
            signals(error = SSLHandshakeException("Remote host terminated the handshake")),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        assertThat(result.observation.form).isEqualTo("handshake_failed")
    }

    @Test
    fun `a non certificate alert after the certificate still counts as rejection`() {
        // The verdict sits at/after certificate verification even when the
        // alert adbd picks is handshake_failure rather than certificate_unknown.
        val result = classifyProbe(
            signals(
                certificatePresented = true,
                error = SSLHandshakeException("Received fatal alert: handshake_failure"),
            ),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.form).isEqualTo("alert_handshake_failure")
        assertThat(result.observation.alert).isEqualTo("handshake_failure")
    }

    @Test
    fun `refused connection stays inconclusive before tls`() {
        val result = classifyProbe(
            signals(tcpConnected = false, error = ConnectException("Connection refused")),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.PRE_TLS)
        assertThat(result.observation.form).isEqualTo("connect_refused")
    }

    @Test
    fun `reset before the certificate is presented stays inconclusive`() {
        val result = classifyProbe(signals(error = SocketException("Connection reset")))
        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.form).isEqualTo("reset_before_cert")
    }

    @Test
    fun `timeout never classifies even after the certificate was presented`() {
        val result = classifyProbe(
            signals(certificatePresented = true, error = SocketTimeoutException("Read timed out")),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.form).isEqualTo("handshake_timeout")
    }

    @Test
    fun `certificate unknown alert after the handshake is still a rejection`() {
        val result = classifyProbe(
            signals(
                handshakeCompleted = true,
                certificatePresented = true,
                postHandshakeTerminated = true,
                error = SSLHandshakeException("Received fatal alert: certificate_unknown"),
            ),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.POST_HANDSHAKE_TERMINATED)
        assertThat(result.observation.form).isEqualTo("alert_certificate_unknown")
        assertThat(result.observation.alert).isEqualTo("certificate_unknown")
    }

    // --- Bundle 2b: two-probe reproduction rule ---

    private val sentFlight = AdbHandshakeTrace(
        rxBytes = 3000,
        txBytes = 2000,
        certificateRequested = true,
        certificateFlightBytes = 1500,
        emptyCertificateFlight = false,
        certificateDerBytes = 800,
        rxBeforeChainServed = 3000,
        preamble = "stls",
    )

    private fun probeResult(
        trust: AdbTlsTrust,
        form: String,
        phase: AdbProbePhase = AdbProbePhase.CERT_PRESENTED,
        trace: AdbHandshakeTrace? = sentFlight,
    ) = AdbProbeResult(
        trust = trust,
        observation = AdbProbeObservation(
            phase = phase,
            form = form,
            exceptionClass = "SSLHandshakeException",
            alert = null,
            trace = trace,
        ),
    )

    @Test
    fun `trust loss is confirmed by two rejections after the certificate was sent`() {
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        val second = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.CONFIRMED_TRUST_LOSS)
    }

    @Test
    fun `rejections after the certificate confirm even when the form differs`() {
        // Owner decision 2026-12-03: alert vs reset is a timing artifact of the same verdict.
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "alert_certificate_unknown", AdbProbePhase.POST_HANDSHAKE_TERMINATED)
        val second = probeResult(AdbTlsTrust.CERT_REJECTED, "post_handshake_terminated", AdbProbePhase.POST_HANDSHAKE_TERMINATED)
        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.CONFIRMED_TRUST_LOSS)
    }

    @Test
    fun `a rejection without the certificate flight on the wire never confirms`() {
        val noFlight = sentFlight.copy(certificateFlightBytes = 0)
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert", trace = noFlight)
        val second = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert", trace = noFlight)
        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
        val untraced = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert", trace = null)
        assertThat(confirmProbeTrustLoss(untraced, untraced, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
    }

    @Test
    fun `a rejection before the certificate phase never confirms`() {
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "alert_certificate_unknown", AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        val second = probeResult(AdbTlsTrust.CERT_REJECTED, "alert_certificate_unknown", AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
    }

    @Test
    fun `a preamble without stls is inconclusive before tls`() {
        val result = classifyProbe(
            signals(error = java.io.IOException("adb preamble answered: auth"))
                .copy(trace = sentFlight.copy(preamble = "auth", certificateFlightBytes = 0, rxBytes = 0)),
        )
        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.PRE_TLS)
        assertThat(result.observation.form).isEqualTo("preamble_auth")
    }

    @Test
    fun `a single rejection does not confirm trust loss`() {
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "post_handshake_terminated")
        assertThat(confirmProbeTrustLoss(first, second = null, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
    }

    @Test
    fun `a trusted or inconclusive second probe does not confirm trust loss`() {
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        assertThat(
            confirmProbeTrustLoss(first, probeResult(AdbTlsTrust.TRUSTED, "handshake_ok"), portChanged = false),
        ).isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
        assertThat(
            confirmProbeTrustLoss(first, probeResult(AdbTlsTrust.INCONCLUSIVE, "handshake_failed"), portChanged = false),
        ).isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
    }

    @Test
    fun `a port change between probes is transient even for identical rejections`() {
        val first = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        val second = probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        assertThat(confirmProbeTrustLoss(first, second, portChanged = true))
            .isEqualTo(AdbProbeConfirmation.PORT_CHANGED)
    }

    @Test
    fun `confirmation checks the port again after the second probe`() {
        val port = 33545
        var resolvedPort = port
        val targets = mutableListOf<Int>()
        val result = checkProbeTrust(port, { resolvedPort }) { target ->
            targets += target
            if (targets.size == 2) resolvedPort++
            probeResult(AdbTlsTrust.CERT_REJECTED, "abort_after_cert")
        }

        assertThat(targets).containsExactly(port, port).inOrder()
        assertThat(result.outcome).isEqualTo(AdbProbeConfirmation.PORT_CHANGED)
    }

    @Test
    fun `first probe trusted and inconclusive outcomes pass through`() {
        assertThat(
            confirmProbeTrustLoss(probeResult(AdbTlsTrust.TRUSTED, "handshake_ok"), second = null, portChanged = false),
        ).isEqualTo(AdbProbeConfirmation.TRUSTED)
        assertThat(
            confirmProbeTrustLoss(probeResult(AdbTlsTrust.INCONCLUSIVE, "connect_refused"), second = null, portChanged = false),
        ).isEqualTo(AdbProbeConfirmation.INCONCLUSIVE)
    }

    // --- Bundle 2b: audit content for the inconclusive outcome ---

    @Test
    fun `inconclusive evidence records phase form error alert and port`() {
        val result = classifyProbe(
            signals(error = SSLHandshakeException("Remote host terminated the handshake")),
        )
        val evidence = probeAuditEvidence(result, port = 37123)
        assertThat(evidence).contains("probe_phase=handshake_before_cert")
        assertThat(evidence).contains("probe_form=handshake_failed")
        assertThat(evidence).contains("probe_error=SSLHandshakeException")
        assertThat(evidence).contains("probe_alert=none")
        assertThat(evidence).contains("probe_port=37123")
    }

    @Test
    fun `inconclusive evidence surfaces the alert when one was observed`() {
        val result = classifyProbe(
            signals(error = SSLHandshakeException("Received fatal alert: handshake_failure")),
        )
        val evidence = probeAuditEvidence(result, port = 40215)
        assertThat(evidence).contains("probe_form=alert_handshake_failure")
        assertThat(evidence).contains("probe_alert=handshake_failure")
        assertThat(evidence).contains("probe_port=40215")
    }
}
