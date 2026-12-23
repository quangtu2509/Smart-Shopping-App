package com.toked.smartshopping.shopping

import android.graphics.RectF
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.toked.smartshopping.BuildConfig
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

data class MapMarker(val id: String, val point: GeoPoint, val color: String, val chosen: Boolean)

/**
 * MapLibre view shared by the route screen and the exploration map. The camera fits `fit` whenever `fitKey` changes; `focus` moves it to one
 * point and `focusSeq` changes so the same point can be focused twice. `onArea` reports what is visible once the camera stops.
 */
@Composable
internal fun ShoppingMap(markers: List<MapMarker>, start: GeoPoint?, fit: List<GeoPoint>, fitKey: Any?, description: String,
    onMarker: (String) -> Unit, onTap: (GeoPoint) -> Unit, line: List<GeoPoint> = emptyList(), focus: GeoPoint? = null, focusSeq: Int = 0,
    onArea: (MapArea) -> Unit = {}) {
    if (BuildConfig.GEOAPIFY_TILE_KEY.isBlank()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Chưa cấu hình khóa bản đồ cho bản build này. Vẫn có thể dùng vị trí hiện tại.", Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val marker by rememberUpdatedState(onMarker)
    val tap by rememberUpdatedState(onTap)
    val area by rememberUpdatedState(onArea)
    val density = LocalDensity.current.density
    val touch = 24f * density
    val mapView = remember { MapLibre.getInstance(context); MapView(context).apply { onCreate(null) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var failed by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    /** The User (or a focus request) moved the camera since the last fit; a resize must not undo that. */
    var moved by remember { mutableStateOf(false) }
    fun load(m: MapLibreMap) {
        failed = false
        m.setStyle(Style.Builder().fromUri("https://maps.geoapify.com/v1/styles/osm-bright/style.json?apiKey=${BuildConfig.GEOAPIFY_TILE_KEY}")) { loaded ->
            for (id in listOf("line", "markers", "start")) loaded.addSource(GeoJsonSource(id))
            loaded.addLayer(LineLayer("line", "line").withProperties(PropertyFactory.lineColor("#2E7D32"), PropertyFactory.lineWidth(5f)))
            loaded.addLayer(CircleLayer("markers", "markers").withProperties(
                PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleRadius(Expression.switchCase(Expression.get("chosen"), Expression.literal(11f), Expression.literal(6f))),
                PropertyFactory.circleOpacity(Expression.switchCase(Expression.get("chosen"), Expression.literal(1f), Expression.literal(0.7f))),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
                PropertyFactory.circleStrokeWidth(Expression.switchCase(Expression.get("chosen"), Expression.literal(3f), Expression.literal(1f)))))
            loaded.addLayer(CircleLayer("start", "start").withProperties(PropertyFactory.circleColor("#1A73E8"), PropertyFactory.circleRadius(8f),
                PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(2f)))
            style = loaded
        }
    }
    DisposableEffect(lifecycle, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart(); Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause(); Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        mapView.addOnDidFailLoadingMapListener { failed = true }
        mapView.getMapAsync { m ->
            m.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder().target(LatLng(10.776, 106.700)).zoom(11.0).build()
            m.addOnCameraMoveStartedListener { reason -> if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved = true }
            m.addOnCameraIdleListener { m.projection.visibleRegion.latLngBounds.let { area(MapArea(it.longitudeWest, it.latitudeSouth, it.longitudeEast, it.latitudeNorth)) } }
            m.addOnMapClickListener { point ->
                val screen = m.projection.toScreenLocation(point)
                val hit = m.queryRenderedFeatures(RectF(screen.x - touch, screen.y - touch, screen.x + touch, screen.y + touch), "markers").firstOrNull()
                if (hit != null) marker(hit.getStringProperty("id")) else tap(GeoPoint(point.latitude, point.longitude))
                true
            }
            load(m)
            map = m
        }
        onDispose { lifecycle.removeObserver(observer); mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }
    LaunchedEffect(style, markers, start, line) {
        val s = style ?: return@LaunchedEffect
        fun at(p: GeoPoint) = Point.fromLngLat(p.longitude, p.latitude)
        s.getSourceAs<GeoJsonSource>("start")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(start?.let { Feature.fromGeometry(at(it)) })))
        s.getSourceAs<GeoJsonSource>("markers")?.setGeoJson(FeatureCollection.fromFeatures(markers.map { m ->
            Feature.fromGeometry(at(m.point)).apply { addStringProperty("id", m.id); addStringProperty("color", m.color); addBooleanProperty("chosen", m.chosen) }
        }))
        s.getSourceAs<GeoJsonSource>("line")?.setGeoJson(FeatureCollection.fromFeatures(
            if (line.size < 2) emptyList() else listOf(Feature.fromGeometry(LineString.fromLngLats(line.map(::at))))))
    }
    fun fitAll() {
        val m = map ?: return
        if (fit.distinct().size >= 2) m.animateCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(fit.map { LatLng(it.latitude, it.longitude) }).build(), 80, (72 * density).toInt(), 80, 80)) // top: keep clear of the chips
        else fit.firstOrNull()?.let { m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), 14.0)) }
    }
    LaunchedEffect(map, fitKey) { moved = false; fitAll() }
    // The panel below can grow after that fit and shrink the map, so fit again.
    LaunchedEffect(size) { if (!moved) fitAll() }
    LaunchedEffect(map, focusSeq) {
        val m = map ?: return@LaunchedEffect
        focus?.let { moved = true; m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), 15.0)) }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView({ mapView }, Modifier.fillMaxSize().onSizeChanged { size = it }.semantics { contentDescription = description })
        if (failed) Surface(Modifier.align(Alignment.Center).padding(24.dp), shape = MaterialTheme.shapes.medium, shadowElevation = 2.dp) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Chưa tải được bản đồ. Danh sách và dữ liệu của bạn không bị ảnh hưởng.", style = MaterialTheme.typography.bodyMedium)
                TextButton({ map?.let(::load) }) { Text("Tải lại bản đồ") }
            }
        }
    }
}
