package app.skein.field.card

import android.content.Context
import app.skein.field.net.MacEndpoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where the Mac is. An address and a model name only: nothing secret is
 * stored, so this is an ordinary app-private preferences file. Access to the
 * Mac is controlled by the private network it sits on, not by a key kept here.
 */
internal class MacEndpointStore(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    init {
        liveEndpoint.value = readPrefs()
    }

    fun observe(): StateFlow<MacEndpoint?> = liveEndpoint.asStateFlow()

    fun load(): MacEndpoint? = readPrefs().also { liveEndpoint.value = it }

    fun save(endpoint: MacEndpoint) {
        prefs
            .edit()
            .putString(KEY_URL, endpoint.baseUrl)
            .putString(KEY_MODEL, endpoint.model)
            .apply()
        liveEndpoint.value = endpoint
    }

    fun clear() {
        prefs
            .edit()
            .remove(KEY_URL)
            .remove(KEY_MODEL)
            .apply()
        liveEndpoint.value = null
    }

    private fun readPrefs(): MacEndpoint? {
        val url = prefs.getString(KEY_URL, null) ?: return null
        val model = prefs.getString(KEY_MODEL, null) ?: return null
        return MacEndpoint.parse(url, model).getOrNull()
    }

    private companion object {
        const val FILE = "field_mac_endpoint"
        const val KEY_URL = "base_url"
        const val KEY_MODEL = "model"
        val liveEndpoint = MutableStateFlow<MacEndpoint?>(null)
    }
}
