package com.sejin.pdfviewer.viewer

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Remembers the viewer's open tabs so they come back the next time a PDF is opened. */
class TabsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("viewer_tabs", Context.MODE_PRIVATE)

    class Tab(val uri: Uri, val name: String, val page: Int, val rotation: Int)

    fun load(): List<Tab> {
        val raw = prefs.getString(KEY_TABS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                Tab(Uri.parse(item.getString("uri")), item.optString("name"), item.optInt("page"), item.optInt("rotation"))
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    fun activeIndex(): Int = prefs.getInt(KEY_ACTIVE, 0)

    fun save(sessions: List<DocumentSession>, active: Int) {
        val array = JSONArray()
        for (session in sessions) {
            array.put(
                JSONObject()
                    .put("uri", session.uri.toString())
                    .put("name", session.name)
                    .put("page", session.page)
                    .put("rotation", session.rotation),
            )
        }
        prefs.edit().putString(KEY_TABS, array.toString()).putInt(KEY_ACTIVE, active).apply()
    }

    private companion object {
        const val KEY_TABS = "tabs"
        const val KEY_ACTIVE = "active"
    }
}
