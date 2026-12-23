package com.autopilot.android.ui.screen

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.autopilot.android.domain.model.proxy.ProxyHealthStatus
import com.autopilot.android.domain.model.proxy.ProxyProtocol
import com.autopilot.android.feature.proxy.ProxyHealthChecker
import com.autopilot.android.feature.proxy.own.OwnEndpointStore
import com.autopilot.android.feature.proxy.own.OwnResidentialProxy
import com.autopilot.android.feature.proxy.own.OwnVpnConfig
import com.autopilot.android.feature.proxy.own.VpnConfigParser
import com.autopilot.android.feature.proxy.own.pingOwnEndpoint
import com.autopilot.android.feature.proxy.own.validateOwnResidentialProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val OwnCardBorder = Color(0xFFE2E8F0)
private val OwnMutedText = Color(0xFF64748B)
private val OwnBodyText = Color(0xFF334155)

private fun formatCheckedAt(epochMs: Long?): String {
    if (epochMs == null) return "Not checked yet"
    val fmt = SimpleDateFormat("dd MMM, HH:mm", Locale.ENGLISH)
    return "Checked ${fmt.format(Date(epochMs))}"
}

/**
 * Residential tab: bring-your-own residential proxy only (provider gateway
 * or the user's own home exit). No public proxy lists are sourced here.
 */
@Composable
fun ResidentialProxyTab(
    healthChecker: ProxyHealthChecker,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val store = remember { OwnEndpointStore(context) }
    val scope = rememberCoroutineScope()

    var proxies by remember { mutableStateOf(store.loadResidential()) }
    var selectedId by remember { mutableStateOf(store.selectedResidentialId) }
    var showForm by remember { mutableStateOf(false) }
    var checkingId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    var label by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf(ProxyProtocol.HTTP) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var country by remember { mutableStateOf("") }
    var sticky by remember { mutableStateOf(true) }

    fun persist(updated: List<OwnResidentialProxy>) {
        proxies = updated
        try {
            store.saveResidential(updated)
        } catch (e: Exception) {
            message = e.message ?: "Could not save securely."
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Your own residential proxy",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = Color.Black
            )
            Text(
                text = "Add a residential proxy you own: a provider gateway or your own home exit. " +
                    "It is stored encrypted on this device, kept separate from the free pool, and " +
                    "auto-maintenance never deletes or replaces it. Refresh checks only your endpoints. " +
                    "A check proves it connects and shows the exit IP; it cannot promise a site will not flag it.",
                fontSize = 13.sp,
                color = OwnBodyText,
                lineHeight = 18.sp
            )
            message?.let {
                Spacer(modifier = Modifier.height(6.dp))
                Text(it, fontSize = 13.sp, color = Color.Black, fontWeight = FontWeight.Medium)
            }
        }

        if (proxies.isEmpty() && !showForm) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF8FAFC)),
                    border = BorderStroke(1.dp, OwnCardBorder),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "No residential proxy added yet",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black
                        )
                        Text(
                            "Add your own to get started. There are no built-in or public residential proxies here.",
                            fontSize = 13.sp,
                            color = OwnMutedText
                        )
                    }
                }
            }
        }

        items(proxies, key = { it.id }) { proxy ->
            val isSelected = selectedId == proxy.id
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(if (isSelected) 2.dp else 1.dp, if (isSelected) Color.Black else OwnCardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(proxy.label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        if (isSelected) {
                            Text("Chosen", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        }
                    }
                    Text(
                        "${proxy.protocol}  ${proxy.host}:${proxy.port}" +
                            if (proxy.country.isNotBlank()) "  -  ${proxy.country}" else "",
                        fontSize = 13.sp,
                        color = OwnBodyText
                    )
                    Text(
                        if (proxy.stickySession) "Sticky session: keep the same exit IP for a session (provider must support it)"
                        else "Sticky session: off",
                        fontSize = 12.sp,
                        color = OwnMutedText
                    )
                    Text(
                        when {
                            checkingId == proxy.id -> "Checking..."
                            proxy.lastStatus.isBlank() -> formatCheckedAt(proxy.lastCheckedAt)
                            else -> buildString {
                                append(proxy.lastStatus)
                                proxy.lastLatencyMs?.let { append("  -  ${it} ms") }
                                proxy.lastExitCountry?.let { append("  -  exit $it") }
                                proxy.lastExitIp?.let { append(" ($it)") }
                                append("\n")
                                append(formatCheckedAt(proxy.lastCheckedAt))
                                proxy.lastError?.let { append("\n$it") }
                            }
                        },
                        fontSize = 12.sp,
                        color = OwnMutedText
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                checkingId = proxy.id
                                message = null
                                scope.launch {
                                    val result = healthChecker.checkHealth(proxy.toProxyConfiguration())
                                    val statusText = when (result.status) {
                                        ProxyHealthStatus.HEALTHY -> "Connects"
                                        ProxyHealthStatus.AUTH_FAILURE -> "Auth failed - check username/password"
                                        ProxyHealthStatus.TIMEOUT -> "Timed out"
                                        else -> "Does not connect"
                                    }
                                    persist(
                                        proxies.map {
                                            if (it.id == proxy.id) it.copy(
                                                lastStatus = statusText,
                                                lastLatencyMs = result.latencyMs,
                                                lastExitIp = result.exitIp,
                                                lastExitCountry = result.exitCountry,
                                                lastCheckedAt = result.timestamp,
                                                lastError = result.errorMessage
                                            ) else it
                                        }
                                    )
                                    checkingId = null
                                }
                            },
                            enabled = checkingId == null
                        ) {
                            if (checkingId == proxy.id) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
                                Spacer(modifier = Modifier.size(6.dp))
                            }
                            Text("Refresh check", fontSize = 12.sp)
                        }
                        if (!isSelected) {
                            TextButton(onClick = {
                                selectedId = proxy.id
                                store.selectedResidentialId = proxy.id
                            }) { Text("Choose", fontSize = 12.sp) }
                        }
                        TextButton(onClick = {
                            if (selectedId == proxy.id) {
                                selectedId = null
                                store.selectedResidentialId = null
                            }
                            persist(proxies.filterNot { it.id == proxy.id })
                        }) { Text("Delete", fontSize = 12.sp) }
                    }
                }
            }
        }

        item {
            if (!showForm) {
                Button(
                    onClick = { showForm = true; message = null },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White)
                ) {
                    Text("Add my residential proxy", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            } else {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, OwnCardBorder),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Add your own residential proxy", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        OutlinedTextField(
                            value = label, onValueChange = { label = it },
                            label = { Text("Label") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ProxyProtocol.entries.forEach { option ->
                                FilterChip(
                                    selected = protocol == option,
                                    onClick = { protocol = option },
                                    label = { Text(option.displayName, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Color(0xFFE9E4F5),
                                        selectedLabelColor = Color(0xFF5B21B6)
                                    )
                                )
                            }
                        }
                        OutlinedTextField(
                            value = host, onValueChange = { host = it },
                            label = { Text("Host (gateway or home exit)") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = port, onValueChange = { port = it.filter { c -> c.isDigit() } },
                            label = { Text("Port") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = username, onValueChange = { username = it },
                            label = { Text("Username (if your provider gave one)") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password, onValueChange = { password = it },
                            label = { Text("Password") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = country, onValueChange = { country = it },
                            label = { Text("Country label (optional)") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Sticky session", fontSize = 13.sp, color = OwnBodyText)
                                Text(
                                    "Ask the provider to keep one exit IP per session. Put any session id your provider requires in the username.",
                                    fontSize = 11.sp, color = OwnMutedText
                                )
                            }
                            Switch(
                                checked = sticky,
                                onCheckedChange = { sticky = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = Color(0xFFFFC400),
                                    checkedBorderColor = Color(0xFFFFC400)
                                )
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val error = validateOwnResidentialProxy(label, host, port)
                                    if (error != null) {
                                        message = error
                                    } else {
                                        val entry = OwnResidentialProxy(
                                            label = label.trim(),
                                            protocol = protocol.name,
                                            host = host.trim(),
                                            port = port.trim().toInt(),
                                            username = username.trim(),
                                            password = password,
                                            country = country.trim(),
                                            stickySession = sticky
                                        )
                                        persist(proxies + entry)
                                        if (selectedId == null) {
                                            selectedId = entry.id
                                            store.selectedResidentialId = entry.id
                                        }
                                        label = ""; host = ""; port = ""
                                        username = ""; password = ""; country = ""
                                        showForm = false
                                        message = "Saved encrypted on this device. Tap Refresh check to test it."
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White)
                            ) { Text("Save", fontWeight = FontWeight.Bold, fontSize = 13.sp) }
                            TextButton(onClick = { showForm = false }) { Text("Cancel", fontSize = 13.sp) }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

/**
 * My VPN tab: import the user's own OpenVPN / WireGuard config.
 * Import, validation, encrypted storage and endpoint ping are real.
 * A live tunnel is NOT in this build, and the UI says so plainly.
 */
@Composable
fun MyVpnTab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { OwnEndpointStore(context) }
    val scope = rememberCoroutineScope()

    var configs by remember { mutableStateOf(store.loadVpnConfigs()) }
    var pingingId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun persist(updated: List<OwnVpnConfig>) {
        configs = updated
        try {
            store.saveVpnConfigs(updated)
        } catch (e: Exception) {
            message = e.message ?: "Could not save securely."
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val (fileName, text) = withContext(Dispatchers.IO) {
                    var name = "config"
                    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && cursor.moveToFirst()) {
                            cursor.getString(idx)?.let { name = it }
                        }
                    }
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("Could not read that file.")
                    require(bytes.size <= VpnConfigParser.MAX_CONFIG_BYTES) {
                        "Config file is too large (max 256 KB)."
                    }
                    name to bytes.toString(Charsets.UTF_8)
                }
                val parsed = VpnConfigParser.parse(fileName, text)
                val entry = OwnVpnConfig(
                    label = fileName.substringBeforeLast('.').ifBlank { parsed.type.displayName },
                    type = parsed.type.name,
                    endpointHost = parsed.endpointHost,
                    endpointPort = parsed.endpointPort,
                    endpointProtocol = parsed.endpointProtocol,
                    configText = text
                )
                persist(configs + entry)
                message = "Imported ${parsed.type.displayName} config for ${parsed.endpointHost}:${parsed.endpointPort}. " +
                    "Stored encrypted on this device."
            } catch (e: Exception) {
                message = e.message ?: "Could not import that config."
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "My VPN (your own server)",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = Color.Black
            )
            Text(
                text = "Import your own OpenVPN (.ovpn) or WireGuard (.conf) config, for example your home " +
                    "exit node. The config is validated and stored encrypted on this device. " +
                    "Tunnel connection is not in this build yet, so there is no connect button that pretends to work. " +
                    "Refresh only checks whether your endpoint answers, and how fast.",
                fontSize = 13.sp,
                color = OwnBodyText,
                lineHeight = 18.sp
            )
            message?.let {
                Spacer(modifier = Modifier.height(6.dp))
                Text(it, fontSize = 13.sp, color = Color.Black, fontWeight = FontWeight.Medium)
            }
        }

        if (configs.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF8FAFC)),
                    border = BorderStroke(1.dp, OwnCardBorder),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "No VPN config imported yet",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black
                        )
                        Text(
                            "Import a config from your own server or home exit node to get started.",
                            fontSize = 13.sp,
                            color = OwnMutedText
                        )
                    }
                }
            }
        }

        items(configs, key = { it.id }) { config ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = BorderStroke(1.dp, OwnCardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(config.label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                    Text(
                        "${config.type}  -  ${config.endpointHost}:${config.endpointPort}/${config.endpointProtocol}",
                        fontSize = 13.sp,
                        color = OwnBodyText
                    )
                    Text(
                        "Tunnel: not connected (connection not in this build)",
                        fontSize = 12.sp,
                        color = OwnMutedText
                    )
                    Text(
                        when {
                            pingingId == config.id -> "Checking endpoint..."
                            config.lastPingAt == null -> "Endpoint not checked yet"
                            config.lastPingMs != null ->
                                "Endpoint answered in ${config.lastPingMs} ms (TCP check only)\n${formatCheckedAt(config.lastPingAt)}"
                            else -> "Endpoint did not answer: ${config.lastPingError ?: "unknown"}\n${formatCheckedAt(config.lastPingAt)}"
                        },
                        fontSize = 12.sp,
                        color = OwnMutedText
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                pingingId = config.id
                                message = null
                                scope.launch {
                                    val updated = try {
                                        val ms = pingOwnEndpoint(config.endpointHost, config.endpointPort)
                                        config.copy(
                                            lastPingMs = ms,
                                            lastPingAt = System.currentTimeMillis(),
                                            lastPingError = null
                                        )
                                    } catch (e: Exception) {
                                        config.copy(
                                            lastPingMs = null,
                                            lastPingAt = System.currentTimeMillis(),
                                            lastPingError = e.message ?: "No answer"
                                        )
                                    }
                                    persist(configs.map { if (it.id == config.id) updated else it })
                                    pingingId = null
                                }
                            },
                            enabled = pingingId == null
                        ) {
                            if (pingingId == config.id) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
                                Spacer(modifier = Modifier.size(6.dp))
                            }
                            Text("Refresh check", fontSize = 12.sp)
                        }
                        TextButton(onClick = {
                            persist(configs.filterNot { it.id == config.id })
                        }) { Text("Delete", fontSize = 12.sp) }
                    }
                }
            }
        }

        item {
            Button(
                onClick = { picker.launch(arrayOf("*/*")) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB), contentColor = Color.White)
            ) {
                Text("Import my .ovpn / .conf config", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
