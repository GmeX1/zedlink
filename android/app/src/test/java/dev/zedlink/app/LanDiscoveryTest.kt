package dev.zedlink.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LanDiscoveryTest {
    @Test fun acceptsLanAndHotspotInterfacesWithPrivateIpv4() {
        val lanIp = listOf(InetAddress.getByName("192.168.43.1"))
        val private10 = listOf(InetAddress.getByName("10.0.0.5"))
        assertTrue(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = true, isLoopback = false, addresses = lanIp))
        assertTrue(LanDiscovery.isLanOrHotspotInterface("ap0", isUp = true, isLoopback = false, addresses = lanIp))
        assertTrue(LanDiscovery.isLanOrHotspotInterface("swlan0", isUp = true, isLoopback = false, addresses = lanIp))
        assertTrue(LanDiscovery.isLanOrHotspotInterface("eth0", isUp = true, isLoopback = false, addresses = private10))
    }

    @Test fun rejectsVpnCellularDownLoopbackPublicAndIpv6Only() {
        val cgnat = listOf(InetAddress.getByName("100.101.23.36"))
        val lanIp = listOf(InetAddress.getByName("192.168.1.42"))
        val loopback = listOf(InetAddress.getByName("127.0.0.1"))
        val publicIp = listOf(InetAddress.getByName("8.8.8.8"))
        val ipv6Only = listOf(InetAddress.getByName("fe80::1"))

        assertFalse(LanDiscovery.isLanOrHotspotInterface("tun0", isUp = true, isLoopback = false, addresses = cgnat))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("rmnet_data0", isUp = true, isLoopback = false, addresses = cgnat))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("ccmni0", isUp = true, isLoopback = false, addresses = cgnat))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = false, isLoopback = false, addresses = lanIp))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = true, isLoopback = true, addresses = loopback))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = true, isLoopback = false, addresses = loopback))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = true, isLoopback = false, addresses = publicIp))
        assertFalse(LanDiscovery.isLanOrHotspotInterface("wlan0", isUp = true, isLoopback = false, addresses = ipv6Only))
    }
}
