package com.enzimos.remote

import android.content.SharedPreferences
import com.enzimos.remote.connection.ConnectionManager
import com.enzimos.remote.pairing.DeviceStore
import com.enzimos.remote.signaling.HelloAckMessage
import com.enzimos.remote.signaling.SignalingClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PinningAuthTest {

    @Suppress("UNCHECKED_CAST")
    private fun encryptedPrefsOf(store: DeviceStore): SharedPreferences =
        (store.javaClass.getDeclaredField("encryptedPrefs\$delegate").apply {
            isAccessible = true
        }.get(store) as Lazy<SharedPreferences>).value

    @Test
    fun migratedLegacyRecordNeedsPairingAndDoesNotRekey() {
        val app = RuntimeEnvironment.getApplication()
        val store = DeviceStore(app)
        store.clearAll()

        val legacyPrefs = encryptedPrefsOf(store)
        legacyPrefs.edit()
            .putString("token_192.0.2.10:9470", "legacy-secret-token")
            .putString("name_192.0.2.10:9470", "Legacy Computer")
            .commit()

        val migrated = store.listPairedHosts().single { it.hostId == "legacy:192.0.2.10:9470" }
        assertNull(migrated.fingerprint)
        assertTrue(migrated.needsPairing)
        assertTrue(migrated.requiresRepairing)
        assertFalse(legacyPrefs.contains("token_192.0.2.10:9470"))

        val manager = ConnectionManager.get(app)
        manager.reloadHosts()
        assertEquals(ConnectionManager.Status.NEEDS_PAIRING, manager.state(migrated.hostId)?.status)

        val connection = manager.connection(migrated.hostId)!!
        connection.start()
        assertEquals(SignalingClient.State.DISCONNECTED, connection.client.state.value)

        // Legacy rekey must refuse unpinned records even if a callback is invoked.
        connection.client.onAuthenticated?.invoke(
            HelloAckMessage(hostId = "attacker-host-id", hostName = "Attacker"),
            "192.0.2.10:9470",
        )
        store.rekey(migrated.hostId, "attacker-host-id", "Attacker")
        assertNull(store.getHost("attacker-host-id"))
        assertTrue(store.getHost(migrated.hostId)!!.needsPairing)

        // Re-pairing with a verified pin replaces the legacy entry cleanly.
        val validPin = "ab".repeat(32)
        manager.addPaired(
            DeviceStore.PairedHost(
                hostId = "0123456789abcdef0123456789abcdef",
                name = "Legacy Computer",
                token = "fresh-pinned-token",
                addresses = listOf("192.0.2.10:9470"),
                fingerprint = validPin,
            ),
            replacingHostId = migrated.hostId,
        )
        assertNull(store.getHost(migrated.hostId))
        val replaced = store.getHost("0123456789abcdef0123456789abcdef")!!
        assertEquals(validPin, replaced.fingerprint)
        assertFalse(replaced.needsPairing)

        store.clearAll()
        manager.reloadHosts()
    }

    @Test
    fun nullPinLoopbackRecordRequiresRepairingAndIgnoresLanHints() {
        val app = RuntimeEnvironment.getApplication()
        val store = DeviceStore(app)
        store.clearAll()

        store.saveHost(
            DeviceStore.PairedHost(
                hostId = "loopback-host-id",
                name = "Loopback Computer",
                token = "loopback-secret-token",
                addresses = listOf("127.0.0.1:9470"),
                fingerprint = null,
                needsPairing = false,
            ),
        )
        val stored = store.getHost("loopback-host-id")!!
        assertTrue(stored.needsPairing)
        assertTrue(stored.requiresRepairing)

        store.addAddressHints("loopback-host-id", listOf("192.0.2.50:9470"))
        assertEquals(listOf("127.0.0.1:9470"), store.getHost("loopback-host-id")!!.addresses)

        val manager = ConnectionManager.get(app)
        manager.reloadHosts()
        assertEquals(ConnectionManager.Status.NEEDS_PAIRING, manager.state("loopback-host-id")?.status)

        val connection = manager.connection("loopback-host-id")!!
        connection.client.javaClass.getDeclaredField("observedFingerprint").apply {
            isAccessible = true
            set(connection.client, "cd".repeat(32))
        }
        connection.client.onAuthenticated?.invoke(HelloAckMessage(hostId = "loopback-host-id"), "127.0.0.1:9470")
        assertNull(store.getHost("loopback-host-id")!!.fingerprint)
        assertTrue(store.getHost("loopback-host-id")!!.needsPairing)

        assertEquals(
            "A security update changed how this phone connects. Tap Pair again, then approve the request on the computer.",
            app.getString(R.string.home_needs_pairing_unpinned_body),
        )

        store.clearAll()
        manager.reloadHosts()
    }
}
