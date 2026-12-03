package tribixbite.cleverkeys

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * "My keyboard shape": learns where the thumb really lands on each letter key and can build a
 * layout from that. Letter keys move sideways and change width, and each letter row changes height.
 * Everything is stored on the phone only.
 *
 * Positions are measured in layout units: x in key widths from the left edge of the keys, y in row
 * heights from the top of the first letter row. That way they mean the same thing whatever the
 * screen size or keyboard height is.
 */
object AdaptiveLayout {
    private const val PREFS = "adaptive_layout"
    /** Taps needed on a letter before its key is moved. */
    const val MIN_TAPS = 25
    private const val MAX_TAPS = 150
    /** How strongly few taps are pulled back toward the normal position. */
    private const val SHRINK_K = 25f
    /** A key never moves more than this many key widths / row heights from its normal place. */
    private const val MAX_DX = 0.35f
    private const val MAX_DY = 0.30f

    /** Record where letter keys are pressed. */
    @Volatile @JvmField var learnTaps: Boolean = true
    /** Show the layout built from my taps. */
    @Volatile @JvmField var useLayout: Boolean = false
    /** Called when the layout setting changes so the keyboard can redraw itself. */
    @Volatile @JvmField var onChanged: (() -> Unit)? = null
    /** The normal (un-adapted) letter layout, remembered by the keyboard view. */
    @Volatile @JvmField var lastLetterBase: KeyboardData? = null

    private var prefs: SharedPreferences? = null
    private val taps = HashMap<Char, ArrayList<FloatArray>>()
    private var unsaved = 0
    private var snapName: String? = null
    private val snap = HashMap<Char, FloatArray>()

    @Synchronized
    fun load(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        learnTaps = p.getBoolean("learn_taps", true)
        useLayout = p.getBoolean("use_layout", false)
        try {
            val t = p.getString("taps", null)
            if (t != null) {
                val o = JSONObject(t)
                for (k in o.keys()) {
                    val arr = o.getJSONArray(k)
                    val list = ArrayList<FloatArray>()
                    for (i in 0 until arr.length()) {
                        val a = arr.getJSONArray(i)
                        list.add(floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat()))
                    }
                    taps[k[0]] = list
                }
            }
            val s = p.getString("snapshot", null)
            if (s != null) {
                val o = JSONObject(s)
                snapName = if (o.has("name")) o.getString("name") else null
                val d = o.getJSONObject("d")
                for (k in d.keys()) {
                    val a = d.getJSONArray(k)
                    snap[k[0]] = floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat())
                }
            }
        } catch (e: Exception) { }
    }

    @Synchronized
    fun setLearnTaps(context: Context, on: Boolean) {
        load(context)
        learnTaps = on
        prefs?.edit()?.putBoolean("learn_taps", on)?.apply()
    }

    /** Turn the adapted layout on or off; the keyboard redraws straight away. */
    fun setUseLayout(context: Context, on: Boolean) {
        load(context)
        useLayout = on
        prefs?.edit()?.putBoolean("use_layout", on)?.apply()
        onChanged?.invoke()
    }

    @Synchronized
    fun recordTap(context: Context, letter: Char, x: Float, y: Float) {
        if (!learnTaps) return
        load(context)
        if (abs(x) > 40f || abs(y) > 10f) return
        val list = taps.getOrPut(letter) { ArrayList() }
        list.add(floatArrayOf(x, y))
        while (list.size > MAX_TAPS) list.removeAt(0)
        unsaved++
        if (unsaved >= 25) saveTaps()
    }

    @Synchronized
    fun flush(context: Context) {
        load(context)
        if (unsaved > 0) saveTaps()
    }

    private fun saveTaps() {
        unsaved = 0
        try {
            val o = JSONObject()
            for ((k, list) in taps) {
                val arr = JSONArray()
                for (t in list) arr.put(JSONArray().put(t[0].toDouble()).put(t[1].toDouble()))
                o.put(k.toString(), arr)
            }
            prefs?.edit()?.putString("taps", o.toString())?.apply()
        } catch (e: Exception) { }
    }

    @Synchronized fun totalTaps(): Int = taps.values.sumOf { it.size }
    @Synchronized fun lettersReady(): Int = taps.count { it.value.size >= MIN_TAPS }
    @Synchronized fun hasSnapshot(): Boolean = snap.isNotEmpty()

    @Synchronized
    fun clearTaps(context: Context) {
        load(context)
        taps.clear()
        unsaved = 0
        prefs?.edit()?.remove("taps")?.apply()
    }

    /** Forget the built layout and go back to the normal one. */
    fun clearSnapshot(context: Context) {
        synchronized(this) {
            load(context)
            snap.clear()
            snapName = null
            useLayout = false
            prefs?.edit()?.remove("snapshot")?.putBoolean("use_layout", false)?.apply()
        }
        onChanged?.invoke()
    }

    // ---------- backup / restore ----------

    /** The built layout and the saved taps as JSON text (for backup / another phone), or null if there is nothing. */
    @Synchronized
    fun exportJson(): String? {
        if (snap.isEmpty() && taps.isEmpty()) return null
        val o = JSONObject()
        o.put("format", "cleverkeys-keyboard-layout")
        o.put("version", 1)
        if (snapName != null) o.put("name", snapName)
        val d = JSONObject()
        for ((k, v) in snap) d.put(k.toString(), JSONArray().put(v[0].toDouble()).put(v[1].toDouble()))
        o.put("d", d)
        val t = JSONObject()
        for ((k, list) in taps) {
            val arr = JSONArray()
            for (p in list) arr.put(JSONArray().put(p[0].toDouble()).put(p[1].toDouble()))
            t.put(k.toString(), arr)
        }
        o.put("taps", t)
        return o.toString()
    }

    /**
     * Restores a backup made by [exportJson]: replaces the saved layout and taps, and turns the layout on
     * if the backup had one. Returns the number of letters in the restored layout, or -1 if the text isn't a backup.
     */
    fun importJson(context: Context, text: String): Int {
        val n: Int
        synchronized(this) {
            load(context)
            try {
                val o = JSONObject(text.trim())
                if (o.optString("format") != "cleverkeys-keyboard-layout") return -1
                val newSnap = HashMap<Char, FloatArray>()
                val d = o.optJSONObject("d")
                if (d != null) for (k in d.keys()) {
                    val a = d.getJSONArray(k)
                    if (k.isNotEmpty() && k[0] in 'a'..'z')
                        newSnap[k[0]] = floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat())
                }
                val newTaps = HashMap<Char, ArrayList<FloatArray>>()
                val t = o.optJSONObject("taps")
                if (t != null) for (k in t.keys()) {
                    if (k.isEmpty() || k[0] !in 'a'..'z') continue
                    val arr = t.getJSONArray(k)
                    val list = ArrayList<FloatArray>()
                    for (i in 0 until minOf(arr.length(), MAX_TAPS)) {
                        val a = arr.getJSONArray(i)
                        list.add(floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat()))
                    }
                    newTaps[k[0]] = list
                }
                snap.clear(); snap.putAll(newSnap)
                snapName = if (o.has("name")) o.getString("name") else null
                taps.clear(); taps.putAll(newTaps)
                useLayout = snap.isNotEmpty()
                val so = JSONObject()
                if (snapName != null) so.put("name", snapName)
                val sd = JSONObject()
                for ((k, v) in snap) sd.put(k.toString(), JSONArray().put(v[0].toDouble()).put(v[1].toDouble()))
                so.put("d", sd)
                prefs?.edit()?.putString("snapshot", so.toString())?.putBoolean("use_layout", useLayout)?.apply()
                saveTaps()
                n = snap.size
            } catch (e: Exception) {
                return -1
            }
        }
        onChanged?.invoke()
        return n
    }

    // ---------- geometry helpers ----------

    private fun isLetterKey(k: KeyboardData.Key): Boolean {
        val kv = k.keys[0] ?: return false
        return kv.getKind() == KeyValue.Kind.Char && kv.getChar().lowercaseChar() in 'a'..'z'
    }

    private fun isLetterRow(r: KeyboardData.Row): Boolean = r.keys.count { isLetterKey(it) } >= 5

    /** Distance (in row heights) from the top of the layout to the top of the first letter row, or -1. */
    fun blockTopUnits(kw: KeyboardData?): Float {
        if (kw == null) return -1f
        var y = 0f
        for (r in kw.rows) {
            val top = y + r.shift
            if (isLetterRow(r)) return top
            y = top + r.height
        }
        return -1f
    }

    // ---------- building and applying ----------

    /**
     * Works out, from the saved taps, how far each letter key should move from its normal place,
     * and turns the adapted layout on. Returns a short summary, or null if there isn't enough data yet.
     */
    fun buildSnapshot(context: Context): String? {
        val base = lastLetterBase ?: return "Open the keyboard once in a text box first, so it knows its layout."
        synchronized(this) {
            load(context)
            val blockTop = blockTopUnits(base)
            if (blockTop < 0f) return "Couldn't find the letter rows."
            val out = HashMap<Char, FloatArray>()
            var y = 0f
            var maxMove = 0f
            for (r in base.rows) {
                val top = y + r.shift
                val cy = top + r.height / 2f - blockTop
                y = top + r.height
                if (!isLetterRow(r)) continue
                var x = 0f
                for (k in r.keys) {
                    val left = x + k.shift
                    val cx = left + k.width / 2f
                    x = left + k.width
                    if (!isLetterKey(k)) continue
                    val letter = k.keys[0]!!.getChar().lowercaseChar()
                    val list = taps[letter] ?: continue
                    if (list.size < MIN_TAPS) continue
                    var sx = 0f; var sy = 0f
                    for (t in list) { sx += t[0]; sy += t[1] }
                    val mx = sx / list.size
                    val my = sy / list.size
                    val w = list.size / (list.size + SHRINK_K)
                    val dx = ((mx - cx) * w).coerceIn(-MAX_DX, MAX_DX)
                    val dy = ((my - cy) * w).coerceIn(-MAX_DY, MAX_DY)
                    out[letter] = floatArrayOf(dx, dy)
                    maxMove = max(maxMove, max(abs(dx), abs(dy)))
                }
            }
            if (out.size < 8) {
                return "Only ${out.size} letters have enough taps yet (need $MIN_TAPS each, at least 8 letters). Keep typing and try again."
            }
            snap.clear()
            snap.putAll(out)
            snapName = base.name
            try {
                val o = JSONObject()
                if (snapName != null) o.put("name", snapName)
                val d = JSONObject()
                for ((k, v) in snap) d.put(k.toString(), JSONArray().put(v[0].toDouble()).put(v[1].toDouble()))
                o.put("d", d)
                prefs?.edit()?.putString("snapshot", o.toString())?.putBoolean("use_layout", true)?.apply()
            } catch (e: Exception) { }
            useLayout = true
            onChanged?.let { cb -> android.os.Handler(android.os.Looper.getMainLooper()).post { cb() } }
            return "Built from ${out.size} letters. Biggest move: %.0f%% of a key.".format(maxMove * 100f)
        }
    }

    /** Returns the layout with the adapted letter rows, or [kw] unchanged if there is nothing to apply. */
    @Synchronized
    fun apply(kw: KeyboardData): KeyboardData {
        if (!useLayout || snap.isEmpty()) return kw
        if (snapName != null && kw.name != snapName) return kw
        return try { applyInner(kw) ?: kw } catch (e: Exception) { kw }
    }

    private fun applyInner(kw: KeyboardData): KeyboardData? {
        val rows = kw.rows
        val letterIdx = rows.indices.filter { isLetterRow(rows[it]) }
        if (letterIdx.size < 2) return null
        for (i in 1 until letterIdx.size) {
            if (letterIdx[i] != letterIdx[i - 1] + 1 || rows[letterIdx[i]].shift != 0f) return null
        }
        // Vertical: move each letter row's centre by the average move of its letters, then put the
        // row boundaries halfway between the centres. The block keeps its total height.
        var y = 0f
        val top = FloatArray(rows.size)
        for (i in rows.indices) { top[i] = y + rows[i].shift; y = top[i] + rows[i].height }
        val n = letterIdx.size
        val d = FloatArray(n)
        for (j in 0 until n) {
            var s = 0f; var c = 0
            for (k in rows[letterIdx[j]].keys) {
                if (!isLetterKey(k)) continue
                val v = snap[k.keys[0]!!.getChar().lowercaseChar()] ?: continue
                s += v[1]; c++
            }
            d[j] = if (c > 0) s / c else 0f
        }
        val blockTop = top[letterIdx[0]]
        val blockBottom = top[letterIdx[n - 1]] + rows[letterIdx[n - 1]].height
        val centre = FloatArray(n) { top[letterIdx[it]] + rows[letterIdx[it]].height / 2f + d[it] }
        val bounds = FloatArray(n + 1)
        bounds[0] = blockTop; bounds[n] = blockBottom
        for (j in 1 until n) bounds[j] = (centre[j - 1] + centre[j]) / 2f
        val newH = FloatArray(n)
        var sum = 0f
        for (j in 0 until n) {
            val base = rows[letterIdx[j]].height
            newH[j] = (bounds[j + 1] - bounds[j]).coerceIn(base * 0.8f, base * 1.25f)
            sum += newH[j]
        }
        val scale = (blockBottom - blockTop) / sum
        for (j in 0 until n) newH[j] *= scale

        val newRows = ArrayList<KeyboardData.Row>(rows)
        for (j in 0 until n) {
            val ri = letterIdx[j]
            val adapted = adaptRow(rows[ri], kw.keysWidth) ?: return null
            newRows[ri] = adapted.copy(height = newH[j])
        }
        val result = kw.withRows(newRows)
        // Safety: the overall width must not change, otherwise every key would rescale.
        if (abs(result.keysWidth - kw.keysWidth) > 0.01f) return null
        return result
    }

    private fun adaptRow(row: KeyboardData.Row, totalW: Float): KeyboardData.Row? {
        val n = row.keys.size
        val left = FloatArray(n); val w = FloatArray(n)
        var x = 0f
        for (i in 0 until n) { left[i] = x + row.keys[i].shift; w[i] = row.keys[i].width; x = left[i] + w[i] }
        val letters = (0 until n).filter { isLetterKey(row.keys[it]) }
        if (letters.size < 3) return null
        val first = letters.first(); val last = letters.last()
        if (last - first + 1 != letters.size) return null
        val a0 = if (first > 0) left[first - 1] + w[first - 1] else 0f
        val b0 = if (last < n - 1) left[last + 1] else totalW
        val m = letters.size
        val cx = FloatArray(m) { j ->
            val i = letters[j]
            val dx = snap[row.keys[i].keys[0]!!.getChar().lowercaseChar()]?.get(0) ?: 0f
            left[i] + w[i] / 2f + dx
        }
        val nw = FloatArray(m)
        for (j in 0 until m) {
            val l = if (j == 0) cx[0] - ((cx[0] + cx[1]) / 2f - cx[0]) else (cx[j - 1] + cx[j]) / 2f
            val r = if (j == m - 1) cx[j] + (cx[j] - (cx[j - 1] + cx[j]) / 2f) else (cx[j] + cx[j + 1]) / 2f
            val bw = w[letters[j]]
            nw[j] = (r - l).coerceIn(bw * 0.8f, bw * 1.3f)
        }
        val lf = FloatArray(m)
        var prevRight = a0
        for (j in 0 until m) { lf[j] = max(cx[j] - nw[j] / 2f, prevRight); prevRight = lf[j] + nw[j] }
        var nextLeft = b0
        for (j in m - 1 downTo 0) { lf[j] = min(lf[j], nextLeft - nw[j]); nextLeft = lf[j] }
        if (lf[0] < a0 - 0.001f) return null

        val keys = ArrayList<KeyboardData.Key>(n)
        var pr = 0f
        for (i in 0 until n) {
            val k = row.keys[i]
            val j = i - first
            val l: Float; val width: Float
            if (i in first..last) { l = lf[j]; width = nw[j] } else { l = left[i]; width = w[i] }
            keys.add(k.copy(width = width, shift = max(0f, l - pr)))
            pr = l + width
        }
        return KeyboardData.Row(keys, row.height, row.shift)
    }
}
