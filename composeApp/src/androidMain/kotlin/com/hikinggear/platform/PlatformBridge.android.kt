package com.hikinggear.platform

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hikinggear.geo.Bounds
import com.hikinggear.geo.GeoPdfInfo
import com.hikinggear.geo.GpxDocument
import com.hikinggear.geo.LatLon
import com.hikinggear.geo.LiveLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import java.io.File
import kotlin.math.roundToInt

private object AndroidPlatformContext {
    @Volatile
    var appContext: Context? = null

    @Volatile
    var mapLibreInitialized: Boolean = false

    fun requireContext(): Context =
        checkNotNull(appContext) { "Call initHikingGearAndroid(context) before using Android PlatformBridge." }
}

fun initHikingGearAndroid(context: Context) {
    val app = context.applicationContext
    if (AndroidPlatformContext.appContext == null) {
        AndroidPlatformContext.appContext = app
    }
}

private fun ensureMapLibreInitialized(context: Context) {
    initHikingGearAndroid(context)
    if (!AndroidPlatformContext.mapLibreInitialized) {
        AndroidPlatformContext.mapLibreInitialized = true
        runCatching { MapLibre.getInstance(context.applicationContext) }
    }
}

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual object LocalFileStore {
    private val dir: File
        get() = File(AndroidPlatformContext.requireContext().filesDir, "hiking-gear/library").apply { mkdirs() }

    private val activeSessionFile: File
        get() = File(dir, "active_hike_session.txt")

    private val titlesFile: File
        get() = File(dir, "library_titles.txt")

    private val languageFile: File
        get() = File(dir, "app_language.txt")

    private fun readTitles(): MutableMap<String, String> =
        parseTitleMap(if (titlesFile.isFile) runCatching { titlesFile.readText() }.getOrNull() else null)

    private fun writeTitles(titles: Map<String, String>): Boolean =
        runCatching { titlesFile.writeText(serializeTitleMap(titles)); true }.getOrDefault(false)

    actual fun list(): List<SavedFileEntry> {
        val titles = readTitles()
        return dir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile }
            ?.mapNotNull { file ->
                val id = file.name
                val kind = kindFromId(id) ?: return@mapNotNull null
                SavedFileEntry(
                    id = id,
                    name = titles[id] ?: id.substringAfter("__"),
                    kind = kind,
                    sizeBytes = file.length(),
                    savedAtEpochMs = file.lastModified(),
                )
            }
            ?.sortedByDescending { it.savedAtEpochMs }
            ?.toList()
            .orEmpty()
    }

    actual fun save(name: String, kind: SavedFileKind, bytes: ByteArray): SavedFileEntry? {
        val id = buildStoredId(name, kind)
        val target = File(dir, id)
        return runCatching {
            target.writeBytes(bytes)
            SavedFileEntry(
                id = id,
                name = id.substringAfter("__"),
                kind = kind,
                sizeBytes = bytes.size.toLong(),
                savedAtEpochMs = target.lastModified(),
            )
        }.getOrNull()
    }

    actual fun read(id: String): ByteArray? {
        if (!isSafeId(id)) return null
        val target = File(dir, id)
        return if (target.isFile) runCatching { target.readBytes() }.getOrNull() else null
    }

    actual fun rename(id: String, newName: String): Boolean {
        if (!isSafeId(id)) return false
        val clean = newName.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        if (clean.isEmpty()) return false
        if (!File(dir, id).isFile) return false
        val titles = readTitles()
        titles[id] = clean
        return writeTitles(titles)
    }

    actual fun delete(id: String): Boolean {
        if (!isSafeId(id)) return false
        val target = File(dir, id)
        val removed = target.isFile && target.delete()
        if (removed) {
            val titles = readTitles()
            if (titles.remove(id) != null) {
                writeTitles(titles)
            }
        }
        return removed
    }

    actual fun readActiveSession(): String? =
        if (activeSessionFile.isFile) runCatching { activeSessionFile.readText() }.getOrNull() else null

    actual fun writeActiveSession(content: String): Boolean =
        runCatching { activeSessionFile.writeText(content); true }.getOrDefault(false)

    actual fun clearActiveSession(): Boolean =
        !activeSessionFile.exists() || activeSessionFile.delete()

    actual fun readLanguageCode(): String? =
        if (languageFile.isFile) runCatching { languageFile.readText().trim() }.getOrNull() else null

    actual fun writeLanguageCode(code: String): Boolean =
        runCatching { languageFile.writeText(code.trim()); true }.getOrDefault(false)
}

actual object OfflineMapManager {
    private val _states = MutableStateFlow<Map<String, OfflinePackState>>(emptyMap())
    actual val states: StateFlow<Map<String, OfflinePackState>> = _states

    actual fun refresh() {}

    actual fun download(regionId: String, bounds: Bounds, minZoom: Double, maxZoom: Double, mapMode: MapMode) {
        _states.value = _states.value + (offlinePackKey(regionId, mapMode) to OfflinePackState.Error("Offline pack download tersedia di build MapLibre offline"))
    }

    actual fun cancel(regionId: String, mapMode: MapMode) {
        _states.value = _states.value - offlinePackKey(regionId, mapMode)
    }

    actual fun delete(regionId: String) {
        val prefix = "$regionId::"
        _states.value = _states.value.filterKeys { it != regionId && !it.startsWith(prefix) }
    }
}

private fun buildStoredId(name: String, kind: SavedFileKind): String {
    val clean = name.substringAfterLast('/').substringAfterLast('\\')
        .replace("..", "_")
        .ifBlank { "file" }
    val prefix = when (kind) {
        SavedFileKind.GPX -> "gpx__"
        SavedFileKind.GEOPDF -> "pdf__"
        SavedFileKind.ACTIVITY -> "act__"
    }
    return prefix + clean
}

private fun kindFromId(id: String): SavedFileKind? = when {
    id.startsWith("gpx__") -> SavedFileKind.GPX
    id.startsWith("pdf__") -> SavedFileKind.GEOPDF
    id.startsWith("act__") -> SavedFileKind.ACTIVITY
    else -> null
}

private fun isSafeId(id: String): Boolean =
    kindFromId(id) != null && !id.contains('/') && !id.contains('\\') && !id.contains("..")

@Composable
actual fun rememberFilePicker(
    allowedExtensions: List<String>,
    onResult: (PickedFile?) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val normalizedExts = remember(allowedExtensions) {
        allowedExtensions.map { it.trim().lowercase().removePrefix(".") }.toSet()
    }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) {
            onResult(null)
            return@rememberLauncherForActivityResult
        }
        val name = queryDisplayName(context, uri) ?: "file"
        val ext = name.substringAfterLast('.', "").lowercase()
        if (normalizedExts.isNotEmpty() && ext !in normalizedExts) {
            onResult(null)
            return@rememberLauncherForActivityResult
        }
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        onResult(if (bytes != null) PickedFile(name = name, bytes = bytes) else null)
    }
    return remember(launcher) {
        { launcher.launch(arrayOf("*/*")) }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx)
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
}

actual object BackgroundLocationController {
    actual fun setRecordingActive(active: Boolean) {
        val context = AndroidPlatformContext.appContext ?: return
        if (active) {
            if (!hasLocationPermission(context)) return
            val intent = Intent(context, HikeRecordingForegroundService::class.java).apply {
                action = HikeRecordingForegroundService.ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        } else {
            runCatching {
                context.stopService(Intent(context, HikeRecordingForegroundService::class.java))
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
actual fun rememberLiveLocation(
    enabled: Boolean,
    keepActiveInBackground: Boolean,
): State<LiveLocation?> {
    val context = LocalContext.current
    var hasPermission by remember { mutableStateOf(hasLocationPermission(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var requestedNotificationPermission by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        hasPermission = grants.values.any { it } || hasLocationPermission(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasNotificationPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasNotificationPermission = granted ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(enabled) {
        if (enabled && !hasPermission) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }

    LaunchedEffect(keepActiveInBackground, hasPermission) {
        if (!keepActiveInBackground || !hasPermission) return@LaunchedEffect
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission &&
            !requestedNotificationPermission
        ) {
            requestedNotificationPermission = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        BackgroundLocationController.setRecordingActive(true)
    }

    DisposableEffect(enabled, hasPermission, keepActiveInBackground) {
        if (keepActiveInBackground || !enabled || !hasPermission) {
            if (!enabled && !keepActiveInBackground) {
                HikeRecordingManager.updateLiveLocation(null)
            }
            onDispose { }
        } else {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager == null) {
                onDispose { }
            } else {
                fun publish(loc: Location?) {
                    val sample = loc?.toLocationSample() ?: return
                    HikeRecordingManager.updateLiveLocation(sample.location, epochMs = sample.epochMs)
                }

                val listener = simpleLocationListener(::publish)

                runCatching {
                    val lastGps = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    val lastNet = manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                    publish(lastGps ?: lastNet)
                }
                if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    runCatching {
                        manager.requestLocationUpdates(
                            LocationManager.GPS_PROVIDER,
                            1500L,
                            2f,
                            listener,
                            Looper.getMainLooper(),
                        )
                    }
                }
                if (manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    runCatching {
                        manager.requestLocationUpdates(
                            LocationManager.NETWORK_PROVIDER,
                            3000L,
                            5f,
                            listener,
                            Looper.getMainLooper(),
                        )
                    }
                }

                onDispose {
                    runCatching { manager.removeUpdates(listener) }
                }
            }
        }
    }
    return HikeRecordingManager.liveLocation.collectAsState()
}

internal fun Location.toLocationSample(): LocationSample = LocationSample(
    location = LiveLocation(
        coord = LatLon(latitude, longitude),
        altitudeMeters = if (hasAltitude()) altitude else null,
        accuracyMeters = if (hasAccuracy()) accuracy.toDouble() else null,
    ),
    epochMs = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
)

internal fun simpleLocationListener(onLocation: (Location) -> Unit): LocationListener =
    object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocation(location)
        }

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

internal fun hasLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

@Composable
actual fun rememberCompassHeading(): State<CompassHeading?> {
    val context = LocalContext.current
    val state = remember { mutableStateOf<CompassHeading?>(null) }

    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensorManager == null || rotationSensor == null) {
            onDispose { }
        } else {
            val rotationMatrix = FloatArray(9)
            val orientation = FloatArray(3)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    SensorManager.getOrientation(rotationMatrix, orientation)
                    val deg = ((Math.toDegrees(orientation[0].toDouble()) % 360.0) + 360.0) % 360.0
                    val acc = when (event.accuracy) {
                        SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> 5.0
                        SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> 15.0
                        else -> 30.0
                    }
                    state.value = CompassHeading(
                        degrees = deg,
                        isTrueNorth = false,
                        accuracyDegrees = acc,
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sensorManager.registerListener(listener, rotationSensor, SensorManager.SENSOR_DELAY_UI)
            onDispose {
                sensorManager.unregisterListener(listener)
            }
        }
    }
    return state
}

actual fun shareActivityRoute(
    title: String,
    description: String?,
    doc: GpxDocument,
    distanceText: String,
    durationText: String,
    elevationGainText: String,
    maxElevationText: String,
    mapMode: MapMode,
    shareModel: ActivityShareModel,
    language: AppLanguage,
    onComplete: () -> Unit,
) {
    val context = AndroidPlatformContext.requireContext()
    val summary = buildString {
        appendLine(title)
        if (!description.isNullOrBlank()) appendLine(description)
        appendLine("Jarak: $distanceText • Durasi: $durationText")
        appendLine("Gain: $elevationGainText • Puncak: $maxElevationText")
    }.trim()
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, summary)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching {
        context.startActivity(
            Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
    onComplete()
}

private const val TRACK_SOURCE_ID = "hiking-track-source"
private const val TRACK_LAYER_ID = "hiking-track-layer"
private const val RECORDED_SOURCE_ID = "hiking-recorded-source"
private const val RECORDED_LAYER_ID = "hiking-recorded-layer"
private const val USER_SOURCE_ID = "hiking-user-source"
private const val USER_LAYER_ID = "hiking-user-layer"

@Composable
actual fun GpxNativeMapViewer(
    doc: GpxDocument?,
    liveLocation: LiveLocation?,
    recordedSegments: List<List<LatLon>>,
    showUserLocation: Boolean,
    mapMode: MapMode,
    recenterTrigger: Int,
    modifier: Modifier,
) {
    val context = LocalContext.current
    ensureMapLibreInitialized(context)
    val lifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember {
        MapView(context).apply { onCreate(null) }
    }
    var mapRef by remember { mutableStateOf<MapLibreMap?>(null) }
    var loadedStyle by remember { mutableStateOf<Style?>(null) }
    var activeStyleMode by remember { mutableStateOf<MapMode?>(null) }
    var lastCenteredKey by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(mapView) {
        mapView.getMapAsync { map ->
            mapRef = map
            map.uiSettings.isCompassEnabled = true
            map.uiSettings.isRotateGesturesEnabled = true
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(-7.2, 109.9))
                .zoom(6.0)
                .build()
        }
    }

    LaunchedEffect(mapRef, mapMode) {
        val map = mapRef ?: return@LaunchedEffect
        if (activeStyleMode == mapMode && loadedStyle != null) return@LaunchedEffect
        activeStyleMode = mapMode
        val styleUri = mapStyleUri(context, mapMode)
        map.setStyle(Style.Builder().fromUri(styleUri)) { style ->
            loadedStyle = style
            syncMapLayers(style, doc, recordedSegments, liveLocation, showUserLocation)
        }
    }

    LaunchedEffect(loadedStyle, doc, recordedSegments, liveLocation, showUserLocation) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncMapLayers(style, doc, recordedSegments, liveLocation, showUserLocation)
    }

    LaunchedEffect(mapRef, doc, liveLocation, recenterTrigger) {
        val map = mapRef ?: return@LaunchedEffect
        val docKey = "${doc?.name}:${doc?.tracks?.size}:${recenterTrigger}"
        if (lastCenteredKey == docKey && recenterTrigger == 0) return@LaunchedEffect
        val bounds = doc?.bounds
        if (bounds != null) {
            lastCenteredKey = docKey
            val llBounds = LatLngBounds.Builder()
                .include(LatLng(bounds.minLat, bounds.minLon))
                .include(LatLng(bounds.maxLat, bounds.maxLon))
                .build()
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(llBounds, 96))
        } else if (liveLocation != null && (recenterTrigger > 0 || lastCenteredKey == null)) {
            lastCenteredKey = docKey
            map.animateCamera(
                CameraUpdateFactory.newLatLngZoom(
                    LatLng(liveLocation.coord.lat, liveLocation.coord.lon),
                    14.0,
                ),
            )
        }
    }

    AndroidView(
        factory = { mapView },
        modifier = modifier,
    )
}

private fun mapStyleUri(context: Context, mode: MapMode): String = when (mode) {
    MapMode.STANDARD -> "https://tiles.openfreemap.org/styles/liberty"
    MapMode.DARK -> "https://tiles.openfreemap.org/styles/dark"
    MapMode.TOPO -> ensureRasterStyleUri(
        context = context,
        fileName = "hiking_style_topo.json",
        name = "Topografi",
        tiles = listOf(
            "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://b.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://c.tile.opentopomap.org/{z}/{x}/{y}.png",
        ),
        maxZoom = 17,
        attribution = "© OpenTopoMap",
    )
    MapMode.SATELLITE -> ensureRasterStyleUri(
        context = context,
        fileName = "hiking_style_satellite.json",
        name = "Satelit",
        tiles = listOf(
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}",
        ),
        maxZoom = 18,
        attribution = "© Esri",
    )
}

private fun ensureRasterStyleUri(
    context: Context,
    fileName: String,
    name: String,
    tiles: List<String>,
    maxZoom: Int,
    attribution: String,
): String {
    val styleDir = File(context.filesDir, "map_styles").apply { mkdirs() }
    val outFile = File(styleDir, fileName)
    val styleJson = JSONObject().apply {
        put("version", 8)
        put("name", name)
        put(
            "sources",
            JSONObject().put(
                "raster-tiles",
                JSONObject().apply {
                    put("type", "raster")
                    put("tiles", JSONArray(tiles))
                    put("tileSize", 256)
                    put("maxzoom", maxZoom)
                    put("attribution", attribution)
                },
            ),
        )
        put(
            "layers",
            JSONArray().put(
                JSONObject().apply {
                    put("id", "raster-layer")
                    put("type", "raster")
                    put("source", "raster-tiles")
                },
            ),
        )
    }
    outFile.writeText(styleJson.toString())
    return Uri.fromFile(outFile).toString()
}

private fun syncMapLayers(
    style: Style,
    doc: GpxDocument?,
    recordedSegments: List<List<LatLon>>,
    liveLocation: LiveLocation?,
    showUserLocation: Boolean,
) {
    val trackLines = doc?.tracks?.map { trk -> trk.points.map { it.coord } }.orEmpty()
    upsertLineSourceAndLayer(
        style = style,
        sourceId = TRACK_SOURCE_ID,
        layerId = TRACK_LAYER_ID,
        geoJson = linesToGeoJson(trackLines),
        colorHex = "#E65100",
        width = 4f,
    )
    upsertLineSourceAndLayer(
        style = style,
        sourceId = RECORDED_SOURCE_ID,
        layerId = RECORDED_LAYER_ID,
        geoJson = linesToGeoJson(recordedSegments),
        colorHex = "#1E88E5",
        width = 4.5f,
    )
    val userGeoJson = if (showUserLocation && liveLocation != null) {
        pointToGeoJson(liveLocation.coord)
    } else {
        emptyFeatureCollection()
    }
    val existingUser = style.getSourceAs<GeoJsonSource>(USER_SOURCE_ID)
    if (existingUser != null) {
        existingUser.setGeoJson(userGeoJson)
    } else {
        style.addSource(GeoJsonSource(USER_SOURCE_ID, userGeoJson))
        style.addLayer(
            CircleLayer(USER_LAYER_ID, USER_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleColor("#1565C0"),
                PropertyFactory.circleStrokeWidth(2.5f),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
            ),
        )
    }
}

private fun upsertLineSourceAndLayer(
    style: Style,
    sourceId: String,
    layerId: String,
    geoJson: String,
    colorHex: String,
    width: Float,
) {
    val existing = style.getSourceAs<GeoJsonSource>(sourceId)
    if (existing != null) {
        existing.setGeoJson(geoJson)
    } else {
        style.addSource(GeoJsonSource(sourceId, geoJson))
        style.addLayer(
            LineLayer(layerId, sourceId).withProperties(
                PropertyFactory.lineColor(colorHex),
                PropertyFactory.lineWidth(width),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            ),
        )
    }
}

private fun emptyFeatureCollection(): String = """{"type":"FeatureCollection","features":[]}"""

private fun linesToGeoJson(lines: List<List<LatLon>>): String {
    val features = JSONArray()
    for (line in lines) {
        if (line.size < 2) continue
        val coords = JSONArray()
        for (p in line) {
            coords.put(JSONArray().put(p.lon).put(p.lat))
        }
        features.put(
            JSONObject().apply {
                put("type", "Feature")
                put(
                    "geometry",
                    JSONObject().apply {
                        put("type", "LineString")
                        put("coordinates", coords)
                    },
                )
            },
        )
    }
    return JSONObject().apply {
        put("type", "FeatureCollection")
        put("features", features)
    }.toString()
}

private fun pointToGeoJson(coord: LatLon): String =
    JSONObject().apply {
        put("type", "FeatureCollection")
        put(
            "features",
            JSONArray().put(
                JSONObject().apply {
                    put("type", "Feature")
                    put(
                        "geometry",
                        JSONObject().apply {
                            put("type", "Point")
                            put("coordinates", JSONArray().put(coord.lon).put(coord.lat))
                        },
                    )
                },
            ),
        )
    }.toString()

@Composable
actual fun GeoPdfNativeViewer(
    pdfBytes: ByteArray,
    geoInfo: GeoPdfInfo,
    liveLocation: LiveLocation?,
    gpxOverlay: GpxDocument?,
    recordedSegments: List<List<LatLon>>,
    modifier: Modifier,
) {
    val context = LocalContext.current
    var bitmap by remember(pdfBytes) { mutableStateOf<Bitmap?>(null) }
    var pageWidthPt by remember(pdfBytes) { mutableFloatStateOf(0f) }
    var pageHeightPt by remember(pdfBytes) { mutableFloatStateOf(0f) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(pdfBytes) {
        val result = withContext(Dispatchers.IO) {
            val tempPdf = File(context.cacheDir, "preview_geopdf.pdf")
            runCatching {
                tempPdf.writeBytes(pdfBytes)
                ParcelFileDescriptor.open(tempPdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (renderer.pageCount > 0) {
                            renderer.openPage(0).use { page ->
                                val wPt = page.width.toFloat()
                                val hPt = page.height.toFloat()
                                val maxSide = maxOf(page.width, page.height).coerceAtLeast(1)
                                val renderScale = minOf(2f, 1400f / maxSide)
                                val targetW = (page.width * renderScale).roundToInt().coerceAtLeast(1)
                                val targetH = (page.height * renderScale).roundToInt().coerceAtLeast(1)
                                val rendered = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                rendered.eraseColor(AndroidColor.WHITE)
                                page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                Triple(rendered, wPt, hPt)
                            }
                        } else null
                    }
                }
            }.getOrNull()
        }
        if (result != null) {
            pageWidthPt = result.second
            pageHeightPt = result.third
            bitmap = result.first
        }
    }

    Box(
        modifier = modifier
            .background(Color(0xFF14181F))
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 6f)
                    offset += pan
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp == null) {
            Text("Memuat PDF...", color = Color.White)
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            ) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "GeoPDF",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                if (geoInfo.isGeoreferenced && pageWidthPt > 0f && pageHeightPt > 0f) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val imgRatio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
                        val boxRatio = size.width / size.height.coerceAtLeast(1f)
                        val drawW: Float
                        val drawH: Float
                        if (imgRatio > boxRatio) {
                            drawW = size.width
                            drawH = size.width / imgRatio
                        } else {
                            drawH = size.height
                            drawW = size.height * imgRatio
                        }
                        val left = (size.width - drawW) / 2f
                        val top = (size.height - drawH) / 2f
                        val media = geoInfo.mediaBox
                        val minX = media?.minX ?: 0.0
                        val minY = media?.minY ?: 0.0
                        val spanX = media?.width?.takeIf { it > 0 } ?: pageWidthPt.toDouble()
                        val spanY = media?.height?.takeIf { it > 0 } ?: pageHeightPt.toDouble()

                        fun toCanvas(coord: LatLon): Offset? {
                            val pt = geoInfo.latLonToPage(coord) ?: return null
                            val nx = ((pt.x - minX) / spanX).toFloat()
                            val ny = 1f - ((pt.y - minY) / spanY).toFloat()
                            return Offset(left + nx * drawW, top + ny * drawH)
                        }

                        gpxOverlay?.tracks?.forEach { trk ->
                            val path = Path()
                            var started = false
                            for (p in trk.points) {
                                val o = toCanvas(p.coord) ?: continue
                                if (!started) {
                                    path.moveTo(o.x, o.y)
                                    started = true
                                } else {
                                    path.lineTo(o.x, o.y)
                                }
                            }
                            if (started) {
                                drawPath(
                                    path = path,
                                    color = Color(0xFFE65100),
                                    style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                                )
                            }
                        }

                        recordedSegments.forEach { seg ->
                            val path = Path()
                            var started = false
                            for (c in seg) {
                                val o = toCanvas(c) ?: continue
                                if (!started) {
                                    path.moveTo(o.x, o.y)
                                    started = true
                                } else {
                                    path.lineTo(o.x, o.y)
                                }
                            }
                            if (started) {
                                drawPath(
                                    path = path,
                                    color = Color(0xFF1E88E5),
                                    style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                                )
                            }
                        }

                        liveLocation?.let { loc ->
                            toCanvas(loc.coord)?.let { center ->
                                drawCircle(color = Color.White, radius = 9f, center = center)
                                drawCircle(color = Color(0xFF1565C0), radius = 6f, center = center)
                            }
                        }
                    }
                }
            }
        }
    }
}
