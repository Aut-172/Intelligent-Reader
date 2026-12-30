package reader.androidapp

import android.content.Context
import org.json.JSONObject

internal class ReaderAnchorStore(context: Context) {
    private val preferences = context.getSharedPreferences("reader_excerpt_anchors", Context.MODE_PRIVATE)

    fun get(noteId: String): ExcerptAnchor? = runCatching {
        val data = JSONObject(preferences.getString(noteId, null) ?: return null)
        ExcerptAnchor(data.getString("fingerprint"), data.getInt("ordinal"), data.getInt("start"), data.getString("excerpt"))
    }.getOrNull()

    fun put(noteId: String, anchor: ExcerptAnchor): Boolean = preferences.edit().putString(noteId, JSONObject().apply {
        put("fingerprint", anchor.fingerprint)
        put("ordinal", anchor.ordinal)
        put("start", anchor.start)
        put("excerpt", anchor.excerpt)
    }.toString()).commit()

    fun remove(noteId: String) { preferences.edit().remove(noteId).apply() }
}
