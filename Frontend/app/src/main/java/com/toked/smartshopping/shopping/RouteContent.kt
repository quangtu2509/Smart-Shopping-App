package com.toked.smartshopping.shopping

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.RectF
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.location.LocationManagerCompat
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

/** One color per retailer, in the Plan's order (at most three). Blue is kept for the User's position, green for the route. */
private val retailerColors = listOf("#E65100", "#D81B60", "#6A1B9A")
private fun retailerColor(index: Int) = retailerColors[index % retailerColors.size]
private fun composeColor(hex: String) = Color(hex.toColorInt())
private fun distance(meters: Double?) = meters?.let { if (it < 1000) "${Math.round(it)} m" else "%.1f km".format(it / 1000) }

/** MAP-01 + ROUTE-01 (US-19, US-23). The checklist never depends on this screen: leaving it keeps the Plan as it was. */
@Composable
fun RouteContent(state: RouteUiState, onAction: (RouteAction) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    BackHandler(enabled = !state.busy) { onAction(RouteAction.Close) }
    // Opening the screen (and "Vị trí hiện tại") asks for location once; denial falls back to picking a point on the map.
    LocationRequest(state.locating) { onAction(RouteAction.Located(it)) }
    val run = state.run
    val route = run?.route
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ onAction(RouteAction.Close) }, enabled = !state.busy) { Text("Đóng") }
                Text("Bản đồ và tuyến đi", style = MaterialTheme.typography.titleLarge)
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (BuildConfig.GEOAPIFY_TILE_KEY.isBlank()) Text("Chưa cấu hình khóa bản đồ cho bản build này. Vẫn có thể tính tuyến từ vị trí hiện tại.",
                    Modifier.align(Alignment.Center).padding(24.dp), style = MaterialTheme.typography.bodyMedium)
                else RouteMap(state, onAction)
                Legend(state, onAction, Modifier.align(Alignment.TopStart))
            }
            Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when {
                    state.placing != null -> "Chạm lên bản đồ để đặt vị trí cửa hàng ${state.name(state.placing)}."
                    state.locating -> "Đang lấy vị trí hiện tại…"
                    state.start == null -> "Chạm lên bản đồ để chọn điểm xuất phát."
                    state.loadingBranches -> "Đang tìm chi nhánh quanh điểm xuất phát…"
                    route == null && state.retailers.isNotEmpty() -> "Đã chọn sẵn chi nhánh gần nhất. Chạm chấm màu khác trên bản đồ để đổi chi nhánh."
                    else -> "Chạm chỗ trống trên bản đồ để đổi điểm xuất phát."
                }, style = MaterialTheme.typography.bodyMedium)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                run?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (route == null) state.retailers.forEachIndexed { index, retailer -> RetailerRow(state, retailer, index, onAction) }
                else {
                    Text("Khoảng ${"%.1f".format(route.distanceMeters / 1000)} km · khoảng ${Math.round(route.durationSeconds / 60)} phút đi xe máy",
                        style = MaterialTheme.typography.titleMedium)
                    route.stops.forEach { stop ->
                        Text("${stop.sequence}. ${stop.name}" + (stop.address?.let { "\n$it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                    }
                    route.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (route.stops.isNotEmpty()) OutlinedButton({ openGoogleMaps(context, route) }, Modifier.fillMaxWidth()) { Text("Dẫn đường bằng Google Maps") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ onAction(RouteAction.Locate) }, Modifier.weight(1f), enabled = !state.busy && !state.locating) { Text("Vị trí hiện tại") }
                    Button({ onAction(RouteAction.Compute) }, Modifier.weight(1f),
                        enabled = !state.busy && state.start != null && state.placing == null && !state.loadingBranches) {
                        if (state.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(if (route == null) "Tính tuyến" else "Tính lại")
                    }
                }
                if (route?.status == "READY") Button({ onAction(RouteAction.StartShopping) }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    enabled = !state.busy, shape = RoundedCornerShape(16.dp)) { Text("Bắt đầu mua theo tuyến này") }
                // ADR-0004: OSM and provider attribution stays visible, not only inside the JSON.
                Text((route?.attribution ?: listOf("© OpenStreetMap contributors", "Powered by Geoapify")).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** Color legend over the map; a chip zooms to that retailer's chosen branch. */
@Composable
private fun Legend(state: RouteUiState, onAction: (RouteAction) -> Unit, modifier: Modifier) {
    if (state.retailers.isEmpty()) return
    Row(modifier.horizontalScroll(rememberScrollState()).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        state.retailers.forEachIndexed { index, retailer ->
            val skipped = retailer.retailerId in state.skipped
            AssistChip({ onAction(RouteAction.Focus(retailer.retailerId)) }, label = { Text(retailer.name + if (skipped) " (bỏ qua)" else "") },
                leadingIcon = { Box(Modifier.size(12.dp).background(composeColor(retailerColor(index)), CircleShape)) },
                colors = AssistChipDefaults.assistChipColors(containerColor = MaterialTheme.colorScheme.surface))
        }
    }
}

@Composable
private fun RetailerRow(state: RouteUiState, retailer: RetailerBranches, index: Int, onAction: (RouteAction) -> Unit) {
    val id = retailer.retailerId
    val skipped = id in state.skipped
    val chosen = state.chosen[id]
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(12.dp).background(composeColor(retailerColor(index)), CircleShape))
            Text(retailer.name, fontWeight = FontWeight.SemiBold)
        }
        Text(when {
            skipped -> "Đã bỏ qua; các món của nơi này vẫn có trong danh sách."
            chosen != null -> chosen.name + (distance(chosen.distanceMeters)?.let { " · cách $it" } ?: "") + (chosen.address?.let { "\n$it" } ?: "")
            else -> "Không tìm thấy chi nhánh trong ${state.radius / 1000} km."
        }, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (skipped) TextButton({ onAction(RouteAction.Unskip(id)) }, enabled = !state.busy) { Text("Đưa lại vào tuyến") }
            else {
                if (retailer.candidates.isEmpty() && state.radius == RouteUiState.NEAR)
                    TextButton({ onAction(RouteAction.SearchWider) }, enabled = !state.busy && !state.loadingBranches) { Text("Tìm rộng hơn") }
                if (retailer.candidates.isEmpty() || chosen?.source == "MANUAL")
                    TextButton({ onAction(RouteAction.Place(id)) }, enabled = !state.busy) { Text(if (chosen?.source == "MANUAL") "Đặt lại vị trí" else "Đặt vị trí trên bản đồ") }
                TextButton({ onAction(RouteAction.Skip(id)) }, enabled = !state.busy && state.retailers.count { it.retailerId !in state.skipped } > 1) { Text("Bỏ qua") }
            }
        }
    }
}

@Composable
private fun RouteMap(state: RouteUiState, onAction: (RouteAction) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val act by rememberUpdatedState(onAction)
    val density = LocalDensity.current.density
    val touch = 24f * density
    val mapView = remember { MapLibre.getInstance(context); MapView(context).apply { onCreate(null) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    /** The User (or a legend chip) moved the camera since the last fit; a resize must not undo that. */
    var moved by remember { mutableStateOf(false) }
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
        mapView.getMapAsync { m ->
            m.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder().target(LatLng(10.776, 106.700)).zoom(11.0).build()
            m.addOnCameraMoveStartedListener { reason -> if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved = true }
            m.addOnMapClickListener { point ->
                // A tap near a branch marker chooses it; elsewhere it moves the start (or places the pending store).
                val screen = m.projection.toScreenLocation(point)
                val hit = m.queryRenderedFeatures(RectF(screen.x - touch, screen.y - touch, screen.x + touch, screen.y + touch), "route-branches").firstOrNull()
                if (hit != null) act(RouteAction.ChooseBranch(hit.getStringProperty("retailer"), hit.getNumberProperty("index").toInt()))
                else act(RouteAction.Tap(GeoPoint(point.latitude, point.longitude)))
                true
            }
            m.setStyle(Style.Builder().fromUri("https://maps.geoapify.com/v1/styles/osm-bright/style.json?apiKey=${BuildConfig.GEOAPIFY_TILE_KEY}")) { loaded ->
                for (id in listOf("route-line", "route-branches", "route-start")) loaded.addSource(GeoJsonSource(id))
                loaded.addLayer(LineLayer("route-line", "route-line").withProperties(PropertyFactory.lineColor("#2E7D32"), PropertyFactory.lineWidth(5f)))
                loaded.addLayer(CircleLayer("route-branches", "route-branches").withProperties(
                    PropertyFactory.circleColor(Expression.get("color")),
                    PropertyFactory.circleRadius(Expression.switchCase(Expression.get("chosen"), Expression.literal(11f), Expression.literal(6f))),
                    PropertyFactory.circleOpacity(Expression.switchCase(Expression.get("chosen"), Expression.literal(1f), Expression.literal(0.7f))),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(Expression.switchCase(Expression.get("chosen"), Expression.literal(3f), Expression.literal(1f)))))
                loaded.addLayer(CircleLayer("route-start", "route-start").withProperties(PropertyFactory.circleColor("#1A73E8"), PropertyFactory.circleRadius(8f),
                    PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(2f)))
                style = loaded
            }
            map = m
        }
        onDispose { lifecycle.removeObserver(observer); mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }
    val route = state.run?.route
    LaunchedEffect(style, state.start, state.retailers, state.chosen, state.skipped, route) {
        val s = style ?: return@LaunchedEffect
        fun at(p: GeoPoint) = Point.fromLngLat(p.longitude, p.latitude)
        s.getSourceAs<GeoJsonSource>("route-start")?.setGeoJson(FeatureCollection.fromFeatures(listOfNotNull(state.start?.let { Feature.fromGeometry(at(it)) })))
        val branches = state.retailers.withIndex().filter { it.value.retailerId !in state.skipped }.flatMap { (order, retailer) ->
            val chosen = state.chosen[retailer.retailerId]
            // A placed point is not in the candidate list; draw it as the chosen marker too.
            val listed = retailer.candidates.mapIndexed { index, branch -> Triple(branch, index, branch == chosen) }
            (listed + listOfNotNull(chosen?.takeIf { it.source == "MANUAL" }?.let { Triple(it, -1, true) })).map { (branch, index, isChosen) ->
                Feature.fromGeometry(at(branch.location)).apply {
                    addStringProperty("retailer", retailer.retailerId); addNumberProperty("index", index)
                    addStringProperty("color", retailerColor(order)); addBooleanProperty("chosen", isChosen)
                }
            }
        }
        s.getSourceAs<GeoJsonSource>("route-branches")?.setGeoJson(FeatureCollection.fromFeatures(branches))
        s.getSourceAs<GeoJsonSource>("route-line")?.setGeoJson(FeatureCollection.fromFeatures(
            if (route == null || route.geometry.size < 2) emptyList() else listOf(Feature.fromGeometry(LineString.fromLngLats(route.geometry.map(::at))))))
    }
    fun fit() {
        val m = map ?: return
        val all = listOfNotNull(state.start) + (route?.geometry ?: state.chosen.filterKeys { it !in state.skipped }.values.map { it.location })
        if (all.size >= 2) m.animateCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(all.map { LatLng(it.latitude, it.longitude) }).build(), 80, (72 * density).toInt(), 80, 80)) // top: keep clear of the legend chips
        else all.firstOrNull()?.let { m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), 14.0)) }
    }
    // Fit the camera when the start, the branch list or the route changes, not on every branch choice.
    LaunchedEffect(map, state.start, state.retailers, route) { moved = false; fit() }
    // The panel below grows once the branches are listed and shrinks the map after that fit, so fit again.
    LaunchedEffect(size) { if (!moved) fit() }
    LaunchedEffect(map, state.focusSeq) {
        val m = map ?: return@LaunchedEffect
        state.focus?.let { moved = true; m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), 15.0)) }
    }
    AndroidView({ mapView }, Modifier.fillMaxSize().onSizeChanged { size = it }.semantics { contentDescription = "Bản đồ. Chạm chấm màu để chọn chi nhánh, chạm chỗ trống để chọn điểm xuất phát." })
}

/**
 * Google Maps directions URL (Maps URLs, api=1) through the stops in route order, motorbike mode.
 * No origin: Google Maps starts from the device's live position and does voice guidance/rerouting itself.
 */
internal fun googleMapsDirectionsUrl(route: ShoppingRoute): String {
    val stops = route.stops.sortedBy { it.sequence }.map { "${it.location.latitude},${it.location.longitude}" }
    val waypoints = stops.dropLast(1).takeIf { it.isNotEmpty() }?.joinToString("%7C", prefix = "&waypoints=") ?: ""
    return "https://www.google.com/maps/dir/?api=1&destination=${stops.last()}$waypoints&travelmode=two-wheeler"
}

/** Opens Google Maps (or the browser when it is not installed). */
internal fun openGoogleMaps(context: Context, route: ShoppingRoute) {
    try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, googleMapsDirectionsUrl(route).toUri())) }
    catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(context, "Không có ứng dụng nào mở được bản đồ.", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** Asks for the current position (and the permission when missing) each time `active` turns true; null when there is none. */
@Composable
internal fun LocationRequest(active: Boolean, onLocated: (GeoPoint?) -> Unit) {
    val context = LocalContext.current
    val located by rememberUpdatedState(onLocated)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) currentLocation(context) { located(it) } else located(null)
    }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        if (hasLocation(context)) currentLocation(context) { located(it) }
        else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
}
private fun hasLocation(context: Context) = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

/**
 * Providers to ask, in order. FUSED (API 31+) combines every source; otherwise NETWORK answers fastest with coarse permission.
 * An enabled provider can still have no fix (emulators, indoors), so the caller falls through to the next one.
 */
@SuppressLint("InlinedApi") // FUSED is only listed when sdk >= 31; lint cannot see the guard through the parameter.
internal fun locationProviders(sdk: Int, fine: Boolean, enabled: (String) -> Boolean): List<String> = listOfNotNull(
    LocationManager.FUSED_PROVIDER.takeIf { sdk >= 31 }, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER.takeIf { fine },
).filter(enabled)

/** One fix from the first provider that has one; null when location is off or no provider answers. */
@SuppressLint("MissingPermission")
private fun currentLocation(context: Context, result: (GeoPoint?) -> Unit) {
    val manager = context.getSystemService(LocationManager::class.java)
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val providers = locationProviders(android.os.Build.VERSION.SDK_INT, fine) { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
    fun ask(index: Int) {
        val provider = providers.getOrNull(index)
        if (provider == null || !hasLocation(context)) { result(null); return }
        LocationManagerCompat.getCurrentLocation(manager, provider, CancellationSignal(), ContextCompat.getMainExecutor(context)) { location ->
            if (location == null) ask(index + 1) else result(GeoPoint(location.latitude, location.longitude))
        }
    }
    ask(0)
}
