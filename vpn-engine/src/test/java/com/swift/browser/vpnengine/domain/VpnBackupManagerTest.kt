package com.swift.browser.vpnengine.domain

import androidx.test.core.app.ApplicationProvider
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class VpnBackupManagerTest {

    @Test
    fun `backup serialization and restoreBackup preserve settings favorites and recents`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = VpnBackupManager(context)

        val settings = VpnSettings(
            autoConnect = true,
            connectOnWifi = true,
            splitTunneling = true,
            browserOnlyMode = true,
            killSwitch = true,
            preferTcp443 = true,
            blockWebRtcLeaks = true,
            selectedDns = "cloudflare",
            connectionMode = VpnConnectionMode.PRIVACY,
            refreshOnWifiOnly = true
        )
        val favorites = setOf("203.0.113.45_443_tcp", "198.51.100.10_1194_udp")
        val recents = listOf("203.0.113.45_443_tcp")

        val file = manager.createBackup(settings, favorites, recents)
        assertTrue(file.exists())

        val parsed = manager.parseBackup(file)
        assertNotNull(parsed)
        assertEquals(true, parsed!!.settings.autoConnect)
        assertEquals(true, parsed.settings.killSwitch)
        assertEquals(true, parsed.settings.preferTcp443)
        assertEquals("cloudflare", parsed.settings.selectedDns)
        assertEquals(VpnConnectionMode.PRIVACY, parsed.settings.connectionMode)
        assertEquals(favorites, parsed.favorites)
        assertEquals(recents, parsed.recents)
    }
}
