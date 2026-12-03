package tribixbite.cleverkeys

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers which emoji you tapped on the emoji keys, most recent first, so the "recently used" row
 * on each emoji page can show them. Stored on the phone only.
 */
object EmojiUsage {
    private const val PREFS = "emoji_usage"
    private const val KEY = "recent"
    private const val OLD_KEY = "counts"
    private const val MAX_RECENT = 300

    /** Set by the keyboard: true while the emoji keys are on screen (only then do taps count). */
    @Volatile @JvmField var activeCheck: (() -> Boolean)? = null

    private var prefs: SharedPreferences? = null
    /** Most recently used first. */
    private val recent = ArrayList<String>()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        try {
            val saved = p.getString(KEY, null)
            if (saved != null) {
                val arr = JSONArray(saved)
                for (i in 0 until arr.length()) recent.add(arr.getString(i))
            } else {
                // Older build counted taps instead: start from the ones tapped most.
                val json = JSONObject(p.getString(OLD_KEY, "{}") ?: "{}")
                val pairs = ArrayList<Pair<String, Int>>()
                for (k in json.keys()) pairs.add(Pair(k, json.getInt(k)))
                pairs.sortByDescending { it.second }
                for ((k, _) in pairs.take(MAX_RECENT)) recent.add(k)
            }
        } catch (e: Exception) { }
    }

    /** Called for every string key tapped; remembers it if the emoji keys are showing. */
    @Synchronized
    fun noteTap(s: String) {
        if (activeCheck?.invoke() != true) return
        if (s.isBlank() || s.length > 16) return
        recent.remove(s)
        recent.add(0, s)
        while (recent.size > MAX_RECENT) recent.removeAt(recent.size - 1)
        val p = prefs ?: return
        try {
            val arr = JSONArray()
            for (e in recent) arr.put(e)
            p.edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) { }
    }

    private fun plain(s: String): String = s.replace("️", "")

    /**
     * Up to [n] emoji from [candidates]: the ones you used most recently first, then [defaults]
     * (matched ignoring the invisible variation selector), then the rest in their usual order.
     */
    @Synchronized
    fun topOf(candidates: List<String>, n: Int, defaults: List<String> = emptyList()): List<String> {
        val out = ArrayList<String>(n)
        val have = HashSet<String>(candidates)
        for (e in recent) { if (out.size >= n) break; if (e in have && e !in out) out.add(e) }
        if (out.size < n && defaults.isNotEmpty()) {
            val byPlain = HashMap<String, String>()
            for (c in candidates) byPlain.putIfAbsent(plain(c), c)
            for (d in defaults) {
                if (out.size >= n) break
                val c = byPlain[plain(d)] ?: continue
                if (c !in out) out.add(c)
            }
        }
        for (e in candidates) { if (out.size >= n) break; if (e !in out) out.add(e) }
        return out
    }

    /** Forget what you've tapped. */
    @Synchronized
    fun clear() {
        recent.clear()
        prefs?.edit()?.remove(KEY)?.remove(OLD_KEY)?.apply()
    }
}
