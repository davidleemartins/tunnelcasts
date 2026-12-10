package com.jomurgel.pocketcasts.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jomurgel.pocketcasts.tunnel.AdCheckRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

// Tunnelcasts keys. Kept apart from LibraryPrefs so upstream changes to that file merge cleanly.
// LibraryPrefs.pruneShows only removes its own prefixes, so these survive it.
private const val TUNNEL_SHOW_PREFIX = "tunnel_show:"
private const val TUNNEL_FAILURE_PREFIX = "tunnel_failure:"
private const val AD_CHECK_PREFIX = "tunnel_ad_check:"
private fun tunnelShowKey(podcastUuid: String) = booleanPreferencesKey(TUNNEL_SHOW_PREFIX + podcastUuid)
private fun tunnelFailureKey(episodeUuid: String) = stringPreferencesKey(TUNNEL_FAILURE_PREFIX + episodeUuid)
private fun adCheckKey(episodeUuid: String) = stringPreferencesKey(AD_CHECK_PREFIX + episodeUuid)

/**
 * Which shows download through the tunnel, why a tunnel download last failed, and what the ad
 * check found for each tunnel download.
 * Off is the default and isn't stored. Nothing here is secret: the tunnel config
 * itself lives in TunnelConfigStore, never in this store.
 */
class TunnelShows(private val dataStore: DataStore<Preferences>) {

    fun tunneled(podcastUuid: String): Flow<Boolean> = dataStore.data
        .map { it[tunnelShowKey(podcastUuid)] == true }
        .distinctUntilChanged()

    suspend fun isTunneled(podcastUuid: String): Boolean = tunneled(podcastUuid).first()

    suspend fun setTunneled(podcastUuid: String, on: Boolean) {
        dataStore.edit { prefs ->
            val key = tunnelShowKey(podcastUuid)
            if (on) prefs[key] = true else prefs.remove(key)
        }
    }

    /** The message from the episode's last failed tunnel download, if it failed. */
    fun failure(episodeUuid: String): Flow<String?> = dataStore.data
        .map { it[tunnelFailureKey(episodeUuid)] }
        .distinctUntilChanged()

    suspend fun setFailure(episodeUuid: String, message: String?) {
        dataStore.edit { prefs ->
            val key = tunnelFailureKey(episodeUuid)
            if (message == null) prefs.remove(key) else prefs[key] = message
        }
    }

    /** What the ad check found for the episode's latest tunnel download, if it ran. */
    fun adCheck(episodeUuid: String): Flow<AdCheckRecord?> = dataStore.data
        .map { prefs -> prefs[adCheckKey(episodeUuid)]?.let(AdCheckRecord::decode) }
        .distinctUntilChanged()

    suspend fun setAdCheck(episodeUuid: String, record: AdCheckRecord?) {
        dataStore.edit { prefs ->
            val key = adCheckKey(episodeUuid)
            if (record == null) prefs.remove(key) else prefs[key] = record.encode()
        }
    }
}
