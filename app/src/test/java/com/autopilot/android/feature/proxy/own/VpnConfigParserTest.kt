package com.autopilot.android.feature.proxy.own

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnConfigParserTest {

    @Test
    fun `parses wireguard config endpoint`() {
        val parsed = VpnConfigParser.parse(
            "home.conf",
            """
            [Interface]
            PrivateKey = abc123=
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = def456=
            Endpoint = home.example.com:51820
            AllowedIPs = 0.0.0.0/0
            """.trimIndent()
        )
        assertEquals(OwnVpnType.WIREGUARD, parsed.type)
        assertEquals("home.example.com", parsed.endpointHost)
        assertEquals(51820, parsed.endpointPort)
        assertEquals("udp", parsed.endpointProtocol)
    }

    @Test
    fun `parses openvpn config remote`() {
        val parsed = VpnConfigParser.parse(
            "home.ovpn",
            """
            client
            dev tun
            proto udp
            remote vpn.example.com 1194
            """.trimIndent()
        )
        assertEquals(OwnVpnType.OPENVPN, parsed.type)
        assertEquals("vpn.example.com", parsed.endpointHost)
        assertEquals(1194, parsed.endpointPort)
    }

    @Test
    fun `rejects wireguard config without endpoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigParser.parse(
                "bad.conf",
                "[Interface]\nPrivateKey = abc=\n[Peer]\nPublicKey = def=\n"
            )
        }
    }

    @Test
    fun `rejects unrecognised file`() {
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigParser.parse("notes.txt", "hello world")
        }
    }

    @Test
    fun `validates own residential proxy fields`() {
        assertNull(validateOwnResidentialProxy("Home", "gw.example.com", "8080"))
        assertNotNull(validateOwnResidentialProxy("", "gw.example.com", "8080"))
        assertNotNull(validateOwnResidentialProxy("Home", "https://gw.example.com", "8080"))
        assertNotNull(validateOwnResidentialProxy("Home", "gw.example.com", "99999"))
        assertNotNull(validateOwnResidentialProxy("Home", "gw.example.com", "abc"))
    }
}
