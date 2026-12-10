package com.example.wakeonlanhomephone

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.wakeonlanhomephone.ui.components.*
import com.example.wakeonlanhomephone.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    private var wolService by mutableStateOf<WolListenerService?>(null)
    private var isBound by mutableStateOf(false)
    private var bindRequested = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as WolListenerService.LocalBinder
            wolService = binder.getService()
            isBound = true
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            wolService = null
            isBound = false
        }
    }

    @Suppress("DEPRECATION")
    private fun applyStartupWindowBackground() {
        val dark = when (ThemePreference(this).mode) {
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
            AppThemeMode.SYSTEM ->
                (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
        }
        val background = if (dark) 0xFF121214.toInt() else 0xFFF2F2F7.toInt()
        window.setBackgroundDrawable(ColorDrawable(background))
        // Android 15+ enforces edge-to-edge and ignores these legacy colours.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = background
            window.navigationBarColor = if (dark) 0xFF1C1C1E.toInt() else 0xFFE9E9EF.toInt()
        }
        WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = !dark
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyStartupWindowBackground()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

        setContent {
            val configManager = remember { MqttConfigManager(this) }
            val deviceManager = remember { DeviceManager(this) }

            // Load initial devices to state
            LaunchedEffect(Unit) {
                AppGlobalState.updateDevices(deviceManager.getDevices())
            }

            var isServiceRunning by remember { mutableStateOf(false) }
            LaunchedEffect(wolService) {
                wolService?.isRunning?.collect { running ->
                    isServiceRunning = running
                } ?: run {
                    isServiceRunning = false
                }
            }

            MainScreen(
                isServiceRunning = isServiceRunning,
                isBound = isBound,
                onStartService = {
                    Intent(this, WolListenerService::class.java).also { intent ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                        if (!isBound && !bindRequested) {
                            bindRequested = bindService(intent, connection, Context.BIND_AUTO_CREATE)
                        }
                    }
                },
                onStopService = {
                    Intent(this, WolListenerService::class.java).also { intent ->
                        if (bindRequested || isBound) {
                            try {
                                unbindService(connection)
                            } catch (_: IllegalArgumentException) {
                                // Not bound (anymore); nothing to release.
                            }
                            bindRequested = false
                            isBound = false
                            wolService = null
                        }
                        stopService(intent)
                    }
                },
                onStartMqtt = {
                    Intent(this, MqttWolService::class.java).also { intent ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                    }
                },
                onStopMqtt = {
                    Intent(this, MqttWolService::class.java).also { intent ->
                        stopService(intent)
                    }
                },
                onRestartMqttService = {
                    Intent(this, MqttWolService::class.java).also { intent ->
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                startForegroundService(intent)
                            } else {
                                startService(intent)
                            }
                        } catch (e: IllegalStateException) {
                            android.util.Log.e("MainActivity", "Cannot restart MQTT service", e)
                        }
                    }
                },
                configManager = configManager,
                deviceManager = deviceManager
            )
        }
    }

    override fun onStart() {
        super.onStart()
        if (!isBound && !bindRequested) {
            Intent(this, WolListenerService::class.java).also { intent ->
                bindRequested = bindService(intent, connection, 0)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (bindRequested || isBound) {
            try {
                unbindService(connection)
            } catch (_: IllegalArgumentException) {
                // The binding was already released by the system.
            }
            bindRequested = false
            isBound = false
            wolService = null
        }
    }
}



@Composable
fun MainScreen(
    isServiceRunning: Boolean,
    isBound: Boolean,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onStartMqtt: () -> Unit,
    onStopMqtt: () -> Unit,
    onRestartMqttService: () -> Unit,
    configManager: MqttConfigManager,
    deviceManager: DeviceManager
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val deviceProfileManager = remember { DeviceProfileManager(context) }
    var currentTab by rememberSaveable { mutableStateOf(Tab.Server) }
    var showAddDevice by remember { mutableStateOf(false) } 
    var deviceToEdit by remember { mutableStateOf<MqttDevice?>(null) } 

    // Service & Data State

    val logs by AppLogger.logs.collectAsState()
    val devices by AppGlobalState.devices.collectAsState()
    val deviceStatuses by AppGlobalState.deviceStatuses.collectAsState()
    val brokerUrl by AppGlobalState.brokerUrl.collectAsState()
    val mqttState by AppGlobalState.connectionState.collectAsState()

    // Update state lives here so a check or a download survives tab switches.
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }
    val updateManager = remember { UpdateManager(context) }
    var updateCheckResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var isCheckingForUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<DownloadProgress?>(null) }
    var installResult by remember { mutableStateOf<InstallResult?>(null) }
    var pendingPermissionApk by remember { mutableStateOf<File?>(null) }
    val availableUpdate = (updateCheckResult as? UpdateCheckResult.Available)?.info
    val isDownloading = downloadProgress is DownloadProgress.Downloading ||
        downloadProgress is DownloadProgress.Verifying

    // Silent check on launch; errors stay quiet until the user asks for a check.
    LaunchedEffect(Unit) {
        val result = updateManager.checkForUpdate(versionName)
        if (result is UpdateCheckResult.Available) {
            updateCheckResult = result
        }
    }

    val startUpdateCheck: () -> Unit = {
        if (!isCheckingForUpdate) {
            coroutineScope.launch {
                isCheckingForUpdate = true
                updateCheckResult = updateManager.checkForUpdate(versionName)
                isCheckingForUpdate = false
            }
        }
    }

    val startDownloadAndInstall: () -> Unit = {
        val info = (updateCheckResult as? UpdateCheckResult.Available)?.info
        if (info != null && !isDownloading) {
            coroutineScope.launch {
                installResult = null
                downloadProgress = DownloadProgress.Downloading(0L, info.apkSizeBytes)
                val result = updateManager.downloadAndVerify(info) { progress ->
                    downloadProgress = progress
                }
                downloadProgress = result
                if (result is DownloadProgress.Ready) {
                    // Let the card paint the "Opening installer…" state before the
                    // package installer activity takes over the screen.
                    delay(180)
                    val installed = updateManager.installApk(result.apkFile)
                    installResult = installed
                    if (installed == InstallResult.PermissionRequired) {
                        pendingPermissionApk = result.apkFile
                    }
                }
            }
        }
    }

    // Auto-retry the pending install once the user returns from the permission page.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val apk = pendingPermissionApk
                if (apk != null && updateManager.canInstallPackages()) {
                    pendingPermissionApk = null
                    installResult = updateManager.installApk(apk)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    WakeOnLanTheme {
        FrostBackground(modifier = Modifier.fillMaxSize()) {
            if (showAddDevice) {
            AddDeviceScreen(
                configManager = configManager,
                deviceToEdit = deviceToEdit,
                onCancel = { 
                    showAddDevice = false
                    deviceToEdit = null
                },
                onSave = { newDevice ->
                    if (deviceToEdit != null) {
                        deviceManager.updateDevice(newDevice)
                    } else {
                        deviceManager.addDevice(newDevice)
                    }
                    onRestartMqttService()
                    showAddDevice = false
                    deviceToEdit = null
                }
            )
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                // Main content area
                Crossfade(
                    targetState = currentTab,
                    animationSpec = tween(220),
                    label = "TabSwitch"
                ) { tab ->
                    when (tab) {
                        Tab.Server -> {
                            ServerScreen(
                                isRunning = isServiceRunning,
                                onStartService = {
                                    onStartService()
                                    onStartMqtt()
                                },
                                onStopService = {
                                    onStopService()
                                    onStopMqtt()
                                },
                                logs = logs,
                                onClearLogs = { AppLogger.clear() },
                                onSettings = { currentTab = Tab.Settings },
                                deviceProfileManager = deviceProfileManager,
                                onWakeComputer = { device ->
                                    coroutineScope.launch {
                                        val dispatcher = PcActionDispatcher(
                                            pcSecretProvider = { MqttConfigManager(context).getConfig().pcSecret }
                                        )
                                        val result = dispatcher.dispatch("WAKE:${device.mac}", "HomePhoneUI")
                                        if (result.isSuccess) {
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.toast_wake_broadcast, device.name, device.mac),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } else {
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.toast_send_failed,
                                                    (result as PcActionResult.Failure).error
                                                ),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                },
                                onPowerCommand = { device, action ->
                                    coroutineScope.launch {
                                        val dispatcher = PcActionDispatcher(
                                            pcSecretProvider = {
                                                val currentConfig = MqttConfigManager(context).getConfig()
                                                device.pcSecret.ifBlank { currentConfig.pcSecret }
                                            }
                                        )
                                        val result = dispatcher.dispatch("${action.uppercase()}:${device.ip}", "HomePhoneUI")
                                        if (result.isSuccess) {
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.toast_power_command_sent,
                                                    action,
                                                    device.name,
                                                    device.ip
                                                ),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } else {
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.toast_send_failed,
                                                    (result as PcActionResult.Failure).error
                                                ),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                },
                                availableUpdate = availableUpdate,
                                onUpdateClick = { currentTab = Tab.Settings }
                            )
                        }
                        Tab.Connections -> {
                            ConnectionsScreen(
                                devices = devices,
                                deviceStatuses = deviceStatuses,
                                mqttState = mqttState,
                                onAddDevice = { showAddDevice = true },
                                onDeleteDevice = { 
                                    deviceManager.removeDevice(it)
                                    onRestartMqttService()
                                },
                                onEditDevice = { device ->
                                    deviceToEdit = device
                                    showAddDevice = true
                                },
                                onToggleDevice = { device ->
                                    val isOnline = deviceStatuses[device.id] ?: false
                                    val payload = if (isOnline) device.offlinePayload else device.onlinePayload
                                    
                                    Intent(context, MqttWolService::class.java).also { intent ->
                                        intent.action = MqttWolService.ACTION_PUBLISH
                                        intent.putExtra(MqttWolService.EXTRA_TOPIC, device.topic)
                                        intent.putExtra(MqttWolService.EXTRA_MESSAGE, payload)
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                            context.startForegroundService(intent)
                                        } else {
                                            context.startService(intent)
                                        }
                                    }
                                    val action = if (isOnline) R.string.toast_device_disconnecting else R.string.toast_device_connecting
                                    Toast.makeText(context, context.getString(action), Toast.LENGTH_SHORT).show()
                                },
                                onSettings = { currentTab = Tab.Settings },
                                brokerUrl = brokerUrl
                            )
                        }
                        Tab.Settings -> {
                            NewSettingsScreen(
                                configManager = configManager,
                                mqttState = mqttState,
                                versionName = versionName,
                                checkResult = updateCheckResult,
                                isChecking = isCheckingForUpdate,
                                downloadProgress = downloadProgress,
                                installResult = installResult,
                                onCheckForUpdate = startUpdateCheck,
                                onDownloadAndInstall = startDownloadAndInstall,
                                onSave = { onRestartMqttService() }
                            )
                        }
                    }
                }
                
                // Floating navigation bar
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                ) {
                    GlassNavBar {
                        // Server tab
                        GlassNavItem(
                            selected = currentTab == Tab.Server,
                            onClick = { currentTab = Tab.Server },
                            icon = { Icon(Icons.Default.Home, contentDescription = null, modifier = Modifier.size(24.dp)) },
                            label = stringResource(R.string.tab_server),
                            selectedColor = AccentEmerald
                        )
                        
                        // MQTT tab
                        GlassNavItem(
                            selected = currentTab == Tab.Connections,
                            onClick = { currentTab = Tab.Connections },
                            icon = { Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(24.dp)) },
                            label = "MQTT",
                            selectedColor = AccentEmerald
                        )
                        
                        // Settings tab
                        GlassNavItem(
                            selected = currentTab == Tab.Settings,
                            onClick = { currentTab = Tab.Settings },
                            icon = { Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(24.dp)) },
                            label = stringResource(R.string.tab_settings),
                            selectedColor = AccentEmerald
                        )
                    }
                }
            }
            }

            if (installResult == InstallResult.PermissionRequired) {
                AlertDialog(
                    onDismissRequest = {
                        pendingPermissionApk = null
                        installResult = null
                        downloadProgress = null
                    },
                    title = { Text(stringResource(R.string.update_permission_title)) },
                    text = { Text(stringResource(R.string.update_permission_message)) },
                    confirmButton = {
                        val canInstall = updateManager.canInstallPackages()
                        TextButton(
                            onClick = {
                                val apk = pendingPermissionApk
                                if (apk != null) {
                                    val result = updateManager.installApk(apk)
                                    installResult = result
                                    if (result != InstallResult.PermissionRequired) {
                                        pendingPermissionApk = null
                                    }
                                } else {
                                    installResult = null
                                }
                            }
                        ) {
                            Text(
                                stringResource(
                                    if (canInstall) R.string.update_permission_retry
                                    else R.string.update_permission_allow
                                )
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                pendingPermissionApk = null
                                installResult = null
                                downloadProgress = null
                            }
                        ) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                )
            }
        }
    }
}

enum class Tab {
    Server,
    Connections,
    Settings
}
        


/**
 * Refined Settings screen with precision dark hardware styling
 */
@Composable
fun NewSettingsScreen(
    configManager: MqttConfigManager,
    mqttState: MqttConnectionState,
    versionName: String,
    checkResult: UpdateCheckResult?,
    isChecking: Boolean,
    downloadProgress: DownloadProgress?,
    installResult: InstallResult?,
    onCheckForUpdate: () -> Unit,
    onDownloadAndInstall: () -> Unit,
    onSave: () -> Unit
) {
    val context = LocalContext.current
    val isDownloading = downloadProgress is DownloadProgress.Downloading ||
        downloadProgress is DownloadProgress.Verifying

    val themePreference = remember { ThemePreference(context) }
    val currentTheme = themePreference.mode

    val currentConfig = remember { configManager.getConfig() }
    var brokerHost by remember { mutableStateOf(currentConfig.host) }
    var brokerPort by remember { mutableStateOf(if (currentConfig.port > 0) currentConfig.port.toString() else if (currentConfig.useSsl) "8883" else "1883") }
    var brokerUser by remember { mutableStateOf(currentConfig.username) }
    var brokerPass by remember { mutableStateOf(currentConfig.password) }
    var brokerTopic by remember { mutableStateOf(currentConfig.topic) }
    var useSsl by remember { mutableStateOf(currentConfig.useSsl) }
    var autoConnect by remember { mutableStateOf(currentConfig.autoConnect) }
    var isPasswordVisible by remember { mutableStateOf(false) }
    var helperSecret by remember { mutableStateOf(currentConfig.helperSecret) }
    var pcSecret by remember { mutableStateOf(currentConfig.pcSecret) }
    var helperSecretVisible by remember { mutableStateOf(false) }
    var pcSecretVisible by remember { mutableStateOf(false) }
    val lastError by AppGlobalState.lastErrorMessage.collectAsState()
    
    Column(modifier = Modifier.fillMaxSize()) {
        // Large iOS-style title
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 48.dp, start = 20.dp, end = 20.dp, bottom = 8.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_title),
                style = FrostLargeTitle,
                color = FrostTextPrimary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.settings_subtitle),
                style = FrostCaption,
                color = FrostTextSecondary
            )
        }

        // Grouped content
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 120.dp)
        ) {
            item {
                Column {
                    SectionHeader(stringResource(R.string.settings_mqtt_panel_title))
                    GlassPanel(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .background(FrostAccentDim, RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Share,
                                        contentDescription = null,
                                        tint = FrostAccent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "MQTT",
                                        style = FrostCallout,
                                        color = FrostTextPrimary
                                    )
                                    Text(
                                        text = brokerHost.ifBlank { "—" },
                                        style = FrostCaption,
                                        color = FrostTextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            MqttStatusPill(mqttState)
                        }

                        if (mqttState == MqttConnectionState.FAILED && !lastError.isNullOrEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = FrostDangerDim,
                                border = androidx.compose.foundation.BorderStroke(1.dp, FrostDangerBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_connection_error, lastError ?: ""),
                                    color = FrostTextPrimary,
                                    style = FrostCaption,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider(color = FrostBorderSubtle)
                        Spacer(Modifier.height(14.dp))

                        SettingsField(
                            label = "Broker Host / URL",
                            value = brokerHost,
                            onValueChange = { brokerHost = it },
                            placeholder = "io.adafruit.com"
                        )

                        Spacer(Modifier.height(14.dp))

                        SettingsField(
                            label = "Port",
                            value = brokerPort,
                            onValueChange = { brokerPort = it },
                            placeholder = if (useSsl) "8883" else "1883"
                        )

                        Spacer(Modifier.height(10.dp))

                        SettingsSwitchRow(
                            label = stringResource(R.string.settings_ssl_encryption),
                            checked = useSsl,
                            onCheckedChange = { checked ->
                                useSsl = checked
                                if (checked && brokerPort == "1883") brokerPort = "8883"
                                else if (!checked && brokerPort == "8883") brokerPort = "1883"
                            }
                        )

                        SettingsDivider()

                        SettingsField(
                            label = stringResource(R.string.settings_username_label),
                            value = brokerUser,
                            onValueChange = { brokerUser = it },
                            placeholder = "username"
                        )

                        SettingsDivider()

                        SettingsField(
                            label = "Password (Adafruit AIO Key)",
                            value = brokerPass,
                            onValueChange = { brokerPass = it },
                            placeholder = "aio_xxxxxxxxxxxxxxxxxxxxxxxx",
                            visualTransformation = if (isPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { isPasswordVisible = !isPasswordVisible }) {
                                    Icon(
                                        imageVector = if (isPasswordVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                        contentDescription = if (isPasswordVisible) stringResource(R.string.password_hide) else stringResource(R.string.password_show),
                                        tint = if (isPasswordVisible) FrostAccent else FrostTextSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        )

                        SettingsDivider()

                        SettingsField(
                            label = stringResource(R.string.settings_topic_label),
                            value = brokerTopic,
                            onValueChange = { brokerTopic = it },
                            placeholder = "username/feeds/feed-name"
                        )

                        SettingsDivider()

                        SettingsSwitchRow(
                            label = stringResource(R.string.settings_auto_connect),
                            checked = autoConnect,
                            onCheckedChange = { autoConnect = it }
                        )
                    }
                }
            }

            item {
                Button(
                    onClick = {
                        val parsedPort = brokerPort.toIntOrNull() ?: if (useSsl) 8883 else 1883
                        // Keep scheme/port/path/IPv6; MqttEndpoint parses it.
                        val cleanHost = brokerHost.trim()
                        // Read fresh: secrets may have been generated meanwhile.
                        val freshConfig = configManager.getConfig()

                        configManager.saveConfig(
                            freshConfig.copy(
                                host = cleanHost,
                                port = parsedPort,
                                username = brokerUser.trim(),
                                password = brokerPass.trim(),
                                useSsl = useSsl,
                                topic = brokerTopic.trim().ifEmpty { freshConfig.topic },
                                autoConnect = autoConnect,
                                helperSecret = helperSecret.trim(),
                                pcSecret = pcSecret.trim()
                            )
                        )
                        onSave()
                        Toast.makeText(context, context.getString(R.string.toast_mqtt_saved), Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FrostAccent,
                        contentColor = Color.White
                    )
                ) {
                    Icon(Icons.Default.Done, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.settings_save_reconnect),
                        color = Color.White,
                        style = FrostCallout,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Security / shared secrets
            item {
                Column {
                    SectionHeader(stringResource(R.string.settings_security_title))
                    Text(
                        text = stringResource(R.string.settings_security_description),
                        color = FrostTextSecondary,
                        style = FrostCaption,
                        modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
                    )
                    GlassPanel(modifier = Modifier.fillMaxWidth()) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SettingsField(
                                label = stringResource(R.string.settings_helper_secret_label),
                                value = helperSecret,
                                onValueChange = { helperSecret = it },
                                placeholder = stringResource(R.string.settings_helper_secret_label),
                                visualTransformation = if (helperSecretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { helperSecretVisible = !helperSecretVisible }) {
                                        Icon(
                                            imageVector = if (helperSecretVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                            contentDescription = if (helperSecretVisible) stringResource(R.string.password_hide) else stringResource(R.string.password_show),
                                            tint = FrostTextSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = {
                                    helperSecret = CommandAuth.generateSecret()
                                    helperSecretVisible = true
                                }) {
                                    Text(stringResource(R.string.security_generate), color = FrostAccent, style = FrostCaption)
                                }
                                TextButton(
                                    enabled = helperSecret.isNotBlank(),
                                    onClick = {
                                        val clip = android.content.ClipData.newPlainText(
                                            context.getString(R.string.settings_helper_secret_label),
                                            helperSecret
                                        )
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            clip.description.extras = android.os.PersistableBundle().apply {
                                                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                            }
                                        }
                                        clipboard?.setPrimaryClip(clip)
                                        Toast.makeText(context, context.getString(R.string.toast_secret_copied), Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Text(stringResource(R.string.security_copy), color = FrostTextSecondary, style = FrostCaption)
                                }
                            }

                            SettingsField(
                                label = stringResource(R.string.settings_pc_secret_label),
                                value = pcSecret,
                                onValueChange = { pcSecret = it },
                                placeholder = stringResource(R.string.settings_pc_secret_label),
                                visualTransformation = if (pcSecretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { pcSecretVisible = !pcSecretVisible }) {
                                        Icon(
                                            imageVector = if (pcSecretVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                            contentDescription = if (pcSecretVisible) stringResource(R.string.password_hide) else stringResource(R.string.password_show),
                                            tint = FrostTextSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = {
                                    val clip = clipboard?.primaryClip
                                    val pasted = if (clip != null && clip.itemCount > 0) {
                                        clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                                    } else {
                                        ""
                                    }
                                    if (pasted.isNotBlank()) pcSecret = pasted.trim()
                                }) {
                                    Text(stringResource(R.string.security_paste), color = FrostTextSecondary, style = FrostCaption)
                                }
                            }
                            if (pcSecret.isBlank()) {
                                Text(
                                    text = stringResource(R.string.security_pc_secret_missing_hint),
                                    color = FrostWarning,
                                    style = FrostCaption
                                )
                            }

                            // Persist secrets without requiring the user to scroll back to
                            // the MQTT "Save & reconnect" button.
                            Button(
                                onClick = {
                                    val freshConfig = configManager.getConfig()
                                    configManager.saveConfig(
                                        freshConfig.copy(
                                            helperSecret = helperSecret.trim(),
                                            pcSecret = pcSecret.trim()
                                        )
                                    )
                                    // Deliberately no onSave(): secrets are read fresh by
                                    // WolListenerService/PcActionDispatcher, and TCP-only
                                    // users must not start the MQTT foreground service.
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.toast_secrets_saved),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FrostAccent,
                                    contentColor = Color.White
                                )
                            ) {
                                Icon(Icons.Default.Done, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(R.string.settings_save_secrets),
                                    color = Color.White,
                                    style = FrostCaption,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // About / updates
            item {
                Column {
                    SectionHeader(stringResource(R.string.about_title))
                    GlassPanel(modifier = Modifier.fillMaxWidth()) {
                        val availableInfo = (checkResult as? UpdateCheckResult.Available)?.info
                        val latestVersionLabel = when {
                            availableInfo != null -> availableInfo.tagName
                            checkResult is UpdateCheckResult.UpToDate -> "v$versionName"
                            else -> "—"
                        }
                        val isOpeningInstaller = downloadProgress is DownloadProgress.Ready &&
                            (installResult == null || installResult == InstallResult.PermissionRequired)
                        val isInstallBusy = isDownloading || isOpeningInstaller
                        val statusText = when {
                            isChecking -> stringResource(R.string.update_checking)
                            availableInfo != null ->
                                stringResource(R.string.update_available, availableInfo.tagName)
                            checkResult is UpdateCheckResult.UpToDate ->
                                stringResource(R.string.update_latest)
                            checkResult is UpdateCheckResult.Error ->
                                stringResource(R.string.update_check_failed, checkResult.message)
                            else -> stringResource(R.string.update_status_idle)
                        }
                        val statusColor = when {
                            availableInfo != null -> FrostTextPrimary
                            checkResult is UpdateCheckResult.Error -> FrostDanger
                            else -> FrostTextSecondary
                        }

                        // 1. Current version.
                        UpdateVersionRow(
                            label = stringResource(R.string.update_current_version),
                            value = "v$versionName"
                        )
                        Spacer(Modifier.height(8.dp))

                        // 2. Latest version.
                        UpdateVersionRow(
                            label = stringResource(R.string.update_latest_version),
                            value = latestVersionLabel
                        )

                        // 3. Release notes.
                        if (availableInfo != null && availableInfo.releaseNotes.isNotBlank()) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = stringResource(R.string.update_release_notes_title),
                                color = FrostTextSecondary,
                                style = FrostCaption
                            )
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = FrostSurfaceElevated,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(max = 180.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(12.dp)
                                ) {
                                    Text(
                                        text = availableInfo.releaseNotes,
                                        color = FrostTextSecondary,
                                        style = FrostCaption
                                    )
                                }
                            }
                        }

                        // 4. Status area: every updater state stays in this card.
                        Spacer(Modifier.height(14.dp))
                        when {
                            installResult == InstallResult.Launched -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = FrostSuccess,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.update_installer_opened),
                                        color = FrostSuccess,
                                        style = FrostCaption
                                    )
                                }
                            }
                            installResult is InstallResult.Error -> {
                                Text(
                                    text = installResult.message,
                                    color = FrostDanger,
                                    style = FrostCaption
                                )
                            }
                            downloadProgress is DownloadProgress.Error -> {
                                Text(
                                    text = downloadProgress.message,
                                    color = FrostDanger,
                                    style = FrostCaption
                                )
                            }
                            downloadProgress is DownloadProgress.Downloading -> {
                                val total = downloadProgress.totalBytes
                                val fraction = if (total > 0) {
                                    (downloadProgress.bytesRead.toFloat() / total.toFloat())
                                        .coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                val percent = (fraction * 100f).toInt().coerceIn(0, 100)
                                Column {
                                    LinearProgressIndicator(
                                        progress = { fraction },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = FrostAccent,
                                        trackColor = FrostBorderSubtle
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.update_downloading_percent,
                                            percent
                                        ),
                                        color = FrostTextSecondary,
                                        style = FrostCaption
                                    )
                                }
                            }
                            downloadProgress is DownloadProgress.Verifying -> {
                                Column {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = FrostAccent,
                                        trackColor = FrostBorderSubtle
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(R.string.update_verifying),
                                        color = FrostTextSecondary,
                                        style = FrostCaption
                                    )
                                }
                            }
                            isOpeningInstaller -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        color = FrostAccent,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.update_opening_installer),
                                        color = FrostTextSecondary,
                                        style = FrostCaption
                                    )
                                }
                            }
                            else -> {
                                Text(
                                    text = statusText,
                                    color = statusColor,
                                    style = FrostCaption
                                )
                            }
                        }

                        // 5. Primary action: fixed 44 dp height; while busy it morphs
                        // in place into a centered spinner instead of resizing.
                        Spacer(Modifier.height(16.dp))
                        if (availableInfo != null) {
                            UpdateDownloadButton(
                                busy = isInstallBusy,
                                onClick = onDownloadAndInstall
                            )
                        } else {
                            OutlinedButton(
                                onClick = onCheckForUpdate,
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = CircleShape,
                                border = androidx.compose.foundation.BorderStroke(1.dp, FrostBorderStandard),
                                enabled = !isChecking,
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = FrostTextPrimary,
                                    disabledContentColor = FrostTextPrimary
                                )
                            ) {
                                if (isChecking) {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            color = FrostAccent,
                                            strokeWidth = 2.dp
                                        )
                                    }
                                } else {
                                    Text(
                                        stringResource(R.string.update_check_now),
                                        color = FrostTextPrimary,
                                        style = FrostCaption,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))

                    TextButton(
                        onClick = {
                            try {
                                val intent = Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://github.com/pinchiu/wake-on-lan-for-android/releases")
                                )
                                context.startActivity(intent)
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.about_view_releases_failed),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    ) {
                        Text(
                            stringResource(R.string.about_view_releases),
                            color = FrostAccent,
                            style = FrostCaption
                        )
                    }
                }
            }

            // Appearance
            item {
                Column {
                    SectionHeader(stringResource(R.string.settings_appearance_title))
                    Text(
                        text = stringResource(R.string.settings_appearance_description),
                        color = FrostTextSecondary,
                        style = FrostCaption,
                        modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
                    )
                    GlassPanel(modifier = Modifier.fillMaxWidth()) {
                        SettingsChoiceRow(
                            label = stringResource(R.string.theme_system),
                            selected = currentTheme == AppThemeMode.SYSTEM,
                            onClick = {
                                themePreference.mode = AppThemeMode.SYSTEM
                                (context as? Activity)?.recreate()
                            }
                        )
                        HorizontalDivider(color = FrostBorderSubtle)
                        SettingsChoiceRow(
                            label = stringResource(R.string.theme_light),
                            selected = currentTheme == AppThemeMode.LIGHT,
                            onClick = {
                                themePreference.mode = AppThemeMode.LIGHT
                                (context as? Activity)?.recreate()
                            }
                        )
                        HorizontalDivider(color = FrostBorderSubtle)
                        SettingsChoiceRow(
                            label = stringResource(R.string.theme_dark),
                            selected = currentTheme == AppThemeMode.DARK,
                            onClick = {
                                themePreference.mode = AppThemeMode.DARK
                                (context as? Activity)?.recreate()
                            }
                        )
                    }
                }
            }

            // Language
            item {
                Column {
                    SectionHeader(stringResource(R.string.settings_language_title))
                    Text(
                        text = stringResource(R.string.settings_language_description),
                        color = FrostTextSecondary,
                        style = FrostCaption,
                        modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
                    )
                    GlassPanel(modifier = Modifier.fillMaxWidth()) {
                        val currentLanguage = AppLocale.currentTag(context)
                        SettingsChoiceRow(
                            label = stringResource(R.string.language_system),
                            selected = currentLanguage == AppLocale.TAG_SYSTEM,
                            onClick = { AppLocale.set(context, AppLocale.TAG_SYSTEM) }
                        )
                        HorizontalDivider(color = FrostBorderSubtle)
                        SettingsChoiceRow(
                            label = stringResource(R.string.language_chinese_traditional),
                            selected = currentLanguage == AppLocale.TAG_TRADITIONAL_CHINESE,
                            onClick = { AppLocale.set(context, AppLocale.TAG_TRADITIONAL_CHINESE) }
                        )
                        HorizontalDivider(color = FrostBorderSubtle)
                        SettingsChoiceRow(
                            label = stringResource(R.string.language_english),
                            selected = currentLanguage == AppLocale.TAG_ENGLISH,
                            onClick = { AppLocale.set(context, AppLocale.TAG_ENGLISH) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = FrostCaption,
        color = FrostTextSecondary,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}

@Composable
private fun UpdateVersionRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = FrostTextSecondary,
            style = FrostCaption,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            color = FrostTextPrimary,
            style = FrostCallout,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Download & install CTA. Keeps a fixed 44 dp height, springs to 0.965 while
 * pressed, emits a light haptic on press, and morphs into a centered spinner
 * in place while the updater is busy.
 */
@Composable
private fun UpdateDownloadButton(
    busy: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.965f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 500f),
        label = "updateDownloadScale"
    )

    LaunchedEffect(isPressed) {
        if (isPressed) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .scale(scale),
        shape = CircleShape,
        enabled = !busy,
        interactionSource = interactionSource,
        colors = ButtonDefaults.buttonColors(
            containerColor = FrostAccent,
            contentColor = Color.White,
            disabledContainerColor = FrostAccent,
            disabledContentColor = Color.White
        )
    ) {
        Crossfade(
            targetState = busy,
            animationSpec = tween(160),
            label = "updateButtonMorph"
        ) { isBusy ->
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.update_download_and_install),
                            color = Color.White,
                            style = FrostCaption,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDivider() {
    Spacer(Modifier.height(14.dp))
    HorizontalDivider(color = FrostBorderSubtle)
    Spacer(Modifier.height(14.dp))
}

@Composable
private fun SettingsField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: @Composable (() -> Unit)? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = FrostTextSecondary, style = FrostCaption)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder, color = FrostTextTertiary, style = FrostCaption) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = FrostTextPrimary,
                unfocusedTextColor = FrostTextPrimary,
                focusedBorderColor = FrostAccentBorder,
                unfocusedBorderColor = FrostBorderSubtle,
                focusedContainerColor = FrostSurfaceElevated,
                unfocusedContainerColor = FrostSurfaceElevated,
                cursorColor = FrostAccent,
                focusedPlaceholderColor = FrostTextTertiary,
                unfocusedPlaceholderColor = FrostTextTertiary
            ),
            textStyle = FrostBody.copy(fontSize = 15.sp),
            shape = RoundedCornerShape(14.dp),
            visualTransformation = visualTransformation,
            trailingIcon = trailingIcon
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = FrostTextPrimary,
            style = FrostBody.copy(fontSize = 15.sp),
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = FrostAccent,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = FrostSegmentTrack
            )
        )
    }
}

@Composable
private fun MqttStatusPill(state: MqttConnectionState) {
    val accent = when (state) {
        MqttConnectionState.CONNECTED -> FrostSuccess
        MqttConnectionState.CONNECTING -> FrostWarning
        MqttConnectionState.FAILED -> FrostDanger
        MqttConnectionState.DISCONNECTED -> FrostTextTertiary
    }
    val background = when (state) {
        MqttConnectionState.CONNECTED -> FrostSuccessDim
        MqttConnectionState.CONNECTING -> FrostWarningDim
        MqttConnectionState.FAILED -> FrostDangerDim
        MqttConnectionState.DISCONNECTED -> Color.White.copy(alpha = 0.46f)
    }
    val label = when (state) {
        MqttConnectionState.CONNECTED -> R.string.mqtt_status_connected
        MqttConnectionState.CONNECTING -> R.string.mqtt_status_connecting
        MqttConnectionState.FAILED -> R.string.mqtt_status_failed
        MqttConnectionState.DISCONNECTED -> R.string.mqtt_status_disconnected
    }

    Surface(
        shape = CircleShape,
        color = background,
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.22f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state == MqttConnectionState.CONNECTED || state == MqttConnectionState.CONNECTING) {
                AnimatedPingDot(color = accent, size = 6.dp)
            } else {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(accent, CircleShape)
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(label),
                color = if (state == MqttConnectionState.DISCONNECTED) FrostTextSecondary else FrostTextPrimary,
                style = FrostMicro
            )
        }
    }
}

@Composable
private fun SettingsChoiceRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { if (!selected) onClick() }
            .padding(horizontal = 4.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = FrostTextPrimary,
            style = FrostBody.copy(fontSize = 15.sp),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
        if (selected) {
            Icon(
                imageVector = Icons.Default.Done,
                contentDescription = null,
                tint = FrostAccent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
