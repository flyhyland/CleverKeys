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
    private const val KEY_SAMPLES = "samples_v2"
    private const val KEY_ENABLED = "enabled"
    private const val MAX_SAMPLES = 1500
    private const val MAX_RECORD_DIST_PX = 220f
    private const val MIN_PER_LETTER = 3
    private const val MIN_SIGMA_PX = 30f
    private const val MAX_SIGMA_PX = 120f
    /** How strongly a poor fit lowers a candidate (higher = stronger). */
    private const val STRENGTH = 0.25
    /** How strongly a candidate is lowered when its ideal path doesn't match the trail. */
    private const val PATH_STRENGTH = 0.6
    /** Path mismatch (as a fraction of a key width) at which the penalty starts to bite. */
    private const val PATH_TAU_KEYS = 0.5f
    /** How many of the most common dictionary words per (first, last) letter pair are considered. */
    private const val DICT_LIMIT = 500
    /** Base score of a dictionary-only candidate relative to the model's best score. */
    private const val DICT_FLOOR = 0.35
    private const val MAX_RESULTS = 10

    /** One training swipe: aimed letter and end point relative to that key's centre. */
    private class Sample(val letter: Char, val ox: Float, val oy: Float)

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
    @Volatile @JvmField var keepTrail: Boolean = false
    @Volatile @JvmField var lastTrail: List<PointF>? = null
    @Volatile @JvmField var onTrail: (() -> Unit)? = null

    /** Called by the engine with every swipe; stores a copy of the trail when "keep trail" is on. */
    fun showTrail(input: SwipeInput) {
        if (!keepTrail) return
        lastTrail = ArrayList(input.coordinates)
        onTrail?.invoke()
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
            val json = prefs.getString(KEY_SAMPLES, null) ?: return
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                samples.add(Sample(a.getString(0)[0], a.getDouble(1).toFloat(), a.getDouble(2).toFloat()))
            }
            rebuild()
        } catch (e: Exception) {
            samples.clear()
            rebuild()
        }
    }

    @Synchronized
    fun count(): Int = samples.size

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

    private fun save(context: Context) {
        val arr = JSONArray()
        for (s in samples) {
            arr.put(JSONArray().put(s.letter.toString()).put(s.ox.toDouble()).put(s.oy.toDouble()))
        }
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
            val mx = list.sumOf { it.ox.toDouble() }.toFloat() / list.size
            val my = list.sumOf { it.oy.toDouble() }.toFloat() / list.size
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
    @Synchronized
    fun rerank(
        input: SwipeInput,
        words: List<String>,
        scores: List<Int>,
        lookup: ((Char, Char, Int) -> List<Pair<String, Float>>)? = null
    ): PredictionResult {
        val keys = keyPositions
        val n = input.coordinates.size
        if (!enabled || keys == null || words.size != scores.size || n < 2) {
            return PredictionResult(words, scores)
        }

        var w0: List<String> = words
        var s0: List<Int> = scores
        val first = firstTouchLetter(input, keys)
        if (first != null) {
            val idx = words.indices.filter { words[it].firstOrNull()?.lowercaseChar() == first }
            if (idx.isNotEmpty() && idx.size < words.size) {
                w0 = idx.map { words[it] }
                s0 = idx.map { scores[it] }
            }
        }

        val end = input.coordinates[n - 1]
        val qp = keys['q']
        val wp = keys['w']
        val keyW = if (qp != null && wp != null) max(20f, abs(wp.x - qp.x)) else 100f
        // Tolerance: at least half a key, and never tighter than this user's normal scatter.
        val tau = max(PATH_TAU_KEYS * keyW, sigma)
        val origTop = (s0.maxOrNull() ?: 1000).coerceAtLeast(1)

        // Pool of candidates: (word, base score, comes from the dictionary lookup).
        val poolWords = ArrayList<String>(w0.size + 64)
        val poolBase = ArrayList<Double>(w0.size + 64)
        val poolFromDict = ArrayList<Boolean>(w0.size + 64)
        val seen = HashSet<String>()
        for (i in w0.indices) {
            if (seen.add(w0[i].lowercase())) {
                poolWords.add(w0[i]); poolBase.add(s0[i].toDouble()); poolFromDict.add(false)
            }
        }

        // 2) Dictionary candidates for the key(s) nearest the end point.
        if (lookup != null && first != null) {
            val ranked = keys.entries
                .filter { it.key in 'a'..'z' }
                .map { (c, pos) ->
                    val prof = profiles[c]
                    val ex = pos.x + (prof?.mx ?: 0f)
                    val ey = pos.y + (prof?.my ?: 0f)
                    Pair(c, hypot(end.x - ex, end.y - ey))
                }
                .sortedBy { it.second }
            if (ranked.isNotEmpty()) {
                val bestD = ranked[0].second
                val endLetters = ranked.filter { it.second <= keyW * 1.1f && it.second <= bestD + keyW * 0.6f }
                    .take(2).map { it.first }
                for (letter in endLetters) {
                    for ((word, freq) in lookup(first, letter, DICT_LIMIT)) {
                        if (seen.add(word)) {
                            poolWords.add(word)
                            poolBase.add(origTop * DICT_FLOOR * (0.5 + 0.5 * freq.coerceIn(0f, 1f)))
                            poolFromDict.add(true)
                        }
                    }
                }
            }
        }
        if (poolWords.isEmpty()) return PredictionResult(w0, s0)

        // Cheap pre-filter for dictionary words: their path must be a sensible length for this swipe.
        var trailLen = 0f
        for (k in 0 until n - 1) {
            trailLen += hypot(input.coordinates[k + 1].x - input.coordinates[k].x, input.coordinates[k + 1].y - input.coordinates[k].y)
        }

        val adjusted = ArrayList<Pair<String, Double>>(poolWords.size)
        for (i in poolWords.indices) {
            val w = poolWords[i]
            val pts = letterPoints(w, keys)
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
                val z = if (centre != null && prof != null) {
                    val ex = centre.x + prof.mx
                    val ey = centre.y + prof.my
                    val dx = (end.x - ex) / sigma
                    val dy = (end.y - ey) / sigma
                    dx * dx + dy * dy
                } else {
                    2.0f // no information about this letter: treated as an average-quality fit
                }
                factor *= exp(-STRENGTH * z)
            }

            // Does the trail follow this word's path (letters it never needs are a penalty).
            if (pts != null) {
                val r = mismatch(input.coordinates, pts) / tau
                factor *= exp(-PATH_STRENGTH * r * r)
            }

            adjusted.add(Pair(w, poolBase[i] * factor))
        }
        if (adjusted.isEmpty()) return PredictionResult(w0, s0)
        val sorted = adjusted.sortedByDescending { it.second }.take(MAX_RESULTS)

        // Keep the best candidate's score where it was, so confidence thresholds elsewhere behave as before.
        val newTop = sorted.first().second
        val scale = if (newTop > 0.0) origTop / newTop else 1.0
        return PredictionResult(
            sorted.map { it.first },
            sorted.map { (it.second * scale).toInt().coerceIn(0, 1000) }
        )
    }
}
