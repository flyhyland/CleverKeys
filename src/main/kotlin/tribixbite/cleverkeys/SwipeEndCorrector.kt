package tribixbite.cleverkeys

import android.content.Context
import android.graphics.PointF
import org.json.JSONArray
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Personal swipe end-point learning.
 *
 * Training: the user swipes known words. For each swipe we store which letter they were aiming
 * to finish on and where the trail really ended, relative to the centre of that key.
 *
 * Use: the neural model proposes candidate words. For each candidate we look at its last letter,
 * work out where THIS user's trail usually ends when aiming at that letter, and compare that with
 * where this swipe actually ended. Candidates whose last letter fits move up, others move down.
 * No coordinates are changed; only the ranking of the candidates.
 *
 * Data accumulates; it is only removed by [clear].
 */
object SwipeEndCorrector {
    private const val PREFS = "swipe_end_corrector"
    private const val KEY_SAMPLES = "samples_v3"
    private const val KEY_ENABLED = "enabled"
    private const val MAX_SAMPLES = 2000
    private const val MAX_RECORD_DIST_PX = 220f
    private const val MIN_PER_LETTER = 3
    private const val MIN_SIGMA_PX = 30f
    private const val MAX_SIGMA_PX = 120f
    /** How strongly a poor fit lowers a candidate (higher = stronger). */
    private const val STRENGTH = 0.25
    /** How strongly a candidate is lowered when its ideal path doesn't match the trail. */
    private const val PATH_STRENGTH = 1.0
    /** Path mismatch (as a fraction of a key width) at which the penalty starts to bite. */
    private const val PATH_TAU_KEYS = 0.4f
    private const val BORDER_BAND_KEYS = 0.10f
    private const val HEAD_STRENGTH = 0.8
    private const val FAST_POINTS = 32
    /** How strongly a word is penalised for letters the trail never passes near. */
    private const val COVER_STRENGTH = 1.2
    /** Penalty (log scale) when the swipe did not end inside the word's last key. */
    private const val END_BOX_PENALTY = 0.7
    private const val FAST_LIMIT = 1500
    private const val FAST_SHAPE = 1.0
    private const val FAST_FREQ = 0.8
    /** Fast answer only when the best word beats the runner-up by this much (log scale, 0.7 = 2x). */
    private const val FAST_MARGIN = 0.9
    /** ...and its shape fits within this many tolerances. */
    private const val FAST_MAX_FIT = 1.3
    /** Hard cap on time spent scoring dictionary candidates per swipe (nanoseconds). */
    private const val BUDGET_NS = 30_000_000L
    /** How many of the most common dictionary words per (first, last) letter pair are considered. */
    private const val DICT_LIMIT = 1500
    /** Base score of a dictionary-only candidate relative to the model's best score. */
    private const val DICT_FLOOR = 0.7
    private const val MAX_HABIT_SHIFT_PX = 40f
    private const val MAX_RESULTS = 10
    /** A swipe at least this many key widths long counts as a long swipe. */
    private const val LONG_SWIPE_KEYS = 8f

    /** One training swipe: aimed letter and end point relative to that key's centre. */
    private class Sample(val letter: Char, val ox: Float, val oy: Float, val learned: Boolean = false)

    /** Learned end-point habit for one letter. */
    private class Profile(val mx: Float, val my: Float, val n: Int)

    private val samples = ArrayList<Sample>()
    private var profiles: Map<Char, Profile> = emptyMap()
    private var sigma = MIN_SIGMA_PX
    private var loaded = false

    /** Set by the neural engine whenever the keyboard layout is (re)measured. */
    @Volatile @JvmField var keyPositions: Map<Char, PointF>? = null
    /** Called with the raw swipe each time a swipe is predicted (used by the training screen). */
    @Volatile @JvmField var listener: ((SwipeInput) -> Unit)? = null
    @Volatile @JvmField var enabled: Boolean = true

    /** Keep the last swipe's trail on screen until the next touch (for checking where you really swipe). */
    @Volatile @JvmField var fastMode: Boolean = true
    @Volatile @JvmField var keepTrail: Boolean = false
    /** true: backspace after an autocorrect puts back what I typed. false: it just deletes, and my word is offered in the suggestion bar. */
    @Volatile @JvmField var backspaceRevert: Boolean = true

    /** Swipe trail fades from blue (start) to purple (end) so crossings can be read; keys under the finger light up. */
    @Volatile @JvmField var gradientTrail: Boolean = true
    @Volatile @JvmField var highlightKeys: Boolean = true
    /** Long swipes: a word ending on the key right next to where the finger lifted is still allowed (softly). */
    @Volatile @JvmField var longSwipeLenient: Boolean = true
    fun setLongSwipeLenient(context: Context, on: Boolean) {
        longSwipeLenient = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("long_swipe_lenient", on).apply()
    }
    fun setGradientTrail(context: Context, on: Boolean) {
        gradientTrail = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("gradient_trail", on).apply()
    }
    fun setHighlightKeys(context: Context, on: Boolean) {
        highlightKeys = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("highlight_keys", on).apply()
    }

    // ---- Learning from real use -------------------------------------------------------------

    /** 0 = off, 1 = stop learning a letter once its bank is full (default), 2 = keep adapting (replace the oldest). */
    @Volatile @JvmField var learnMode: Int = 1
    private const val BANK_SIZE = 60
    /** End point of the latest swipe (view coordinates), kept until we know whether its word was kept. */
    @Volatile @JvmField var pendingEnd: PointF? = null
    private var learnedSinceSave = 0

    fun setLearnMode(context: Context, mode: Int) {
        learnMode = mode
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("learn_mode", mode).apply()
    }

    fun bankCount(letter: Char): Int = synchronized(this) { samples.count { it.letter == letter } }

    /** How many letters have a full bank, for the status line. */
    fun fullBanks(): Int = synchronized(this) { samples.groupBy { it.letter }.count { it.value.size >= BANK_SIZE } }

    /**
     * Called when the next swipe starts: if the previous swipe's word is still in the text box unchanged, it was kept,
     * so note where the finger ended relative to the middle of the word's last key.
     * Only swipes that ended INSIDE that key are used, so this can never teach a wrong-key habit.
     */
    @Synchronized
    fun learnFromUse(context: Context, word: String, textBeforeCursor: String) {
        val end = pendingEnd ?: return
        pendingEnd = null
        if (learnMode == 0 || word.length < 3) return
        if (!textBeforeCursor.trimEnd().endsWith(word, ignoreCase = true)) return
        val letter = word.last().lowercaseChar()
        if (letter !in 'a'..'z') return
        val keys = keyPositions ?: return
        val t = keys[letter] ?: return
        val a = keys['a']; val sKey = keys['s']; val q = keys['q']
        if (a == null || sKey == null || q == null) return
        val halfW = kotlin.math.abs(sKey.x - a.x) / 2f
        val halfH = kotlin.math.abs(a.y - q.y) / 2f
        val ox = end.x - t.x
        val oy = end.y - t.y
        if (kotlin.math.abs(ox) > halfW || kotlin.math.abs(oy) > halfH) return
        val count = samples.count { it.letter == letter }
        if (count >= BANK_SIZE) {
            if (learnMode != 2) return
            val idx = samples.indexOfFirst { it.letter == letter }
            if (idx >= 0) samples.removeAt(idx)
        }
        samples.add(Sample(letter, ox, oy, true))
        while (samples.size > MAX_SAMPLES) samples.removeAt(0)
        rebuild()
        learnedSinceSave++
        if (learnedSinceSave >= 10) { learnedSinceSave = 0; save(context) }
    }

    /** Write any not-yet-saved learned swipes (called when the keyboard closes). */
    @Synchronized
    fun flush(context: Context) {
        if (learnedSinceSave > 0) { learnedSinceSave = 0; save(context) }
    }

    /** The old (guessed) key centres, kept only to convert training data recorded by older builds. */
    @Volatile @JvmField var oldEstimate: Map<Char, PointF>? = null

    /**
     * Converts a version-1 backup: those swipes were measured against the old guessed key centres, so each one is
     * shifted by (old centre - real centre) for its letter. Returns the number added, -2 if the text isn't
     * a backup, -3 if the keyboard hasn't been measured yet (show the keyboard first, then try again).
     * Only meaningful if the keyboard was the same size when the swipes were recorded.
     */
    /** Plain-text account of the last old-backup conversion, shown to the user so a failure can be diagnosed. */
    @Volatile @JvmField var lastImportReport: String = ""

    @Synchronized
    fun importOldJson(context: Context, text: String): Int {
        val oldPos = oldEstimate
        val realPos = keyPositions
        if (oldPos == null || realPos == null) {
            lastImportReport = "Keyboard not measured yet (old=${oldPos?.size}, real=${realPos?.size}). Tap the swipe box so the keyboard shows, then retry."
            return -3
        }
        return try {
            val arr = org.json.JSONObject(text.trim()).getJSONArray("samples")
            var added = 0; var noOld = 0; var noReal = 0; var tooFar = 0
            var sumDx = 0f; var sumDy = 0f
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                val c = a.getString(0).firstOrNull() ?: continue
                val o = oldPos[c]
                if (o == null) { noOld++; continue }
                val t = realPos[c]
                if (t == null) { noReal++; continue }
                val dx = o.x - t.x
                val dy = o.y - t.y
                val ox = a.getDouble(1).toFloat() + dx
                val oy = a.getDouble(2).toFloat() + dy
                if (hypot(ox, oy) > 300f) { tooFar++; continue }
                sumDx += dx; sumDy += dy
                samples.add(Sample(c, ox, oy))
                added++
            }
            while (samples.size > MAX_SAMPLES) samples.removeAt(0)
            rebuild()
            save(context)
            fun fmt(m: Map<Char, PointF>, c: Char) = m[c]?.let { "(${it.x.toInt()},${it.y.toInt()})" } ?: "none"
            lastImportReport = "In backup: ${arr.length()}. Added: $added. Skipped: no old position $noOld, no real position $noReal, " +
                "still too far after shifting $tooFar.\n" +
                (if (added > 0) "Average shift applied: x %.0f px, y %.0f px.\n".format(sumDx / added, sumDy / added) else "") +
                "Old guess vs real centre:  q ${fmt(oldPos, 'q')} vs ${fmt(realPos, 'q')},  a ${fmt(oldPos, 'a')} vs ${fmt(realPos, 'a')},  " +
                "z ${fmt(oldPos, 'z')} vs ${fmt(realPos, 'z')}  (keys known: old ${oldPos.size}, real ${realPos.size})"
            added
        } catch (e: Exception) {
            lastImportReport = "Couldn't read the clipboard as a backup: ${e.message}"
            -2
        }
    }

    /** Debug overlay: prints on the keyboard what the swipe logic decided (setting on the Swipe Training screen). */
    const val BUILD_TAG = "dbg1"
    @Volatile @JvmField var showDebug: Boolean = false
    @Volatile @JvmField var debugText: String = ""
    private val dbgBuf = StringBuilder()
    private fun dbgReset() { if (showDebug) dbgBuf.setLength(0) }
    private fun dbg(line: String) { if (showDebug) { dbgBuf.append(line).append('\n') } }
    private fun dbgPublish() { if (showDebug) { debugText = dbgBuf.toString(); onTrail?.invoke(); refreshDebugView() } }

    /** The strip above the keyboard where the debug text is shown (created with the suggestion bar). */
    @Volatile @JvmField var debugView: android.widget.TextView? = null

    fun refreshDebugView() {
        val v = debugView ?: return
        v.post {
            if (showDebug) {
                v.visibility = android.view.View.VISIBLE
                v.text = debugText.ifEmpty { "swipe debug on (build $BUILD_TAG) - swipe a word" }
            } else {
                v.visibility = android.view.View.GONE
            }
        }
    }

    fun setShowDebug(context: Context, on: Boolean) {
        showDebug = on
        if (!on) { debugText = ""; onTrail?.invoke() }
        refreshDebugView()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("swipe_debug", on).apply()
    }

    /** The letter key under the finger when the current touch began (set by the keyboard view). */
    @Volatile @JvmField var downLetter: Char? = null
    /** Called (main thread) while a swipe is under way with "start" or "start -> current key"; null = hide it again. */
    @JvmField var onStartKey: ((String?) -> Unit)? = null

    /** Typing an opening ' or " and then pasting closes the quote after the pasted text. */
    @Volatile @JvmField var closeQuoteOnPaste: Boolean = true
    /** Backspace straight after a paste removes the whole paste. */
    @Volatile @JvmField var backspaceUndoPaste: Boolean = true

    fun setCloseQuoteOnPaste(context: Context, on: Boolean) {
        closeQuoteOnPaste = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("close_quote_paste", on).apply()
    }

    fun setBackspaceUndoPaste(context: Context, on: Boolean) {
        backspaceUndoPaste = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("backspace_undo_paste", on).apply()
    }

    fun setBackspaceRevert(context: Context, on: Boolean) {
        backspaceRevert = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("backspace_revert", on).apply()
    }
    @Volatile @JvmField var lastTrail: List<PointF>? = null
    @Volatile @JvmField var onTrail: (() -> Unit)? = null

    /** Called by the engine with every swipe; stores a copy of the trail when "keep trail" is on. */
    fun showTrail(input: SwipeInput) {
        if (!keepTrail) return
        lastTrail = ArrayList(input.coordinates)
        onTrail?.invoke()
    }

    fun setFastMode(context: Context, on: Boolean) {
        fastMode = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("fast_mode", on).apply()
    }

    fun setKeepTrail(context: Context, on: Boolean) {
        keepTrail = on
        if (!on) { lastTrail = null; onTrail?.invoke() }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("keep_trail", on).apply()
    }

    /** Offset of the most recently recorded training swipe (pixels, end minus key centre). */
    @Volatile @JvmField var lastOffsetX = 0f
    @Volatile @JvmField var lastOffsetY = 0f

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            enabled = prefs.getBoolean(KEY_ENABLED, true)
            keepTrail = prefs.getBoolean("keep_trail", false)
            backspaceRevert = prefs.getBoolean("backspace_revert", true)
            closeQuoteOnPaste = prefs.getBoolean("close_quote_paste", true)
            backspaceUndoPaste = prefs.getBoolean("backspace_undo_paste", true)
            showDebug = prefs.getBoolean("swipe_debug", false)
            learnMode = prefs.getInt("learn_mode", 1)
            gradientTrail = prefs.getBoolean("gradient_trail", true)
            longSwipeLenient = prefs.getBoolean("long_swipe_lenient", true)
            highlightKeys = prefs.getBoolean("highlight_keys", true)
            fastMode = prefs.getBoolean("fast_mode", true)
            refreshDebugView()
            val json = prefs.getString(KEY_SAMPLES, null) ?: return
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                samples.add(Sample(a.getString(0)[0], a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.optInt(3, 0) == 1))
            }
            rebuild()
        } catch (e: Exception) {
            samples.clear()
            rebuild()
        }
    }

    /** One saved swipe as JSON: [letter, x offset, y offset] plus a trailing 1 if it was learned from real use. */
    private fun sampleJson(s: Sample): JSONArray {
        val a = JSONArray().put(s.letter.toString()).put(s.ox.toDouble()).put(s.oy.toDouble())
        if (s.learned) a.put(1)
        return a
    }

    @Synchronized
    fun count(): Int = samples.size

    /** Swipes learned from real typing (as opposed to deliberate training swipes). */
    @Synchronized
    fun learnedCount(): Int = samples.count { it.learned }

    /** Deletes only the learned swipes ([learned] = true) or only the deliberately trained ones (false). */
    @Synchronized
    fun clearKind(context: Context, learned: Boolean) {
        samples.removeAll { it.learned == learned }
        rebuild()
        save(context)
    }

    /** Number of distinct letters with enough samples to be used. */
    @Synchronized
    fun lettersLearned(): Int = profiles.size

    @Synchronized
    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
    }

    @Synchronized
    fun clear(context: Context) {
        samples.clear()
        rebuild()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_SAMPLES).apply()
    }

    /** Average miss distance (px) from the key centre, and the scatter used for ranking; null if no data. */
    @Synchronized
    fun stats(): FloatArray? {
        if (samples.isEmpty()) return null
        var sd = 0f
        for (s in samples) sd += hypot(s.ox, s.oy)
        return floatArrayOf(sd / samples.size, sigma)
    }

    /**
     * Record one training swipe aimed at [letter]. [target] is the centre of that key.
     * Returns false if the swipe ended too far away to be a sensible measurement.
     */
    @Synchronized
    fun record(context: Context, input: SwipeInput, letter: Char, target: PointF): Boolean {
        val n = input.coordinates.size
        if (n < 2) return false
        val end = input.coordinates[n - 1]
        val ox = end.x - target.x
        val oy = end.y - target.y
        if (hypot(ox, oy) > MAX_RECORD_DIST_PX) return false
        lastOffsetX = ox
        lastOffsetY = oy
        samples.add(Sample(letter.lowercaseChar(), ox, oy))
        while (samples.size > MAX_SAMPLES) samples.removeAt(0)
        rebuild()
        save(context)
        return true
    }

    /** All training swipes as JSON text (for backup / moving to another phone). */
    @Synchronized
    fun exportJson(): String {
        val root = org.json.JSONObject()
        root.put("format", "cleverkeys-swipe-training")
        root.put("version", 2)
        val arr = JSONArray()
        for (s in samples) arr.put(sampleJson(s))
        root.put("samples", arr)
        return root.toString()
    }

    /** Adds the swipes from exported JSON to the saved ones. Returns how many were added, or -1 if the text isn't valid. */
    @Synchronized
    fun importJson(context: Context, text: String): Int {
        return try {
            val obj = org.json.JSONObject(text.trim())
            // Version 1 data was measured against the old, slightly wrong key positions and would skew results.
            if (obj.optInt("version", 1) < 2) return -2
            val arr = obj.getJSONArray("samples")
            var added = 0
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                val c = a.getString(0).firstOrNull() ?: continue
                if (c !in 'a'..'z') continue
                samples.add(Sample(c, a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.optInt(3, 0) == 1))
                added++
            }
            while (samples.size > MAX_SAMPLES) samples.removeAt(0)
            rebuild()
            save(context)
            added
        } catch (e: Exception) {
            -1
        }
    }

    private fun save(context: Context) {
        val arr = JSONArray()
        for (s in samples) arr.put(sampleJson(s))
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SAMPLES, arr.toString()).apply()
    }

    /** Recompute the per-letter averages and the overall scatter. */
    private fun rebuild() {
        val byLetter = samples.groupBy { it.letter }
        val p = HashMap<Char, Profile>()
        var sumSq = 0f
        var cnt = 0
        for ((letter, list) in byLetter) {
            if (list.size < MIN_PER_LETTER) continue
            // A habit can move a key's end spot by at most ~a third of a key, so a few odd swipes can't drag it far.
            val mx = (list.sumOf { it.ox.toDouble() }.toFloat() / list.size).coerceIn(-MAX_HABIT_SHIFT_PX, MAX_HABIT_SHIFT_PX)
            val my = (list.sumOf { it.oy.toDouble() }.toFloat() / list.size).coerceIn(-MAX_HABIT_SHIFT_PX, MAX_HABIT_SHIFT_PX)
            p[letter] = Profile(mx, my, list.size)
            for (s in list) {
                val dx = s.ox - mx
                val dy = s.oy - my
                sumSq += dx * dx + dy * dy
                cnt++
            }
        }
        profiles = p
        // Per-axis scatter, clamped to a sensible range.
        sigma = if (cnt > 0) sqrt(sumSq / (2f * cnt)).coerceIn(MIN_SIGMA_PX, MAX_SIGMA_PX) else MIN_SIGMA_PX
    }

    /** Letter of the key nearest to the first touch point, or null if that key isn't a letter. */
    private fun firstTouchLetter(input: SwipeInput, keys: Map<Char, PointF>): Char? {
        if (input.coordinates.isEmpty()) return null
        val p = input.coordinates[0]
        var best: Char? = null
        var bestD = Float.MAX_VALUE
        for ((c, pos) in keys) {
            val d = hypot(p.x - pos.x, p.y - pos.y)
            if (d < bestD) { bestD = d; best = c }
        }
        return best?.lowercaseChar()?.takeIf { it in 'a'..'z' }
    }

    /**
     * Letters the swipe may have started on: the nearest key, plus the second-nearest only when the
     * first touch sits right on the border between the two (so a clear start is still decisive).
     */
    private fun firstLetters(input: SwipeInput, keys: Map<Char, PointF>, keyW: Float, hx: Float, hy: Float, hlen: Float): List<Char> {
        if (input.coordinates.isEmpty()) return emptyList()
        val p = input.coordinates[0]
        // The key the view says was pressed is the start letter, full stop (you can see it lit up
        // and in the suggestion bar). Only trusted when it sits where the swipe really began.
        val dl = downLetter
        if (dl != null) {
            val kp = keys[dl]
            if (kp != null && hypot(p.x - kp.x, p.y - kp.y) <= 1.3f * keyW) return listOf(dl)
        }
        val ranked = keys.entries
            .filter { it.key.lowercaseChar() in 'a'..'z' }
            .map { Pair(it.key.lowercaseChar(), hypot(p.x - it.value.x, p.y - it.value.y)) }
            .sortedBy { it.second }
        if (ranked.isEmpty()) return emptyList()
        val out = arrayListOf(ranked[0].first)
        if (ranked.size > 1 && ranked[1].second - ranked[0].second < BORDER_BAND_KEYS * keyW) {
            val a = ranked[0].first
            val b = ranked[1].first
            val pa = keys[a]
            val pb = keys[b]
            if (hlen > 0f && pa != null && pb != null) {
                // Start on a border: the finger heads away from its start key towards the next letter,
                // so the key that lies in the direction of travel is the one it started on.
                val da = hx * (pa.x - p.x) + hy * (pa.y - p.y)
                val db = hx * (pb.x - p.x) + hy * (pb.y - p.y)
                return listOf(if (db > da) b else a)
            }
            out.add(b)
        }
        return out
    }

    private fun distToSegment(px: Float, py: Float, a: PointF, b: PointF): Float {
        val vx = b.x - a.x
        val vy = b.y - a.y
        val len2 = vx * vx + vy * vy
        val t = if (len2 <= 0f) 0f else (((px - a.x) * vx + (py - a.y) * vy) / len2).coerceIn(0f, 1f)
        return hypot(px - (a.x + vx * t), py - (a.y + vy * t))
    }

    /**
     * Ideal path of [word]: the key centres of its letters, shifted by this user's learned habit
     * for each letter (except the first, which is pressed deliberately). Null if not placeable.
     */
    private fun letterPoints(word: String, keys: Map<Char, PointF>): List<PointF>? {
        val letters = ArrayList<PointF>()
        var prev: Char? = null
        for (ch in word.lowercase()) {
            if (ch !in 'a'..'z') continue // apostrophes, hyphens etc. have no key on the swipe path
            if (ch == prev) continue
            val base = keys[ch] ?: return null
            val prof = profiles[ch]
            letters.add(if (prof != null && letters.isNotEmpty()) PointF(base.x + prof.mx, base.y + prof.my) else base)
            prev = ch
        }
        return if (letters.size >= 2) letters else null
    }

    private val pointsCache = HashMap<String, List<PointF>?>()
    private val resCache = HashMap<String, FloatArray?>()

    private fun ensureCache(keys: Map<Char, PointF>) {
        if (cacheKeys !== keys || cacheProfiles !== profiles || pointsCache.size > 20000) {
            pointsCache.clear()
            resCache.clear()
            cacheKeys = keys
            cacheProfiles = profiles
        }
    }

    private fun cachedPoints(w: String, keys: Map<Char, PointF>): List<PointF>? =
        if (pointsCache.containsKey(w)) pointsCache[w] else letterPoints(w, keys).also { pointsCache[w] = it }

    /**
     * Letter coverage: for each letter of the word, how far (in tolerances, squared and capped) the
     * trail comes to that letter at its closest; averaged over the letters. Zero means the trail
     * passes right through every letter.
     */
    private fun coverage(pts: List<PointF>, trail: FloatArray, tau: Float): Double {
        if (pts.isEmpty()) return 0.0
        val t2 = tau * tau
        val m = trail.size / 2
        var from = 0 // letters must be met in order along the trail
        var sum = 0.0
        for (p in pts) {
            var best = Float.MAX_VALUE
            var bestJ = from
            var j = from
            while (j < m) {
                val dx = trail[2 * j] - p.x
                val dy = trail[2 * j + 1] - p.y
                val d = dx * dx + dy * dy
                if (d < best) { best = d; bestJ = j }
                j++
            }
            sum += kotlin.math.min(best / t2, 9f).toDouble()
            from = bestJ
        }
        return sum / pts.size
    }

    /** Log-penalty for a word whose ideal path length does not suit the trail's length. */
    private fun lengthLog(idealLen: Float, trailLen: Float): Double {
        if (idealLen <= 0f || trailLen <= 0f) return 0.0
        val l = Math.log((idealLen / trailLen).toDouble())
        // Too short a word for a long trail is common (loops, wobble); too long a word is not.
        val w = if (l > 0) 2.0 else 0.6
        return -w * l * l
    }

    /** The one or two keys nearest where the swipe ended (allowing for this user's end habit). */
    private fun endLettersFor(end: PointF, keys: Map<Char, PointF>, keyW: Float, long: Boolean = false): List<Char> {
        val letters = keys.entries.filter { it.key in 'a'..'z' }
        if (letters.isEmpty()) return emptyList()
        val keyH = keyHeight(keys, keyW)
        // How far the finger is from a key's box (0 when inside it).
        fun boxDist(pos: PointF): Float {
            val dx = max(abs(end.x - pos.x) - keyW * 0.5f, 0f)
            val dy = max(abs(end.y - pos.y) - keyH * 0.5f, 0f)
            return hypot(dx, dy)
        }
        val out = LinkedHashSet<Char>()
        val why = StringBuilder()
        // 1) The key the finger ended inside is the last letter.
        letters.firstOrNull { boxDist(it.value) == 0f }?.let { out.add(it.key); why.append("${it.key}=in ") }
        // 2) A neighbour only when the finger ended right on the border with it.
        letters.filter { it.key !in out && boxDist(it.value) <= 0.10f * keyW }
            .sortedBy { boxDist(it.value) }.forEach { out.add(it.key); why.append("${it.key}=edge(${boxDist(it.value).toInt()}px) ") }
        // 3) Letters this user habitually lands near when finishing on them (learned in training).
        //    Only used when the finger did NOT end inside a key: being inside a key is decisive.
        val endedInside = out.isNotEmpty() && boxDist(letters.first { it.key == out.first() }.value) == 0f
        for ((c, pos) in letters) {
            if (endedInside) break
            val prof = profiles[c] ?: continue
            if (c in out) continue
            if (hypot(end.x - (pos.x + prof.mx), end.y - (pos.y + prof.my)) <= 0.30f * keyW) { out.add(c); why.append("$c=habit ") }
        }
        // 4) Long swipe that ended inside a key: the keys directly left and right of it are allowed too
        //    (scored with a penalty below), because long paths prove the word well and lifting a key early/late is common.
        if (long && endedInside) {
            val inKey = letters.first { it.key == out.first() }.value
            letters.filter { it.key !in out && abs(it.value.y - inKey.y) < keyH * 0.5f && abs(it.value.x - inKey.x) < keyW * 1.5f }
                .sortedBy { abs(it.value.x - end.x) }.forEach { out.add(it.key); why.append("${it.key}=long-neighbour ") }
        }
        if (out.isNotEmpty()) {
            val r = out.take(3)
            dbg("end(${end.x.toInt()},${end.y.toInt()}) -> ${r.joinToString("")}  [$why]")
            return r
        }
        // Ended in a gap or outside the keys: nearest two.
        val near = letters
            .map { Pair(it.key, hypot(end.x - it.value.x, end.y - it.value.y)) }
            .sortedBy { it.second }.take(2).map { it.first }
        dbg("end(${end.x.toInt()},${end.y.toInt()}) -> ${near.joinToString("")}  [gap: nearest two]")
        return near
    }

    /** 0 if the swipe ended inside the word's last key, a negative penalty if not. */
    private fun endBoxLog(w: String, end: PointF, keys: Map<Char, PointF>, keyW: Float, keyH: Float): Double {
        val letter = w.lastOrNull { it.lowercaseChar() in 'a'..'z' }?.lowercaseChar() ?: return 0.0
        val c = keys[letter] ?: return 0.0
        return if (abs(end.x - c.x) <= keyW * 0.5f && abs(end.y - c.y) <= keyH * 0.5f) 0.0 else -END_BOX_PENALTY
    }

    /** True if this is a long swipe and the word ends on a key beside (same row) the one the finger lifted on. */
    private fun softEnd(w: String, end: PointF, keys: Map<Char, PointF>, keyW: Float, keyH: Float, long: Boolean): Boolean {
        if (!long) return false
        val letter = w.lastOrNull { it.lowercaseChar() in 'a'..'z' }?.lowercaseChar() ?: return false
        val c = keys[letter] ?: return false
        return abs(end.y - c.y) < keyH * 0.5f && abs(end.x - c.x) <= keyW * 1.5f
    }

    private fun trailLength(input: SwipeInput): Float {
        var t = 0f
        for (k in 0 until input.coordinates.size - 1) {
            t += hypot(input.coordinates[k + 1].x - input.coordinates[k].x, input.coordinates[k + 1].y - input.coordinates[k].y)
        }
        return t
    }

    private fun keyHeight(keys: Map<Char, PointF>, keyW: Float): Float {
        val q = keys['q']
        val a = keys['a']
        return if (q != null && a != null) max(20f, abs(a.y - q.y)) else keyW * 1.1f
    }

    /** [count] points spaced evenly along the polyline, as x0,y0,x1,y1,... (null if it has no length). */
    private fun resample(pts: List<PointF>, count: Int): FloatArray? {
        if (pts.size < 2) return null
        var total = 0f
        for (k in 0 until pts.size - 1) total += hypot(pts[k + 1].x - pts[k].x, pts[k + 1].y - pts[k].y)
        if (total <= 0f) return null
        val out = FloatArray(count * 2)
        val step = total / (count - 1)
        var seg = 0
        var segStart = 0f
        var segLen = hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y)
        for (i in 0 until count) {
            val target = step * i
            while (seg < pts.size - 2 && target > segStart + segLen) {
                segStart += segLen
                seg++
                segLen = hypot(pts[seg + 1].x - pts[seg].x, pts[seg + 1].y - pts[seg].y)
            }
            val t = if (segLen <= 0f) 0f else ((target - segStart) / segLen).coerceIn(0f, 1f)
            out[2 * i] = pts[seg].x + (pts[seg + 1].x - pts[seg].x) * t
            out[2 * i + 1] = pts[seg].y + (pts[seg + 1].y - pts[seg].y) * t
        }
        return out
    }

    /**
     * Fast path (the way shape-writing keyboards work): compare the trail's shape with the ideal path of
     * the most common words that fit the start and end keys. Returns null unless one word is clearly best,
     * so the caller can fall back to the slower neural prediction.
     */
    @Synchronized
    fun fastPredict(
        input: SwipeInput,
        lookup: (Char, Char, Int) -> List<Pair<String, Float>>
    ): PredictionResult? {
        val keys = keyPositions
        val n = input.coordinates.size
        dbgReset()
        dbg("build $BUILD_TAG  keys=${keys?.size ?: 0} pts=$n enabled=$enabled fast=$fastMode prof=${profiles.size} sigma=${sigma.toInt()}")
        if (!enabled || !fastMode || keys == null || n < 4) { dbg("fast: off/too few points"); dbgPublish(); return null }
        val qp = keys['q']
        val wp = keys['w']
        val keyW = if (qp != null && wp != null) max(20f, abs(wp.x - qp.x)) else 100f
        val tau = max(PATH_TAU_KEYS * keyW, 0.7f * sigma)

        val trail = resample(input.coordinates, FAST_POINTS) ?: return null
        var trailLen = 0f
        for (k in 0 until n - 1) {
            trailLen += hypot(input.coordinates[k + 1].x - input.coordinates[k].x, input.coordinates[k + 1].y - input.coordinates[k].y)
        }
        if (trailLen < 1.2f * keyW) { dbg("fast: trail too short"); dbgPublish(); return null } // too short to judge: let the full method handle it

        var hx = 0f
        var hy = 0f
        var hlen = 0f
        val p0 = input.coordinates[0]
        for (k in 1 until n) {
            val dx = input.coordinates[k].x - p0.x
            val dy = input.coordinates[k].y - p0.y
            val d = hypot(dx, dy)
            if (d >= 0.5f * keyW) { hx = dx; hy = dy; hlen = d; break }
        }
        val firsts = firstLetters(input, keys, keyW, hx, hy, hlen)
        dbg("start(down=${downLetter ?: '-'}) -> ${firsts.joinToString("")}")
        if (firsts.isEmpty()) { dbgPublish(); return null }

        val end = input.coordinates[n - 1]
        val long = longSwipeLenient && trailLen >= LONG_SWIPE_KEYS * keyW
        if (long) dbg("long swipe: neighbour end keys allowed")
        val endLetters = endLettersFor(end, keys, keyW, long)
        if (endLetters.isEmpty()) { dbgPublish(); return null }
        val keyH = keyHeight(keys, keyW)

        ensureCache(keys)
        val names = ArrayList<String>()
        val logs = ArrayList<Double>()
        val fits = ArrayList<Double>()
        val seen = HashSet<String>()
        for (f in firsts) for (l in endLetters) {
            for ((w, freq) in lookup(f, l, FAST_LIMIT)) {
                if (!seen.add(w)) continue
                val pts = cachedPoints(w, keys) ?: continue
                val pl = polylineLength(pts)
                if (pl < 0.55f * trailLen || pl > 1.8f * trailLen) continue
                val ideal = (if (resCache.containsKey(w)) resCache[w] else resample(pts, FAST_POINTS).also { resCache[w] = it }) ?: continue
                var sum = 0f
                for (i in 0 until FAST_POINTS) {
                    sum += hypot(trail[2 * i] - ideal[2 * i], trail[2 * i + 1] - ideal[2 * i + 1])
                }
                val r = (sum / FAST_POINTS) / tau
                val letter = w.last()
                val centre = keys[letter]
                val prof = profiles[letter]
                var z = 2.0f
                if (centre != null && prof != null) {
                    val dx = (end.x - (centre.x + prof.mx)) / sigma
                    val dy = (end.y - (centre.y + prof.my)) / sigma
                    z = dx * dx + dy * dy
                }
                if (softEnd(w, end, keys, keyW, keyH, long)) z = min(z, 2.0f)
                val cover = coverage(pts, trail, tau)
                val lg = -FAST_SHAPE * r * r - COVER_STRENGTH * cover - STRENGTH * z +
                    lengthLog(pl, trailLen) + endBoxLog(w, end, keys, keyW, keyH) + FAST_FREQ * Math.log(0.05 + freq.coerceIn(0f, 1f).toDouble())
                names.add(w); logs.add(lg); fits.add(r.toDouble())
            }
        }
        if (names.size < 2) { dbg("fast: <2 candidates"); dbgPublish(); return null }
        val order = names.indices.sortedByDescending { logs[it] }
        val top = order[0]
        val margin = logs[top] - logs[order[1]]
        dbg("fast top: " + order.take(4).joinToString("  ") { "${names[it]}(${"%.1f".format(logs[it])})" } +
            "  margin=${"%.2f".format(margin)} fit=${"%.2f".format(fits[top])}")
        if (margin < FAST_MARGIN || fits[top] > FAST_MAX_FIT) { dbg("fast: not sure -> neural+rerank"); dbgPublish(); return null }
        dbg("fast: ANSWERED")
        dbgPublish()

        val take = order.take(MAX_RESULTS)
        return PredictionResult(
            take.map { names[it] },
            take.map { (1000.0 * Math.exp(logs[it] - logs[top])).toInt().coerceIn(1, 1000) }
        )
    }


    private var cacheKeys: Map<Char, PointF>? = null
    private var cacheProfiles: Map<Char, Profile>? = null

    private fun polylineLength(pts: List<PointF>): Float {
        var total = 0f
        for (k in 0 until pts.size - 1) total += hypot(pts[k + 1].x - pts[k].x, pts[k + 1].y - pts[k].y)
        return total
    }

    /** Average two-way distance (px) between the trail and an ideal path. */
    private fun mismatch(coords: List<PointF>, letters: List<PointF>): Float {
        val stride = max(1, coords.size / 40)

        // Trail -> path: how far the finger strayed from the word's path.
        var sumA = 0f
        var cntA = 0
        var i = 0
        while (i < coords.size) {
            val c = coords[i]
            var best = Float.MAX_VALUE
            for (k in 0 until letters.size - 1) best = min(best, distToSegment(c.x, c.y, letters[k], letters[k + 1]))
            sumA += best
            cntA++
            i += stride
        }

        // Path -> trail: whether the finger actually visited every part of the word's path.
        var sumB = 0f
        var cntB = 0
        for (k in 0 until letters.size - 1) {
            val a = letters[k]
            val b = letters[k + 1]
            val len = hypot(b.x - a.x, b.y - a.y)
            val steps = max(1, (len / 25f).toInt())
            for (st in 0..steps) {
                val t = st.toFloat() / steps
                val x = a.x + (b.x - a.x) * t
                val y = a.y + (b.y - a.y) * t
                var best = Float.MAX_VALUE
                var j = 0
                while (j < coords.size) {
                    best = min(best, hypot(coords[j].x - x, coords[j].y - y))
                    j += stride
                }
                sumB += best
                cntB++
            }
        }
        return (sumA / cntA + sumB / cntB) / 2f
    }

    /**
     * Candidate selection and ranking:
     * 1) First-letter rule: candidates must start with the key first touched (skipped if none would remain).
     * 2) Dictionary candidates: the most common words that start with that letter and end on a key near
     *    where the swipe ended are added, so the right word isn't missed just because the neural beam
     *    search didn't list it.
     * 3) Every candidate is scored on how well the trail fits its path, and how well the end point fits
     *    this user's habit for its last letter, and ranked by that together with the original score
     *    (model score for model words, commonness for dictionary words).
     * Returns the inputs unchanged when disabled or there is nothing to do.
     */
    /**
     * Last line of defence for the first-letter rule: whatever happened earlier, no suggestion
     * may start with a letter other than the key the swipe began on (unless nothing else is left).
     */
    fun enforceStart(input: SwipeInput, r: PredictionResult): PredictionResult {
        val keys = keyPositions ?: return r
        if (!enabled || input.coordinates.isEmpty() || r.words.isEmpty() || r.words.size != r.scores.size) return r
        val qp = keys['q']
        val wp = keys['w']
        val keyW = if (qp != null && wp != null) max(20f, abs(wp.x - qp.x)) else 100f
        val firsts = firstLetters(input, keys, keyW, 0f, 0f, 0f)
        if (firsts.isEmpty()) return r
        val idx = r.words.indices.filter { (r.words[it].firstOrNull()?.lowercaseChar() ?: ' ') in firsts }
        if (idx.isEmpty() || idx.size == r.words.size) return r
        return PredictionResult(idx.map { r.words[it] }, idx.map { r.scores[it] })
    }

    @Synchronized
    fun rerank(
        input: SwipeInput,
        words: List<String>,
        scores: List<Int>,
        lookup: ((Char, Char, Int) -> List<Pair<String, Float>>)? = null
    ): PredictionResult {
        val keys = keyPositions
        val n = input.coordinates.size
        dbg("rerank: model=" + words.take(5).joinToString(","))
        if (!enabled || keys == null || words.size != scores.size || n < 2) {
            dbgPublish()
            return PredictionResult(words, scores)
        }

        val qp = keys['q']
        val wp = keys['w']
        val keyW = if (qp != null && wp != null) max(20f, abs(wp.x - qp.x)) else 100f
        val end = input.coordinates[n - 1]
        // Tolerance: never tighter than 0.4 of a key, and about this user's normal scatter.
        val tau = max(PATH_TAU_KEYS * keyW, 0.7f * sigma)

        // The key(s) the swipe started on decide the first letter. Model words that start
        // with anything else are dropped, even if that leaves none (the dictionary fills in).
        // Which way the trail first heads (over about half a key).
        var hx = 0f
        var hy = 0f
        var hlen = 0f
        val p0 = input.coordinates[0]
        for (k in 1 until n) {
            val dx = input.coordinates[k].x - p0.x
            val dy = input.coordinates[k].y - p0.y
            val d = hypot(dx, dy)
            if (d >= 0.5f * keyW) { hx = dx; hy = dy; hlen = d; break }
        }
        val firsts = firstLetters(input, keys, keyW, hx, hy, hlen)
        dbg("start(down=${downLetter ?: '-'}) -> ${firsts.joinToString("")}")
        var w0: List<String> = words
        var s0: List<Int> = scores
        if (firsts.isNotEmpty()) {
            val idx = words.indices.filter { (words[it].firstOrNull()?.lowercaseChar() ?: ' ') in firsts }
            if (idx.isNotEmpty() || lookup != null) {
                w0 = idx.map { words[it] }
                s0 = idx.map { scores[it] }
            }
        }

        // The key(s) the swipe ended on decide the last letter, the same way: model words that
        // end elsewhere are dropped (the dictionary supplies words for the right ending).
        val long = longSwipeLenient && trailLength(input) >= LONG_SWIPE_KEYS * keyW
        val endLetters = endLettersFor(end, keys, keyW, long)
        val keyH = keyHeight(keys, keyW)
        if (lookup != null && endLetters.isNotEmpty()) {
            val keep = w0.indices.filter {
                val l = w0[it].lastOrNull { c -> c.lowercaseChar() in 'a'..'z' }?.lowercaseChar()
                l != null && l in endLetters
            }
            w0 = keep.map { w0[it] }
            s0 = keep.map { s0[it] }
        }

        val origTop = ((scores.maxOrNull() ?: 1000)).coerceAtLeast(1)

        // Dictionary candidates for the key(s) nearest the end point, with how common each word is.
        val dictList = ArrayList<Pair<String, Float>>()
        val freqOf = HashMap<String, Float>()
        if (lookup != null && firsts.isNotEmpty()) {
            for (letter in endLetters) {
                for (f in firsts) {
                    for ((word, freq) in lookup(f, letter, DICT_LIMIT)) {
                        if (freqOf.putIfAbsent(word, freq) == null) dictList.add(Pair(word, freq))
                    }
                }
            }
        }

        // Pool of candidates: (word, base score, comes from the dictionary lookup).
        // The neural model can be very over-confident about one word, so its scores are softened
        // (square root), and a word the dictionary knows is never rated below what its commonness
        // alone would give it. The trail evidence below then has a fair say.
        val poolWords = ArrayList<String>(w0.size + 64)
        val poolBase = ArrayList<Double>(w0.size + 64)
        val poolFromDict = ArrayList<Boolean>(w0.size + 64)
        val seen = HashSet<String>()
        for (i in w0.indices) {
            if (seen.add(w0[i].lowercase())) {
                val soft = origTop * Math.sqrt((s0[i].toDouble() / origTop).coerceIn(0.0, 1.0))
                val fq = freqOf[w0[i].lowercase()]
                val floor = if (fq != null) origTop * DICT_FLOOR * (0.35 + 0.65 * fq.coerceIn(0f, 1f)) else 0.0
                poolWords.add(w0[i]); poolBase.add(max(soft, floor)); poolFromDict.add(false)
            }
        }
        for ((word, freq) in dictList) {
            if (seen.add(word)) {
                poolWords.add(word)
                poolBase.add(origTop * DICT_FLOOR * (0.35 + 0.65 * freq.coerceIn(0f, 1f)))
                poolFromDict.add(true)
            }
        }
        if (poolWords.isEmpty()) return PredictionResult(words, scores)

        // Cheap pre-filter for dictionary words: their path must be a sensible length for this swipe.
        var trailLen = 0f
        for (k in 0 until n - 1) {
            trailLen += hypot(input.coordinates[k + 1].x - input.coordinates[k].x, input.coordinates[k + 1].y - input.coordinates[k].y)
        }

        val adjusted = ArrayList<Pair<String, Double>>(poolWords.size)
        // Ideal paths are cached: they only change when the layout or your training changes.
        ensureCache(keys)
        val trailRs = resample(input.coordinates, FAST_POINTS)
        val t0 = System.nanoTime()
        for (i in poolWords.indices) {
            // Model words are always scored; dictionary words (most common first) stop at the time budget.
            if (poolFromDict[i] && System.nanoTime() - t0 > BUDGET_NS) break
            val w = poolWords[i]
            val pts = if (pointsCache.containsKey(w)) pointsCache[w] else letterPoints(w, keys).also { pointsCache[w] = it }
            if (poolFromDict[i]) {
                if (pts == null) continue
                val pl = polylineLength(pts)
                if (pl < 0.45f * trailLen || pl > 2.2f * trailLen) continue
            }
            var factor = 1.0

            // Learned end-of-swipe habit for the word's last letter.
            if (profiles.isNotEmpty()) {
                val letter = w.lastOrNull { it.lowercaseChar() in 'a'..'z' }?.lowercaseChar()
                val centre = if (letter != null) keys[letter] else null
                val prof = if (letter != null) profiles[letter] else null
                var z = if (centre != null && prof != null) {
                    val ex = centre.x + prof.mx
                    val ey = centre.y + prof.my
                    val dx = (end.x - ex) / sigma
                    val dy = (end.y - ey) / sigma
                    dx * dx + dy * dy
                } else {
                    2.0f // no information about this letter: treated as an average-quality fit
                }
                if (softEnd(w, end, keys, keyW, keyH, long)) z = min(z, 2.0f)
                factor *= exp(-STRENGTH * z)
            }

            // Does the trail follow this word's path (letters it never needs are a penalty).
            if (pts != null) {
                val r = mismatch(input.coordinates, pts) / tau
                factor *= exp(-PATH_STRENGTH * r * r)
                if (trailRs != null) factor *= exp(-COVER_STRENGTH * coverage(pts, trailRs, tau))
                factor *= exp(lengthLog(polylineLength(pts), trailLen))
                if (hlen > 0f) {
                    val vx = pts[1].x - pts[0].x
                    val vy = pts[1].y - pts[0].y
                    val vlen = hypot(vx, vy)
                    if (vlen > 0f) {
                        val cosA = (hx * vx + hy * vy) / (hlen * vlen)
                        factor *= exp(-HEAD_STRENGTH * (1f - cosA))
                    }
                }
            }

            factor *= exp(endBoxLog(w, end, keys, keyW, keyH))
            adjusted.add(Pair(w, poolBase[i] * factor))
        }
        if (adjusted.isEmpty()) { dbg("rerank: nothing scored"); dbgPublish(); return PredictionResult(words, scores) }
        val sorted = adjusted.sortedByDescending { it.second }.take(MAX_RESULTS)
        dbg("rerank top: " + sorted.take(5).joinToString("  ") { "${it.first}(${it.second.toInt()})" })
        dbgPublish()

        // Keep the best candidate's score where it was, so confidence thresholds elsewhere behave as before.
        val newTop = sorted.first().second
        val scale = if (newTop > 0.0) origTop / newTop else 1.0
        return PredictionResult(
            sorted.map { it.first },
            sorted.map { (it.second * scale).toInt().coerceIn(0, 1000) }
        )
    }
}
