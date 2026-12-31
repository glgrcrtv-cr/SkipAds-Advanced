package com.vindroid.skipads.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material3.TextButton
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import com.vindroid.skipads.data.engine.AdMemory
import com.vindroid.skipads.data.engine.CloseLog
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vindroid.skipads.R
import com.vindroid.skipads.data.model.EngineSettings
import com.vindroid.skipads.ui.theme.CoralAlert
import com.vindroid.skipads.ui.theme.CyanShizuku
import com.vindroid.skipads.ui.theme.EmeraldPulse
import com.vindroid.skipads.ui.theme.SlateBorder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun SettingsScreen(
    settings: EngineSettings,
    onUpdateSettings: ((EngineSettings) -> EngineSettings) -> Unit,
    onClearLogs: () -> Unit,
    onClearFilters: () -> Unit,
    onResetSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = stringResource(R.string.settings_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Performance & Gesture sliders
        item {
            val logLines by CloseLog.lines.collectAsState()
            val context = LocalContext.current
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Registro del cierre de anuncios",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Muestra solo la secuencia de toques. El panel flotante lo dibuja sobre la app y no bloquea toques.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.closeLogOverlay,
                        onCheckedChange = { enabled -> onUpdateSettings { it.copy(closeLogOverlay = enabled) } },
                        modifier = Modifier.testTag("toggle_close_log_overlay"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = EmeraldPulse
                        )
                    )
                }
                Text(
                    text = if (logLines.isEmpty()) "Sin eventos todavía." else logLines.takeLast(60).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .verticalScroll(rememberScrollState())
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("skipads-close-log", CloseLog.text()))
                    }) { Text("Copiar") }
                    TextButton(onClick = { CloseLog.clear() }) { Text("Limpiar") }
                }
            }
        }

        item {
            val memorySize by AdMemory.size.collectAsState()
            val context = LocalContext.current
            AdMemory.init(context.applicationContext)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Memoria de anuncios cerrados ($memorySize)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Guarda cada anuncio saltado (cuenta, altura del post, tiempo). Se carga en RAM al iniciar el servicio y acelera la próxima vez que aparece.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("skipads-ad-memory", AdMemory.json()))
                    }) { Text("Copiar JSON") }
                    TextButton(onClick = { AdMemory.clear() }) { Text("Borrar") }
                }
            }
        }

        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SlateBorder)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            tint = EmeraldPulse,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "Respuesta y gestos",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    SettingSlider(
                        label = "Intervalo de escaneo",
                        valueText = "${settings.retryDelayMs} ms",
                        value = settings.retryDelayMs.toFloat(),
                        valueRange = 80f..500f,
                        onValueChange = { next ->
                            onUpdateSettings { it.copy(retryDelayMs = next.roundToLong()) }
                        }
                    )

                    SettingSlider(
                        label = "Reintentos por pantalla",
                        valueText = "${settings.maxRetries}",
                        value = settings.maxRetries.toFloat(),
                        valueRange = 2f..15f,
                        onValueChange = { next ->
                            onUpdateSettings { it.copy(maxRetries = next.roundToInt()) }
                        }
                    )

                    SettingSlider(
                        label = "Enfriamiento entre saltos",
                        valueText = "${settings.cooldownMs} ms",
                        value = settings.cooldownMs.toFloat(),
                        valueRange = 400f..3000f,
                        onValueChange = { next ->
                            onUpdateSettings { it.copy(cooldownMs = next.roundToLong()) }
                        }
                    )

                    SettingSlider(
                        label = "Duración del gesto",
                        valueText = "${settings.gestureDurationMs} ms",
                        value = settings.gestureDurationMs.toFloat(),
                        valueRange = 60f..300f,
                        onValueChange = { next ->
                            onUpdateSettings { it.copy(gestureDurationMs = next.roundToLong()) }
                        }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Efecto de desaparición del anuncio",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "El anuncio se pliega hacia arriba y desaparece mientras se cierra o se desliza exactamente su altura. Solo es visual.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.adCoverEnabled,
                            onCheckedChange = { enabled ->
                                onUpdateSettings { it.copy(adCoverEnabled = enabled) }
                            },
                            modifier = Modifier.testTag("toggle_ad_cover"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = EmeraldPulse
                            )
                        )
                    }

                    if (settings.adCoverEnabled) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            listOf(
                                "fold" to "Plegar hacia arriba",
                                "blur" to "Difuminar (blur)",
                                "shimmer" to "Esqueleto de carga (shimmer)",
                                "fade" to "Respiración suave",
                                "solid" to "Bloque liso"
                            ).forEach { (id, name) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onUpdateSettings { it.copy(adCoverEffect = id) } },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = settings.adCoverEffect == id,
                                        onClick = { onUpdateSettings { it.copy(adCoverEffect = id) } }
                                    )
                                    Text(
                                        text = name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Cerrar anuncio con secuencia de toques",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Abre el menú del anuncio y pulsa Ocultar anuncio / No es relevante. Si falla, desliza.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.closeSequenceEnabled,
                            onCheckedChange = { enabled ->
                                onUpdateSettings { it.copy(closeSequenceEnabled = enabled) }
                            },
                            modifier = Modifier.testTag("toggle_close_sequence"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = EmeraldPulse
                            )
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Deslizamiento inteligente en feeds",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Permite saltar tarjetas patrocinadas en Facebook, Instagram y Discover.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.scrollSwipeEnabled,
                            onCheckedChange = { enabled ->
                                onUpdateSettings { it.copy(scrollSwipeEnabled = enabled) }
                            },
                            modifier = Modifier.testTag("toggle_scroll_swipe"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = EmeraldPulse
                            )
                        )
                    }
                }
            }
        }

        // Maintenance actions
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, SlateBorder)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Mantenimiento",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FilledTonalButton(
                        onClick = onClearLogs,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("clear_logs_button")
                    ) {
                        Text(stringResource(R.string.settings_clear_logs))
                    }
                    FilledTonalButton(
                        onClick = onResetSettings,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("reset_settings_button")
                    ) {
                        Text(stringResource(R.string.settings_reset_all))
                    }
                    FilledTonalButton(
                        onClick = onClearFilters,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("clear_filters_button"),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = CoralAlert.copy(alpha = 0.16f),
                            contentColor = CoralAlert
                        )
                    ) {
                        Text(stringResource(R.string.settings_clear_filters))
                    }
                }
            }
        }

        // Honest technical architecture notes
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, CyanShizuku.copy(alpha = 0.3f))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = CyanShizuku,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Notas técnicas del motor",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = "• Shizuku: se usa la API Binder directa (IInputManager) en vez de subprocesos rish para minimizar latencia. Si Shizuku no está activo, se usa Accesibilidad automáticamente.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "• Kotlin vs Rust: este entorno cloud no compila NDK/Rust (.so), por lo que el motor de coincidencia y regex está optimizado en Kotlin puro con validación anti-ReDoS.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "• Reglas ||dominio^: el parser las reconoce y etiqueta como reglas de red; para bloquear tráfico DNS de dominios se requiere DNS privado o un servicio VPN local.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}

@Composable
private fun SettingSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = EmeraldPulse
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = EmeraldPulse,
                activeTrackColor = EmeraldPulse
            )
        )
    }
}
