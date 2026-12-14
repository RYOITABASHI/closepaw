package ai.closepaw.app

import ai.closepaw.adb.AdbTrustLossRecord
import ai.closepaw.browser.cdp.wireless.AdbCryptoKeyStore
import ai.closepaw.browser.cdp.wireless.AndroidPubkey
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.nio.file.Files
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

class AdbTrustRepairTest {

    @Test
    fun `confirmation is reusable only within one day on the same port`() {
        val confirmedAt = 1_000L
        val day = 86_400_000L
        val record = AdbTrustLossRecord(confirmedAt, 33545, "probe_form=alert_certificate_unknown")

        assertThat(record.isReusable(confirmedAt + day, 33545)).isTrue()
        assertThat(record.isReusable(confirmedAt + day + 1, 33545)).isFalse()
        assertThat(record.isReusable(confirmedAt - 1, 33545)).isFalse()
        assertThat(record.isReusable(confirmedAt, 33546)).isFalse()
        assertThat(record.isReusable(confirmedAt, null)).isFalse()
    }

    private lateinit var dir: File

    @Before fun setUp() {
        dir = Files.createTempDirectory("adb-trust-repair-test").toFile()
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `channel identity presents the certificate it was built from`() {
        val store = AdbCryptoKeyStore(File(dir, "channel"))
        val material = store.loadOrCreate()

        val identity = ChannelPairingIdentity(material.certificate)

        assertThat(identity.publicKey()).isEqualTo(material.keyPair.public)
        val expected = Base64.getEncoder()
            .encodeToString(AndroidPubkey.encode(material.keyPair.public as RSAPublicKey))
        assertThat(identity.androidPubkeyBase64()).isEqualTo(expected)
        assertThat(identity.androidPubkeyBase64()).isEqualTo(store.androidPubkeyBase64())
    }

    @Test
    fun `channel identity never presents another component's key`() {
        // The CDP self-pair key and the channel key are different identities;
        // the repair must authorize the channel's, or the channel stays broken.
        val channelStore = AdbCryptoKeyStore(File(dir, "channel"))
        val otherStore = AdbCryptoKeyStore(File(dir, "other"))
        val channelMaterial = channelStore.loadOrCreate()
        otherStore.loadOrCreate()

        val identity = ChannelPairingIdentity(channelMaterial.certificate)

        assertThat(identity.androidPubkeyBase64()).isEqualTo(channelStore.androidPubkeyBase64())
        assertThat(identity.androidPubkeyBase64()).isNotEqualTo(otherStore.androidPubkeyBase64())
    }

    @Test
    fun `verification succeeds on the first real connection`() = runBlocking {
        var calls = 0
        val delays = mutableListOf<Long>()
        val connected = verifyConnectionWithRetries(
            attempts = 4,
            delaysMs = longArrayOf(10, 20, 40),
            delay = { delays += it },
        ) {
            calls++
            true
        }
        assertThat(connected).isTrue()
        assertThat(calls).isEqualTo(1)
        assertThat(delays).isEmpty()
    }

    @Test
    fun `verification keeps trying until a real connection lands`() = runBlocking {
        var calls = 0
        val delays = mutableListOf<Long>()
        val connected = verifyConnectionWithRetries(
            attempts = 4,
            delaysMs = longArrayOf(10, 20, 40),
            delay = { delays += it },
        ) {
            calls++
            calls >= 3
        }
        assertThat(connected).isTrue()
        assertThat(calls).isEqualTo(3)
        assertThat(delays).containsExactly(10L, 20L).inOrder()
    }

    @Test
    fun `verification gives up after the bounded attempts when no connection lands`() = runBlocking {
        var calls = 0
        val delays = mutableListOf<Long>()
        val connected = verifyConnectionWithRetries(
            attempts = 4,
            delaysMs = longArrayOf(10, 20, 40),
            delay = { delays += it },
        ) {
            calls++
            false
        }
        assertThat(connected).isFalse()
        assertThat(calls).isEqualTo(4)
        assertThat(delays).containsExactly(10L, 20L, 40L).inOrder()
    }
}
