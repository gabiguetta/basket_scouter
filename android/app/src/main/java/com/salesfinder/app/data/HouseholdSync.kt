package com.salesfinder.app.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.first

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

    /** Pull: the household's store list wins over this phone's, unless it was changed here and not shared yet. */
    suspend fun pull(api: Api, settings: Settings) {
        val st = runCatching { api.household() }.getOrNull()
        failed = st == null
        if (st == null) return
        status = st
        val mine = settings.favorites.first()       // now, not when the question was asked
        val shared = st.stores?.toSet()
        if (shared.isNullOrEmpty() || settings.storesEdited()) push(api, settings, mine)   // empty: a new household starts with this phone's
        else if (st.inHousehold && shared != mine) settings.setFavorites(shared)
    }

    /** Push this phone's store list after the user changed it. */
    suspend fun push(api: Api, settings: Settings, favorites: Set<String>) {
        val st = status ?: return
        if (st.inHousehold && favorites.isNotEmpty() && st.stores?.toSet() != favorites) {
            status = runCatching { api.setHouseholdStores(favorites) }.getOrNull() ?: return      // sent at the next pull
        }
        settings.storesShared()
    }
}
