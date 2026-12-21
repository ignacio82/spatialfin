package dev.jdtech.jellyfin.player.beam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.core.util.QrCodeDecoder
import dev.jdtech.jellyfin.core.util.rememberQrBitmap
import dev.jdtech.jellyfin.models.SyncPlayGroup
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.service.LocalSyncSessionManager
import dev.spatialfin.localsync.service.LocalSyncUiState
import dev.spatialfin.localsync.service.WatchTogetherHostEngine
import dev.spatialfin.localsync.service.WatchTogetherHostOptions
import dev.spatialfin.localsync.service.WatchTogetherHostPlan
import dev.spatialfin.localsync.service.WatchTogetherPreferredMode
import dev.spatialfin.localsync.service.WatchTogetherRoutingPolicy
import dev.spatialfin.localsync.service.WatchTogetherVideoOption
import dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost
import dev.spatialfin.localsync.transport.HotspotPreFlightResult
import dev.spatialfin.localsync.transport.PairingCodec
import dev.spatialfin.localsync.transport.QrDecodeResult
import dev.spatialfin.unified.applock.SystemModalGraceState
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Pure-ZXing + CameraX QR scanner view (zero ML Kit / Play Services).
 * Reusable across `:player:beam` and `:shell:beam`.
 */
@Composable
fun LocalSyncQrScannerView(
    onQrDecoded: (String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!hasCameraPermission) {
            Text(
                text = "Camera permission is required to scan the Host's Watch Together QR code.",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Allow Camera")
                }
                OutlinedButton(onClick = onCancel) {
                    Text("Cancel")
                }
            }
            return
        }

        val delivered = remember { AtomicBoolean(false) }
        val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
        var useFrontCamera by remember { mutableStateOf(false) }
        var scanHint by remember { mutableStateOf<String?>(null) }
        var boundCamera by remember { mutableStateOf<Camera?>(null) }
        var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
        val cameraProviderFuture = remember(context) { ProcessCameraProvider.getInstance(context) }

        DisposableEffect(Unit) {
            onDispose {
                runCatching {
                    if (cameraProviderFuture.isDone) {
                        cameraProviderFuture.get().unbindAll()
                    }
                }
                analyzerExecutor.shutdownNow()
            }
        }

        // Trigger periodic center auto-focus so dense phone-screen QR codes lock focus cleanly.
        LaunchedEffect(boundCamera, previewViewRef) {
            val cam = boundCamera ?: return@LaunchedEffect
            val pv = previewViewRef ?: return@LaunchedEffect
            while (true) {
                runCatching {
                    val factory = pv.meteringPointFactory
                    val point = factory.createPoint(0.5f, 0.5f)
                    val action = FocusMeteringAction.Builder(point)
                        .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                        .build()
                    cam.cameraControl.startFocusAndMetering(action)
                }
                kotlinx.coroutines.delay(2_500L)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .clip(RoundedCornerShape(16.dp))
                .border(1.dp, Color(0xFF4FC3F7).copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .clickable {
                    val cam = boundCamera ?: return@clickable
                    val pv = previewViewRef ?: return@clickable
                    runCatching {
                        val point = pv.meteringPointFactory.createPoint(0.5f, 0.5f)
                        cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                    }
                },
        ) {
            androidx.compose.runtime.key(useFrontCamera) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val previewView = PreviewView(ctx).apply {
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                        }
                        previewViewRef = previewView
                        cameraProviderFuture.addListener(
                            {
                                runCatching {
                                    val provider = cameraProviderFuture.get()
                                    val previewSelector = ResolutionSelector.Builder()
                                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                                        .setResolutionStrategy(
                                            ResolutionStrategy(
                                                Size(1280, 720),
                                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                            ),
                                        )
                                        .build()
                                    val analysisSelector = ResolutionSelector.Builder()
                                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                                        .setResolutionStrategy(
                                            ResolutionStrategy(
                                                Size(1920, 1080),
                                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                            ),
                                        )
                                        .build()
                                    val preview = Preview.Builder()
                                        .setResolutionSelector(previewSelector)
                                        .build()
                                        .also { it.surfaceProvider = previewView.surfaceProvider }
                                    val analysis = ImageAnalysis.Builder()
                                        .setResolutionSelector(analysisSelector)
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                    var loggedFirstFrame = false
                                    analysis.setAnalyzer(analyzerExecutor) { proxy ->
                                        try {
                                            if (delivered.get()) return@setAnalyzer
                                            val plane = proxy.planes.firstOrNull() ?: return@setAnalyzer
                                            val buffer = plane.buffer
                                            val bytes = ByteArray(buffer.remaining())
                                            buffer.get(bytes)
                                            if (!loggedFirstFrame) {
                                                loggedFirstFrame = true
                                                Timber.i(
                                                    "LocalSyncPlay: QR scanner frame %dx%d stride=%d rot=%d front=%b",
                                                    proxy.width,
                                                    proxy.height,
                                                    plane.rowStride,
                                                    proxy.imageInfo.rotationDegrees,
                                                    useFrontCamera,
                                                )
                                            }
                                            val decoded = QrCodeDecoder.decodeYuv(
                                                yData = bytes,
                                                width = proxy.width,
                                                height = proxy.height,
                                                rowStride = plane.rowStride,
                                                rotationDegrees = proxy.imageInfo.rotationDegrees,
                                            )
                                            if (decoded != null) {
                                                when (val res = PairingCodec.decodeQrPayload(decoded)) {
                                                    is QrDecodeResult.Valid -> {
                                                        if (delivered.compareAndSet(false, true)) {
                                                            Timber.i("LocalSyncPlay: Decoded valid Watch Together QR (%s)", res.payload.mode)
                                                            previewView.post { onQrDecoded(decoded) }
                                                        }
                                                    }
                                                    is QrDecodeResult.IncompatibleVersion -> {
                                                        Timber.w("LocalSyncPlay: Incompatible QR version: %s", res.message)
                                                        previewView.post { scanHint = res.message }
                                                    }
                                                    is QrDecodeResult.Invalid -> {
                                                        Timber.d("LocalSyncPlay: Ignored non-Watch-Together QR: %s", res.message)
                                                        previewView.post { scanHint = res.message }
                                                    }
                                                }
                                            }
                                        } finally {
                                            proxy.close()
                                        }
                                    }
                                    val selector = when {
                                        useFrontCamera && provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                                            CameraSelector.DEFAULT_FRONT_CAMERA
                                        !useFrontCamera && provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                                            CameraSelector.DEFAULT_BACK_CAMERA
                                        provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                                            CameraSelector.DEFAULT_BACK_CAMERA
                                        else -> CameraSelector.DEFAULT_FRONT_CAMERA
                                    }
                                    provider.unbindAll()
                                    val camera = provider.bindToLifecycle(
                                        lifecycleOwner,
                                        selector,
                                        preview,
                                        analysis,
                                    )
                                    boundCamera = camera
                                    // Apply gentle 1.5x zoom on back camera so a phone QR fills
                                    // the viewfinder cleanly at comfortable hand distance.
                                    if (!useFrontCamera) {
                                        val zoomState = camera.cameraInfo.zoomState.value
                                        val targetZoom = 1.5f.coerceIn(
                                            zoomState?.minZoomRatio ?: 1.0f,
                                            zoomState?.maxZoomRatio ?: 1.0f,
                                        )
                                        camera.cameraControl.setZoomRatio(targetZoom)
                                    }
                                }.onFailure { err ->
                                    Timber.w(err, "LocalSyncPlay: CameraX bind failed")
                                    scanHint = "Camera error: ${err.localizedMessage ?: "unable to start camera"}"
                                }
                            },
                            ContextCompat.getMainExecutor(ctx),
                        )
                        previewView
                    },
                )
            }
            // Subtle centered viewfinder square guide
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(200.dp)
                    .border(2.dp, Color(0xFF4FC3F7).copy(alpha = 0.7f), RoundedCornerShape(16.dp)),
            )
            // Flip camera button (helpful on tablets)
            Surface(
                onClick = { useFrontCamera = !useFrontCamera },
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cameraswitch,
                    contentDescription = "Switch camera",
                    tint = Color.White,
                    modifier = Modifier.padding(8.dp).size(20.dp),
                )
            }
        }
        Text(
            text = scanHint ?: "Center the Host's QR code inside the frame (tap preview to refocus)",
            color = if (scanHint != null) Color(0xFFFFCC80) else Color.White.copy(alpha = 0.78f),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { useFrontCamera = !useFrontCamera }) {
                Text(if (useFrontCamera) "Use Back Camera" else "Use Front Camera")
            }
            OutlinedButton(onClick = onCancel) {
                Text("Back")
            }
        }
    }
}

/**
 * Unified, protocol-free Watch Together dialog shown inside `BeamPlayerActivity`.
 *
 * SpatialFin automatically selects Local Watch Together (Same Wi-Fi or Direct Offline) vs.
 * Jellyfin SyncPlay in the background based on where the currently loaded video lives and whether
 * the device is on Wi-Fi / online.
 */
@Composable
fun LocalWatchTogetherPlayerDialog(
    sessionManager: LocalSyncSessionManager,
    systemModalGraceState: SystemModalGraceState,
    jellyfinSyncPlayState: PlayerViewModel.SyncPlayUiState,
    canHostCurrentItem: Boolean,
    currentMediaUriString: String?,
    isCurrentItemJellyfin: Boolean,
    canUseServerSyncPlay: Boolean,
    autoStartOnOpen: Boolean = false,
    preferredMode: WatchTogetherPreferredMode = WatchTogetherPreferredMode.AUTO,
    statsForNerdsEnabled: Boolean,
    onToggleStatsForNerds: () -> Unit,
    onStartHost: (LocalSyncUnderlay) -> Unit,
    onJoinedAsGuest: () -> Unit,
    onRefreshJellyfinGroups: () -> Unit,
    onCreateJellyfinGroup: () -> Unit,
    onJoinJellyfinGroup: (UUID) -> Unit,
    onLeaveJellyfinGroup: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uiState by sessionManager.uiState.collectAsStateWithLifecycle()
    val discoveredHosts by sessionManager.discoveredHosts.collectAsStateWithLifecycle()
    var showScanner by remember { mutableStateOf(false) }
    var showHotspotConfirmHint by remember { mutableStateOf<String?>(null) }
    var manualHostText by remember { mutableStateOf("") }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var autoStartTriggered by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val hotspotPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
        arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
    }
    var pendingHostUnderlay by remember { mutableStateOf<LocalSyncUnderlay?>(null) }
    val hotspotPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val underlay = pendingHostUnderlay
        pendingHostUnderlay = null
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            results[Manifest.permission.NEARBY_WIFI_DEVICES] == true
        } else {
            results[Manifest.permission.ACCESS_FINE_LOCATION] == true
        }
        if (granted && underlay != null) {
            onStartHost(underlay)
        }
    }

    val requestLocalHost: (LocalSyncUnderlay) -> Unit = { underlay ->
        val needsPerm = underlay == LocalSyncUnderlay.HOTSPOT &&
            hotspotPermissions.any { perm ->
                ContextCompat.checkSelfPermission(context, perm) !=
                    PackageManager.PERMISSION_GRANTED
            }
        if (needsPerm) {
            pendingHostUnderlay = underlay
            hotspotPermissionLauncher.launch(hotspotPermissions)
        } else {
            onStartHost(underlay)
        }
    }

    val isActiveAny = uiState.active || jellyfinSyncPlayState.activeGroup != null
    val hasLan = remember(uiState.active, currentMediaUriString) { sessionManager.hasPhysicalLanIpv4() }
    val hostOptions = remember(currentMediaUriString, isCurrentItemJellyfin, canUseServerSyncPlay, hasLan) {
        WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = currentMediaUriString,
            isJellyfinItem = isCurrentItemJellyfin,
            isServerOnline = canUseServerSyncPlay,
            hasLanIpv4 = hasLan,
            supportsHotspot = true,
        )
    }

    val startHostEngine: (WatchTogetherHostEngine) -> Unit = { engine ->
        when (engine) {
            WatchTogetherHostEngine.LOCAL_LAN -> requestLocalHost(LocalSyncUnderlay.LAN)
            WatchTogetherHostEngine.LOCAL_HOTSPOT -> requestLocalHost(LocalSyncUnderlay.HOTSPOT)
            WatchTogetherHostEngine.JELLYFIN_SYNCPLAY -> onCreateJellyfinGroup()
        }
    }

    val startHostFromDevice: () -> Unit = {
        (hostOptions.hostDevicePlan as? WatchTogetherHostPlan.Start)?.let { startHostEngine(it.engine) }
    }

    val startJellyfinSyncPlay: () -> Unit = {
        if (hostOptions.canUseJellyfinSyncPlay) {
            onCreateJellyfinGroup()
        }
    }

    LaunchedEffect(isActiveAny, canUseServerSyncPlay) {
        if (!isActiveAny) {
            sessionManager.startLanDiscovery()
            if (canUseServerSyncPlay) {
                onRefreshJellyfinGroups()
            }
        } else {
            sessionManager.stopLanDiscovery()
        }
    }
    DisposableEffect(Unit) {
        onDispose { sessionManager.stopLanDiscovery() }
    }

    // Auto-start when an explicit mode was selected (or when only one mode is valid).
    LaunchedEffect(autoStartOnOpen, preferredMode, canHostCurrentItem, currentMediaUriString, isActiveAny) {
        if (autoStartOnOpen && !autoStartTriggered && canHostCurrentItem && !isActiveAny && !currentMediaUriString.isNullOrBlank()) {
            val engine = WatchTogetherRoutingPolicy.resolveAutoStartEngine(hostOptions, preferredMode)
            autoStartTriggered = true
            if (engine != null) {
                startHostEngine(engine)
            }
        }
    }

    val preFlight = remember(uiState.active) { sessionManager.checkHotspotPreFlight() }
    val alwaysOnVpn = remember(uiState.active) { sessionManager.isAlwaysOnVpnActive() }

    val connectWithQr: (String) -> Unit = { raw ->
        showHotspotConfirmHint = null
        busyMessage = "Connecting to Watch Party…"
        scope.launch {
            systemModalGraceState.acquireExtendedGrace(45_000L)
            val result = try {
                sessionManager.joinViaQrText(raw, LocalSyncFormFactor.BEAM)
            } finally {
                systemModalGraceState.releaseExtendedGrace()
            }
            busyMessage = null
            if (result.isSuccess) {
                onJoinedAsGuest()
                onDismiss()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 560.dp)
                .heightIn(max = 680.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF141923),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Watch Together",
                        style = MaterialTheme.typography.titleLarge,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    )
                    TextButton(onClick = onToggleStatsForNerds) {
                        Text(
                            text = if (statsForNerdsEnabled) "Stats: On" else "Stats",
                            color = if (statsForNerdsEnabled) Color(0xFF4FC3F7) else Color.White.copy(alpha = 0.78f),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val activeJellyfinGroup = jellyfinSyncPlayState.activeGroup
                    if (activeJellyfinGroup != null && !uiState.active) {
                        ActiveJellyfinWatchPartySection(
                            group = activeJellyfinGroup,
                            statusMessage = jellyfinSyncPlayState.statusMessage,
                            onRefresh = onRefreshJellyfinGroups,
                            onLeave = {
                                onLeaveJellyfinGroup()
                                onDismiss()
                            },
                        )
                    } else {
                        UnifiedWatchTogetherPlayerBody(
                            uiState = uiState,
                            discoveredHosts = discoveredHosts,
                            jellyfinGroups = if (canUseServerSyncPlay) jellyfinSyncPlayState.availableGroups else emptyList(),
                            jellyfinLoading = jellyfinSyncPlayState.isLoading,
                            jellyfinStatusMessage = jellyfinSyncPlayState.statusMessage,
                            preFlight = preFlight,
                            alwaysOnVpn = alwaysOnVpn,
                            canHostCurrentItem = canHostCurrentItem,
                            hostOptions = hostOptions,
                            showScanner = showScanner,
                            showHotspotConfirmHint = showHotspotConfirmHint,
                            manualHostText = manualHostText,
                            busyMessage = busyMessage,
                            onManualHostTextChange = { manualHostText = it },
                            onToggleScanner = { showScanner = it },
                            onDismissHotspotHint = { showHotspotConfirmHint = null },
                            onStartHostFromDevice = startHostFromDevice,
                            onStartJellyfinSyncPlay = startJellyfinSyncPlay,
                            onSwitchToDirectOffline = { requestLocalHost(LocalSyncUnderlay.HOTSPOT) },
                            onQrDecoded = { raw ->
                                showScanner = false
                                val decoded = PairingCodec.decodeQrPayload(raw) as? QrDecodeResult.Valid
                                if (decoded?.payload?.mode == LocalSyncUnderlay.HOTSPOT) {
                                    showHotspotConfirmHint = raw
                                } else {
                                    connectWithQr(raw)
                                }
                            },
                            onConfirmJoinQr = connectWithQr,
                            onJoinLanHost = { ip, port ->
                                busyMessage = "Requesting to join $ip:$port…"
                                scope.launch {
                                    val result = sessionManager.joinViaLanCommitReveal(
                                        hostIp = ip,
                                        httpPort = port,
                                        formFactor = LocalSyncFormFactor.BEAM,
                                    )
                                    busyMessage = null
                                    if (result.isSuccess) {
                                        onJoinedAsGuest()
                                        onDismiss()
                                    }
                                }
                            },
                            onJoinJellyfinGroup = { groupId ->
                                onJoinJellyfinGroup(groupId)
                                onDismiss()
                            },
                            onRefreshParties = {
                                if (canUseServerSyncPlay) onRefreshJellyfinGroups()
                            },
                            onApprovePeer = { sessionManager.approvePendingPeer(it) },
                            onRejectPeer = { sessionManager.rejectPendingPeer(it) },
                            onShareQuickShare = { qrText ->
                                runCatching {
                                    systemModalGraceState.acquireExtendedGrace(45_000L)
                                    val shareIntent = dev.spatialfin.localsync.transport.WatchTogetherInviteShare.createQuickShareIntent(
                                        context = context,
                                        qrPayloadText = qrText,
                                        title = uiState.activeItem?.title,
                                    )
                                    context.startActivity(shareIntent)
                                }.onFailure { err ->
                                    Timber.w(err, "LocalSyncPlay: Quick Share launch failed")
                                    busyMessage = "Unable to open Quick Share: ${err.localizedMessage ?: "error"}"
                                }
                            },
                            onRotateQr = { sessionManager.rotateHostQrSecret() },
                            onKeepWaiting = { sessionManager.keepWaiting() },
                            onContinueSolo = { sessionManager.continueSolo() },
                            onAdjustBtNudge = { delta ->
                                sessionManager.setBtNudgeMs(uiState.btNudgeMs + delta)
                            },
                            onResetBtNudge = { sessionManager.setBtNudgeMs(0L) },
                            onLeaveOrStop = {
                                sessionManager.stopSession(null)
                                onDismiss()
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = Color.White)
                    }
                }
            }
        }
    }
}

/**
 * Unified pre-playback **Watch Together** hub shown from `:shell:beam` (Home, Downloads, Local,
 * Offline, and Unconfigured screens).
 *
 * Lets the user either:
 * 1. **Start a Watch Party** — pick a downloaded, local, or continue-watching video and launch
 *    directly into hosting (SpatialFin picks Local Watch Together or Jellyfin SyncPlay in the
 *    background).
 * 2. **Join a Watch Party** — scan a Host QR code, tap any active party nearby or on the Jellyfin
 *    server, or enter a Host address (`IP:Port`) and start watching immediately.
 */
@Composable
fun WatchTogetherHubDialog(
    sessionManager: LocalSyncSessionManager,
    systemModalGraceState: SystemModalGraceState,
    videoOptions: List<WatchTogetherVideoOption> = emptyList(),
    videoOptionsLoading: Boolean = false,
    canUseServerSyncPlay: Boolean = false,
    jellyfinGroups: List<SyncPlayGroup> = emptyList(),
    jellyfinGroupsLoading: Boolean = false,
    onRefreshParties: (() -> Unit)? = null,
    onStartPartyForVideo: ((WatchTogetherVideoOption, WatchTogetherPreferredMode) -> Unit)? = null,
    onBrowseLibraryToHost: (() -> Unit)? = null,
    onJoinJellyfinGroup: ((UUID) -> Unit)? = null,
    onJoinedGuest: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uiState by sessionManager.uiState.collectAsStateWithLifecycle()
    val discoveredHosts by sessionManager.discoveredHosts.collectAsStateWithLifecycle()
    var showVideoPicker by remember { mutableStateOf(false) }
    var selectedStartMode by remember(canUseServerSyncPlay) {
        mutableStateOf(WatchTogetherPreferredMode.HOST_DEVICE)
    }
    var showScanner by remember { mutableStateOf(false) }
    var showHotspotConfirmHint by remember { mutableStateOf<String?>(null) }
    var manualHostText by remember { mutableStateOf("") }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        sessionManager.startLanDiscovery()
        onRefreshParties?.invoke()
    }
    DisposableEffect(Unit) {
        onDispose { sessionManager.stopLanDiscovery() }
    }

    val alwaysOnVpn = remember { sessionManager.isAlwaysOnVpnActive() }

    val connectWithQr: (String) -> Unit = { raw ->
        showHotspotConfirmHint = null
        busyMessage = "Connecting to Watch Party…"
        scope.launch {
            systemModalGraceState.acquireExtendedGrace(45_000L)
            val result = try {
                sessionManager.joinViaQrText(raw, LocalSyncFormFactor.BEAM)
            } finally {
                systemModalGraceState.releaseExtendedGrace()
            }
            busyMessage = null
            if (result.isSuccess) {
                onJoinedGuest()
                onDismiss()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 540.dp)
                .heightIn(max = 680.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF141923),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (showVideoPicker) {
                            IconButton(
                                onClick = { showVideoPicker = false },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Back",
                                    tint = Color.White,
                                )
                            }
                        }
                        Text(
                            text = if (showVideoPicker) "Start a Watch Party" else "Watch Together",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (!showVideoPicker && !showScanner && onRefreshParties != null) {
                        IconButton(
                            onClick = onRefreshParties,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh active watch parties",
                                tint = Color.White.copy(alpha = 0.8f),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (showVideoPicker) {
                        val deviceVideos = remember(videoOptions) { videoOptions.filter { it.isOfflineReady } }
                        val serverVideos = remember(videoOptions) { videoOptions.filter { it.jellyfinItemId != null } }
                        val displayedVideos = if (selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY) {
                            serverVideos
                        } else {
                            deviceVideos
                        }
                        Text(
                            text = "Choose how you want to host:",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HostModeChoiceCard(
                                title = "From This Device",
                                subtitle = "Stream a downloaded or local video directly from this device (no server needed).",
                                selected = selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE,
                                enabled = true,
                                onClick = { selectedStartMode = WatchTogetherPreferredMode.HOST_DEVICE },
                            )
                            HostModeChoiceCard(
                                title = "Jellyfin SyncPlay",
                                subtitle = if (canUseServerSyncPlay) {
                                    "Everyone streams from your Jellyfin server in sync."
                                } else {
                                    "Connect to your Jellyfin server to watch from the server in sync."
                                },
                                selected = selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY,
                                enabled = canUseServerSyncPlay,
                                onClick = { selectedStartMode = WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY },
                            )
                        }
                        HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                        if (videoOptionsLoading) {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = Color(0xFF4FC3F7))
                            }
                        } else if (displayedVideos.isEmpty()) {
                            Surface(
                                color = Color(0xFF1C2331),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                            "No downloaded or local videos found on this device."
                                        } else {
                                            "No recent Jellyfin videos listed yet."
                                        },
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                            "Download a movie or episode to host directly from this device, or pick Jellyfin SyncPlay above."
                                        } else {
                                            "Open any movie or show from your library and tap Watch Together."
                                        },
                                        color = Color.White.copy(alpha = 0.72f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (onBrowseLibraryToHost != null) {
                                        Button(
                                            onClick = {
                                                onDismiss()
                                                onBrowseLibraryToHost()
                                            },
                                        ) {
                                            Text("Browse Videos")
                                        }
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                    "Pick a video on this device"
                                } else {
                                    "Pick a Jellyfin video"
                                },
                                color = Color.White.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            for (option in displayedVideos) {
                                Surface(
                                    onClick = {
                                        onDismiss()
                                        onStartPartyForVideo?.invoke(option, selectedStartMode)
                                    },
                                    color = Color(0xFF1C2331),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f).padding(end = 10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = option.title,
                                                color = Color.White,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            option.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                                                Text(
                                                    text = sub,
                                                    color = Color.White.copy(alpha = 0.68f),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Surface(
                                            color = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                                Color(0xFF1A3A4A)
                                            } else {
                                                Color(0xFF283244)
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                        ) {
                                            Text(
                                                text = if (selectedStartMode == WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY) {
                                                    "SyncPlay"
                                                } else {
                                                    option.badge
                                                },
                                                color = if (selectedStartMode == WatchTogetherPreferredMode.HOST_DEVICE) {
                                                    Color(0xFF4FC3F7)
                                                } else {
                                                    Color.White.copy(alpha = 0.85f)
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            if (onBrowseLibraryToHost != null) {
                                TextButton(
                                    onClick = {
                                        onDismiss()
                                        onBrowseLibraryToHost()
                                    },
                                    modifier = Modifier.align(Alignment.CenterHorizontally),
                                ) {
                                    Text("Browse all videos", color = Color(0xFF4FC3F7))
                                }
                            }
                        }
                    } else {
                        if (onStartPartyForVideo != null && !showScanner && showHotspotConfirmHint == null) {
                            Surface(
                                onClick = { showVideoPicker = true },
                                color = Color(0xFF1D2D44),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, Color(0xFF4FC3F7).copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = "Start a Watch Party",
                                            color = Color.White,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "Pick a movie or show to watch together",
                                            color = Color.White.copy(alpha = 0.74f),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = null,
                                        tint = Color(0xFF4FC3F7),
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                            }
                        }

                        UnifiedJoinWatchPartySection(
                            uiState = uiState,
                            discoveredHosts = discoveredHosts,
                            jellyfinGroups = jellyfinGroups,
                            jellyfinLoading = jellyfinGroupsLoading,
                            alwaysOnVpn = alwaysOnVpn,
                            showScanner = showScanner,
                            showHotspotConfirmHint = showHotspotConfirmHint,
                            manualHostText = manualHostText,
                            busyMessage = busyMessage,
                            onManualHostTextChange = { manualHostText = it },
                            onToggleScanner = { showScanner = it },
                            onDismissHotspotHint = { showHotspotConfirmHint = null },
                            onQrDecoded = { raw ->
                                showScanner = false
                                val decoded = PairingCodec.decodeQrPayload(raw) as? QrDecodeResult.Valid
                                if (decoded?.payload?.mode == LocalSyncUnderlay.HOTSPOT) {
                                    showHotspotConfirmHint = raw
                                } else {
                                    connectWithQr(raw)
                                }
                            },
                            onConfirmJoinQr = connectWithQr,
                            onJoinLanHost = { ip, port ->
                                busyMessage = "Waiting for Host approval ($ip:$port)…"
                                scope.launch {
                                    val result = sessionManager.joinViaLanCommitReveal(
                                        hostIp = ip,
                                        httpPort = port,
                                        formFactor = LocalSyncFormFactor.BEAM,
                                    )
                                    busyMessage = null
                                    if (result.isSuccess) {
                                        onJoinedGuest()
                                        onDismiss()
                                    }
                                }
                            },
                            onJoinJellyfinGroup = onJoinJellyfinGroup?.let { handler ->
                                { groupId: UUID ->
                                    onDismiss()
                                    handler(groupId)
                                }
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = Color.White)
                    }
                }
            }
        }
    }
}

/** Backwards-compatible entry point delegating to [WatchTogetherHubDialog]. */
@Composable
fun JoinWatchTogetherDialog(
    sessionManager: LocalSyncSessionManager,
    systemModalGraceState: SystemModalGraceState,
    onJoinedGuest: () -> Unit,
    onDismiss: () -> Unit,
) {
    WatchTogetherHubDialog(
        sessionManager = sessionManager,
        systemModalGraceState = systemModalGraceState,
        onJoinedGuest = onJoinedGuest,
        onDismiss = onDismiss,
    )
}

@Composable
private fun ActiveJellyfinWatchPartySection(
    group: SyncPlayGroup,
    statusMessage: String?,
    onRefresh: () -> Unit,
    onLeave: () -> Unit,
) {
    InfoCard("Watch Party live · ${group.name} (${group.participants.size} watching)")
    if (group.participants.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Watching Together", color = Color.White, fontWeight = FontWeight.SemiBold)
            for (participant in group.participants) {
                Text(
                    text = "• $participant",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
    statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
        Text(msg, color = Color.White.copy(alpha = 0.72f), style = MaterialTheme.typography.bodySmall)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) {
            Text("Refresh")
        }
        Button(
            onClick = onLeave,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C)),
            modifier = Modifier.weight(1f),
        ) {
            Text("Leave Party")
        }
    }
}

@Composable
private fun UnifiedWatchTogetherPlayerBody(
    uiState: LocalSyncUiState,
    discoveredHosts: List<DiscoveredLocalSyncHost>,
    jellyfinGroups: List<SyncPlayGroup>,
    jellyfinLoading: Boolean,
    jellyfinStatusMessage: String?,
    preFlight: HotspotPreFlightResult,
    alwaysOnVpn: Boolean,
    canHostCurrentItem: Boolean,
    hostOptions: WatchTogetherHostOptions,
    showScanner: Boolean,
    showHotspotConfirmHint: String?,
    manualHostText: String,
    busyMessage: String?,
    onManualHostTextChange: (String) -> Unit,
    onToggleScanner: (Boolean) -> Unit,
    onDismissHotspotHint: () -> Unit,
    onStartHostFromDevice: () -> Unit,
    onStartJellyfinSyncPlay: () -> Unit,
    onSwitchToDirectOffline: () -> Unit,
    onQrDecoded: (String) -> Unit,
    onConfirmJoinQr: (String) -> Unit,
    onJoinLanHost: (String, Int) -> Unit,
    onJoinJellyfinGroup: (UUID) -> Unit,
    onRefreshParties: () -> Unit,
    onApprovePeer: (String) -> Unit,
    onRejectPeer: (String) -> Unit,
    onShareQuickShare: (String) -> Unit,
    onRotateQr: () -> Unit,
    onKeepWaiting: () -> Unit,
    onContinueSolo: () -> Unit,
    onAdjustBtNudge: (Long) -> Unit,
    onResetBtNudge: () -> Unit,
    onLeaveOrStop: () -> Unit,
) {
    if (uiState.isHost) {
        val statusPrefix = if (uiState.peers.isEmpty()) {
            "Watch Party live · waiting for partner"
        } else {
            "Watch Party live · ${uiState.peers.size + 1} watching"
        }
        InfoCard(statusPrefix + (uiState.attributionBadge()?.let { " · $it" } ?: ""))

        uiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            WarningCard(err, isError = true)
        }

        if (uiState.showDisconnectGracePrompt) {
            Surface(
                color = Color(0xFF3A2416),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${uiState.disconnectedPeerNames.joinToString(", ").ifBlank { "Partner" }} disconnected.",
                        color = Color(0xFFFFCC80),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onKeepWaiting) { Text("Keep waiting") }
                        Button(onClick = onContinueSolo) { Text("Continue solo") }
                    }
                }
            }
        }

        if (uiState.showBarrierTimeoutBanner) {
            Surface(
                color = Color(0xFF3A2416),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Waiting on ${uiState.barrierMissingPeerNames.joinToString(", ").ifBlank { "partner" }} to finish buffering…",
                        color = Color(0xFFFFCC80),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = onContinueSolo) { Text("Continue solo") }
                }
            }
        }

        for (pending in uiState.pendingApprovals) {
            Surface(
                color = Color(0xFF1D2A3F),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${pending.deviceName} wants to join",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Code: ${formatSas(pending.sasCode)}",
                        color = Color(0xFF4FC3F7),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onApprovePeer(pending.pairId) }) { Text("Approve") }
                        OutlinedButton(onClick = { onRejectPeer(pending.pairId) }) { Text("Reject") }
                    }
                }
            }
        }

        uiState.qrPayloadText?.let { qrText ->
            val qrBitmap = rememberQrBitmap(
                content = qrText,
                size = 640,
                backgroundColor = 0xFFFFFFFF.toInt(),
                margin = 4,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1C2331), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "Watch Together pairing QR code",
                        filterQuality = FilterQuality.None,
                        modifier = Modifier
                            .size(250.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                }
                Button(
                    onClick = { onShareQuickShare(qrText) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.size(8.dp))
                    Text("Share via Quick Share")
                }
                Text(
                    text = if (uiState.underlay == LocalSyncUnderlay.HOTSPOT) {
                        "Share via Quick Share (bring devices close) or scan QR — works offline"
                    } else {
                        "Share via Quick Share (bring devices close), scan QR, or pick on Wi-Fi"
                    },
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                uiState.hostEndpointIp?.let { ip ->
                    Text(
                        text = "Address: $ip:${uiState.hostHttpPort ?: 0}",
                        color = Color.White.copy(alpha = 0.72f),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onRotateQr) {
                        Text("New QR Code", color = Color(0xFF4FC3F7))
                    }
                    if (uiState.underlay == LocalSyncUnderlay.LAN &&
                        (preFlight.blockingError == null || preFlight.missingPermissions.isNotEmpty())
                    ) {
                        TextButton(onClick = onSwitchToDirectOffline) {
                            Text("Switch to Direct Offline", color = Color.White.copy(alpha = 0.8f))
                        }
                    }
                }
            }
        }

        if (uiState.peers.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Connected Devices", color = Color.White, fontWeight = FontWeight.SemiBold)
                for (peer in uiState.peers) {
                    Text(
                        text = "• ${peer.deviceName} — ${if (peer.connected) "Watching" else "Reconnecting"}",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        Button(
            onClick = onLeaveOrStop,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("End Watch Party")
        }
        return
    }

    if (uiState.isGuest) {
        InfoCard(
            "Watching Together" + (uiState.attributionBadge()?.let { " · $it" } ?: ""),
        )
        uiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            WarningCard(err, isError = true)
        }
        Surface(
            color = Color(0xFF1C2331),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Bluetooth Sync Nudge: ${if (uiState.btNudgeMs >= 0) "+${uiState.btNudgeMs}" else "${uiState.btNudgeMs}"} ms",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Fine-tune sync for different Bluetooth headphones without affecting your partner.",
                    color = Color.White.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onAdjustBtNudge(-25L) }) { Text("-25 ms") }
                    OutlinedButton(onClick = onResetBtNudge) { Text("Reset") }
                    OutlinedButton(onClick = { onAdjustBtNudge(25L) }) { Text("+25 ms") }
                }
            }
        }
        Button(
            onClick = onLeaveOrStop,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Leave Watch Party")
        }
        return
    }

    // Idle state: two clear Start a Watch Party options (Host from This Device vs Jellyfin SyncPlay) + unified Join section.
    if (canHostCurrentItem && !showScanner && showHotspotConfirmHint == null) {
        Text("Start a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
        HostActionCard(
            title = "Host from This Device",
            subtitle = WatchTogetherRoutingPolicy.describeHostDeviceOption(hostOptions.hostDevicePlan),
            actionLabel = "Start",
            enabled = hostOptions.canHostFromDevice,
            highlighted = hostOptions.canHostFromDevice,
            onClick = onStartHostFromDevice,
        )
        val devicePlan = hostOptions.hostDevicePlan
        if (devicePlan is WatchTogetherHostPlan.Start &&
            devicePlan.engine == WatchTogetherHostEngine.LOCAL_LAN
        ) {
            TextButton(
                onClick = onSwitchToDirectOffline,
            ) {
                Text(
                    text = "On cruise/hotel Wi-Fi? Use Direct Offline instead",
                    color = Color(0xFF4FC3F7),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        HostActionCard(
            title = "Jellyfin SyncPlay",
            subtitle = WatchTogetherRoutingPolicy.describeJellyfinSyncPlayOption(hostOptions.jellyfinSyncPlayPlan),
            actionLabel = "Start",
            enabled = hostOptions.canUseJellyfinSyncPlay,
            highlighted = !hostOptions.canHostFromDevice && hostOptions.canUseJellyfinSyncPlay,
            onClick = onStartJellyfinSyncPlay,
        )
        HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
    }

    jellyfinStatusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
        InfoCard(msg)
    }

    UnifiedJoinWatchPartySection(
        uiState = uiState,
        discoveredHosts = discoveredHosts,
        jellyfinGroups = jellyfinGroups,
        jellyfinLoading = jellyfinLoading,
        alwaysOnVpn = alwaysOnVpn,
        showScanner = showScanner,
        showHotspotConfirmHint = showHotspotConfirmHint,
        manualHostText = manualHostText,
        busyMessage = busyMessage,
        onManualHostTextChange = onManualHostTextChange,
        onToggleScanner = onToggleScanner,
        onDismissHotspotHint = onDismissHotspotHint,
        onQrDecoded = onQrDecoded,
        onConfirmJoinQr = onConfirmJoinQr,
        onJoinLanHost = onJoinLanHost,
        onJoinJellyfinGroup = onJoinJellyfinGroup,
        onRefreshParties = onRefreshParties,
    )
}

@Composable
private fun UnifiedJoinWatchPartySection(
    uiState: LocalSyncUiState,
    discoveredHosts: List<DiscoveredLocalSyncHost>,
    jellyfinGroups: List<SyncPlayGroup>,
    jellyfinLoading: Boolean,
    alwaysOnVpn: Boolean,
    showScanner: Boolean,
    showHotspotConfirmHint: String?,
    manualHostText: String,
    busyMessage: String?,
    onManualHostTextChange: (String) -> Unit,
    onToggleScanner: (Boolean) -> Unit,
    onDismissHotspotHint: () -> Unit,
    onQrDecoded: (String) -> Unit,
    onConfirmJoinQr: (String) -> Unit,
    onJoinLanHost: (String, Int) -> Unit,
    onJoinJellyfinGroup: ((UUID) -> Unit)? = null,
    onRefreshParties: (() -> Unit)? = null,
) {
    uiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        WarningCard(err, isError = true)
    }
    busyMessage?.let { msg ->
        InfoCard(msg)
    }

    uiState.pendingGuestSasCode?.let { sas ->
        Surface(
            color = Color(0xFF1D2A3F),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Confirm this code on the Host",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = formatSas(sas),
                    color = Color(0xFF4FC3F7),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }

    if (showHotspotConfirmHint != null) {
        Surface(
            color = Color(0xFF1D2A3F),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Ready to connect",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Android will ask to connect to the Host's offline Wi-Fi (it has no internet access — tap Connect).",
                    color = Color.White.copy(alpha = 0.82f),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onConfirmJoinQr(showHotspotConfirmHint) }) {
                        Text("Connect Now")
                    }
                    OutlinedButton(onClick = onDismissHotspotHint) {
                        Text("Cancel")
                    }
                }
            }
        }
        return
    }

    if (showScanner) {
        LocalSyncQrScannerView(
            onQrDecoded = onQrDecoded,
            onCancel = { onToggleScanner(false) },
        )
        return
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Join a Watch Party", color = Color.White, fontWeight = FontWeight.SemiBold)
        if (onRefreshParties != null) {
            TextButton(onClick = onRefreshParties) {
                Text("Refresh", color = Color(0xFF4FC3F7), style = MaterialTheme.typography.labelMedium)
            }
        }
    }

    Button(
        onClick = { onToggleScanner(true) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(
            imageVector = Icons.Rounded.QrCodeScanner,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.size(8.dp))
        Text("Scan QR Code")
    }

    val hasAnyActiveParty = discoveredHosts.isNotEmpty() || (jellyfinGroups.isNotEmpty() && onJoinJellyfinGroup != null)
    if (hasAnyActiveParty) {
        for (host in discoveredHosts) {
            Surface(
                color = Color(0xFF1C2331),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(host.hostName, color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Nearby · ${host.ip}:${host.httpPort}",
                            color = Color.White.copy(alpha = 0.65f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Button(onClick = { onJoinLanHost(host.ip, host.httpPort) }) {
                        Text("Join")
                    }
                }
            }
        }
        if (onJoinJellyfinGroup != null) {
            for (group in jellyfinGroups) {
                Surface(
                    color = Color(0xFF1C2331),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(group.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Server · ${group.participants.size} watching",
                                color = Color.White.copy(alpha = 0.65f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Button(onClick = { onJoinJellyfinGroup(group.id) }) {
                            Text("Join")
                        }
                    }
                }
            }
        }
    } else {
        Text(
            text = if (jellyfinLoading) {
                "Looking for active Watch Parties…"
            } else {
                "Looking for nearby or server Watch Parties…"
            },
            color = Color.White.copy(alpha = 0.65f),
            style = MaterialTheme.typography.bodySmall,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = manualHostText,
            onValueChange = onManualHostTextChange,
            label = { Text("Host IP:Port or invite link") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(
            onClick = {
                val trimmed = manualHostText.trim()
                val invitePayload = dev.spatialfin.localsync.transport.WatchTogetherInviteShare.extractInviteFromText(trimmed)
                if (invitePayload != null) {
                    onQrDecoded(invitePayload)
                    return@OutlinedButton
                }
                val parts = trimmed.split(":")
                val ip = parts.getOrNull(0).orEmpty().trim()
                val port = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (ip.isNotEmpty() && port in 1..65535) {
                    onJoinLanHost(ip, port)
                }
            },
        ) {
            Text("Join")
        }
    }

    if (alwaysOnVpn) {
        Text(
            text = "Tip: If a nearby connection fails, pause your VPN or allow LAN bypass.",
            color = Color(0xFFFFCC80).copy(alpha = 0.85f),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun HostModeChoiceCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = when {
            selected -> Color(0xFF1D2D44)
            enabled -> Color(0xFF1C2331)
            else -> Color(0xFF171C26)
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Color(0xFF4FC3F7) else Color.White.copy(alpha = 0.1f),
                shape = RoundedCornerShape(14.dp),
            ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = if (enabled) Color.White else Color.White.copy(alpha = 0.48f),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = subtitle,
                color = if (enabled) Color.White.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.42f),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun HostActionCard(
    title: String,
    subtitle: String,
    actionLabel: String,
    enabled: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = when {
            highlighted -> Color(0xFF1D2D44)
            enabled -> Color(0xFF1C2331)
            else -> Color(0xFF171C26)
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = if (highlighted) Color(0xFF4FC3F7).copy(alpha = 0.45f) else Color.White.copy(alpha = 0.1f),
                shape = RoundedCornerShape(14.dp),
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = if (enabled) Color.White else Color.White.copy(alpha = 0.48f),
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    color = if (enabled) Color.White.copy(alpha = 0.74f) else Color.White.copy(alpha = 0.42f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (enabled) {
                Button(onClick = onClick) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun WarningCard(text: String, isError: Boolean = false) {
    Surface(
        color = if (isError) Color(0xFF4A1919) else Color(0xFF3A2A14),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            color = if (isError) Color(0xFFFFB4AB) else Color(0xFFFFCC80),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun InfoCard(text: String) {
    Surface(
        color = Color(0xFF1D2A3F),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            color = Color(0xFFB3E5FC),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(12.dp),
        )
    }
}

private fun formatSas(code: String): String =
    if (code.length == 6) "${code.substring(0, 3)}-${code.substring(3)}" else code
