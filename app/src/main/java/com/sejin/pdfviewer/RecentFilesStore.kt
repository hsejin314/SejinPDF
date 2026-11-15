package com.sejin.pdfviewer

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class RecentFile(
    val uri: Uri,
    val name: String,
    val lastPage: Int,
    val pageCount: Int,
    val lastOpened: Long,
)

/** Recently opened files, newest first, with the page each was left on. */
class RecentFilesStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): List<RecentFile> {
        val raw = prefs.getString(KEY_FILES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                RecentFile(
                    uri = Uri.parse(item.getString("uri")),
                    name = item.optString("name"),
                    lastPage = item.optInt("page"),
                    pageCount = item.optInt("count"),
                    lastOpened = item.optLong("opened"),
                )
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    fun find(uri: Uri): RecentFile? = load().firstOrNull { it.uri == uri }

    /** Adds [file] at the top, replacing any older entry for the same file. */
    fun add(file: RecentFile) {
        val all = listOf(file) + load().filterNot { it.uri == file.uri }
        all.drop(MAX_FILES).forEach { forget(it.uri) }
        save(all.take(MAX_FILES))
    }

    fun updatePosition(uri: Uri, page: Int, pageCount: Int) {
        val files = load()
        if (files.none { it.uri == uri }) return
        save(files.map { if (it.uri == uri) it.copy(lastPage = page, pageCount = pageCount) else it })
    }

    /** Points the entry for [from] at [to] after the file was renamed or moved. */
    fun rename(from: Uri, to: Uri, name: String) {
        val files = load()
        if (files.none { it.uri == from }) return
        thumbnailFile(from).renameTo(thumbnailFile(to))
        save(files.map { if (it.uri == from) it.copy(uri = to, name = name) else it })
    }

    fun remove(uri: Uri) {
        save(load().filterNot { it.uri == uri })
        forget(uri)
    }

    fun clear() {
        load().forEach { forget(it.uri) }
        save(emptyList())
    }

    /** Where the first-page preview shown in the recent list is kept. */
    fun thumbnailFile(uri: Uri): File = File(File(appContext.noBackupFilesDir, THUMBNAILS), sha1(uri.toString()) + ".png")

    /**
     * Previews show document pages, so they live where backups and device transfers don't reach.
     * Earlier versions kept them in backed-up storage; this removes those copies.
     */
    fun deleteBackedUpThumbnails() {
        File(appContext.filesDir, THUMBNAILS).deleteRecursively()
    }

    private fun forget(uri: Uri) {
        thumbnailFile(uri).delete()
        try {
            appContext.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // We never held a lasting permission for this file.
        }
    }

    private fun save(files: List<RecentFile>) {
        val array = JSONArray()
        for (file in files) {
            array.put(
                JSONObject()
                    .put("uri", file.uri.toString())
                    .put("name", file.name)
                    .put("page", file.lastPage)
                    .put("count", file.pageCount)
                    .put("opened", file.lastOpened),
            )
        }
        prefs.edit().putString(KEY_FILES, array.toString()).apply()
    }

    private fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val PREFS = "recent_files"
        private const val KEY_FILES = "files"
        private const val MAX_FILES = 50
        private const val THUMBNAILS = "thumbnails"
    }
}
