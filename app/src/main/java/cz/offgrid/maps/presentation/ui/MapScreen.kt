package cz.offgrid.maps.presentation.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.wear.compose.foundation.BasicSwipeToDismissBox
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyColumnDefaults
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.material.*
import cz.offgrid.maps.data.map.MapFileManager
import cz.offgrid.maps.data.map.OfflinePresetRegion
import cz.offgrid.maps.data.map.OfflineRegionHelper
import cz.offgrid.maps.data.map.OutdoorPoi
import cz.offgrid.maps.data.map.SavedOfflineRegion
import cz.offgrid.maps.data.tracking.BarometricAltimeterManager
import cz.offgrid.maps.data.tracking.CompassSensorManager
import cz.offgrid.maps.data.tracking.GpxExporter
import cz.offgrid.maps.data.tracking.LiveGpsManager
import cz.offgrid.maps.data.tracking.LocationTrackingService
import cz.offgrid.maps.data.tracking.TrackingManager
import cz.offgrid.maps.domain.model.UnitFormatter
import cz.offgrid.maps.domain.model.UnitPreference
import cz.offgrid.maps.domain.model.UnitSystem
import cz.offgrid.maps.presentation.theme.*
import cz.offgrid.maps.presentation.ui.map.MapLibreMapView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import java.io.File
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

private val CONTINENT_ORDER = listOf(
    "Europe",
    "North America",
    "South America",
    "Asia",
    "Africa",
    "Australia & Oceania"
)

private val CARDINAL_DIRECTIONS = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

private data class ContinentSummaryRow(
    val name: String,
    val countryCount: Int,
    val regionCount: Int,
    val savedCount: Int
)

private data class CountrySummaryRow(
    val name: String,
    val regionCount: Int,
    val savedCount: Int
)

internal sealed interface OverlayPage {
    val tabIndex: Int

    data object Routes : OverlayPage {
        override val tabIndex: Int = 0
    }

    data object Pois : OverlayPage {
        override val tabIndex: Int = 2
    }

    data object MapsRoot : OverlayPage {
        override val tabIndex: Int = 1
    }

    data object MapsSaved : OverlayPage {
        override val tabIndex: Int = 1
    }

    data class MapsContinent(val continentName: String) : OverlayPage {
        override val tabIndex: Int = 1
    }

    data class MapsCountry(val continentName: String, val countryName: String) : OverlayPage {
        override val tabIndex: Int = 1
    }

    fun parentPage(): OverlayPage? = when (this) {
        is MapsCountry -> MapsContinent(continentName)
        is MapsContinent -> MapsRoot
        MapsSaved -> MapsRoot
        Routes, Pois, MapsRoot -> null
    }
}

/**
 * Primary map screen designed around Czech Tourist Club (KCT) trail blazes and Ultra-Pure AMOLED
 * black palette, compatible with all Wear OS smartwatches (with automatic sensor fallback).
 */
@Composable
fun MapScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val lifecycleOwner = LocalLifecycleOwner.current
    val mapFileManager = remember { MapFileManager(context) }
    val defaultMapFile = remember { mapFileManager.getDefaultMap() }
    val compassManager = remember { CompassSensorManager(context) }
    val altimeterManager = remember { BarometricAltimeterManager(context) }
    val liveGpsManager = remember { LiveGpsManager(context, altimeterManager) }

    var showGpxPicker by remember { mutableStateOf(false) }
    var availableGpxFiles by remember { mutableStateOf<List<File>>(emptyList()) }
    var isFollowingGps by remember { mutableStateOf(true) }

    // Note: on the main map, hardware Back exits cleanly (Wear OS WQ-N1) while windowSwipeToDismiss=false
    // protects map panning. Inside GpxRoutePickerOverlay, both hardware Back and swipe-right step back / dismiss.
    var isScreenVisible by remember { mutableStateOf(true) }
    var unitPreference by remember { mutableStateOf(OfflineRegionHelper.loadUnitPreference(context)) }
    val unitSystem = remember(unitPreference, isScreenVisible) {
        OfflineRegionHelper.resolveUnitSystem(context, unitPreference)
    }

    // Start on user's last known position (or nearest saved region / fallback)
    var activeLocation by remember {
        val (lat, lon) = OfflineRegionHelper.loadLastKnownCenter(context)
        mutableStateOf(LatLng(lat, lon))
    }

    // Sensors and live satellite GPS receiver run while the screen is awake (0 mW when wrist is lowered)
    DisposableEffect(lifecycleOwner, compassManager, altimeterManager, liveGpsManager) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isScreenVisible = true
                    compassManager.start()
                    altimeterManager.start()
                    liveGpsManager.start()
                    LocationTrackingService.notifyScreenState(context, interactive = true)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isScreenVisible = false
                    OfflineRegionHelper.saveLastKnownCenter(
                        context = context,
                        lat = activeLocation.latitude,
                        lon = activeLocation.longitude,
                        force = true
                    )
                    compassManager.stop()
                    altimeterManager.stop()
                    liveGpsManager.stop()
                    LocationTrackingService.notifyScreenState(context, interactive = false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            compassManager.stop()
            altimeterManager.stop()
            liveGpsManager.stop()
        }
    }

    val isTracking by TrackingManager.isTracking.collectAsState()
    val totalDistanceMeters by TrackingManager.totalDistanceMeters.collectAsState()
    val totalAscentMeters by TrackingManager.totalAscentMeters.collectAsState()
    val currentAltitudeMeters by TrackingManager.currentAltitudeMeters.collectAsState()
    val latestGpsPoint by TrackingManager.currentLocation.collectAsState()
    val trackPoints by TrackingManager.trackPoints.collectAsState()
    val plannedRoutePoints by TrackingManager.plannedRoutePoints.collectAsState()
    val plannedRouteName by TrackingManager.plannedRouteName.collectAsState()
    val isOffRoute by TrackingManager.isOffRoute.collectAsState()
    val lastSavedSummary by TrackingManager.lastSavedSummary.collectAsState()
    val pendingCameraFocus by TrackingManager.pendingCameraFocus.collectAsState()
    val offlineStatus by OfflineRegionHelper.statusText.collectAsState()
    val isOfflineReady by OfflineRegionHelper.isOfflineReady.collectAsState()
    val isSavedRegionsLoaded by OfflineRegionHelper.isSavedRegionsLoaded.collectAsState()
    val isGlobalCatalogLoaded by OfflineRegionHelper.isGlobalCatalogLoaded.collectAsState()
    val catalogRegions by OfflineRegionHelper.catalogRegions.collectAsState()
    val activeDownloadTitle by OfflineRegionHelper.activeDownloadTitle.collectAsState()
    val downloadError by OfflineRegionHelper.downloadError.collectAsState()
    val savedOfflineRegions by OfflineRegionHelper.savedRegions.collectAsState()

    var zoomLevel by remember { mutableFloatStateOf(13.0f) }
    var maplibreMapInstance by remember { mutableStateOf<MapLibreMap?>(null) }
    var dismissOfflinePrompt by remember {
        mutableStateOf(OfflineRegionHelper.isOfflinePromptDismissed(context))
    }

    // Center camera on externally imported GPX routes (Quick Share / Bluetooth / Mapy.com ACTION_VIEW)
    LaunchedEffect(pendingCameraFocus, maplibreMapInstance) {
        val focusPt = pendingCameraFocus
        val map = maplibreMapInstance
        if (focusPt != null && map != null) {
            isFollowingGps = false
            val targetLatLng = LatLng(focusPt.latitude, focusPt.longitude)
            zoomLevel = 13.5f
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(targetLatLng, 13.5))
            TrackingManager.consumePendingCameraFocus()
        }
    }

    // Haptic alert on the wrist when deviating from the planned GPX route (> 60 m)
    LaunchedEffect(isOffRoute) {
        if (isOffRoute) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    // Auto-hide the saved GPX summary banner after 4.5 seconds
    LaunchedEffect(lastSavedSummary) {
        if (lastSavedSummary != null) {
            kotlinx.coroutines.delay(4500L)
            TrackingManager.setSavedSummary(null)
        }
    }

    // When the user pans the map manually (isFollowingGps == false) and is not recording a trek,
    // allow live tile preview (e.g. when browsing another region before downloading it).
    LaunchedEffect(isFollowingGps, isTracking) {
        OfflineRegionHelper.setBrowsingMode(!isFollowingGps && !isTracking)
    }

    // Keep screen on during active map downloads so Wear OS does not freeze the app mid-transfer.
    val isDownloadActive = activeDownloadTitle != null || offlineStatus.startsWith("DL")
    DisposableEffect(isDownloadActive) {
        val window = (context as? Activity)?.window
        if (isDownloadActive) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Camera follows GPS only while the screen is awake AND the user has not panned away (isFollowingGps)
    LaunchedEffect(latestGpsPoint, isScreenVisible) {
        if (isScreenVisible) {
            latestGpsPoint?.let { pt ->
                compassManager.updateLocationForHeading(pt)
                val newLatLng = LatLng(pt.latitude, pt.longitude)
                activeLocation = newLatLng
                OfflineRegionHelper.saveLastKnownCenter(context, pt.latitude, pt.longitude)
                if (isFollowingGps) {
                    maplibreMapInstance?.moveCamera(
                        CameraUpdateFactory.newLatLng(newLatLng)
                    )
                }
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fineGranted || coarseGranted) {
            liveGpsManager.start()
            liveGpsManager.requestImmediateHighAccuracyFix()
        }
    }

    val gpxImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                val imported = withContext(Dispatchers.IO) {
                    GpxExporter.importGpxRouteFromUri(context, uri)
                }
                if (imported != null) {
                    val importedFile = imported.file
                    val points = imported.points
                    if (points.isNotEmpty()) {
                        TrackingManager.setPlannedRoute(importedFile.nameWithoutExtension, points)
                        isFollowingGps = false
                        val startLatLng = LatLng(points.first().latitude, points.first().longitude)
                        maplibreMapInstance?.moveCamera(CameraUpdateFactory.newLatLngZoom(startLatLng, 14.0))
                        zoomLevel = 14.0f
                        TrackingManager.setSavedSummary("Loaded: ${importedFile.nameWithoutExtension}")
                    }
                    availableGpxFiles = withContext(Dispatchers.IO) { GpxExporter.listSavedGpxFiles(context) }
                    showGpxPicker = false
                }
            }
        }
    }

    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        OfflineRegionHelper.syncCatalogFromGithub(context)
        val recoveredFile = withContext(Dispatchers.IO) {
            GpxExporter.recoverUnfinishedTrackIfAny(context)
        }
        if (recoveredFile != null) {
            TrackingManager.setSavedSummary("Track recovered")
        }

        val hasLocation = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (hasLocation) {
            liveGpsManager.start()
            liveGpsManager.requestImmediateHighAccuracyFix()
        } else {
            permissionLauncher.launch(requiredRuntimePermissions())
        }
    }

    val configuration = LocalConfiguration.current
    val layoutMetrics = remember(configuration.screenWidthDp, configuration.isScreenRound) {
        computeRoundWatchLayoutMetrics(
            screenWidthDp = configuration.screenWidthDp,
            isRound = configuration.isScreenRound
        )
    }

    LaunchedEffect(showGpxPicker) {
        if (!showGpxPicker) {
            focusRequester.requestFocus()
        }
    }

    // Shared diameter and border thickness for symmetry across all 4 circular buttons
    val buttonSize = layoutMetrics.buttonSizeDp.dp
    val buttonBorder = 1.5.dp
    val buttonLabelFontSize = if (layoutMetrics.isCompactWatch) 8.5.sp else 9.5.sp

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AmoledBlack)
            .focusRequester(focusRequester)
            .focusable()
            .rotaryZoom(
                onZoomIn = {
                    if (!showGpxPicker && zoomLevel < 18.0f) zoomLevel += 0.5f
                },
                onZoomOut = {
                    if (!showGpxPicker && zoomLevel > 6.0f) zoomLevel -= 0.5f
                }
            )
    ) {
        // Native vector map with compass heading arrow, offline overlays, and GPX tracks
        MapLibreMapView(
            zoomLevel = zoomLevel,
            targetLocation = activeLocation,
            azimuthDegreesFlow = compassManager.azimuthDegrees,
            trackPoints = trackPoints,
            plannedRoutePoints = plannedRoutePoints,
            mbtilesFile = defaultMapFile,
            unitSystem = unitSystem,
            modifier = Modifier.fillMaxSize(),
            onUserPanGesture = {
                isFollowingGps = false
            },
            onCameraZoomChanged = { camZoom ->
                if (kotlin.math.abs(zoomLevel - camZoom) > 0.05f) {
                    zoomLevel = camZoom.coerceIn(6.0f, 18.0f)
                }
            },
            onMapReady = { map ->
                maplibreMapInstance = map
            }
        )

        // Top status pill with KCT trail blaze badge (capsule shape sized for the circular chord)
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = layoutMetrics.topPillTopPaddingDp.dp)
                .widthIn(max = layoutMetrics.topPillMaxWidthDp.dp)
                .clip(RoundedCornerShape(50))
                .background(AmoledBlack.copy(alpha = 0.92f), RoundedCornerShape(50))
                .border(
                    width = if (isTracking || isOffRoute) 1.5.dp else 1.dp,
                    color = when {
                        isOffRoute -> TrailRed
                        isTracking -> TrailRed
                        plannedRouteName != null -> TrailBlue
                        else -> DarkSurfaceVariant
                    },
                    shape = RoundedCornerShape(50)
                )
                .clickable {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showGpxPicker = true
                    coroutineScope.launch {
                        availableGpxFiles = withContext(Dispatchers.IO) {
                            GpxExporter.listSavedGpxFiles(context)
                        }
                    }
                    OfflineRegionHelper.refreshSavedRegions(context)
                    OfflineRegionHelper.syncCatalogFromGithub(context)
                }
                .padding(horizontal = if (layoutMetrics.isCompactWatch) 8.dp else 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            // Iconic KCT trail blaze badge (Red = active recording, Blue = GPX navigation, Green = idle)
            KctTrailBlazeBadge(
                stripeColor = when {
                    isTracking -> TrailRed
                    plannedRouteName != null -> TrailBlue
                    else -> TrailGreen
                }
            )
            Spacer(modifier = Modifier.width(5.dp))

            val displayAltitude = currentAltitudeMeters ?: latestGpsPoint?.altitudeMeters
            val altitudeText = displayAltitude?.let { "▲ ${UnitFormatter.formatElevation(it, unitSystem)}" }
            val pillLabel = if (offlineStatus.startsWith("DL")) {
                offlineStatus
            } else {
                altitudeText ?: offlineStatus
            }
            Text(
                text = pillLabel,
                color = OutdoorTextPrimary,
                fontSize = if (layoutMetrics.isCompactWatch) 9.5.sp else 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )

            Spacer(modifier = Modifier.width(5.dp))

            CompassCardinalText(
                azimuthFlow = compassManager.azimuthDegrees,
                fontSize = if (layoutMetrics.isCompactWatch) 9.5.sp else 10.sp
            )
        }

        if (isOffRoute) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = layoutMetrics.subPillTopPaddingDp.dp)
                    .widthIn(max = layoutMetrics.subPillMaxWidthDp.dp)
                    .background(AmoledBlack.copy(alpha = 0.94f), RoundedCornerShape(50))
                    .border(1.2.dp, TrailRed, RoundedCornerShape(50))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "Off route (>${UnitFormatter.formatOffRouteThreshold(60.0, unitSystem)})",
                    color = TrailRed,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else if (isTracking) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = layoutMetrics.subPillTopPaddingDp.dp)
                    .widthIn(max = layoutMetrics.subPillMaxWidthDp.dp)
                    .background(AmoledBlack.copy(alpha = 0.94f), RoundedCornerShape(50))
                    .border(1.1.dp, TrailRed, RoundedCornerShape(50))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "${UnitFormatter.formatTrackDistance(totalDistanceMeters, unitSystem)} • ↑${UnitFormatter.formatElevation(totalAscentMeters, unitSystem)}",
                    color = OutdoorTextPrimary,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = (layoutMetrics.subPillTopPaddingDp - 1).dp)
                    .widthIn(max = layoutMetrics.subPillMaxWidthDp.dp)
            ) {
                MapScaleBar(
                    latitude = activeLocation.latitude,
                    zoomLevel = zoomLevel,
                    unitSystem = unitSystem
                )
            }
        }

        // Confirmation banner after stopping trek recording and saving the GPX file
        lastSavedSummary?.let { summary ->
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = layoutMetrics.bottomBannerPaddingDp.dp)
                    .widthIn(max = layoutMetrics.bottomBannerMaxWidthDp.dp)
                    .background(AmoledBlack.copy(alpha = 0.94f), RoundedCornerShape(50))
                    .border(1.2.dp, TrailGreen, RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = summary,
                    color = TrailGreen,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // For users without any saved offline region yet, suggest the nearest catalog region by GPS
        if (shouldShowOfflinePrompt(
                hasSavedSummary = lastSavedSummary != null,
                isSavedRegionsLoaded = isSavedRegionsLoaded,
                isGlobalCatalogLoaded = isGlobalCatalogLoaded,
                isOfflineReady = isOfflineReady,
                hasSavedRegions = savedOfflineRegions.isNotEmpty(),
                isDownloading = activeDownloadTitle != null,
                offlineStatus = offlineStatus,
                isDismissed = dismissOfflinePrompt,
                hasGpsFix = latestGpsPoint != null
            )
        ) {
            val (nearestQLat, nearestQLon) = quantizeCoordBucket(
                activeLocation.latitude,
                activeLocation.longitude
            )
            val nearestPreset = remember(catalogRegions, nearestQLat, nearestQLon) {
                findNearestOfflinePromptRegion(
                    catalogRegions = catalogRegions,
                    latitude = activeLocation.latitude,
                    longitude = activeLocation.longitude
                )
            }
            if (nearestPreset != null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = layoutMetrics.bottomBannerPaddingDp.dp)
                        .widthIn(max = layoutMetrics.bottomBannerMaxWidthDp.dp)
                        .clip(RoundedCornerShape(50))
                        .background(AmoledBlack.copy(alpha = 0.94f), RoundedCornerShape(50))
                        .border(1.2.dp, TrailBlue, RoundedCornerShape(50))
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            OfflineRegionHelper.downloadPresetRegion(context, nearestPreset)
                        }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "⬇ Get: ${nearestPreset.title}",
                        color = TrailBlue,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = "✕",
                        color = OutdoorTextSecondary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clickable {
                                dismissOfflinePrompt = true
                                OfflineRegionHelper.setOfflinePromptDismissed(context, true)
                            }
                            .padding(horizontal = 2.dp)
                    )
                }
            }
        }

        // Center-left: Zoom Out (−) styled in KCT BLUE trail color
        Button(
            onClick = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val currentCamZoom = maplibreMapInstance?.cameraPosition?.zoom?.toFloat() ?: zoomLevel
                val nextZoom = (currentCamZoom - 1.0f).coerceAtLeast(6.0f)
                zoomLevel = nextZoom
                maplibreMapInstance?.moveCamera(CameraUpdateFactory.zoomTo(nextZoom.toDouble()))
            },
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = layoutMetrics.sideButtonInsetDp.dp)
                .size(buttonSize)
                .border(buttonBorder, TrailBlue, CircleShape),
            colors = ButtonDefaults.buttonColors(
                backgroundColor = AmoledBlack.copy(alpha = 0.88f),
                contentColor = TrailBlue
            )
        ) {
            Text(
                text = "−",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }

        // Center-right: Zoom In (+) styled in KCT YELLOW trail color
        Button(
            onClick = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val currentCamZoom = maplibreMapInstance?.cameraPosition?.zoom?.toFloat() ?: zoomLevel
                val nextZoom = (currentCamZoom + 1.0f).coerceAtMost(18.0f)
                zoomLevel = nextZoom
                maplibreMapInstance?.moveCamera(CameraUpdateFactory.zoomTo(nextZoom.toDouble()))
            },
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = layoutMetrics.sideButtonInsetDp.dp)
                .size(buttonSize)
                .border(buttonBorder, TrailYellow, CircleShape),
            colors = ButtonDefaults.buttonColors(
                backgroundColor = AmoledBlack.copy(alpha = 0.88f),
                contentColor = TrailYellow
            )
        ) {
            Text(
                text = "+",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }

        // Bottom bar: Trek recording (KCT RED) and GPS Lock/Center (KCT GREEN)
        // Compact center spacing ensures buttons stay comfortably inside the round watch bezel
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = layoutMetrics.bottomBarPaddingDp.dp),
            horizontalArrangement = Arrangement.spacedBy(layoutMetrics.bottomBarSpacingDp.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Trek recording toggle button (REC / STOP) styled in KCT RED trail color
            Button(
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (isTracking) {
                        LocationTrackingService.stop(context)
                    } else {
                        val hasFine = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED

                        if (hasFine) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                            }
                            LocationTrackingService.start(context)
                        } else {
                            permissionLauncher.launch(requiredRuntimePermissions())
                        }
                    }
                },
                modifier = Modifier
                    .size(buttonSize)
                    .border(buttonBorder, TrailRed, CircleShape),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = if (isTracking) TrailRed else AmoledBlack.copy(alpha = 0.88f),
                    contentColor = if (isTracking) OutdoorTextPrimary else TrailRed
                )
            ) {
                Text(
                    text = if (isTracking) "STOP" else "REC",
                    fontSize = buttonLabelFontSize,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            // 3-tier satellite lock indicator:
            // Green = crisp open-sky satellite lock (<= 10 m)
            // Amber = moderate forest/urban fix (10..20 m)
            // Yellow = coarse estimate (> 20 m) or acquiring satellites
            val gpsAccuracy = latestGpsPoint?.accuracyMeters
            val gpsIndicatorColor = when {
                gpsAccuracy != null && gpsAccuracy in 0.1f..LiveGpsManager.STRICT_ACCURACY_METERS -> TrailGreen
                gpsAccuracy != null && gpsAccuracy <= LiveGpsManager.FOREST_SAT_ACCURACY_METERS -> OutdoorAmber
                else -> TrailYellow
            }

            // Button for immediate re-centering, forcing a fresh satellite fix, and locking camera follow
            Button(
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    isFollowingGps = true
                    LocationTrackingService.flushNow(context)
                    liveGpsManager.start()
                    liveGpsManager.requestImmediateHighAccuracyFix()
                    val latest = TrackingManager.currentLocation.value
                    val targetLatLng = if (latest != null) {
                        LatLng(latest.latitude, latest.longitude)
                    } else {
                        activeLocation
                    }
                    activeLocation = targetLatLng
                    val targetZoom = maxOf(zoomLevel, 14.0f)
                    zoomLevel = targetZoom
                    maplibreMapInstance?.moveCamera(
                        CameraUpdateFactory.newLatLngZoom(targetLatLng, targetZoom.toDouble())
                    )
                },
                modifier = Modifier
                    .size(buttonSize)
                    .border(
                        width = if (isFollowingGps) 2.0.dp else buttonBorder,
                        color = gpsIndicatorColor,
                        shape = CircleShape
                    ),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = AmoledBlack.copy(alpha = 0.88f),
                    contentColor = if (isFollowingGps) gpsIndicatorColor else OutdoorTextSecondary
                )
            ) {
                Text(
                    text = "GPS",
                    fontSize = buttonLabelFontSize,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // AMOLED modal overlay split into three tabs: 1) Routes, 2) POIs, 3) Offline Maps
        if (showGpxPicker) {
            GpxRoutePickerOverlay(
                layoutMetrics = layoutMetrics,
                files = availableGpxFiles,
                activeRouteName = plannedRouteName,
                savedRegions = savedOfflineRegions,
                offlineStatus = offlineStatus,
                onSelectFile = { file ->
                    showGpxPicker = false
                    coroutineScope.launch {
                        val currentLoc = activeLocation
                        val (points, closestPt) = withContext(Dispatchers.IO) {
                            val pts = GpxExporter.parseGpxFile(file)
                            val closest = pts.minByOrNull { pt ->
                                TrackingManager.calculateDistanceMeters(
                                    currentLoc.latitude, currentLoc.longitude,
                                    pt.latitude, pt.longitude
                                )
                            } ?: pts.firstOrNull()
                            pts to closest
                        }
                        if (points.isNotEmpty() && closestPt != null) {
                            if (plannedRouteName != file.nameWithoutExtension || plannedRoutePoints != points) {
                                TrackingManager.setPlannedRoute(file.nameWithoutExtension, points)
                            }
                            isFollowingGps = false

                            val focusLatLng = LatLng(closestPt.latitude, closestPt.longitude)
                            maplibreMapInstance?.moveCamera(CameraUpdateFactory.newLatLngZoom(focusLatLng, 13.5))
                            zoomLevel = 13.5f
                        }
                    }
                },
                onDeleteFile = { file ->
                    if (plannedRouteName == file.nameWithoutExtension) {
                        TrackingManager.setPlannedRoute(null, emptyList())
                    }
                    coroutineScope.launch {
                        availableGpxFiles = withContext(Dispatchers.IO) {
                            GpxExporter.deleteGpxFile(file, context)
                            GpxExporter.listSavedGpxFiles(context)
                        }
                    }
                },
                onRemoveActiveRoute = {
                    TrackingManager.setPlannedRoute(null, emptyList())
                    isFollowingGps = true
                    maplibreMapInstance?.moveCamera(CameraUpdateFactory.newLatLng(activeLocation))
                    showGpxPicker = false
                },
                onImportGpx = {
                    coroutineScope.launch {
                        availableGpxFiles = withContext(Dispatchers.IO) {
                            GpxExporter.listSavedGpxFiles(context)
                        }
                    }
                    try {
                        gpxImportLauncher.launch(arrayOf("*/*"))
                    } catch (_: Exception) {
                        TrackingManager.setSavedSummary("Place .gpx in Download folder")
                        showGpxPicker = false
                    }
                },
                onDownloadPresetRegion = { preset ->
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    OfflineRegionHelper.downloadPresetRegion(context, preset)
                },
                activeDownloadTitle = activeDownloadTitle,
                downloadError = downloadError,
                currentLat = activeLocation.latitude,
                currentLon = activeLocation.longitude,
                onSelectOfflineRegion = { region ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    isFollowingGps = false
                    val regionCenter = LatLng(region.centerLat, region.centerLon)
                    maplibreMapInstance?.moveCamera(CameraUpdateFactory.newLatLngZoom(regionCenter, 12.5))
                    zoomLevel = 12.5f
                    showGpxPicker = false
                },
                onSelectPoi = { poi ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    isFollowingGps = false
                    val poiLatLng = LatLng(poi.lat, poi.lon)
                    maplibreMapInstance?.moveCamera(CameraUpdateFactory.newLatLngZoom(poiLatLng, 15.0))
                    zoomLevel = 15.0f
                    showGpxPicker = false
                },
                onDeleteOfflineRegion = { region ->
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    OfflineRegionHelper.deleteOfflineRegion(context, region.id)
                },
                unitPreference = unitPreference,
                unitSystem = unitSystem,
                onToggleUnitPreference = {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    val next = unitPreference.next()
                    unitPreference = next
                    OfflineRegionHelper.setUnitPreference(context, next)
                },
                onDismiss = {
                    showGpxPicker = false
                }
            )
        }
    }
}

/**
 * Compact cartographic scale bar calculated from latitude and zoom level.
 */
@Composable
private fun MapScaleBar(
    latitude: Double,
    zoomLevel: Float,
    unitSystem: UnitSystem = UnitSystem.METRIC
) {
    val metersPerDp = (156543.03392 * cos(Math.toRadians(latitude))) / 2.0.pow(zoomLevel.toDouble())
    val targetMeters = metersPerDp * 34.0

    val (chosenMeters, label) = UnitFormatter.pickScaleBarStep(targetMeters, unitSystem)
    val barWidthDp = (chosenMeters / metersPerDp).coerceIn(22.0, 44.0).dp

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .background(AmoledBlack.copy(alpha = 0.82f), RoundedCornerShape(6.dp))
            .padding(horizontal = 5.dp, vertical = 1.5.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(5.dp)
                    .background(OutdoorTextSecondary)
            )
            Box(
                modifier = Modifier
                    .width(barWidthDp)
                    .height(1.8.dp)
                    .background(OutdoorTextSecondary)
            )
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(5.dp)
                    .background(OutdoorTextSecondary)
            )
        }
        Text(
            text = label,
            color = OutdoorTextSecondary,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Pure black AMOLED overlay menu with three tabs:
 * 1) Routes (remaining route distance/ascent, GPX import, route list, delete)
 * 2) POIs (Survival Radar: nearest springs/water, shelters/huts, saddles & landmarks)
 * 3) Maps (Nearby GPS shortcut, saved regions, and 3-level Continent -> Country -> Region catalog)
 */
@Composable
private fun GpxRoutePickerOverlay(
    layoutMetrics: RoundWatchLayoutMetrics,
    files: List<File>,
    activeRouteName: String?,
    savedRegions: List<SavedOfflineRegion>,
    offlineStatus: String,
    activeDownloadTitle: String?,
    downloadError: String?,
    currentLat: Double,
    currentLon: Double,
    unitPreference: UnitPreference,
    unitSystem: UnitSystem,
    onToggleUnitPreference: () -> Unit,
    onSelectFile: (File) -> Unit,
    onDeleteFile: (File) -> Unit,
    onRemoveActiveRoute: () -> Unit,
    onImportGpx: () -> Unit,
    onDownloadPresetRegion: (OfflinePresetRegion) -> Unit,
    onSelectOfflineRegion: (SavedOfflineRegion) -> Unit,
    onSelectPoi: (OutdoorPoi) -> Unit,
    onDeleteOfflineRegion: (SavedOfflineRegion) -> Unit,
    onDismiss: () -> Unit
) {
    var currentPage by remember { mutableStateOf<OverlayPage>(OverlayPage.Routes) }
    var expandedSavedCountries by remember { mutableStateOf(emptySet<String>()) }
    val pageListStates = remember { mutableMapOf<OverlayPage, ScalingLazyListState>() }

    // Retain scroll offsets only along the active navigation stack (root -> continent -> country)
    // so stepping back restores where the user tapped, while fresh entries always start at index 0.
    SideEffect {
        val activeChain = generateSequence(currentPage) { it.parentPage() }.toSet()
        pageListStates.keys.retainAll(activeChain)
    }

    fun listStateFor(page: OverlayPage): ScalingLazyListState =
        pageListStates.getOrPut(page) { ScalingLazyListState(initialCenterItemIndex = 0) }

    val stepBackOrDismiss = {
        val parent = currentPage.parentPage()
        if (parent != null) {
            currentPage = parent
        } else {
            onDismiss()
        }
    }

    BackHandler(enabled = true) {
        stepBackOrDismiss()
    }

    val activeTab = currentPage.tabIndex
    val activeContinentName = when (val page = currentPage) {
        is OverlayPage.MapsContinent -> page.continentName
        is OverlayPage.MapsCountry -> page.continentName
        else -> null
    }
    val activeCountryName = (currentPage as? OverlayPage.MapsCountry)?.countryName

    val catalogRegions by OfflineRegionHelper.catalogRegions.collectAsState()
    val queuedRegions by OfflineRegionHelper.queuedRegions.collectAsState()
    val queuedIds = remember(queuedRegions) { queuedRegions.map { it.id }.toSet() }
    val activePois by OfflineRegionHelper.activePois.collectAsState()
    val savedByTitle = remember(savedRegions) {
        savedRegions.associateBy { it.displayName }
    }
    val presetByTitle = remember(catalogRegions) {
        catalogRegions.associateBy { it.title }
    }
    val savedGroupedByCountry = remember(savedRegions, presetByTitle) {
        savedRegions
            .groupBy { region ->
                val rawCountry = presetByTitle[region.displayName]?.countryName
                    ?: if (region.isDefaultJmk) "Czechia – Regions" else "Other Regions"
                rawCountry.substringBefore(" – ")
            }
            .entries
            .sortedBy { it.key }
    }
    val savedSummary = remember(savedRegions, savedGroupedByCountry) {
        if (savedRegions.isEmpty()) {
            "No offline maps saved yet"
        } else {
            savedGroupedByCountry.joinToString(", ") { "${it.key} (${it.value.size})" }
        }
    }
    val (qLat, qLon) = quantizeCoordBucket(currentLat, currentLon)
    val nearbyRegions = remember(activeTab, catalogRegions, savedByTitle, qLat, qLon) {
        if (activeTab != 1) {
            emptyList()
        } else {
            catalogRegions
                .filter { it.title !in savedByTitle }
                .map { preset ->
                    val distMeters = TrackingManager.calculateDistanceMeters(
                        currentLat, currentLon, preset.centerLat, preset.centerLon
                    )
                    preset to distMeters
                }
                .sortedBy { it.second }
                .take(2)
        }
    }
    val continentRows = remember(catalogRegions, savedByTitle) {
        val grouped = catalogRegions.groupBy { it.continent }
        CONTINENT_ORDER.mapNotNull { cont ->
            grouped[cont]?.let { contRegions ->
                ContinentSummaryRow(
                    name = cont,
                    countryCount = contRegions.map { it.countryName }.distinct().size,
                    regionCount = contRegions.size,
                    savedCount = contRegions.count { it.title in savedByTitle }
                )
            }
        }
    }

    val remainingRouteStats = remember(activeTab, activeRouteName, qLat, qLon) {
        if (activeTab == 0 && activeRouteName != null) {
            TrackingManager.calculateRemainingRouteStats(currentLat, currentLon)
        } else {
            null
        }
    }

    val enrichedPois = remember(activeTab, activePois, qLat, qLon) {
        if (activeTab != 2) {
            emptyList()
        } else {
            activePois.map { poi ->
                val distM = TrackingManager.calculateDistanceMeters(
                    currentLat, currentLon, poi.lat, poi.lon
                )
                val bearing = TrackingManager.calculateBearingDegrees(
                    currentLat, currentLon, poi.lat, poi.lon
                )
                Triple(poi, distM, formatCompassCardinal(bearing))
            }.sortedBy { it.second }
        }
    }
    val nearestWater = remember(enrichedPois) {
        enrichedPois.filter { it.first.category == "water" }.take(4)
    }
    val nearestShelters = remember(enrichedPois) {
        enrichedPois.filter { it.first.category in setOf("shelter", "picnic") }.take(4)
    }
    val nearestLandmarks = remember(enrichedPois) {
        enrichedPois.filter { it.first.category in setOf("viewpoint", "saddle", "landmark", "rescue") }.take(4)
    }

    val countryRows = remember(catalogRegions, activeContinentName, savedByTitle) {
        val cont = activeContinentName ?: return@remember emptyList()
        catalogRegions
            .filter { it.continent == cont }
            .groupBy { it.countryName }
            .entries
            .map { (countryName, cRegions) ->
                CountrySummaryRow(
                    name = countryName,
                    regionCount = cRegions.size,
                    savedCount = cRegions.count { it.title in savedByTitle }
                )
            }
    }
    val regionsInCountry = remember(catalogRegions, activeCountryName) {
        val country = activeCountryName ?: return@remember emptyList()
        catalogRegions.filter { it.countryName == country }
    }

    val isDownloading = activeDownloadTitle != null || offlineStatus.startsWith("DL")
    val overlayCoroutineScope = rememberCoroutineScope()

    val scalingParams = if (layoutMetrics.isRound) {
        ScalingLazyColumnDefaults.scalingParams(
            edgeScale = 0.55f,
            edgeAlpha = 0.0f,
            minTransitionArea = 0.22f,
            maxTransitionArea = 0.28f
        )
    } else {
        ScalingLazyColumnDefaults.scalingParams(
            edgeScale = 0.9f,
            edgeAlpha = 0.85f,
            minTransitionArea = 0.10f,
            maxTransitionArea = 0.15f
        )
    }

    val renderOverlayPage: @Composable (OverlayPage, Boolean) -> Unit = { page, isInteractive ->
        val pageTab = page.tabIndex
        val pageListState = listStateFor(page)
        val listModifier = if (isInteractive) {
            val pageFocusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                pageFocusRequester.requestFocus()
            }
            Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { keyEvent ->
                    if (keyEvent.key == Key.Back) {
                        if (keyEvent.type == KeyEventType.KeyUp) {
                            stepBackOrDismiss()
                        }
                        true
                    } else {
                        false
                    }
                }
                .onRotaryScrollEvent { event ->
                    overlayCoroutineScope.launch {
                        pageListState.scrollBy(event.verticalScrollPixels)
                    }
                    true
                }
                .focusRequester(pageFocusRequester)
                .focusable()
        } else {
            Modifier.fillMaxSize()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(AmoledBlack)
        ) {
            Scaffold(
                vignette = {
                    if (layoutMetrics.isRound) {
                        Vignette(vignettePosition = VignettePosition.TopAndBottom)
                    }
                },
                positionIndicator = {
                    PositionIndicator(scalingLazyListState = pageListState)
                }
            ) {
                ScalingLazyColumn(
                    state = pageListState,
                    anchorType = ScalingLazyListAnchorType.ItemStart,
                    autoCentering = null,
                    scalingParams = scalingParams,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(layoutMetrics.overlayItemSpacingDp.dp),
                    contentPadding = PaddingValues(
                        top = if (layoutMetrics.isRound) 0.dp else layoutMetrics.overlayTopPaddingDp.dp,
                        bottom = if (layoutMetrics.isRound) 0.dp else layoutMetrics.overlayBottomPaddingDp.dp,
                        start = layoutMetrics.overlayHorizontalPaddingDp.dp,
                        end = layoutMetrics.overlayHorizontalPaddingDp.dp
                    ),
                    modifier = listModifier
                ) {
                    // Explicit top spacer guarantees tab_switcher starts strictly inside the safe circular chord
                    // even on short 4-item lists vertically centered by ScalingLazyColumn.
                    if (layoutMetrics.isRound) {
                        item(key = "top_round_inset") {
                            Spacer(modifier = Modifier.height(layoutMetrics.overlayTopPaddingDp.dp))
                        }
                    }

                    // Top tab switcher: [Routes] | [POIs] | [Maps] sized cleanly for small round chords
                    item(key = "tab_switcher") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OverlayTabPill(
                                label = "Routes",
                                selected = pageTab == 0,
                                accentColor = TrailGreen,
                                isCompact = layoutMetrics.isCompactWatch,
                                modifier = Modifier.weight(1f),
                                onClick = { currentPage = OverlayPage.Routes }
                            )
                            OverlayTabPill(
                                label = "POIs",
                                selected = pageTab == 2,
                                accentColor = TrailYellow,
                                isCompact = layoutMetrics.isCompactWatch,
                                modifier = Modifier.weight(0.78f),
                                onClick = { currentPage = OverlayPage.Pois }
                            )
                            OverlayTabPill(
                                label = "Maps",
                                selected = pageTab == 1,
                                accentColor = TrailBlue,
                                isCompact = layoutMetrics.isCompactWatch,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    pageListStates.remove(OverlayPage.MapsRoot)
                                    currentPage = OverlayPage.MapsRoot
                                }
                            )
                        }
                    }

                    // Active download progress / error cards live inside ScalingLazyColumn so they scale cleanly with the round bezel
                    if (pageTab == 1 && isDownloading) {
                        item(key = "active_download_banner") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(DarkSurface)
                                    .border(1.6.dp, TrailYellow, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val queueSuffix = if (queuedRegions.isNotEmpty()) " · +${queuedRegions.size}" else ""
                                val dlLabel = if (!activeDownloadTitle.isNullOrBlank()) {
                                    "⏳ $activeDownloadTitle ($offlineStatus)$queueSuffix"
                                } else {
                                    "⏳ Downloading ($offlineStatus)$queueSuffix"
                                }
                                Text(
                                    text = dlLabel,
                                    color = TrailYellow,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (pageTab == 1 && !downloadError.isNullOrBlank()) {
                        item(key = "download_error_banner") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(DarkSurface)
                                    .border(1.4.dp, TrailRed, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "⚠ $downloadError",
                                    color = TrailRed,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    when (page) {
                        OverlayPage.Routes -> {
                            // --- TAB 1: GPX ROUTES ---
                            if (activeRouteName != null && remainingRouteStats != null) {
                                item(key = "active_route_stats") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(DarkSurface)
                                            .border(1.4.dp, TrailYellow, RoundedCornerShape(14.dp))
                                            .padding(horizontal = 10.dp, vertical = 6.5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        val ascentStr = UnitFormatter.formatElevation(remainingRouteStats.second.toDouble(), unitSystem)
                                        val distStr = UnitFormatter.formatTrackDistance(
                                            remainingRouteStats.first * 1000.0,
                                            unitSystem,
                                            decimals = 1
                                        )
                                        Text(
                                            text = "▲ +$ascentStr · $distStr left",
                                            color = TrailYellow,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            item(key = "import_gpx_btn") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(DarkSurface)
                                        .border(1.5.dp, TrailGreen, RoundedCornerShape(14.dp))
                                        .clickable { onImportGpx() }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "+ Import GPX",
                                        color = TrailGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (files.isEmpty()) {
                                item(key = "no_routes") {
                                    Text(
                                        text = "No saved routes",
                                        color = OutdoorTextSecondary,
                                        fontSize = 10.5.sp,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp)
                                    )
                                }
                            } else {
                                items(files, key = { it.name }) { file ->
                                    val isSelected = activeRouteName == file.nameWithoutExtension
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(DarkSurface)
                                            .border(
                                                width = if (isSelected) 1.6.dp else 1.2.dp,
                                                color = if (isSelected) TrailGreen else DarkSurfaceVariant,
                                                shape = RoundedCornerShape(14.dp)
                                            )
                                            .clickable { onSelectFile(file) }
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = file.nameWithoutExtension.replace("_", " "),
                                            color = if (isSelected) TrailGreen else OutdoorTextPrimary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(CircleShape)
                                                .background(AmoledBlack)
                                                .border(1.2.dp, TrailRed, CircleShape)
                                                .clickable { onDeleteFile(file) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "✕",
                                                color = TrailRed,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OverlayPage.Pois -> {
                            // --- TAB 3: SURVIVAL RADAR (Nearest Water, Shelters, Saddles & Landmarks) ---
                            if (enrichedPois.isEmpty()) {
                                item(key = "no_pois") {
                                    Text(
                                        text = "No offline POIs in this area yet",
                                        color = OutdoorTextSecondary,
                                        fontSize = 10.5.sp,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp)
                                    )
                                }
                            } else {
                                if (nearestWater.isNotEmpty()) {
                                    item(key = "poi_water_header") {
                                        OverlaySectionHeader(
                                            text = "NEAREST WATER & SPRINGS",
                                            color = Color(0xFF00C8FF)
                                        )
                                    }
                                    items(nearestWater, key = { "w_${it.first.label}_${it.first.lat}_${it.first.lon}" }) { (poi, distM, dir) ->
                                        SurvivalPoiRow(
                                            title = poi.label,
                                            distanceMeters = distM,
                                            cardinal = dir,
                                            accentColor = Color(0xFF00C8FF),
                                            unitSystem = unitSystem,
                                            onClick = { onSelectPoi(poi) }
                                        )
                                    }
                                }

                                if (nearestShelters.isNotEmpty()) {
                                    item(key = "poi_shelter_header") {
                                        OverlaySectionHeader(
                                            text = "NEAREST SHELTERS & PICNIC",
                                            color = TrailYellow,
                                            topPadding = 4.dp
                                        )
                                    }
                                    items(nearestShelters, key = { "s_${it.first.category}_${it.first.label}_${it.first.lat}_${it.first.lon}" }) { (poi, distM, dir) ->
                                        SurvivalPoiRow(
                                            title = poi.label,
                                            distanceMeters = distM,
                                            cardinal = dir,
                                            accentColor = TrailYellow,
                                            unitSystem = unitSystem,
                                            onClick = { onSelectPoi(poi) }
                                        )
                                    }
                                }

                                if (nearestLandmarks.isNotEmpty()) {
                                    item(key = "poi_landmark_header") {
                                        OverlaySectionHeader(
                                            text = "VIEWPOINTS & LANDMARKS",
                                            color = TrailGreen,
                                            topPadding = 4.dp
                                        )
                                    }
                                    items(nearestLandmarks, key = { "l_${it.first.category}_${it.first.label}_${it.first.lat}_${it.first.lon}" }) { (poi, distM, dir) ->
                                        SurvivalPoiRow(
                                            title = poi.label,
                                            distanceMeters = distM,
                                            cardinal = dir,
                                            accentColor = TrailGreen,
                                            unitSystem = unitSystem,
                                            onClick = { onSelectPoi(poi) }
                                        )
                                    }
                                }
                            }
                        }

                        OverlayPage.MapsSaved -> {
                            // --- SAVED MAPS VIEW (Grouped by Country with Collapsible Sections) ---
                            item(key = "saved_view_header") {
                                OverlaySectionHeader(
                                    text = "SAVED ON WATCH (${savedRegions.size})",
                                    color = TrailGreen
                                )
                            }
                            if (savedRegions.isEmpty()) {
                                item(key = "no_saved_maps") {
                                    Text(
                                        text = "No offline maps saved yet",
                                        color = OutdoorTextSecondary,
                                        fontSize = 10.5.sp,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp)
                                    )
                                }
                            } else {
                                val singleCountry = savedGroupedByCountry.size == 1
                                savedGroupedByCountry.forEach { (countryName, countryRegions) ->
                                    val isExpanded = singleCountry || countryName in expandedSavedCountries
                                    if (singleCountry) {
                                        item(key = "saved_hdr_$countryName") {
                                            OverlaySectionHeader(
                                                text = countryName.uppercase(),
                                                color = TrailGreen
                                            )
                                        }
                                    } else {
                                        item(key = "saved_grp_$countryName") {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(14.dp))
                                                    .background(DarkSurface)
                                                    .border(
                                                        width = 1.2.dp,
                                                        color = TrailGreen.copy(alpha = 0.85f),
                                                        shape = RoundedCornerShape(14.dp)
                                                    )
                                                    .clickable {
                                                        expandedSavedCountries = if (countryName in expandedSavedCountries) {
                                                            expandedSavedCountries - countryName
                                                        } else {
                                                            expandedSavedCountries + countryName
                                                        }
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    text = "${if (isExpanded) "▾" else "▸"} $countryName (${countryRegions.size})",
                                                    color = OutdoorTextPrimary,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(
                                                    text = if (isExpanded) "Hide" else "Show",
                                                    color = TrailGreen,
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                    if (isExpanded) {
                                        items(countryRegions, key = { "saved_${it.id}" }) { region ->
                                            SavedRegionRow(
                                                region = region,
                                                onSelect = { onSelectOfflineRegion(region) },
                                                onDelete = { onDeleteOfflineRegion(region) }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OverlayPage.MapsRoot -> {
                            // --- LEVEL 0: OFFLINE ROOT (Nearby + Saved Folder + Continents) ---
                            if (nearbyRegions.isNotEmpty()) {
                                item(key = "nearby_header") {
                                    OverlaySectionHeader(
                                        text = "NEARBY BY GPS",
                                        color = TrailYellow
                                    )
                                }
                                items(nearbyRegions, key = { "nearby_${it.first.id}" }) { (preset, distMeters) ->
                                    val isActiveDl = isDownloading && preset.title == activeDownloadTitle
                                    val isQueued = preset.id in queuedIds
                                    OfflinePresetRow(
                                        preset = preset,
                                        subtitleOverride = "~${UnitFormatter.formatNearbyDistance(distMeters, unitSystem)} · ${preset.subtitle}",
                                        isSaved = false,
                                        isQueued = isQueued,
                                        isActiveDownload = isActiveDl,
                                        accentColor = TrailYellow,
                                        onClick = {
                                            if (isQueued) {
                                                OfflineRegionHelper.removeFromDownloadQueue(preset.id)
                                            } else if (!isActiveDl) {
                                                onDownloadPresetRegion(preset)
                                            }
                                        }
                                    )
                                }
                            }

                            item(key = "saved_header") {
                                OverlaySectionHeader(
                                    text = "SAVED ON WATCH (${savedRegions.size})",
                                    color = TrailGreen,
                                    topPadding = 4.dp
                                )
                            }

                            item(key = "saved_folder") {
                                DrillDownFolderRow(
                                    title = "✓ Saved Maps (${savedRegions.size})",
                                    subtitle = savedSummary,
                                    accentColor = TrailGreen,
                                    onClick = {
                                        if (savedRegions.isNotEmpty()) {
                                            currentPage = OverlayPage.MapsSaved
                                        }
                                    }
                                )
                            }

                            item(key = "continents_header") {
                                OverlaySectionHeader(
                                    text = "BROWSE CATALOG (${catalogRegions.size})",
                                    color = TrailBlue,
                                    topPadding = 6.dp
                                )
                            }

                            items(continentRows, key = { "cont_${it.name}" }) { row ->
                                val savedInfo = if (row.savedCount > 0) " · ${row.savedCount} saved" else ""
                                DrillDownFolderRow(
                                    title = row.name,
                                    subtitle = "${row.countryCount} countries · ${row.regionCount} regions$savedInfo",
                                    onClick = {
                                        currentPage = OverlayPage.MapsContinent(row.name)
                                    }
                                )
                            }

                            item(key = "settings_header") {
                                OverlaySectionHeader(
                                    text = "SETTINGS",
                                    color = OutdoorTextSecondary,
                                    topPadding = 6.dp
                                )
                            }

                            item(key = "units_toggle") {
                                DrillDownFolderRow(
                                    title = "Units",
                                    subtitle = UnitFormatter.formatPreferenceLabel(unitPreference, unitSystem),
                                    accentColor = TrailYellow,
                                    trailingIcon = "⇄",
                                    onClick = onToggleUnitPreference
                                )
                            }
                        }

                        is OverlayPage.MapsContinent -> {
                            // --- LEVEL 1: CONTINENT -> COUNTRIES ---
                            item(key = "continent_title") {
                                OverlaySectionHeader(
                                    text = page.continentName.uppercase(),
                                    color = TrailBlue
                                )
                            }

                            items(countryRows, key = { "country_${it.name}" }) { row ->
                                val sub = if (row.savedCount > 0) {
                                    "${row.regionCount} regions · ${row.savedCount} saved"
                                } else {
                                    "${row.regionCount} regions"
                                }
                                DrillDownFolderRow(
                                    title = row.name,
                                    subtitle = sub,
                                    onClick = {
                                        currentPage = OverlayPage.MapsCountry(
                                            continentName = page.continentName,
                                            countryName = row.name
                                        )
                                    }
                                )
                            }
                        }

                        is OverlayPage.MapsCountry -> {
                            // --- LEVEL 2: COUNTRY -> REGIONS ---
                            item(key = "country_title") {
                                OverlaySectionHeader(
                                    text = page.countryName.uppercase(),
                                    color = TrailBlue
                                )
                            }

                            items(regionsInCountry, key = { "reg_${it.id}" }) { preset ->
                                val existingSaved = savedByTitle[preset.title]
                                val isActiveDl = isDownloading && preset.title == activeDownloadTitle
                                val isQueued = preset.id in queuedIds
                                OfflinePresetRow(
                                    preset = preset,
                                    subtitleOverride = null,
                                    isSaved = existingSaved != null,
                                    isQueued = isQueued,
                                    isActiveDownload = isActiveDl,
                                    accentColor = if (existingSaved != null) TrailGreen else TrailBlue,
                                    onClick = {
                                        when {
                                            existingSaved != null -> onSelectOfflineRegion(existingSaved)
                                            isQueued -> OfflineRegionHelper.removeFromDownloadQueue(preset.id)
                                            !isActiveDl -> onDownloadPresetRegion(preset)
                                        }
                                    }
                                )
                            }
                        }
                    }

                    if (page is OverlayPage.Routes && activeRouteName != null) {
                        item(key = "clear_active_route") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(DarkSurface)
                                    .border(1.5.dp, TrailYellow, RoundedCornerShape(14.dp))
                                    .clickable { onRemoveActiveRoute() }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Clear GPX",
                                    color = TrailYellow,
                                    fontSize = if (layoutMetrics.isCompactWatch) 10.sp else 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (layoutMetrics.isRound) {
                        item(key = "bottom_round_inset") {
                            val bottomSpacerDp = (layoutMetrics.overlayBottomPaddingDp - 32).coerceAtLeast(16)
                            Spacer(modifier = Modifier.height(bottomSpacerDp.dp))
                        }
                    }
                }
            }
        }
    }

    val parentPage = currentPage.parentPage()
    key(currentPage) {
        val swipeState = rememberSwipeToDismissBoxState(
            animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)
        )
        LaunchedEffect(swipeState.currentValue) {
            if (swipeState.currentValue == SwipeToDismissValue.Dismissed) {
                stepBackOrDismiss()
            }
        }

        BasicSwipeToDismissBox(
            state = swipeState,
            backgroundKey = parentPage ?: "live_map_backdrop",
            contentKey = currentPage,
            modifier = Modifier.fillMaxSize()
        ) { isBackground ->
            if (isBackground) {
                if (parentPage != null) {
                    renderOverlayPage(parentPage, false)
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Transparent)
                    )
                }
            } else {
                renderOverlayPage(currentPage, true)
            }
        }
    }
}

@Composable
private fun OverlaySectionHeader(
    text: String,
    color: Color,
    topPadding: Dp = 2.dp
) {
    Text(
        text = text,
        color = color,
        fontSize = 9.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = topPadding)
    )
}

@Composable
private fun OverlayTabPill(
    label: String,
    selected: Boolean,
    accentColor: Color,
    isCompact: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) DarkSurface else AmoledBlack)
            .border(
                width = if (selected) 1.8.dp else 1.2.dp,
                color = if (selected) accentColor else DarkSurfaceVariant,
                shape = RoundedCornerShape(14.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) accentColor else OutdoorTextSecondary,
            fontSize = if (isCompact) 9.sp else 9.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DrillDownFolderRow(
    title: String,
    subtitle: String,
    accentColor: Color = TrailBlue,
    trailingIcon: String = "›",
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkSurface)
            .border(1.2.dp, accentColor.copy(alpha = 0.85f), RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = OutdoorTextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                color = OutdoorTextSecondary,
                fontSize = 8.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(AmoledBlack)
                .border(1.2.dp, accentColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = trailingIcon,
                color = accentColor,
                fontSize = if (trailingIcon == "›") 14.sp else 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun SavedRegionRow(
    region: SavedOfflineRegion,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkSurface)
            .border(
                width = 1.3.dp,
                color = if (region.isDefaultJmk) TrailYellow.copy(alpha = 0.85f) else TrailGreen.copy(alpha = 0.85f),
                shape = RoundedCornerShape(14.dp)
            )
            .clickable { onSelect() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = if (region.isDefaultJmk) "★ ${region.displayName}" else "✓ ${region.displayName}",
            color = OutdoorTextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!region.isDefaultJmk) {
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(AmoledBlack)
                    .border(1.2.dp, TrailRed, CircleShape)
                    .clickable { onDelete() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "✕",
                    color = TrailRed,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun OfflinePresetRow(
    preset: OfflinePresetRegion,
    subtitleOverride: String?,
    isSaved: Boolean,
    isQueued: Boolean,
    isActiveDownload: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    val effectiveAccent = when {
        isActiveDownload -> TrailYellow
        isQueued -> OutdoorAmber
        else -> accentColor
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkSurface)
            .border(1.2.dp, effectiveAccent.copy(alpha = 0.85f), RoundedCornerShape(14.dp))
            .clickable(enabled = !isActiveDownload) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = when {
                    isSaved -> "✓ ${preset.title}"
                    isActiveDownload -> "⏳ ${preset.title}"
                    isQueued -> "⏱ ${preset.title}"
                    else -> preset.title
                },
                color = when {
                    isActiveDownload -> TrailYellow
                    isQueued -> OutdoorAmber
                    else -> OutdoorTextPrimary
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (isQueued) "Queued · tap to remove" else (subtitleOverride ?: preset.subtitle),
                color = if (isQueued) OutdoorAmber.copy(alpha = 0.85f) else OutdoorTextSecondary,
                fontSize = 8.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(AmoledBlack)
                .border(1.2.dp, effectiveAccent, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when {
                    isSaved -> "✓"
                    isActiveDownload -> "⏳"
                    isQueued -> "⏱"
                    else -> "⬇"
                },
                color = effectiveAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun SurvivalPoiRow(
    title: String,
    distanceMeters: Double,
    cardinal: String,
    accentColor: Color,
    unitSystem: UnitSystem = UnitSystem.METRIC,
    onClick: () -> Unit
) {
    val distStr = UnitFormatter.formatShortDistance(distanceMeters, unitSystem)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(DarkSurface)
            .border(1.2.dp, accentColor.copy(alpha = 0.85f), RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = OutdoorTextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$distStr · $cardinal",
                color = accentColor,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(AmoledBlack)
                .border(1.2.dp, accentColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "◎",
                color = accentColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

/**
 * Renders a miniature Czech KCT trail blaze badge (White stripe – Colored stripe – White stripe).
 */
@Composable
private fun KctTrailBlazeBadge(stripeColor: Color) {
    Column(
        modifier = Modifier
            .size(width = 11.dp, height = 9.dp)
            .clip(RoundedCornerShape(1.5.dp))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(OutdoorTextPrimary)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.4f)
                .background(stripeColor)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(OutdoorTextPrimary)
        )
    }
}

/**
 * Isolated compass cardinal indicator (`N/NE/E/...`) collecting only distinct 8-wind transitions so
 * wrist rotations never recompose the surrounding [MapScreen].
 */
@Composable
private fun CompassCardinalText(
    azimuthFlow: StateFlow<Float>,
    fontSize: TextUnit = 10.sp
) {
    val cardinal by remember(azimuthFlow) {
        azimuthFlow
            .map { formatCompassCardinal(it) }
            .distinctUntilChanged()
    }.collectAsState(initial = formatCompassCardinal(azimuthFlow.value))
    Text(
        text = cardinal,
        color = TrailYellow,
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        softWrap = false
    )
}

/**
 * Circular-bezel-safe layout dimensions for Wear OS round and square displays.
 * Guarantees every HUD control, status pill, banner, and overlay list item stays strictly
 * inside the physical circular screen chord from 192 dp (Small Round) through 240+ dp.
 */
internal data class RoundWatchLayoutMetrics(
    val isRound: Boolean,
    val isCompactWatch: Boolean,
    val topPillTopPaddingDp: Int,
    val topPillMaxWidthDp: Int,
    val subPillTopPaddingDp: Int,
    val subPillMaxWidthDp: Int,
    val buttonSizeDp: Int,
    val sideButtonInsetDp: Int,
    val bottomBarPaddingDp: Int,
    val bottomBarSpacingDp: Int,
    val bottomBannerPaddingDp: Int,
    val bottomBannerMaxWidthDp: Int,
    val overlayHorizontalPaddingDp: Int,
    val overlayTopPaddingDp: Int,
    val overlayBottomPaddingDp: Int,
    val overlayItemSpacingDp: Int
)

/**
 * Computes round-watch-safe insets and width caps proportional to display diameter.
 */
internal fun computeRoundWatchLayoutMetrics(
    screenWidthDp: Int,
    isRound: Boolean
): RoundWatchLayoutMetrics {
    val safeWidth = screenWidthDp.coerceAtLeast(160)
    val isCompact = safeWidth <= 205
    val buttonSizeDp = if (isCompact) 36 else 38
    val bottomBarSpacingDp = if (isCompact) 14 else 18
    val overlayItemSpacingDp = if (isCompact) 5 else 6

    if (!isRound) {
        val bottomBarPaddingDp = 10
        val squareMaxWidth = (safeWidth - 16).coerceAtLeast(120)
        return RoundWatchLayoutMetrics(
            isRound = false,
            isCompactWatch = isCompact,
            topPillTopPaddingDp = 6,
            topPillMaxWidthDp = squareMaxWidth,
            subPillTopPaddingDp = 30,
            subPillMaxWidthDp = squareMaxWidth,
            buttonSizeDp = buttonSizeDp,
            sideButtonInsetDp = 8,
            bottomBarPaddingDp = bottomBarPaddingDp,
            bottomBarSpacingDp = bottomBarSpacingDp,
            bottomBannerPaddingDp = bottomBarPaddingDp + buttonSizeDp + 4,
            bottomBannerMaxWidthDp = squareMaxWidth,
            overlayHorizontalPaddingDp = 10,
            overlayTopPaddingDp = 12,
            overlayBottomPaddingDp = 16,
            overlayItemSpacingDp = overlayItemSpacingDp
        )
    }

    val topPillTopPaddingDp = (safeWidth * 0.085f).roundToInt().coerceAtLeast(16)
    val bottomBarPaddingDp = if (isCompact) 15 else 16
    return RoundWatchLayoutMetrics(
        isRound = true,
        isCompactWatch = isCompact,
        topPillTopPaddingDp = topPillTopPaddingDp,
        topPillMaxWidthDp = (safeWidth * 0.54f).roundToInt(),
        subPillTopPaddingDp = topPillTopPaddingDp + 24,
        subPillMaxWidthDp = (safeWidth * 0.68f).roundToInt(),
        buttonSizeDp = buttonSizeDp,
        sideButtonInsetDp = 10,
        bottomBarPaddingDp = bottomBarPaddingDp,
        bottomBarSpacingDp = bottomBarSpacingDp,
        bottomBannerPaddingDp = bottomBarPaddingDp + buttonSizeDp + 3,
        bottomBannerMaxWidthDp = (safeWidth * 0.68f).roundToInt(),
        overlayHorizontalPaddingDp = (safeWidth * 0.12f).roundToInt().coerceAtLeast(22),
        overlayTopPaddingDp = (safeWidth * 0.22f).roundToInt().coerceAtLeast(42),
        overlayBottomPaddingDp = (safeWidth * 0.25f).roundToInt().coerceAtLeast(48),
        overlayItemSpacingDp = overlayItemSpacingDp
    )
}

/**
 * Converts an azimuth in degrees (0..360) to an 8-wind cardinal direction abbreviation (N, NE, E, SE, S, SW, W, NW).
 */
internal fun formatCompassCardinal(azimuthDeg: Float): String {
    if (!azimuthDeg.isFinite()) return CARDINAL_DIRECTIONS[0]
    val normalized = ((azimuthDeg % 360f) + 360f) % 360f
    val index = ((normalized + 22.5f) / 45.0f).toInt() and 7
    return CARDINAL_DIRECTIONS[index]
}

/**
 * Quantizes coordinates into ~50 m grid buckets so overlay region/POI distance lists only recompute
 * when the hiker actually moves noticeably rather than on every 1.5 s GPS micro-drift.
 */
internal fun quantizeCoordBucket(lat: Double, lon: Double): Pair<Int, Int> {
    val qLat = (lat / 0.00045).roundToInt()
    val qLon = (lon / 0.00065).roundToInt()
    return qLat to qLon
}

internal const val OFFLINE_PROMPT_MAX_DISTANCE_METERS = 250_000.0

/**
 * Pure visibility predicate for the bottom "Get: <nearest region>" banner so it never flashes
 * before saved regions or the global catalog have loaded, nor reappears once dismissed.
 */
internal fun shouldShowOfflinePrompt(
    hasSavedSummary: Boolean,
    isSavedRegionsLoaded: Boolean,
    isGlobalCatalogLoaded: Boolean,
    isOfflineReady: Boolean,
    hasSavedRegions: Boolean,
    isDownloading: Boolean,
    offlineStatus: String,
    isDismissed: Boolean,
    hasGpsFix: Boolean
): Boolean = !hasSavedSummary &&
    isSavedRegionsLoaded &&
    isGlobalCatalogLoaded &&
    !isOfflineReady &&
    !hasSavedRegions &&
    !isDownloading &&
    offlineStatus == "NO MAP" &&
    !isDismissed &&
    hasGpsFix

/**
 * Returns the closest catalog region within [maxDistanceMeters] of ([latitude], [longitude]), or null.
 */
internal fun findNearestOfflinePromptRegion(
    catalogRegions: List<OfflinePresetRegion>,
    latitude: Double,
    longitude: Double,
    maxDistanceMeters: Double = OFFLINE_PROMPT_MAX_DISTANCE_METERS
): OfflinePresetRegion? {
    var bestRegion: OfflinePresetRegion? = null
    var bestDistance = maxDistanceMeters
    for (preset in catalogRegions) {
        val distance = TrackingManager.calculateDistanceMeters(
            latitude, longitude,
            preset.centerLat, preset.centerLon
        )
        if (distance <= bestDistance) {
            bestDistance = distance
            bestRegion = preset
        }
    }
    return bestRegion
}

private fun requiredRuntimePermissions(): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}.toTypedArray()


