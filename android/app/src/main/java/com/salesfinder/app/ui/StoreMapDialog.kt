package com.salesfinder.app.ui

import android.Manifest
import android.location.Location
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.StoreInfo
import com.salesfinder.app.location.StoreLocator
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

/** Within this distance of the store's point, the user is "there": nothing to fix. */
private const val NEAR_METERS = 150f

/**
 * Where the app thinks a store is, on a map. Only if the user is somewhere else
 * (and says they're in the store) is the point moved to their current location.
 */
@Composable
fun StoreMapDialog(store: StoreInfo, settings: Settings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var point by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var located by remember { mutableStateOf(false) }          // lookup finished (point may still be null)
    var here by remember { mutableStateOf<Location?>(null) }
    var granted by remember { mutableStateOf(StoreLocator.hasPermission(context)) }
    var checking by remember { mutableStateOf(false) }
    var saved by remember { mutableIntStateOf(0) }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r.values.any { it }
    }
    LaunchedEffect(saved) {
        point = StoreLocator.storeCoords(context, settings, listOf(store))[store.key]
        located = true
    }
    LaunchedEffect(granted) {
        if (granted) { checking = true; here = StoreLocator.currentLocation(context); checking = false }
    }
    val distance = point?.let { (lat, lon) ->
        here?.let { h -> FloatArray(1).also { Location.distanceBetween(h.latitude, h.longitude, lat, lon, it) }[0] }
    }
    val near = distance != null && distance <= NEAR_METERS

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(shortName(store.label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOfNotNull(store.address, store.city).joinToString(", ").takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                Box(Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    val p = point
                    when {
                        p != null -> StoreMap(p, here)
                        !located -> CircularProgressIndicator()
                        else -> Text("לא מצאנו את הכתובת על המפה.", Modifier.padding(16.dp))
                    }
                }
                Text(
                    when {
                        saved > 0 -> "עודכן: זה המיקום של החנות מעכשיו."
                        point == null && here != null -> "אתם בחנות עכשיו? אפשר לקבוע את המיקום שלכם כמיקום החנות."
                        point == null -> "אפשרו מיקום ותוכלו לקבוע את מיקום החנות כשתהיו בה."
                        near -> "אתם ליד המיקום הזה, כך שנזהה את החנות כשתפתחו כאן את האפליקציה."
                        here != null -> "לפי המיקום הזה נזהה שאתם בחנות. אתם בחנות עכשיו (${meters(distance)} מהנקודה)? אפשר לעדכן למיקום שלכם."
                        checking -> "בודקים איפה אתם..."
                        else -> "לפי המיקום הזה נזהה שאתם בחנות."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            when {
                !granted -> TextButton(onClick = {
                    askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }) { Text("אפשר מיקום") }
                here != null && !near && saved == 0 -> TextButton(onClick = {
                    val h = here ?: return@TextButton
                    scope.launch {
                        settings.setStoreCoord(store.key, h.latitude, h.longitude, pinned = true)
                        saved++
                    }
                }) { Text("אני בחנות: עדכון למיקום שלי") }
                else -> Unit
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("סגירה") } },
    )
}

private fun meters(d: Float?) = when {
    d == null -> ""
    d >= 1000 -> "${"%.1f".format(d / 1000)} ק\"מ"
    else -> "${d.toInt()} מ'"
}

@Composable
private fun StoreMap(store: Pair<Double, Double>, here: Location?) {
    val context = LocalContext.current
    AndroidView(
        modifier = Modifier.fillMaxWidth().height(260.dp),
        factory = {
            Configuration.getInstance().apply {
                userAgentValue = context.packageName       // OpenStreetMap's tile policy asks for an app id
                osmdroidBasePath = context.cacheDir.resolve("osmdroid")
                osmdroidTileCache = context.cacheDir.resolve("osmdroid/tiles")
            }
            MapView(it).apply {
                setTileSource(TileSourceFactory.MAPNIK)
                setMultiTouchControls(true)
                controller.setZoom(17.0)
            }
        },
        update = { map ->
            map.overlays.clear()
            val storePoint = GeoPoint(store.first, store.second)
            map.overlays.add(Marker(map).apply {
                position = storePoint
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = "החנות"
            })
            here?.let { h ->
                map.overlays.add(Marker(map).apply {
                    position = GeoPoint(h.latitude, h.longitude)
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    icon = androidx.core.content.ContextCompat.getDrawable(context, android.R.drawable.presence_online)
                    title = "אתם כאן"
                })
            }
            val you = here?.let { GeoPoint(it.latitude, it.longitude) }
            if (you == null || storePoint.distanceToAsDouble(you) < 120) {
                map.controller.setZoom(17.0)
                map.controller.setCenter(storePoint)
            } else {
                // Show both the store and the user (laid out first, so the box fits the view)
                map.post {
                    map.zoomToBoundingBox(BoundingBox.fromGeoPointsSafe(listOf(storePoint, you)), false, 80)
                }
            }
            map.invalidate()
        },
    )
}
