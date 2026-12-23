package com.autopilot.android.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.autopilot.android.feature.proxy.AutomaticProxyGenerator

/** Country dropdown for the Select Country proxy mode. */
@Composable
fun ProxyCountryPicker(
    selectedCountryCode: String,
    onCountrySelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val countries = AutomaticProxyGenerator.SUPPORTED_COUNTRIES
    val selected = countries.firstOrNull { it.code == selectedCountryCode }

    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = selected?.let { "${it.name} (${it.code})" } ?: "Select Country",
                fontSize = 12.sp
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 320.dp)
        ) {
            countries.forEach { country ->
                DropdownMenuItem(
                    text = { Text("${country.name} (${country.code})", fontSize = 12.sp) },
                    onClick = {
                        onCountrySelected(country.code)
                        expanded = false
                    }
                )
            }
        }
    }
}
