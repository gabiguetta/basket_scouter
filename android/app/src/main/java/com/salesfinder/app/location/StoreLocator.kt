package com.salesfinder.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.StoreInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/**
 * "Which of my stores am I in?" — checked only while the app is open (no background
 * location: product decision). The phone's location never leaves it: store addresses
 * are turned into coordinates on the phone (Android's geocoder) and cached, and the
 * distance is computed here. A user can also pin a store to where they stand.
 */
object StoreLocator {
    /** Inside if within this distance of the store's point, plus the fix's own uncertainty (capped). */
    private const val INSIDE_METERS = 120f
    private const val MAX_ACCURACY_ALLOWANCE = 100f
    /** Bump to re-geocode stores (pinned ones are kept). 2: results must be in the store's city. */
    private const val GEOCODE_VERSION = 2
    private val STREET_PREFIX = Regex("""^(רח['׳]|רחוב|שד['׳]|שדרות)\s*""")
    private fun norm(s: String) = s.replace(Regex("""[-'"׳״\s]+"""), "")

    fun hasPermission(context: Context) = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(context: Context): Location? {
        if (!hasPermission(context)) return null
        val client = LocationServices.getFusedLocationProviderClient(context)
        val fresh = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine<Location?> { cont ->
                val cts = CancellationTokenSource()
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resume(null) }
                cont.invokeOnCancellation { cts.cancel() }
            }
        }
        if (fresh != null) return fresh
        return suspendCancellableCoroutine { cont ->
            client.lastLocation.addOnSuccessListener { cont.resume(it) }.addOnFailureListener { cont.resume(null) }
        }
    }

    /** Coordinates for every physical store, geocoding (once) those not cached yet. */
    suspend fun storeCoords(context: Context, settings: Settings, stores: List<StoreInfo>): Map<String, Pair<Double, Double>> {
        settings.dropGeocodedBefore(GEOCODE_VERSION)
        val cached = settings.storeCoords()
        for (s in stores) {
            if (s.online || s.key in cached) continue
            val street = s.address?.replace(STREET_PREFIX, "")?.trim()
            val query = listOfNotNull(street, s.city).joinToString(", ").ifBlank { s.label } + ", ישראל"
            geocode(context, query, s.city)?.let { (lat, lon) -> settings.setStoreCoord(s.key, lat, lon, pinned = false) }
        }
        return settings.storeCoords()
    }

    /** The nearest store the user is inside, with its distance in meters. */
    fun storeHere(here: Location, coords: Map<String, Pair<Double, Double>>, keys: Collection<String>): Pair<String, Float>? {
        val allowance = INSIDE_METERS + minOf(if (here.hasAccuracy()) here.accuracy else MAX_ACCURACY_ALLOWANCE, MAX_ACCURACY_ALLOWANCE)
        return keys.mapNotNull { k ->
            val (lat, lon) = coords[k] ?: return@mapNotNull null
            val d = FloatArray(1)
            Location.distanceBetween(here.latitude, here.longitude, lat, lon, d)
            (k to d[0]).takeIf { d[0] <= allowance }
        }.minByOrNull { it.second }
    }

    /** First result in [city] (a street name alone often matches another town's street). */
    private suspend fun geocode(context: Context, query: String, city: String?): Pair<Double, Double>? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.forLanguageTag("he-IL"))
        // Israel's bounding box, so a street name doesn't resolve abroad.
        val (south, west, north, east) = listOf(29.4, 34.2, 33.4, 35.95)
        return withTimeoutOrNull(10_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocationName(query, 5, south, west, north, east, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<android.location.Address>) {
                            cont.resume(pick(addresses, city))
                        }
                        override fun onError(errorMessage: String?) = cont.resume(null)
                    })
                }
            } else withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                runCatching { geocoder.getFromLocationName(query, 5, south, west, north, east) }
                    .getOrNull()?.let { pick(it, city) }
            }
        }
    }

    private fun pick(addresses: List<android.location.Address>, city: String?): Pair<Double, Double>? {
        val hit = if (city == null) addresses.firstOrNull() else addresses.firstOrNull { a ->
            listOfNotNull(a.locality, a.subLocality, a.subAdminArea, a.getAddressLine(0))
                .any { norm(it).contains(norm(city)) }
        }
        return hit?.let { it.latitude to it.longitude }
    }
}
