package com.vindroid.skipads.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vindroid.skipads.R
import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.MatchResult
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.ui.theme.AmberWarn
import com.vindroid.skipads.ui.theme.CoralAlert
import com.vindroid.skipads.ui.theme.CyanShizuku
import com.vindroid.skipads.ui.theme.EmeraldPulse
import com.vindroid.skipads.ui.theme.JetBrainsMonoFamily
import com.vindroid.skipads.ui.theme.SlateBorder

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FiltersScreen(
    customFilters: List<ParsedFilterRule>,
    testResult: MatchResult?,
    onAddFilter: (String) -> Unit,
    onRemoveFilter: (String) -> Unit,
    onImportFilterList: () -> Unit,
    onImportFromUrl: (String) -> Unit,
    dnsRunning: Boolean,
    dnsRuleCount: Int,
    dnsQueries: Int,
    dnsBlocked: Int,
    dnsRecent: List<String>,
    dnsError: String?,
    onToggleDns: (Boolean) -> Unit,
    onLoadStarterPack: () -> Unit,
    onTestRule: (String, String) -> Unit,
    modifier: Modifier = Modifier
) {
    var ruleInput by rememberSaveable { mutableStateOf("") }
    var testText by rememberSaveable { mutableStateOf("Patrocinado") }
    var testPackage by rememberSaveable { mutableStateOf("com.instagram.android") }
    var urlInput by rememberSaveable { mutableStateOf("") }

    val quickTemplates = listOf(
        "Regex" to "/(patrocinado|sponsored)/i\$action=scroll",
        "YouTube" to "/(skip\\s+ad|saltar)/i\$app=com.google.android.youtube,action=click",
        "Excepción @@" to "@@/saltar\\s+intro/i",
        "Dominio" to "||ads.example.com^"
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = stringResource(R.string.filters_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = stringResource(R.string.filters_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Import & starter pack actions
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onImportFilterList,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("import_filter_list_button"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.UploadFile,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.filters_import),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                FilledTonalButton(
                    onClick = onLoadStarterPack,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("load_starter_pack_button"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.filters_load_pack),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Local DNS filter (VpnService): enforces ||domain^, hosts lines and $dns / dotted regex rules
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SlateBorder)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = CyanShizuku,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Filtro DNS local (VPN)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = dnsRunning,
                            onCheckedChange = onToggleDns,
                            modifier = Modifier.testTag("dns_filter_switch")
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (dnsRunning) {
                            "Activo: $dnsRuleCount reglas de dominio/regex, $dnsQueries consultas, $dnsBlocked bloqueadas."
                        } else {
                            "Apagado. Bloquea dominios de tus listas (||dominio^, hosts, regex con \\. o \$dns) respondiendo NXDOMAIN. Solo el DNS pasa por la VPN."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (dnsError != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = dnsError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (dnsRecent.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = dnsRecent.take(8).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Desactiva «DNS privado» en Ajustes del sistema, o Android lo usará en lugar de este filtro.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Import advanced regex/AdGuard blocklist from a URL (e.g. a GitHub raw file)
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SlateBorder)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Link,
                            contentDescription = null,
                            tint = CyanShizuku,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Importar lista avanzada desde URL",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("filter_url_input"),
                        label = { Text("URL https:// (raw.githubusercontent.com/...)") },
                        placeholder = { Text("https://raw.githubusercontent.com/usuario/repo/main/lista.txt") },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFamily),
                        singleLine = true,
                        trailingIcon = {
                            if (urlInput.isNotEmpty()) {
                                IconButton(onClick = { urlInput = "" }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Limpiar campo"
                                    )
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (urlInput.isNotBlank()) {
                                onImportFromUrl(urlInput.trim())
                                urlInput = ""
                            }
                        },
                        enabled = urlInput.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_url_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.UploadFile,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Importar desde URL")
                    }
                }
            }
        }

        // Add custom rule card
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SlateBorder)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    OutlinedTextField(
                        value = ruleInput,
                        onValueChange = { ruleInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("filter_rule_input"),
                        label = { Text("Nueva regla AdGuard / Regex") },
                        placeholder = { Text(stringResource(R.string.filters_add_hint)) },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFamily),
                        singleLine = true,
                        trailingIcon = {
                            if (ruleInput.isNotEmpty()) {
                                IconButton(onClick = { ruleInput = "" }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Limpiar campo"
                                    )
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        quickTemplates.forEach { (label, template) ->
                            Surface(
                                modifier = Modifier
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { ruleInput = template },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "+ $label",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = CyanShizuku
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (ruleInput.isNotBlank()) {
                                onAddFilter(ruleInput)
                                ruleInput = ""
                            }
                        },
                        enabled = ruleInput.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("add_filter_rule_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = stringResource(R.string.filters_add_button))
                    }
                }
            }
        }

        // Live Regex / Filter Tester
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, CyanShizuku.copy(alpha = 0.3f))
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Science,
                            contentDescription = null,
                            tint = CyanShizuku,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.filters_tester_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = testText,
                        onValueChange = { testText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tester_text_input"),
                        label = { Text(stringResource(R.string.filters_tester_text_hint)) },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = testPackage,
                        onValueChange = { testPackage = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tester_package_input"),
                        label = { Text(stringResource(R.string.filters_tester_pkg_hint)) },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFamily),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    FilledTonalButton(
                        onClick = { onTestRule(testText, testPackage) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("run_rule_test_button")
                    ) {
                        Text("Probar coincidencia")
                    }
                    if (testResult != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val resultColor = when {
                            testResult.matched -> EmeraldPulse
                            testResult.blockedByException -> AmberWarn
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = resultColor.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, resultColor.copy(alpha = 0.35f))
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = if (testResult.matched) Icons.Rounded.CheckCircle else Icons.Rounded.FilterList,
                                        contentDescription = null,
                                        tint = resultColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = when {
                                            testResult.matched -> "Coincide · ${testResult.action.label} (${testResult.elapsedMicros} µs)"
                                            testResult.blockedByException -> "Permitido por excepción @@ (${testResult.elapsedMicros} µs)"
                                            else -> "Sin coincidencia (${testResult.elapsedMicros} µs)"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        color = resultColor
                                    )
                                }
                                if (testResult.ruleLabel.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "${testResult.source}: ${testResult.ruleLabel}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Loaded filter rules header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Reglas cargadas (${customFilters.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "ReDoS-safe",
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldPulse
                )
            }
        }

        if (customFilters.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, SlateBorder)
                ) {
                    Text(
                        text = stringResource(R.string.filters_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        } else {
            items(customFilters, key = { it.raw }) { rule ->
                val typeColor = when (rule.type) {
                    FilterRuleType.REGEX -> AmberWarn
                    FilterRuleType.EXCEPTION -> CyanShizuku
                    FilterRuleType.NETWORK_DOMAIN -> MaterialTheme.colorScheme.onSurfaceVariant
                    FilterRuleType.INVALID -> CoralAlert
                    else -> EmeraldPulse
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, SlateBorder)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = typeColor.copy(alpha = 0.16f)
                                ) {
                                    Text(
                                        text = rule.type.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = typeColor,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (rule.isActiveUiRule) {
                                    Text(
                                        text = rule.action.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = rule.raw,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (rule.type == FilterRuleType.NETWORK_DOMAIN) {
                                Text(
                                    text = "Solo referencia DNS (requiere Private DNS o VPN para bloqueo de red)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AmberWarn
                                )
                            }
                        }
                        IconButton(onClick = { onRemoveFilter(rule.raw) }) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "Eliminar regla",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}
