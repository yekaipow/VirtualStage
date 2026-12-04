package com.virtualstage.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.virtualstage.BuildConfig
import com.virtualstage.R
import com.virtualstage.mcp.McpPrefs
import com.virtualstage.mcp.McpRuntime
import com.virtualstage.mcp.McpServerService
import com.virtualstage.mcp.UiHierarchy
import com.virtualstage.model.ConfigBackupCodec
import com.virtualstage.model.StageConfig
import com.virtualstage.receiver.StageNotificationHelper
import com.virtualstage.ui.theme.ThemeSettings
import com.virtualstage.util.AppLocaleHelper
import com.virtualstage.util.UpdateChecker
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import org.json.JSONObject
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class VdPreset(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val labelRes: Int
)

private val VD_PRESETS = listOf(
    VdPreset(720, 1280, 320, R.string.vd_preset_compact),
    VdPreset(1080, 2400, 420, R.string.vd_preset_phone_hd),
    VdPreset(1200, 1920, 320, R.string.vd_preset_tablet)
)

private val TIMEOUT_PRESETS = listOf(30, 60, 120, 240, 480)
private const val GITHUB_REPO_URL = "https://github.com/Linoleic/VirtualStage"

@Composable
fun RulesTab(
    isWide: Boolean,
    config: StageConfig,
    onChange: (StageConfig) -> Unit,
    onResetDefaults: () -> Unit,
    onNotificationPermissionGranted: () -> Unit = {}
) {
    var showResetDialog by remember { mutableStateOf(false) }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.reset_confirm_title)) },
            text = { Text(stringResource(R.string.reset_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onResetDefaults()
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    if (isWide) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    PowerAndLockCard(
                        config = config,
                        onChange = onChange,
                        onNotificationPermissionGranted = onNotificationPermissionGranted
                    )
                }
                item { BlackoutFallbackCard(config = config, onChange = onChange) }
                item { BackupRestoreCard(config = config, onImportConfig = onChange) }
                item { AboutCard() }
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { SafetyCard(config = config, onChange = onChange) }
                item { VirtualDisplayCard(config = config, onChange = onChange) }
                item { McpServerCard() }
                item { AppearanceCard() }
                item {
                    OutlinedButton(
                        onClick = { showResetDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.action_reset_defaults))
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                PowerAndLockCard(
                    config = config,
                    onChange = onChange,
                    onNotificationPermissionGranted = onNotificationPermissionGranted
                )
            }
            item { BlackoutFallbackCard(config = config, onChange = onChange) }
            item { SafetyCard(config = config, onChange = onChange) }
            item { VirtualDisplayCard(config = config, onChange = onChange) }
            item { McpServerCard() }
            item { AppearanceCard() }
            item {
                OutlinedButton(
                    onClick = { showResetDialog = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.action_reset_defaults))
                }
            }
            item { BackupRestoreCard(config = config, onImportConfig = onChange) }
            item { AboutCard() }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun PowerAndLockCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit,
    onNotificationPermissionGranted: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasNotifPerm by remember {
        mutableStateOf(StageNotificationHelper.hasNotificationPermission(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nowGranted = StageNotificationHelper.hasNotificationPermission(context)
                val becameGranted = !hasNotifPerm && nowGranted
                hasNotifPerm = nowGranted
                if (becameGranted) {
                    onNotificationPermissionGranted()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val nowGranted = granted || StageNotificationHelper.hasNotificationPermission(context)
        hasNotifPerm = nowGranted
        if (nowGranted) {
            onNotificationPermissionGranted()
        }
    }

    fun requestOrOpenNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasNotifPerm) return
        val activity = context as? Activity
        val prompted = StageNotificationHelper.hasPromptedNotificationPermission(context)
        val canAskAgain = !prompted || (
            activity != null && ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            )
            )
        if (canAskAgain) {
            StageNotificationHelper.markNotificationPermissionPrompted(context)
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            StageNotificationHelper.openNotificationSettings(context)
        }
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.rules_section_power_lock),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            RuleToggleItem(
                title = stringResource(R.string.rule_lock_keep_alive_title),
                description = stringResource(R.string.rule_lock_keep_alive_desc),
                checked = config.lockScreenKeepAlive,
                onCheckedChange = { onChange(config.copy(lockScreenKeepAlive = it)) }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            RuleToggleItem(
                title = stringResource(R.string.rule_power_stage_lock_title),
                description = stringResource(R.string.rule_power_stage_lock_desc),
                checked = config.powerKeyStageAndLock,
                enabled = config.lockScreenKeepAlive,
                onCheckedChange = { onChange(config.copy(powerKeyStageAndLock = it)) }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            RuleToggleItem(
                title = stringResource(R.string.rule_auto_leave_title),
                description = stringResource(R.string.rule_auto_leave_desc),
                checked = config.autoStageOnLeave,
                onCheckedChange = { onChange(config.copy(autoStageOnLeave = it)) }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            RuleToggleItem(
                title = stringResource(R.string.rule_mute_staged_title),
                description = stringResource(R.string.rule_mute_staged_desc),
                checked = config.muteStagedApps,
                onCheckedChange = { onChange(config.copy(muteStagedApps = it)) }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            RuleToggleItem(
                title = stringResource(R.string.rule_persistent_notif_title),
                description = stringResource(R.string.rule_persistent_notif_desc),
                checked = config.persistentStageNotification,
                onCheckedChange = { enabled ->
                    onChange(config.copy(persistentStageNotification = enabled))
                    if (enabled && !hasNotifPerm) {
                        requestOrOpenNotifPermission()
                    }
                }
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPerm) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { requestOrOpenNotifPermission() }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsOff,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.notif_permission_missing_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.notif_permission_missing_desc),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            text = stringResource(R.string.notif_permission_action_grant),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BlackoutFallbackCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit
) {
    val planAOverridesPowerKey = config.lockScreenKeepAlive && config.powerKeyStageAndLock
    var expanded by remember(planAOverridesPowerKey) { mutableStateOf(!planAOverridesPowerKey) }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = stringResource(R.string.rules_section_blackout),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (planAOverridesPowerKey) {
                        Text(
                            text = stringResource(R.string.rules_blackout_overridden_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = stringResource(R.string.rules_blackout_expand_cd),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RuleToggleItem(
                        title = stringResource(R.string.rule_blackout_staged_title),
                        description = stringResource(R.string.rule_blackout_staged_desc),
                        checked = config.powerKeyBlackoutOnStaged,
                        enabled = !planAOverridesPowerKey,
                        onCheckedChange = { onChange(config.copy(powerKeyBlackoutOnStaged = it)) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    RuleToggleItem(
                        title = stringResource(R.string.rule_blackout_front_title),
                        description = stringResource(R.string.rule_blackout_front_desc),
                        checked = config.powerKeyBlackoutOnWhitelistFront,
                        enabled = !planAOverridesPowerKey,
                        onCheckedChange = { onChange(config.copy(powerKeyBlackoutOnWhitelistFront = it)) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafetyCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit
) {
    var sliderBat by remember { mutableFloatStateOf(config.minBatteryPercent.coerceIn(0, 50).toFloat()) }
    LaunchedEffect(config.minBatteryPercent) {
        sliderBat = config.minBatteryPercent.coerceIn(0, 50).toFloat()
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.rules_section_safety),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.rule_timeout_title),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.rule_timeout_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TIMEOUT_PRESETS.forEach { minutes ->
                        FilterChip(
                            selected = config.blackoutTimeoutMinutes == minutes,
                            onClick = { onChange(config.copy(blackoutTimeoutMinutes = minutes)) },
                            label = { Text(stringResource(R.string.timeout_minutes, minutes)) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Column {
                val previewBat = ((sliderBat / 5f).roundToInt() * 5).coerceIn(0, 50)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.rule_battery_title),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (previewBat == 0) {
                            stringResource(R.string.rule_battery_off)
                        } else {
                            stringResource(R.string.rule_battery_on, previewBat)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = sliderBat,
                    onValueChange = { sliderBat = it },
                    onValueChangeFinished = {
                        val snapped = ((sliderBat / 5f).roundToInt() * 5).coerceIn(0, 50)
                        sliderBat = snapped.toFloat()
                        if (snapped != config.minBatteryPercent) {
                            onChange(config.copy(minBatteryPercent = snapped))
                        }
                    },
                    valueRange = 0f..50f,
                    steps = 9
                )
            }

            RuleToggleItem(
                title = stringResource(R.string.rule_low_battery_stop_title),
                description = stringResource(R.string.rule_low_battery_stop_desc),
                checked = config.lowBatteryStopStaged,
                enabled = config.minBatteryPercent > 0,
                onCheckedChange = { onChange(config.copy(lowBatteryStopStaged = it)) }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Column {
                var sliderTemp by remember(config.maxBatteryTempC) {
                    mutableFloatStateOf(
                        if (config.maxBatteryTempC <= 0) 34f
                        else config.maxBatteryTempC.coerceIn(
                            StageConfig.MIN_BATTERY_TEMP_C,
                            StageConfig.MAX_BATTERY_TEMP_C
                        ).toFloat()
                    )
                }
                val previewTemp = sliderTemp.roundToInt().let { if (it <= 34) 0 else it }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.rule_thermal_title),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (previewTemp == 0) {
                            stringResource(R.string.rule_thermal_off)
                        } else {
                            stringResource(R.string.rule_thermal_on, previewTemp)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(R.string.rule_thermal_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = sliderTemp,
                    onValueChange = { sliderTemp = it },
                    onValueChangeFinished = {
                        val snapped = sliderTemp.roundToInt()
                        val targetTemp = if (snapped <= 34) 0 else snapped.coerceIn(
                            StageConfig.MIN_BATTERY_TEMP_C,
                            StageConfig.MAX_BATTERY_TEMP_C
                        )
                        sliderTemp = if (targetTemp == 0) 34f else targetTemp.toFloat()
                        if (targetTemp != config.maxBatteryTempC) {
                            onChange(config.copy(maxBatteryTempC = targetTemp))
                        }
                    },
                    valueRange = 34f..60f,
                    steps = 25
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VirtualDisplayCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val (mainShort, mainLong, mainDpi) = remember(context, configuration) {
        val wm = context.getSystemService(WindowManager::class.java)
        val bounds = wm?.maximumWindowMetrics?.bounds
        val rawW = bounds?.width() ?: context.resources.displayMetrics.widthPixels
        val rawH = bounds?.height() ?: context.resources.displayMetrics.heightPixels
        val dpi = configuration.densityDpi
            .takeIf { it > 0 }
            ?: context.resources.displayMetrics.densityDpi
        Triple(minOf(rawW, rawH), maxOf(rawW, rawH), dpi)
    }
    var showCustomDialog by remember { mutableStateOf(false) }

    val matchedPreset = VD_PRESETS.any { preset ->
        config.virtualWidth == preset.width &&
            config.virtualHeight == preset.height &&
            config.virtualDpi == preset.dpi
    }
    val isCustomSelected = !config.matchMainDisplay && !matchedPreset

    if (showCustomDialog) {
        CustomVirtualDisplayDialog(
            initialWidth = if (config.matchMainDisplay) mainShort else config.virtualWidth,
            initialHeight = if (config.matchMainDisplay) mainLong else config.virtualHeight,
            initialDpi = if (config.matchMainDisplay) mainDpi else config.virtualDpi,
            mainShort = mainShort,
            mainLong = mainLong,
            mainDpi = mainDpi,
            onDismiss = { showCustomDialog = false },
            onConfirm = { width, height, dpi ->
                showCustomDialog = false
                onChange(
                    config.copy(
                        matchMainDisplay = false,
                        virtualWidth = width,
                        virtualHeight = height,
                        virtualDpi = dpi
                    )
                )
            }
        )
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.rules_section_vd),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = if (config.matchMainDisplay) {
                    stringResource(R.string.rule_vd_desc_native, mainShort, mainLong, mainDpi)
                } else {
                    stringResource(R.string.rule_vd_desc_fixed, config.virtualWidth, config.virtualHeight, config.virtualDpi)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = config.matchMainDisplay,
                    onClick = { onChange(config.copy(matchMainDisplay = true)) },
                    label = { Text(stringResource(R.string.vd_preset_native)) }
                )
                VD_PRESETS.forEach { preset ->
                    val selected = !config.matchMainDisplay &&
                        config.virtualWidth == preset.width &&
                        config.virtualHeight == preset.height &&
                        config.virtualDpi == preset.dpi
                    FilterChip(
                        selected = selected,
                        onClick = {
                            onChange(
                                config.copy(
                                    matchMainDisplay = false,
                                    virtualWidth = preset.width,
                                    virtualHeight = preset.height,
                                    virtualDpi = preset.dpi
                                )
                            )
                        },
                        label = { Text(stringResource(preset.labelRes)) }
                    )
                }
                FilterChip(
                    selected = isCustomSelected,
                    onClick = { showCustomDialog = true },
                    label = {
                        Text(
                            if (isCustomSelected) {
                                stringResource(R.string.vd_preset_custom_value, config.virtualWidth, config.virtualHeight, config.virtualDpi)
                            } else {
                                stringResource(R.string.vd_preset_custom)
                            }
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun CustomVirtualDisplayDialog(
    initialWidth: Int,
    initialHeight: Int,
    initialDpi: Int,
    mainShort: Int,
    mainLong: Int,
    mainDpi: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int, Int) -> Unit
) {
    var widthText by remember { mutableStateOf(initialWidth.toString()) }
    var heightText by remember { mutableStateOf(initialHeight.toString()) }
    var dpiText by remember { mutableStateOf(initialDpi.toString()) }
    var hasError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vd_custom_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.vd_custom_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = widthText,
                        onValueChange = {
                            widthText = it.filter(Char::isDigit)
                            hasError = false
                        },
                        label = { Text(stringResource(R.string.vd_custom_width_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = heightText,
                        onValueChange = {
                            heightText = it.filter(Char::isDigit)
                            hasError = false
                        },
                        label = { Text(stringResource(R.string.vd_custom_height_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = dpiText,
                    onValueChange = {
                        dpiText = it.filter(Char::isDigit)
                        hasError = false
                    },
                    label = { Text(stringResource(R.string.vd_custom_dpi_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(
                    onClick = {
                        val halfW = StageConfig.sanitizeDimension(mainShort / 2, StageConfig.MIN_VIRTUAL_WIDTH, StageConfig.MAX_VIRTUAL_WIDTH)
                        val halfH = StageConfig.sanitizeDimension(mainLong / 2, StageConfig.MIN_VIRTUAL_HEIGHT, StageConfig.MAX_VIRTUAL_HEIGHT)
                        val halfDpi = (mainDpi / 2).coerceIn(StageConfig.MIN_VIRTUAL_DPI, StageConfig.MAX_VIRTUAL_DPI)
                        widthText = halfW.toString()
                        heightText = halfH.toString()
                        dpiText = halfDpi.toString()
                        hasError = false
                    }
                ) {
                    Text(stringResource(R.string.vd_custom_fill_half))
                }
                if (hasError) {
                    Text(
                        text = stringResource(
                            R.string.vd_custom_invalid_range,
                            StageConfig.MIN_VIRTUAL_WIDTH,
                            StageConfig.MAX_VIRTUAL_WIDTH,
                            StageConfig.MIN_VIRTUAL_DPI,
                            StageConfig.MAX_VIRTUAL_DPI
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val w = widthText.toIntOrNull()
                    val h = heightText.toIntOrNull()
                    val dpi = dpiText.toIntOrNull()
                    if (w == null || h == null || dpi == null ||
                        w !in StageConfig.MIN_VIRTUAL_WIDTH..StageConfig.MAX_VIRTUAL_WIDTH ||
                        h !in StageConfig.MIN_VIRTUAL_HEIGHT..StageConfig.MAX_VIRTUAL_HEIGHT ||
                        dpi !in StageConfig.MIN_VIRTUAL_DPI..StageConfig.MAX_VIRTUAL_DPI
                    ) {
                        hasError = true
                    } else {
                        onConfirm(
                            StageConfig.sanitizeDimension(w, StageConfig.MIN_VIRTUAL_WIDTH, StageConfig.MAX_VIRTUAL_WIDTH),
                            StageConfig.sanitizeDimension(h, StageConfig.MIN_VIRTUAL_HEIGHT, StageConfig.MAX_VIRTUAL_HEIGHT),
                            dpi
                        )
                    }
                }
            ) {
                Text(stringResource(R.string.dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_cancel))
            }
        }
    )
}

@Composable
private fun RuleToggleItem(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceCard() {
    val context = LocalContext.current
    val themeMode = ThemeSettings.mode
    val dynamicColor = ThemeSettings.dynamicColor
    val languageTag = ThemeSettings.languageTag

    val themeOptions = listOf(
        "system" to R.string.appearance_theme_system,
        "light" to R.string.appearance_theme_light,
        "dark" to R.string.appearance_theme_dark
    )
    val languageOptions = listOf(
        "" to R.string.appearance_lang_system,
        "zh-CN" to R.string.appearance_lang_zh,
        "en" to R.string.appearance_lang_en
    )

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.rules_section_appearance),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = stringResource(R.string.appearance_theme_title),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                themeOptions.forEach { (value, labelRes) ->
                    FilterChip(
                        selected = themeMode == value,
                        onClick = { ThemeSettings.setMode(context, value) },
                        label = { Text(stringResource(labelRes)) }
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                HorizontalDivider()
                RuleToggleItem(
                    title = stringResource(R.string.appearance_dynamic_title),
                    description = stringResource(R.string.appearance_dynamic_desc),
                    checked = dynamicColor,
                    onCheckedChange = { ThemeSettings.setDynamicColor(context, it) }
                )
            }

            HorizontalDivider()
            Text(
                text = stringResource(R.string.appearance_language_title),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                languageOptions.forEach { (tag, labelRes) ->
                    FilterChip(
                        selected = languageTag == tag,
                        onClick = {
                            if (languageTag != tag) {
                                ThemeSettings.setLanguageTag(context, tag)
                                AppLocaleHelper.applyLanguage(context, tag)
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    (context as? Activity)?.recreate()
                                }
                            }
                        },
                        label = { Text(stringResource(labelRes)) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupRestoreCard(
    config: StageConfig,
    onImportConfig: (StageConfig) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingImport by remember { mutableStateOf<ConfigBackupCodec.DecodedBackup?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val encoded = ConfigBackupCodec.encode(config, BuildConfig.VERSION_NAME)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(encoded.toByteArray(Charsets.UTF_8))
                    } ?: error("Cannot open output stream")
                }.isSuccess
            }
            Toast.makeText(
                context,
                if (ok) R.string.msg_backup_exported else R.string.msg_backup_export_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 512 * 1024) {
                                return@use ConfigBackupCodec.DecodeResult.Error("Backup file exceeds 512 KB")
                            }
                            out.write(buf, 0, n)
                        }
                        ConfigBackupCodec.decode(out.toString(Charsets.UTF_8.name()))
                    } ?: ConfigBackupCodec.DecodeResult.Error("Cannot open file")
                }.getOrElse { ConfigBackupCodec.DecodeResult.Error(it.message ?: "Read failed") }
            }
            when (decoded) {
                is ConfigBackupCodec.DecodeResult.Success -> pendingImport = decoded.backup
                is ConfigBackupCodec.DecodeResult.Error -> {
                    Toast.makeText(context, R.string.msg_backup_invalid, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    pendingImport?.let { backup ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text(stringResource(R.string.backup_import_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.backup_import_confirm_desc,
                        backup.config.whitelistPackages.size,
                        backup.config.perAppPolicies.size
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingImport = null
                        onImportConfig(backup.config)
                        Toast.makeText(context, R.string.msg_backup_imported, Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImport = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.rules_section_backup),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.backup_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                        exportLauncher.launch("virtualstage-backup-$stamp.json")
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.action_export_config),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.action_import_config),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun AboutCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var availableManifest by remember { mutableStateOf<UpdateChecker.UpdateManifest?>(null) }
    val upToDateMsg = stringResource(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
    val checkFailedFmt = stringResource(R.string.update_check_failed, "__ERR__")

    availableManifest?.let { manifest ->
        AlertDialog(
            onDismissRequest = { availableManifest = null },
            title = { Text(stringResource(R.string.update_dialog_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.update_dialog_body,
                        BuildConfig.VERSION_NAME,
                        manifest.version,
                        manifest.versionCode
                    )
                )
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { availableManifest = null }) {
                        Text(stringResource(R.string.update_action_later))
                    }
                    if (manifest.changelogUrl.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manifest.changelogUrl)))
                                }
                            }
                        ) {
                            Text(stringResource(R.string.update_action_changelog))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        availableManifest = null
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manifest.downloadUrl)))
                        }
                    }
                ) {
                    Text(stringResource(R.string.update_action_download))
                }
            }
        )
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.about_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Text(
                text = stringResource(R.string.about_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.about_version_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.about_license_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "GNU GPL-3.0",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Surface(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)))
                    }
                },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Code,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column {
                            Text(
                                text = stringResource(R.string.about_github_title),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                            )
                            Text(
                                text = "github.com/Linoleic/VirtualStage",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = stringResource(R.string.about_open_link_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    if (checkingUpdate) return@OutlinedButton
                    checkingUpdate = true
                    scope.launch {
                        val res = UpdateChecker.checkLatest()
                        checkingUpdate = false
                        when (res) {
                            is UpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                                availableManifest = res.manifest
                            }
                            is UpdateChecker.UpdateCheckResult.UpToDate -> {
                                Toast.makeText(
                                    context,
                                    upToDateMsg,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            is UpdateChecker.UpdateCheckResult.Failed -> {
                                Toast.makeText(
                                    context,
                                    checkFailedFmt.replace("__ERR__", res.message),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                },
                enabled = !checkingUpdate,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (checkingUpdate) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.update_checking))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.action_check_update))
                }
            }
        }
    }
}

@Composable
private fun McpServerCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(McpPrefs.isEnabled(context)) }
    var portInput by remember { mutableStateOf(McpPrefs.port(context).toString()) }
    var tokenInput by remember { mutableStateOf(McpPrefs.token(context)) }
    var statusTick by remember { mutableIntStateOf(0) }
    var accessibilityOn by remember { mutableStateOf(UiHierarchy.isAvailable) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(2000)
            statusTick++
            accessibilityOn = UiHierarchy.isAvailable
            val granted = Settings.canDrawOverlays(context)
            if (granted != overlayGranted) {
                overlayGranted = granted
                // Granted while the service was already up: rebuild the 1px window.
                if (granted && McpRuntime.isRunning && !McpRuntime.keepAliveActive) {
                    McpServerService.restart(context)
                }
            }
        }
    }

    val running = remember(statusTick) { McpRuntime.isRunning }
    val requestCount = remember(statusTick) { McpRuntime.requestCount }
    val lastError = remember(statusTick) { McpRuntime.lastError }
    val activePort = remember(statusTick, enabled) { McpPrefs.activePort(context) }
    val requestedPort = remember(statusTick) { McpRuntime.requestedPort }
    val fellBack = remember(statusTick) { McpRuntime.fellBack }
    val keepAliveActive = remember(statusTick) { McpRuntime.keepAliveActive }
    val endpoint = remember(activePort) { McpPrefs.endpoint(activePort) }

    fun applyPortAndToken(): Boolean {
        val parsed = portInput.trim().toIntOrNull()
        if (parsed == null || parsed !in McpPrefs.MIN_PORT..McpPrefs.MAX_PORT) {
            Toast.makeText(
                context,
                context.getString(R.string.mcp_invalid_port, McpPrefs.MIN_PORT, McpPrefs.MAX_PORT),
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
        McpPrefs.setPort(context, parsed)
        McpPrefs.setToken(context, tokenInput)
        return true
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Computer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.mcp_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = stringResource(R.string.mcp_card_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.mcp_toggle_enable),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(
                            if (running) R.string.mcp_state_running else R.string.mcp_state_stopped
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (running) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(
                    onClick = {
                        if (running) {
                            enabled = false
                            McpPrefs.setEnabled(context, false)
                            McpServerService.stop(context)
                        } else {
                            if (applyPortAndToken()) {
                                enabled = true
                                McpPrefs.setEnabled(context, true)
                                McpServerService.start(context)
                            }
                        }
                        statusTick++
                    },
                    colors = if (running) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Icon(
                        imageVector = if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.size(6.dp))
                    Text(
                        stringResource(
                            if (running) R.string.mcp_action_stop else R.string.mcp_action_start
                        )
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = portInput,
                    onValueChange = { input -> portInput = input.filter { it.isDigit() }.take(5) },
                    label = { Text(stringResource(R.string.mcp_port_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = {
                        if (applyPortAndToken() && enabled) McpServerService.restart(context)
                    }
                ) {
                    Text(stringResource(R.string.mcp_action_apply))
                }
            }

            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it.take(96) },
                label = { Text(stringResource(R.string.mcp_token_label)) },
                placeholder = { Text(stringResource(R.string.mcp_token_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "${stringResource(R.string.mcp_endpoint_label)}  $endpoint",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    Text(
                        text = "${stringResource(R.string.mcp_requests_label)}  $requestCount",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.mcp_adb_hint, activePort),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (running && fellBack && requestedPort > 0) {
                Text(
                    text = stringResource(R.string.mcp_port_shifted_hint, requestedPort, activePort),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }

            if (lastError.isNotBlank() && !running) {
                Text(
                    text = stringResource(R.string.mcp_state_error, lastError),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.mcp_accessibility_title),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    Text(
                        text = stringResource(
                            if (accessibilityOn) R.string.mcp_accessibility_enabled
                            else R.string.mcp_accessibility_disabled
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (accessibilityOn) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                ) {
                    Text(stringResource(R.string.mcp_action_open_accessibility))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.mcp_keepalive_title),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    Text(
                        text = stringResource(
                            when {
                                running && keepAliveActive -> R.string.mcp_keepalive_on
                                running && !overlayGranted -> R.string.mcp_keepalive_need_permission
                                running -> R.string.mcp_keepalive_failed
                                else -> R.string.mcp_keepalive_idle
                            }
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (running && keepAliveActive) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!overlayGranted) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    ) {
                        Text(stringResource(R.string.mcp_action_grant_overlay))
                    }
                }
            }

            OutlinedButton(
                onClick = {
                    val token = McpPrefs.token(context)
                    val client = JSONObject()
                        .put(
                            "mcpServers",
                            JSONObject().put(
                                "virtualstage",
                                JSONObject()
                                    .put("type", "http")
                                    .put("url", McpPrefs.endpoint(activePort))
                                    .put(
                                        "headers",
                                        if (token.isEmpty()) JSONObject()
                                        else JSONObject().put("Authorization", "Bearer $token")
                                    )
                            )
                        )
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("VirtualStage MCP", client.toString(2))
                    )
                    Toast.makeText(context, R.string.mcp_config_copied, Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.mcp_action_copy_config))
            }
        }
    }
}
