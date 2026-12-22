package com.roihan123.roburbiamacro.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roihan123.roburbiamacro.R
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.model.CalibrationTarget
import com.roihan123.roburbiamacro.model.InputBackend
import com.roihan123.roburbiamacro.model.IntRect
import com.roihan123.roburbiamacro.model.MacroConfig
import com.roihan123.roburbiamacro.model.MacroSnapshot
import com.roihan123.roburbiamacro.telemetry.TelemetryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private data class TonalPalette(
    val bg: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
)

private val ACCENT_PRESETS = listOf(
    "#3b82f6", // Blue
    "#10b981", // Emerald
    "#8b5cf6", // Violet
    "#f59e0b", // Amber
    "#ef4444", // Crimson
)

private fun parseColorSafe(hex: String): Color =
    try {
        Color(android.graphics.Color.parseColor(hex))
    } catch (_: Exception) {
        Color(0xFF3B82F6)
    }

@Composable
fun MacroAppScreen(
    overlayGranted: Boolean,
    batteryExempt: Boolean,
    shizukuStatus: String,
    onRequestOverlay: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestBatteryExempt: () -> Unit,
    onRequestShizuku: () -> Unit,
    onLaunchFloatingMacro: () -> Unit,
    onStopFloatingMacro: () -> Unit,
    onOpenRoblox: () -> Unit,
) {
    val context = LocalContext.current
    val config by MacroRepository.config.collectAsState()
    val snapshot by MacroRepository.snapshot.collectAsState()
    val serviceRunning by MacroRepository.serviceRunning.collectAsState()
    val accessibilityOk by MacroRepository.accessibilityConnected.collectAsState()
    val shizukuReady by MacroRepository.shizukuReady.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }

    val accent = parseColorSafe(config.accentHex)
    val palette = if (config.darkTheme) {
        TonalPalette(
            bg = Color(0xFF08080A),
            surface = Color(0xFF121216),
            surfaceAlt = Color(0xFF1B1B21),
            text = Color(0xFFF8F8FA),
            muted = Color(0xFF83838E),
            accent = accent,
        )
    } else {
        TonalPalette(
            bg = Color(0xFFEDEDF2),
            surface = Color(0xFFFFFFFF),
            surfaceAlt = Color(0xFFE4E4EC),
            text = Color(0xFF09090B),
            muted = Color(0xFF686874),
            accent = accent,
        )
    }

    Scaffold(
        containerColor = palette.bg,
        bottomBar = {
            NavigationBar(containerColor = palette.surface, tonalElevation = 0.dp) {
                val items = listOf(
                    Triple("Home", Icons.Rounded.Home, 0),
                    Triple("Calibrate", Icons.Rounded.CropFree, 1),
                    Triple("Tuning", Icons.Rounded.Tune, 2),
                    Triple("Discord", Icons.Rounded.Notifications, 3),
                )
                items.forEach { (label, icon, idx) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = palette.accent,
                            selectedTextColor = palette.accent,
                            indicatorColor = palette.surfaceAlt,
                            unselectedIconColor = palette.muted,
                            unselectedTextColor = palette.muted,
                        ),
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Minimalist roihan123 Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painter = painterResource(id = R.drawable.logo_123),
                        contentDescription = "roihan123 logo",
                        colorFilter = ColorFilter.tint(palette.text),
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Roburbia Fishing Macro",
                            color = palette.text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Mobile AFK Edition • by roihan123",
                            color = palette.muted,
                            fontSize = 12.sp,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        MacroRepository.updateConfig(context) { it.copy(darkTheme = !it.darkTheme) }
                    }
                ) {
                    Icon(
                        imageVector = if (config.darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = "Toggle Theme",
                        tint = palette.text,
                    )
                }
            }

            when (selectedTab) {
                0 -> HomeTab(
                    p = palette,
                    config = config,
                    snapshot = snapshot,
                    serviceRunning = serviceRunning,
                    overlayGranted = overlayGranted,
                    accessibilityOk = accessibilityOk,
                    batteryExempt = batteryExempt,
                    shizukuStatus = shizukuStatus,
                    shizukuReady = shizukuReady,
                    onRequestOverlay = onRequestOverlay,
                    onOpenAccessibility = onOpenAccessibility,
                    onRequestBatteryExempt = onRequestBatteryExempt,
                    onRequestShizuku = onRequestShizuku,
                    onLaunchFloatingMacro = onLaunchFloatingMacro,
                    onStopFloatingMacro = onStopFloatingMacro,
                    onOpenRoblox = onOpenRoblox,
                )
                1 -> CalibrateTab(
                    p = palette,
                    config = config,
                    serviceRunning = serviceRunning,
                    onClearAll = {
                        MacroRepository.updateConfig(context) {
                            it.copy(buttonRect = null, barRect = null, castBarRect = null, catchCardRect = null)
                        }
                    },
                )
                2 -> TuningTab(p = palette, config = config, shizukuReady = shizukuReady)
                3 -> DiscordTab(p = palette, config = config, snapshot = snapshot)
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HomeTab(
    p: TonalPalette,
    config: MacroConfig,
    snapshot: MacroSnapshot,
    serviceRunning: Boolean,
    overlayGranted: Boolean,
    accessibilityOk: Boolean,
    batteryExempt: Boolean,
    shizukuStatus: String,
    shizukuReady: Boolean,
    onRequestOverlay: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestBatteryExempt: () -> Unit,
    onRequestShizuku: () -> Unit,
    onLaunchFloatingMacro: () -> Unit,
    onStopFloatingMacro: () -> Unit,
    onOpenRoblox: () -> Unit,
) {
    // Live status + counters card
    TonalCard(p) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(snapshot.state, color = p.accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(snapshot.detail, color = p.muted, fontSize = 12.sp)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.surfaceAlt)
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = if (shizukuReady && config.inputBackend == InputBackend.SHIZUKU) "Shizuku 60Hz" else "A11y Mode",
                    color = p.text,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            StatTile(p, "Catches", snapshot.catches.toString())
            StatTile(p, "Rate", "${snapshot.hourlyRate.toInt()}/hr")
            StatTile(p, "Casts", snapshot.casts.toString())
            StatTile(p, "Misses", snapshot.misses.toString())
        }
    }

    // Primary launch controls
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = { if (serviceRunning) onStopFloatingMacro() else onLaunchFloatingMacro() },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (serviceRunning) Color(0xFFEF4444) else p.accent,
                contentColor = Color.White,
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.weight(1f).height(48.dp),
        ) {
            Text(
                text = if (serviceRunning) "Stop Floating Macro" else "Launch Floating Macro",
                fontWeight = FontWeight.Bold,
            )
        }
        Button(
            onClick = onOpenRoblox,
            colors = ButtonDefaults.buttonColors(containerColor = p.surfaceAlt, contentColor = p.text),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.height(48.dp),
        ) {
            Text("Roblox", fontWeight = FontWeight.SemiBold)
        }
    }

    // Setup permissions checklist
    TonalCard(p) {
        Text("SETUP CHECKLIST", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))

        PermissionRow(
            p = p,
            title = "1. Display Over Other Apps",
            subtitle = if (overlayGranted) "Granted — floating pill & calibrator ready" else "Required for floating Start/Calibrate pill",
            ok = overlayGranted,
            actionText = "Grant",
            onAction = onRequestOverlay,
        )
        PermissionRow(
            p = p,
            title = "2. Accessibility Touch Engine",
            subtitle = if (accessibilityOk) "Connected — touch & Roblox focus guard ready"
            else "Required for no-root touch. On Android 13+: App Info → ⋮ → Allow restricted settings first",
            ok = accessibilityOk,
            actionText = "Enable",
            onAction = onOpenAccessibility,
        )
        PermissionRow(
            p = p,
            title = "3. Battery Saver Exemption",
            subtitle = if (batteryExempt) "Unrestricted — safe for overnight AFK"
            else "Recommended for overnight AFK (Xiaomi/HyperOS: also allow Autostart & Background Pop-ups)",
            ok = batteryExempt,
            actionText = "Allow",
            onAction = onRequestBatteryExempt,
        )
        PermissionRow(
            p = p,
            title = "4. Shizuku 60 Hz Pro (Optional)",
            subtitle = shizukuStatus,
            ok = shizukuReady,
            actionText = "Connect",
            onAction = onRequestShizuku,
        )
    }

    // Quick how-to
    TonalCard(p) {
        Text("QUICK START (2 MIN)", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "1. Tap Launch Floating Macro → allow 'Entire screen' capture.\n" +
                "2. Tap Roblox and start a fishing shift on the pier in Roburbia.\n" +
                "3. Tap BOX on the floating pill to freeze-frame and box Action Button, FishBar, and CastBar.\n" +
                "4. Tap ▶ to start AFK fishing (tap DIM for 1% OLED brightness while keeping vision full bright!).",
            color = p.text,
            fontSize = 12.5f.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun CalibrateTab(
    p: TonalPalette,
    config: MacroConfig,
    serviceRunning: Boolean,
    onClearAll: () -> Unit,
) {
    TonalCard(p) {
        Text("SCREEN REGIONS (LANDSCAPE ROBLOX)", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Calibrate directly inside Roblox using the floating pill's BOX button so each region freezes on screen cleanly.",
            color = p.muted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))

        CalibrationRow(p, CalibrationTarget.BUTTON, config.buttonRect, serviceRunning, required = true)
        CalibrationRow(p, CalibrationTarget.BAR, config.barRect, serviceRunning, required = true)
        CalibrationRow(p, CalibrationTarget.CAST_BAR, config.castBarRect, serviceRunning, required = false)
        CalibrationRow(p, CalibrationTarget.CATCH_CARD, config.catchCardRect, serviceRunning, required = false, autoLabel = "Auto-Scan Active")

        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onClearAll,
            colors = ButtonDefaults.buttonColors(containerColor = p.surfaceAlt, contentColor = p.text),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Reset All Calibration Boxes")
        }
    }
}

@Composable
private fun TuningTab(p: TonalPalette, config: MacroConfig, shizukuReady: Boolean) {
    val context = LocalContext.current

    TonalCard(p) {
        Text("TOUCH ENGINE", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InputBackend.entries.forEach { mode ->
                val selected = config.inputBackend == mode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) p.accent else p.surfaceAlt)
                        .clickable {
                            MacroRepository.updateConfig(context) { it.copy(inputBackend = mode) }
                        }
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = mode.displayName,
                        color = if (selected) Color.White else p.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        if (config.inputBackend == InputBackend.SHIZUKU && !shizukuReady) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Shizuku isn't connected yet — macro will automatically fall back to Accessibility until connected.",
                color = Color(0xFFF59E0B),
                fontSize = 11.5.sp,
            )
        }
    }

    TonalCard(p) {
        Text("CASTING & REELING PHYSICS", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))

        SettingSlider(
            p = p,
            label = "Target Cast Power",
            valueText = "${(config.castTargetPct * 100).toInt()}%",
            value = config.castTargetPct,
            range = 0.60f..1.00f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(castTargetPct = v) } },
        )
        SettingSlider(
            p = p,
            label = "Fallback Cast Hold (if CastBar unset)",
            valueText = "%.2fs".format(Locale.US, config.castHoldSec),
            value = config.castHoldSec,
            range = 0.40f..2.20f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(castHoldSec = v) } },
        )
        SettingSlider(
            p = p,
            label = "Reel Damping (kd)",
            valueText = "%.2f".format(Locale.US, config.kdBar),
            value = config.kdBar,
            range = 0.06f..0.28f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(kdBar = v) } },
        )
        SettingSlider(
            p = p,
            label = "Fast Fish Lead (kf)",
            valueText = "%.2f".format(Locale.US, config.kdFish),
            value = config.kdFish,
            range = 0.00f..0.16f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(kdFish = v) } },
        )
        SettingSlider(
            p = p,
            label = "Bite Timeout",
            valueText = "${config.biteTimeoutSec.toInt()}s",
            value = config.biteTimeoutSec,
            range = 15f..60f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(biteTimeoutSec = v) } },
        )
        SettingSlider(
            p = p,
            label = "Post-Catch Delay",
            valueText = "%.1fs".format(Locale.US, config.postCatchDelaySec),
            value = config.postCatchDelaySec,
            range = 0.8f..3.5f,
            onChange = { v -> MacroRepository.updateConfig(context) { it.copy(postCatchDelaySec = v) } },
        )
    }

    TonalCard(p) {
        Text("SAFETY & SCREEN", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        SettingSwitch(
            p = p,
            label = "Roblox Focus Guard",
            subtitle = "Immediately release touch & pause if you leave Roblox",
            checked = config.requireRobloxFocus,
            onChecked = { v -> MacroRepository.updateConfig(context) { it.copy(requireRobloxFocus = v) } },
        )
        SettingSwitch(
            p = p,
            label = "Start with AFK Ultra-Dim (1% Brightness)",
            subtitle = "Saves OLED & heat; screen capture still reads full brightness",
            checked = config.oledDimmer,
            onChecked = { v -> MacroRepository.updateConfig(context) { it.copy(oledDimmer = v) } },
        )
    }
}

@Composable
private fun DiscordTab(p: TonalPalette, config: MacroConfig, snapshot: MacroSnapshot) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var urlDraft by remember(config.discordWebhookUrl) { mutableStateOf(config.discordWebhookUrl) }
    var testResult by remember { mutableStateOf(snapshot.telemetryStatus) }

    TonalCard(p) {
        Text("DISCORD WEBHOOK ALERTS", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = urlDraft,
            onValueChange = {
                urlDraft = it
                MacroRepository.updateConfig(context) { c -> c.copy(discordWebhookUrl = it.trim()) }
            },
            label = { Text("Webhook URL", color = p.muted) },
            placeholder = { Text("https://discord.com/api/webhooks/...", color = p.muted) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = p.text,
                unfocusedTextColor = p.text,
                focusedBorderColor = p.accent,
                unfocusedBorderColor = p.surfaceAlt,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        testResult = "Sending test..."
                        val (_, msg) = withContext(Dispatchers.IO) {
                            val hook = MacroRepository.onTestDiscord
                            if (hook != null) {
                                hook()
                            } else {
                                val tm = TelemetryManager(File(context.cacheDir, "test_logs")).apply {
                                    configure(
                                        webhookUrl = urlDraft.trim(),
                                        sendCatches = true,
                                        sendHourly = true,
                                        sendDisconnect = true,
                                        saveLocalPhotos = false,
                                        maxLocalPhotos = 10,
                                        accentHex = config.accentHex,
                                    )
                                }
                                try {
                                    tm.sendTestMessageBlocking()
                                } finally {
                                    tm.shutdown()
                                }
                            }
                        }
                        testResult = msg
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = Color.White),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text("Test Webhook")
            }
            Button(
                onClick = {
                    MacroRepository.onSendRecapNow?.invoke()
                    testResult = if (MacroRepository.onSendRecapNow != null) "Recap queued!" else "Launch macro first"
                },
                colors = ButtonDefaults.buttonColors(containerColor = p.surfaceAlt, contentColor = p.text),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text("Send Recap")
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(testResult, color = p.muted, fontSize = 11.5.sp)

        Spacer(Modifier.height(10.dp))
        SettingSwitch(
            p, "Send Catch Card Photos", "Cropped fish card with rarity color on every catch",
            config.discordSendCatches,
        ) { v -> MacroRepository.updateConfig(context) { it.copy(discordSendCatches = v) } }
        SettingSwitch(
            p, "Hourly Recap + 8-Fish Collage", "Catches/hr, rarity breakdown, and collage built in RAM",
            config.discordHourlySummary,
        ) { v -> MacroRepository.updateConfig(context) { it.copy(discordHourlySummary = v) } }
        SettingSwitch(
            p, "Disconnect Alert", "Sends screenshot if fishing HUD vanishes for 90s",
            config.discordDisconnectAlert,
        ) { v -> MacroRepository.updateConfig(context) { it.copy(discordDisconnectAlert = v) } }
        SettingSwitch(
            p, "Save Photos Locally (Rolling 100 Cap)", "Keep OFF for multi-day AFK to protect storage",
            config.saveLocalPhotos,
        ) { v -> MacroRepository.updateConfig(context) { it.copy(saveLocalPhotos = v) } }
    }

    TonalCard(p) {
        Text("ACCENT COLOR", color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ACCENT_PRESETS.forEach { hex ->
                val c = parseColorSafe(hex)
                val selected = config.accentHex.equals(hex, ignoreCase = true)
                Box(
                    modifier = Modifier
                        .size(if (selected) 34.dp else 28.dp)
                        .clip(CircleShape)
                        .background(c)
                        .clickable {
                            MacroRepository.updateConfig(context) { it.copy(accentHex = hex) }
                        }
                )
            }
        }
    }
}

@Composable
private fun TonalCard(p: TonalPalette, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(p.surface)
            .padding(14.dp)
    ) {
        content()
    }
}

@Composable
private fun StatTile(p: TonalPalette, label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = p.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(label, color = p.muted, fontSize = 11.sp)
    }
}

@Composable
private fun PermissionRow(
    p: TonalPalette,
    title: String,
    subtitle: String,
    ok: Boolean,
    actionText: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (ok) Color(0xFF22C55E) else Color(0xFFF59E0B))
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = p.muted, fontSize = 11.sp, lineHeight = 14.sp)
        }
        if (!ok) {
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.accent)
                    .clickable(onClick = onAction)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(actionText, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun CalibrationRow(
    p: TonalPalette,
    target: CalibrationTarget,
    rect: IntRect?,
    serviceRunning: Boolean,
    required: Boolean,
    autoLabel: String = "Not set",
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = target.title + if (required) " *" else "",
                color = p.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (rect != null) "${rect.w}×${rect.h} at (${rect.x}, ${rect.y})" else autoLabel,
                color = if (rect != null) Color(0xFF22C55E) else p.muted,
                fontSize = 11.5.sp,
            )
        }
        if (serviceRunning) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surfaceAlt)
                    .clickable { MacroRepository.onStartCalibration?.invoke(target) }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("Select", color = p.text, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SettingSlider(
    p: TonalPalette,
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = p.text, fontSize = 12.5.sp)
            Text(valueText, color = p.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = p.text,
                activeTrackColor = p.accent,
                inactiveTrackColor = p.surfaceAlt,
            ),
        )
    }
}

@Composable
private fun SettingSwitch(
    p: TonalPalette,
    label: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = p.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = p.muted, fontSize = 11.sp, lineHeight = 14.sp)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = p.accent,
                uncheckedThumbColor = p.muted,
                uncheckedTrackColor = p.surfaceAlt,
            ),
        )
    }
}
