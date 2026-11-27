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
     * Average two-way distance (px) between the trail and the ideal path of [word] (the line through
     * its letters' key centres). Null if the word can't be placed on the keyboard.
     */
    private fun pathMismatch(coords: List<PointF>, word: String, keys: Map<Char, PointF>): Float? {
        val letters = ArrayList<PointF>()
        var prev: Char? = null
        for (ch in word.lowercase()) {
            if (ch !in 'a'..'z') continue // apostrophes, hyphens etc. have no key on the swipe path
            if (ch == prev) continue
            val base = keys[ch] ?: return null
            // Use where THIS user usually goes for the letter (learned habit), except the first
            // letter, which is pressed deliberately.
            val prof = profiles[ch]
            letters.add(if (prof != null && letters.isNotEmpty()) PointF(base.x + prof.mx, base.y + prof.my) else base)
            prev = ch
        }
        if (letters.size < 2 || coords.isEmpty()) return null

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
     * 1) First-letter rule: candidates must start with the letter of the key first touched
     *    (skipped if that would leave no candidates).
     * 2) Re-rank the remaining candidates using this user's end-point habits.
     * Returns the inputs unchanged when disabled or there is nothing to do.
     */
    @Synchronized
    fun rerank(input: SwipeInput, words: List<String>, scores: List<Int>): PredictionResult {
        val keys = keyPositions
        val n = input.coordinates.size
        if (!enabled || keys == null || words.isEmpty() || words.size != scores.size || n < 2) {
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
        if (w0.size < 2) return PredictionResult(w0, s0)

        val end = input.coordinates[n - 1]
        val qp = keys['q']
        val wp = keys['w']
        val keyW = if (qp != null && wp != null) max(20f, abs(wp.x - qp.x)) else 100f
        // Tolerance: at least half a key, and never tighter than this user's normal scatter.
        val tau = max(PATH_TAU_KEYS * keyW, sigma)

        val adjusted = ArrayList<Pair<String, Double>>(w0.size)
        for (i in w0.indices) {
            val w = w0[i]
            var factor = 1.0

            // 1) Learned end-of-swipe habit for the word's last letter.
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

            // 2) Does the trail follow this word's path (letters it never needs are a penalty).
            val mis = pathMismatch(input.coordinates, w, keys)
            if (mis != null) {
                val r = mis / tau
                factor *= exp(-PATH_STRENGTH * r * r)
            }

            adjusted.add(Pair(w, s0[i] * factor))
        }
        val sorted = adjusted.sortedByDescending { it.second }

        // Keep the best candidate's score where it was, so confidence thresholds elsewhere behave as before.
        val origTop = s0.maxOrNull() ?: 0
        val newTop = sorted.first().second
        val scale = if (newTop > 0.0) origTop / newTop else 1.0
        return PredictionResult(
            sorted.map { it.first },
            sorted.map { (it.second * scale).toInt().coerceIn(0, 1000) }
        )
    }
}
