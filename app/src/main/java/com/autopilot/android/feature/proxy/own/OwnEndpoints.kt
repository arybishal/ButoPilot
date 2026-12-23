package com.autopilot.android.feature.proxy.own

import android.content.Context
import com.autopilot.android.core.security.ProxyCredentialEncryptor
import com.autopilot.android.domain.model.proxy.ProxyConfiguration
import com.autopilot.android.domain.model.proxy.ProxyCredentials
import com.autopilot.android.domain.model.proxy.ProxyProtocol
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/**
 * Bring-your-own endpoints for the VPN section's Residential / My VPN tabs.
 *
 * These are deliberately stored apart from the free-proxy pool (separate
 * encrypted preferences file, never touched by ProxyMaintenanceManager), so
 * auto-fetch / auto-delete / rotation of public proxies can never delete,
 * override, or silently replace an endpoint the user added themselves.
 * Nothing here sources public proxy lists.
 */
data class OwnResidentialProxy(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val protocol: String = ProxyProtocol.HTTP.name,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
    val country: String = "",
    val stickySession: Boolean = true,
    val lastStatus: String = "",
    val lastLatencyMs: Long? = null,
    val lastExitIp: String? = null,
    val lastExitCountry: String? = null,
    val lastCheckedAt: Long? = null,
    val lastError: String? = null
) {
    fun toProxyConfiguration(): ProxyConfiguration = ProxyConfiguration(
        id = id,
        name = label,
        protocol = ProxyProtocol.fromString(protocol),
        host = host,
        port = port,
        credentials = if (username.isBlank() && password.isBlank()) null
        else ProxyCredentials(username.ifBlank { null }, password.ifBlank { null }),
        region = country.ifBlank { null },
        notes = "Own residential proxy",
        sourceId = OWN_SOURCE_ID
    )

    companion object {
        const val OWN_SOURCE_ID = "own-residential"
    }
}

enum class OwnVpnType(val displayName: String) {
    OPENVPN("OpenVPN"),
    WIREGUARD("WireGuard")
}

data class OwnVpnConfig(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val type: String,
    val endpointHost: String,
    val endpointPort: Int,
    val endpointProtocol: String,
    /** Full config text. Only ever persisted inside the encrypted store below. */
    val configText: String,
    val importedAt: Long = System.currentTimeMillis(),
    val lastPingMs: Long? = null,
    val lastPingAt: Long? = null,
    val lastPingError: String? = null
)

fun validateOwnResidentialProxy(
    label: String,
    host: String,
    portText: String
): String? {
    if (label.isBlank()) return "Give this proxy a label."
    val cleanHost = host.trim()
    if (cleanHost.isBlank()) return "Enter the proxy host from your provider or home exit."
    if (cleanHost.contains(' ') || cleanHost.contains("://")) {
        return "Host should be a hostname or IP only, without scheme or spaces."
    }
    val port = portText.trim().toIntOrNull() ?: return "Port must be a number."
    if (port !in 1..65535) return "Port must be between 1 and 65535."
    return null
}

object VpnConfigParser {

    const val MAX_CONFIG_BYTES = 256 * 1024

    data class Parsed(
        val type: OwnVpnType,
        val endpointHost: String,
        val endpointPort: Int,
        val endpointProtocol: String
    )

    /**
     * Parses and validates a user-supplied .ovpn / .conf file. Throws
     * [IllegalArgumentException] with a user-readable reason when invalid.
     * This only validates structure; it does not connect a tunnel.
     */
    fun parse(fileName: String, text: String): Parsed {
        require(text.isNotBlank()) { "That file is empty." }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) {
            "Config file is too large (max 256 KB)."
        }
        val lowerName = fileName.lowercase()
        return when {
            lowerName.endsWith(".ovpn") -> parseOpenVpn(text)
            lowerName.endsWith(".conf") -> parseWireGuard(text)
            text.contains("[Interface]") && text.contains("[Peer]") -> parseWireGuard(text)
            text.lineSequence().any { it.trim().startsWith("remote ") } -> parseOpenVpn(text)
            else -> throw IllegalArgumentException(
                "Unrecognised file. Choose an OpenVPN .ovpn or WireGuard .conf config."
            )
        }
    }

    private fun parseWireGuard(text: String): Parsed {
        var section = ""
        var hasPrivateKey = false
        var hasPublicKey = false
        var endpoint: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.trim('[', ']').trim().lowercase()
                continue
            }
            val key = line.substringBefore('=').trim().lowercase()
            val value = line.substringAfter('=', "").trim()
            when {
                section == "interface" && key == "privatekey" && value.isNotBlank() ->
                    hasPrivateKey = true
                section == "peer" && key == "publickey" && value.isNotBlank() ->
                    hasPublicKey = true
                section == "peer" && key == "endpoint" && value.isNotBlank() ->
                    endpoint = value
            }
        }
        require(hasPrivateKey) { "WireGuard config is missing [Interface] PrivateKey." }
        require(hasPublicKey) { "WireGuard config is missing [Peer] PublicKey." }
        val ep = endpoint ?: throw IllegalArgumentException(
            "WireGuard config is missing [Peer] Endpoint."
        )
        val (host, port) = splitHostPort(ep, defaultPort = 51820)
        return Parsed(OwnVpnType.WIREGUARD, host, port, "udp")
    }

    private fun parseOpenVpn(text: String): Parsed {
        var remoteHost: String? = null
        var remotePort = 1194
        var proto = "udp"
        var hasClientOrDev = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0].lowercase()) {
                "client", "dev" -> hasClientOrDev = true
                "proto" -> if (parts.size > 1) proto = parts[1].lowercase()
                "remote" -> if (parts.size > 1 && remoteHost == null) {
                    remoteHost = parts[1]
                    parts.getOrNull(2)?.toIntOrNull()?.let { remotePort = it }
                    parts.getOrNull(3)?.let { proto = it.lowercase() }
                }
            }
        }
        require(hasClientOrDev) { "OpenVPN config is missing a client/dev directive." }
        val host = remoteHost ?: throw IllegalArgumentException(
            "OpenVPN config is missing a remote server line."
        )
        require(remotePort in 1..65535) { "OpenVPN remote port is invalid." }
        return Parsed(OwnVpnType.OPENVPN, host, remotePort, proto)
    }

    private fun splitHostPort(endpoint: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = endpoint.trim()
        // IPv6 literal: [::1]:51820
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            require(close > 1) { "Endpoint host is invalid." }
            val host = trimmed.substring(1, close)
            val port = trimmed.substring(close + 1).removePrefix(":").toIntOrNull() ?: defaultPort
            require(port in 1..65535) { "Endpoint port is invalid." }
            return host to port
        }
        val idx = trimmed.lastIndexOf(':')
        if (idx <= 0) return trimmed to defaultPort
        val host = trimmed.substring(0, idx)
        val port = trimmed.substring(idx + 1).toIntOrNull()
            ?: throw IllegalArgumentException("Endpoint port is invalid.")
        require(port in 1..65535) { "Endpoint port is invalid." }
        return host to port
    }
}

/**
 * Encrypted on-device store for the user's own endpoints. The whole JSON
 * payload (including proxy passwords and VPN private keys inside configs)
 * is encrypted with the existing KeyStore-backed [ProxyCredentialEncryptor];
 * plaintext is never written to preferences.
 */
class OwnEndpointStore(
    context: Context,
    private val encryptor: ProxyCredentialEncryptor = ProxyCredentialEncryptor()
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    fun loadResidential(): List<OwnResidentialProxy> =
        decryptList(KEY_RESIDENTIAL, object : TypeToken<List<OwnResidentialProxy>>() {}.type)

    fun saveResidential(list: List<OwnResidentialProxy>) =
        encryptList(KEY_RESIDENTIAL, list)

    fun loadVpnConfigs(): List<OwnVpnConfig> =
        decryptList(KEY_VPN, object : TypeToken<List<OwnVpnConfig>>() {}.type)

    fun saveVpnConfigs(list: List<OwnVpnConfig>) =
        encryptList(KEY_VPN, list)

    var selectedResidentialId: String?
        get() = prefs.getString(KEY_SELECTED_RESIDENTIAL, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_SELECTED_RESIDENTIAL)
                else putString(KEY_SELECTED_RESIDENTIAL, value)
            }.apply()
        }

    private fun <T> decryptList(key: String, type: java.lang.reflect.Type): List<T> {
        val cipher = prefs.getString("$key.cipher", null) ?: return emptyList()
        val iv = prefs.getString("$key.iv", null) ?: return emptyList()
        val json = encryptor.decrypt(cipher, iv) ?: return emptyList()
        return try {
            gson.fromJson<List<T>>(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun encryptList(key: String, list: List<*>) {
        if (list.isEmpty()) {
            prefs.edit().remove("$key.cipher").remove("$key.iv").apply()
            return
        }
        val payload = encryptor.encrypt(gson.toJson(list))
            ?: throw IllegalStateException("Could not encrypt your endpoint before saving.")
        prefs.edit()
            .putString("$key.cipher", payload.ciphertextBase64)
            .putString("$key.iv", payload.ivBase64)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "own_endpoints_encrypted"
        private const val KEY_RESIDENTIAL = "residential"
        private const val KEY_VPN = "vpn_configs"
        private const val KEY_SELECTED_RESIDENTIAL = "selected_residential_id"
    }
}

/**
 * TCP reachability + latency for the user's own VPN endpoint. This proves
 * only that the endpoint answers a TCP connection; for UDP tunnels
 * (WireGuard, most OpenVPN) it does not prove the tunnel itself works.
 */
suspend fun pingOwnEndpoint(host: String, port: Int, timeoutMs: Int = 5000): Long =
    withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        }
        System.currentTimeMillis() - start
    }
