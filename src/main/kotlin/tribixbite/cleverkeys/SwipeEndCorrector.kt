package tribixbite.cleverkeys

import android.content.Context
import android.graphics.PointF
import org.json.JSONArray
import kotlin.math.exp
import kotlin.math.hypot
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

    /**
     * Re-rank the candidate words using this user's end-point habits.
     * Returns the inputs unchanged when disabled, when there is no data, or with a single candidate.
     */
    @Synchronized
    fun rerank(input: SwipeInput, words: List<String>, scores: List<Int>): PredictionResult {
        val keys = keyPositions
        val n = input.coordinates.size
        if (!enabled || keys == null || profiles.isEmpty() || words.size < 2 ||
            words.size != scores.size || n < 2) {
            return PredictionResult(words, scores)
        }
        val end = input.coordinates[n - 1]

        val adjusted = ArrayList<Pair<String, Int>>(words.size)
        for (i in words.indices) {
            val w = words[i]
            val letter = w.lastOrNull()?.lowercaseChar()
            val centre = if (letter != null) keys[letter] else null
            val prof = if (letter != null) profiles[letter] else null
            val z = if (centre != null && prof != null) {
                // Where this user usually ends when aiming at this letter.
                val ex = centre.x + prof.mx
                val ey = centre.y + prof.my
                val dx = (end.x - ex) / sigma
                val dy = (end.y - ey) / sigma
                dx * dx + dy * dy
            } else {
                2.0f // no information about this letter: treated as an average-quality fit
            }
            val factor = exp(-STRENGTH * z)
            adjusted.add(Pair(w, (scores[i] * factor).toInt()))
        }
        val sorted = adjusted.sortedByDescending { it.second }
        return PredictionResult(sorted.map { it.first }, sorted.map { it.second })
    }
}
