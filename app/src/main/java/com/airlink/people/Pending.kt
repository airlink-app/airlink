package com.airlink.people

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A send that started and never finished. Kept on disk so it survives a restart. */
class Pending(val peerId: String, val peerName: String, val files: List<File>, val at: Long) {
    class File(val uri: Uri, val name: String, val size: Long)

    val bytes get() = files.sumOf { it.size }

    /** The same batch, whatever order it was picked in. */
    fun matches(other: List<Pair<String, Long>>) =
        files.map { "${it.size}/${it.name}" }.sorted() == other.map { "${it.second}/${it.first}" }.sorted()
}

class PendingStore(context: Context) {
    private val prefs = context.getSharedPreferences("pending", Context.MODE_PRIVATE)
    private val _value = MutableStateFlow(load())
    val value = _value.asStateFlow()

    fun save(pending: Pending) {
        val files = JSONArray()
        pending.files.forEach {
            files.put(JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("size", it.size))
        }
        val json = JSONObject().put("peer", pending.peerId).put("name", pending.peerName)
            .put("at", pending.at).put("files", files)
        prefs.edit().putString("send", json.toString()).apply()
        _value.value = pending
    }

    fun clear() {
        prefs.edit().remove("send").apply()
        _value.value = null
    }

    private fun load(): Pending? = runCatching {
        val json = JSONObject(prefs.getString("send", null)!!)
        val files = json.getJSONArray("files")
        Pending(
            json.getString("peer"), json.getString("name"),
            (0 until files.length()).map {
                val f = files.getJSONObject(it)
                Pending.File(Uri.parse(f.getString("uri")), f.getString("name"), f.getLong("size"))
            },
            json.getLong("at"),
        ).takeIf { System.currentTimeMillis() - it.at < KEEP_MS }
    }.getOrNull()

    companion object {
        const val KEEP_MS = 7 * 24 * 60 * 60_000L
    }
}
