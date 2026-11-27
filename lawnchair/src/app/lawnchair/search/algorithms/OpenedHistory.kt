package app.lawnchair.search.algorithms

import android.content.Context
import app.lawnchair.search.adapter.SearchTargetFactory
import app.lawnchair.search.algorithms.data.SettingInfo
import app.lawnchair.search.algorithms.engine.SearchResult
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.util.ComponentKey
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lawnchair custom: remembers apps and settings opened from search and offers them again,
 * most recent first, when search is opened with an empty query.
 */
object OpenedHistory {
    private const val PREFS = "lawnchair_custom_search"
    private const val KEY = "opened_history"
    private const val MAX = 8

    /** Target id -> result, for whatever the search is currently showing. */
    private val shown = HashMap<String, SearchResult>()

    @Synchronized
    fun index(context: Context, results: List<SearchResult>) {
        val factory = SearchTargetFactory(context)
        for (r in results) {
            when (r) {
                is SearchResult.App -> shown[factory.createAppSearchTarget(r.data).id] = r
                is SearchResult.Setting -> factory.createSettingsTarget(r.data)?.let { shown[it.id] = r }
                else -> Unit
            }
        }
        if (shown.size > 500) shown.clear()
    }

    @Synchronized
    fun onOpened(context: Context, targetId: String) {
        val entry = when (val r = shown[targetId]) {
            is SearchResult.App -> JSONObject().put("t", "app").put("k", key(r.data))
            is SearchResult.Setting -> JSONObject().put("t", "set").put("k", r.data.id)
                .put("name", r.data.name).put("action", r.data.action).put("uri", r.data.requiresUri)
            else -> return
        }
        val old = load(context)
        val out = JSONArray().put(entry)
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (o.optString("k") == entry.optString("k")) continue
            if (out.length() >= MAX) break
            out.put(o)
        }
        prefs(context).edit().putString(KEY, out.toString()).apply()
    }

    /** Opened items still available, most recent first. */
    fun recall(context: Context, apps: List<AppInfo>): List<SearchResult> {
        val arr = synchronized(this) { load(context) }
        if (arr.length() == 0) return emptyList()
        val byKey = apps.associateBy { key(it) }
        val out = ArrayList<SearchResult>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            when (o.optString("t")) {
                "app" -> byKey[o.optString("k")]?.let { out += SearchResult.App(it) }
                "set" -> out += SearchResult.Setting(
                    SettingInfo(o.optString("k"), o.optString("name"), o.optString("action"), o.optBoolean("uri")),
                )
            }
        }
        index(context, out)
        return out
    }

    private fun key(app: AppInfo) = ComponentKey(app.componentName, app.user).toString()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): JSONArray =
        runCatching { JSONArray(prefs(context).getString(KEY, "[]")) }.getOrDefault(JSONArray())
}
