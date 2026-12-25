package com.salesfinder.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.dataStore by preferencesDataStore("settings")

/**
 * User settings. Favorite stores replace location detection (product
 * decision): alerts and comparisons cover the stores the user picked.
 * An empty favorites set means "all stores".
 */
class Settings(private val context: Context) {
    private val favoritesKey = stringSetPreferencesKey("favorite_stores")
    private val storesEditedKey = booleanPreferencesKey("stores_edited")
    private val deviceKey = stringPreferencesKey("device_id")
    private val notifyKey = booleanPreferencesKey("notify_alerts")
    private val seenKey = stringSetPreferencesKey("seen_prices")
    /** "chain:store=lat,lon[,pinned]" per store: geocoded from its address, or pinned by the user in the store. */
    private val coordsKey = stringSetPreferencesKey("store_coords")
    private val locationPromptKey = booleanPreferencesKey("location_prompt_dismissed")
    private val geocodeVersionKey = androidx.datastore.preferences.core.intPreferencesKey("geocode_version")

    val favorites: Flow<Set<String>> = context.dataStore.data.map { it[favoritesKey] ?: emptySet() }
    val notifyAlerts: Flow<Boolean> = context.dataStore.data.map { it[notifyKey] ?: false }

    val locationPromptDismissed: Flow<Boolean> = context.dataStore.data.map { it[locationPromptKey] ?: false }

    suspend fun dismissLocationPrompt() {
        context.dataStore.edit { it[locationPromptKey] = true }
    }

    suspend fun storeCoords(): Map<String, Pair<Double, Double>> =
        (context.dataStore.data.first()[coordsKey] ?: emptySet()).mapNotNull { e ->
            val (key, value) = e.split("=", limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            val parts = value.split(",")
            val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
            key to (lat to lon)
        }.toMap()

    /** Forget geocoded (not pinned) points made by an older lookup method. */
    suspend fun dropGeocodedBefore(version: Int) {
        context.dataStore.edit { prefs ->
            if ((prefs[geocodeVersionKey] ?: 1) >= version) return@edit
            prefs[coordsKey] = (prefs[coordsKey] ?: emptySet()).filter { it.endsWith(",pinned") }.toSet()
            prefs[geocodeVersionKey] = version
        }
    }

    /** A pinned point (the user stood in the store) is never replaced by a geocoded one. */
    suspend fun setStoreCoord(key: String, lat: Double, lon: Double, pinned: Boolean) {
        context.dataStore.edit { prefs ->
            val cur = prefs[coordsKey] ?: emptySet()
            val old = cur.firstOrNull { it.startsWith("$key=") }
            if (old != null && old.endsWith(",pinned") && !pinned) return@edit
            prefs[coordsKey] = cur - setOfNotNull(old) + "$key=$lat,$lon${if (pinned) ",pinned" else ""}"
        }
    }

    suspend fun setNotifyAlerts(on: Boolean) {
        context.dataStore.edit { it[notifyKey] = on }
    }

    /** Prices the last check for alerts saw (AlertsWorker.news); null before the first one. */
    suspend fun seenPrices(): Set<String>? = context.dataStore.data.first()[seenKey]

    suspend fun setSeenPrices(keys: Set<String>) {
        context.dataStore.edit { it[seenKey] = keys }
    }

    /**
     * Anonymous id for this install, so the server can keep this user's
     * receipts and products apart from others'. Not tied to any account.
     */
    suspend fun deviceId(): String {
        context.dataStore.data.first()[deviceKey]?.let { return it }
        val id = UUID.randomUUID().toString()
        context.dataStore.edit { if (it[deviceKey] == null) it[deviceKey] = id }
        return context.dataStore.data.first()[deviceKey]!!
    }

    suspend fun setFavorites(keys: Set<String>) {
        context.dataStore.edit { it[favoritesKey] = keys; it[storesEditedKey] = false }
    }

    /** The user changed the store list here and the household doesn't have the change yet. */
    suspend fun storesEdited(): Boolean = context.dataStore.data.first()[storesEditedKey] ?: false

    suspend fun storesShared() {
        context.dataStore.edit { it[storesEditedKey] = false }
    }

    suspend fun addFavorite(storeKey: String) {
        context.dataStore.edit { it[favoritesKey] = (it[favoritesKey] ?: emptySet()) + storeKey; it[storesEditedKey] = true }
    }

    suspend fun toggleFavorite(storeKey: String) {
        context.dataStore.edit {
            val cur = it[favoritesKey] ?: emptySet()
            it[favoritesKey] = if (storeKey in cur) cur - storeKey else cur + storeKey
            it[storesEditedKey] = true
        }
    }
}
