package app.skein.field.card

import android.content.Context
import app.skein.field.net.MacEndpoint

/**
 * Where the Mac is. An address and a model name only: nothing secret is
 * stored, so this is an ordinary app-private preferences file. Access to the
 * Mac is controlled by the private network it sits on, not by a key kept here.
 */
internal class MacEndpointStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(): MacEndpoint? {
        val url = prefs.getString(KEY_URL, null) ?: return null
        val model = prefs.getString(KEY_MODEL, null) ?: return null
        return MacEndpoint.parse(url, model).getOrNull()
    }

    fun save(endpoint: MacEndpoint) {
        prefs
            .edit()
            .putString(KEY_URL, endpoint.baseUrl)
            .putString(KEY_MODEL, endpoint.model)
            .apply()
    }

    private companion object {
        const val FILE = "field_mac_endpoint"
        const val KEY_URL = "base_url"
        const val KEY_MODEL = "model"
    }
}
