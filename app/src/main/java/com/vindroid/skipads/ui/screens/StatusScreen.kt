package com.vindroid.skipads.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vindroid.skipads.R
import com.vindroid.skipads.data.model.AppPreset
import com.vindroid.skipads.data.model.EngineSettings
import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.data.model.ShizukuState
import com.vindroid.skipads.data.model.SkipAction
import com.vindroid.skipads.data.model.SkipEventLog
import com.vindroid.skipads.data.model.TouchEngineMode
import com.vindroid.skipads.ui.theme.AmberWarn
import com.vindroid.skipads.ui.theme.CyanShizuku
import com.vindroid.skipads.ui.theme.EmeraldPulse
import com.vindroid.skipads.ui.theme.SlateBorder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun StatusScreen(
    accessibilityEnabled: Boolean,
    serviceConnected: Boolean,
    shizukuState: ShizukuState,
    shizukuUid: Int?,
    settings: EngineSettings,
    presets: List<AppPreset>,
    customFilters: List<ParsedFilterRule>,
    totalSkips: Int,
    skipLogs: List<SkipEventLog>,
    onOpenAccessibilitySettings: () -> Unit,
    onAuthorizeShizuku: () -> Unit,
    onRefreshStates: () -> Unit,
    onSelectTouchMode: (TouchEngineMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeEngineLabel = when {
        settings.touchMode == TouchEngineMode.SHIZUKU && shizukuState == ShizukuState.READY -> "Shizuku Binder"
        settings.touchMode == TouchEngineMode.AUTO && shizukuState == ShizukuState.READY && accessibilityEnabled -> "Auto · Shizuku + A11y"
        accessibilityEnabled -> "Accesibilidad"
        else -> "En espera"
    }
    val regexCount = customFilters.count { it.type == FilterRuleType.REGEX } +
        presets.filter { it.enabled }.sumOf { it.regexPatterns.size }
    val activeRulesCount = customFilters.count { it.isActiveUiRule } +
        presets.filter { it.enabled }.sumOf { it.keywords.size }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.status_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.status_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRefreshStates,
                    modifier = Modifier.testTag("refresh_status_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.action_refresh),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Hero Shield Status Card
        item {
            val isActive = accessibilityEnabled || shizukuState == ShizukuState.READY
            val accent by animateColorAsState(
                targetValue = if (isActive) EmeraldPulse else AmberWarn,
                animationSpec = spring(stiffness = Spring.StiffnessLow),
                label = "hero_accent"
            )
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("hero_status_card"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(accent.copy(alpha = 0.16f), Color.Transparent),
                                center = Offset(140f, 120f),
                                radius = 480f
                            )
                        )
                        .padding(18.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Box(
                            modifier = Modifier.size(64.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                drawCircle(
                                    color = accent.copy(alpha = 0.14f),
                                    radius = size.minDimension / 2f
                                )
                                drawCircle(
                                    color = accent.copy(alpha = 0.45f),
                                    radius = size.minDimension / 2f - 2.dp.toPx(),
                                    style = Stroke(width = 1.5.dp.toPx())
                                )
                            }
                            Icon(
                                imageVector = if (isActive) Icons.Rounded.Shield else Icons.Rounded.WarningAmber,
                                contentDescription = if (isActive) "Motor activo" else "Permisos pendientes",
                                tint = accent,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isActive) {
                                    stringResource(R.string.status_engine_active)
                                } else {
                                    stringResource(R.string.status_engine_inactive)
                                },
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = activeEngineLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = accent
                            )
                            if (serviceConnected) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Servicio enlazado y monitoreando",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // Metrics row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    label = "Omisiones",
                    value = totalSkips.toString(),
                    accent = EmeraldPulse,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Reglas UI",
                    value = activeRulesCount.toString(),
                    accent = CyanShizuku,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Regex",
                    value = regexCount.toString(),
                    accent = AmberWarn,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Permission & Backend cards
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PermissionRowCard(
                    title = stringResource(R.string.status_accessibility),
                    subtitle = if (accessibilityEnabled) {
                        stringResource(R.string.status_accessibility_active)
                    } else {
                        stringResource(R.string.status_accessibility_inactive)
                    },
                    isReady = accessibilityEnabled,
                    accent = EmeraldPulse,
                    icon = Icons.Rounded.AccessibilityNew,
                    buttonText = stringResource(R.string.action_enable_accessibility),
                    buttonTag = "enable_accessibility_button",
                    onAction = onOpenAccessibilitySettings
                )
                val shizukuSubtitle = when (shizukuState) {
                    ShizukuState.READY -> buildString {
                        append(stringResource(R.string.status_shizuku_ready))
                        if (shizukuUid != null) append(" (UID $shizukuUid)")
                    }
                    ShizukuState.PERMISSION_REQUIRED -> stringResource(R.string.status_shizuku_need_perm)
                    ShizukuState.UNAVAILABLE -> stringResource(R.string.status_shizuku_unavailable)
                }
                PermissionRowCard(
                    title = stringResource(R.string.status_shizuku),
                    subtitle = shizukuSubtitle,
                    isReady = shizukuState == ShizukuState.READY,
                    accent = CyanShizuku,
                    icon = Icons.Rounded.Bolt,
                    buttonText = when (shizukuState) {
                        ShizukuState.READY -> "OK"
                        ShizukuState.PERMISSION_REQUIRED -> stringResource(R.string.action_authorize_shizuku)
                        ShizukuState.UNAVAILABLE -> "Verificar"
                    },
                    buttonTag = "authorize_shizuku_button",
                    onAction = {
                        if (shizukuState == ShizukuState.PERMISSION_REQUIRED) {
                            onAuthorizeShizuku()
                        } else {
                            onRefreshStates()
                        }
                    }
                )
            }
        }

        // Touch Engine Mode Selector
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
                            imageVector = Icons.Rounded.Memory,
                            contentDescription = null,
                            tint = CyanShizuku,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.touch_mode_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TouchEngineMode.entries.forEach { mode ->
                            val selected = settings.touchMode == mode
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectTouchMode(mode) }
                                    .testTag("touch_mode_${mode.id}"),
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) EmeraldPulse else Color.Transparent
                                )
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                    Text(
                                        text = mode.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) {
                                            EmeraldPulse
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = settings.touchMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Recent Activity header
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.recent_activity),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
        }

        if (skipLogs.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, SlateBorder)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FastForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp)
                        )
                        Text(
                            text = stringResource(R.string.recent_activity_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(skipLogs.take(15), key = { it.id }) { log ->
                SkipLogItem(log)
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, SlateBorder)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineMedium,
                color = accent
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PermissionRowCard(
    title: String,
    subtitle: String,
    isReady: Boolean,
    accent: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    buttonText: String,
    buttonTag: String,
    onAction: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (isReady) accent.copy(alpha = 0.4f) else SlateBorder)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (isReady) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isReady) Icons.Rounded.CheckCircle else icon,
                    contentDescription = title,
                    tint = if (isReady) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (isReady) {
                FilledTonalButton(
                    onClick = onAction,
                    modifier = Modifier.testTag(buttonTag),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = accent.copy(alpha = 0.16f),
                        contentColor = accent
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(text = buttonText, style = MaterialTheme.typography.labelLarge)
                }
            } else {
                Button(
                    onClick = onAction,
                    modifier = Modifier.testTag(buttonTag),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(text = buttonText, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun SkipLogItem(log: SkipEventLog) {
    val timeText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestampMs))
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, SlateBorder)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (log.action == SkipAction.SCROLL_NEXT || log.action == SkipAction.CLOSE_AD) Icons.Rounded.SwipeUp else Icons.Rounded.TouchApp,
                contentDescription = log.action.label,
                tint = EmeraldPulse,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = log.matchedText,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${log.packageName} · ${log.ruleSource}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = log.engineUsed,
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanShizuku
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
