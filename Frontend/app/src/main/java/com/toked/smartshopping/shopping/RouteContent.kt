package com.toked.smartshopping.shopping

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.location.LocationManagerCompat

/** One color per retailer, in the Plan's order (at most three). Blue is kept for the User's position, green for the route. */
private val retailerColors = listOf("#E65100", "#D81B60", "#6A1B9A")
internal fun retailerColor(index: Int) = retailerColors[index % retailerColors.size]
internal fun composeColor(hex: String) = Color(hex.toColorInt())
internal fun distance(meters: Double?) = meters?.let { if (it < 1000) "${Math.round(it)} m" else "%.1f km".format(it / 1000) }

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
                RouteMap(state, onAction)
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
    val context = LocalContext.current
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
            // BR-79: without a route the User can still navigate to each place on its own.
            if (!skipped && chosen != null && (state.error != null || state.run?.error != null))
                TextButton({ openGoogleMaps(context, chosen.location) }) { Text("Dẫn đường tới đây") }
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
    val route = state.run?.route
    // Marker id -> what a tap chooses; a placed point is drawn as chosen but is not in the candidate list, so tapping it does nothing.
    val branches = state.retailers.withIndex().filter { it.value.retailerId !in state.skipped }.flatMap { (order, retailer) ->
        val chosen = state.chosen[retailer.retailerId]
        val listed = retailer.candidates.mapIndexed { index, branch -> Triple(branch, index, branch == chosen) }
        (listed + listOfNotNull(chosen?.takeIf { it.source == "MANUAL" }?.let { Triple(it, -1, true) })).map { (branch, index, isChosen) ->
            MapMarker("${retailer.retailerId}/$index", branch.location, retailerColor(order), isChosen) to RouteAction.ChooseBranch(retailer.retailerId, index)
        }
    }
    ShoppingMap(branches.map { it.first }, state.start,
        fit = listOfNotNull(state.start) + (route?.geometry ?: state.chosen.filterKeys { it !in state.skipped }.values.map { it.location }),
        // Fit when the start, the branch list or the route changes, not on every branch choice.
        fitKey = Triple(state.start, state.retailers, route),
        description = "Bản đồ. Chạm chấm màu để chọn chi nhánh, chạm chỗ trống để chọn điểm xuất phát.",
        onMarker = { id -> branches.firstOrNull { it.first.id == id }?.let { onAction(it.second) } }, onTap = { onAction(RouteAction.Tap(it)) },
        line = route?.geometry.orEmpty(), focus = state.focus, focusSeq = state.focusSeq)
}

/**
 * Google Maps directions URL (Maps URLs, api=1) through the stops in route order, motorbike mode.
 * No origin: Google Maps starts from the device's live position and does voice guidance/rerouting itself.
 */
internal fun googleMapsDirectionsUrl(route: ShoppingRoute): String = googleMapsDirectionsUrl(route.stops.sortedBy { it.sequence }.map { it.location })
internal fun googleMapsDirectionsUrl(points: List<GeoPoint>): String {
    val stops = points.map { "${it.latitude},${it.longitude}" }
    val waypoints = stops.dropLast(1).takeIf { it.isNotEmpty() }?.joinToString("%7C", prefix = "&waypoints=") ?: ""
    return "https://www.google.com/maps/dir/?api=1&destination=${stops.last()}$waypoints&travelmode=two-wheeler"
}

/** Opens Google Maps (or the browser when it is not installed). */
internal fun openGoogleMaps(context: Context, route: ShoppingRoute) = openMapsUrl(context, googleMapsDirectionsUrl(route))
internal fun openGoogleMaps(context: Context, point: GeoPoint) = openMapsUrl(context, googleMapsDirectionsUrl(listOf(point)))
private fun openMapsUrl(context: Context, url: String) {
    try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, url.toUri())) }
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
