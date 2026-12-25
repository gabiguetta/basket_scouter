package com.salesfinder.app.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Phones in one household share receipts and products on the server (by the
 * household's id); the store list lives on each phone, so it is synced here:
 * pulled when the app comes to the front, pushed when the user changes it.
 */
object HouseholdSync {
    var status by mutableStateOf<HouseholdStatus?>(null)

    /** The last look at the server failed: [status] is unknown or old. */
    var failed by mutableStateOf(false)
        private set

    /** Pull: the household's store list wins over this phone's. */
    suspend fun pull(api: Api, settings: Settings, favorites: Set<String>) {
        val st = runCatching { api.household() }.getOrNull()
        failed = st == null
        if (st == null) return
        status = st
        val shared = st.stores?.toSet()
        if (shared.isNullOrEmpty()) push(api, favorites)       // a new household: its first list is this phone's
        else if (st.inHousehold && shared != favorites) settings.setFavorites(shared)
    }

    /** Push this phone's store list after the user changed it. */
    suspend fun push(api: Api, favorites: Set<String>) {
        val st = status ?: return
        if (!st.inHousehold || favorites.isEmpty() || st.stores?.toSet() == favorites) return
        runCatching { api.setHouseholdStores(favorites) }.getOrNull()?.let { status = it }
    }
}
