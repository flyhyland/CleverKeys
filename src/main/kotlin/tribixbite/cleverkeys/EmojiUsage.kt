package tribixbite.cleverkeys

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Counts which emoji you tap on the emoji keys, so the first emoji page can show your most used ones.
 * Stored on the phone only.
 */
object EmojiUsage {
    private const val PREFS = "emoji_usage"
    private const val KEY = "counts"

    /** Set by the keyboard: true while the emoji keys are on screen (only then do taps count). */
    @Volatile @JvmField var activeCheck: (() -> Boolean)? = null

    private var prefs: SharedPreferences? = null
    private val counts = HashMap<String, Int>()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        try {
            val json = JSONObject(p.getString(KEY, "{}") ?: "{}")
            for (k in json.keys()) counts[k] = json.getInt(k)
        } catch (e: Exception) { }
    }

    /** Called for every string key tapped; counts it if the emoji keys are showing. */
    @Synchronized
    fun noteTap(s: String) {
        if (activeCheck?.invoke() != true) return
        if (s.isBlank() || s.length > 16) return
        counts[s] = (counts[s] ?: 0) + 1
        val p = prefs ?: return
        try {
            val json = JSONObject()
            for ((k, v) in counts) json.put(k, v)
            p.edit().putString(KEY, json.toString()).apply()
        } catch (e: Exception) { }
    }

    /** Up to [n] emoji from [candidates]: the ones you tap most first, then the rest in their usual order. */
    @Synchronized
    fun topOf(candidates: List<String>, n: Int): List<String> {
        val used = candidates.filter { (counts[it] ?: 0) > 0 }.sortedByDescending { counts[it] ?: 0 }
        val out = ArrayList<String>(n)
        for (e in used) { if (out.size >= n) break; out.add(e) }
        for (e in candidates) { if (out.size >= n) break; if (e !in out) out.add(e) }
        return out
    }

    /** Forget what you've tapped. */
    @Synchronized
    fun clear() {
        counts.clear()
        prefs?.edit()?.remove(KEY)?.apply()
    }
}
