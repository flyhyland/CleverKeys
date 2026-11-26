package tribixbite.cleverkeys

import android.content.Context
import android.graphics.PointF
import org.json.JSONArray
import kotlin.math.hypot
import kotlin.math.max

/**
 * Personal swipe end-point correction.
 *
 * Training: the user swipes known words. For each swipe we store where the trail ended and how far
 * that was from the centre of the intended last key (as the neural model will see it).
 * Use: on a normal swipe, we look up saved samples that ended near this swipe's end point, average
 * their offsets, and shift the end part of the trail by that amount before prediction.
 *
 * Data accumulates; it is only removed by [clear].
 */
object SwipeEndCorrector {
    private const val PREFS = "swipe_end_corrector"
    private const val KEY_SAMPLES = "samples"
    private const val KEY_ENABLED = "enabled"
    private const val MAX_SAMPLES = 800
    private const val MAX_LOOKUP_DIST_PX = 160f
    private const val MAX_RECORD_OFFSET_PX = 160f
    private const val NEAREST_K = 8
    private const val MIN_SAMPLES = 3

    private class Sample(val ex: Float, val ey: Float, val dx: Float, val dy: Float)

    private val samples = ArrayList<Sample>()
    private var loaded = false

    /** Set by the neural engine whenever the keyboard layout is (re)measured. */
    @Volatile @JvmField var keyPositions: Map<Char, PointF>? = null
    /** Touch Y offset (pixels) that the engine adds to every point before prediction. */
    @Volatile @JvmField var touchYOffset: Float = 0f
    /** Called with the raw swipe each time a swipe is predicted (used by the training screen). */
    @Volatile @JvmField var listener: ((SwipeInput) -> Unit)? = null
    @Volatile @JvmField var enabled: Boolean = true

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
                samples.add(Sample(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(),
                    a.getDouble(2).toFloat(), a.getDouble(3).toFloat()))
            }
        } catch (e: Exception) {
            samples.clear()
        }
    }

    @Synchronized
    fun count(): Int = samples.size

    /** Mean offset (dx, dy) and mean miss distance, in pixels, over all saved swipes; null if none. */
    @Synchronized
    fun stats(): FloatArray? {
        if (samples.isEmpty()) return null
        var sx = 0f; var sy = 0f; var sd = 0f
        for (s in samples) { sx += s.dx; sy += s.dy; sd += hypot(s.dx, s.dy) }
        val n = samples.size.toFloat()
        return floatArrayOf(sx / n, sy / n, sd / n)
    }

    /** Offset (dx, dy) of the most recently recorded swipe. */
    @Volatile @JvmField var lastOffsetX = 0f
    @Volatile @JvmField var lastOffsetY = 0f

    @Synchronized
    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
    }

    @Synchronized
    fun clear(context: Context) {
        samples.clear()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_SAMPLES).apply()
    }

    /**
     * Record one training swipe. [input] is the raw swipe, [target] the centre of the key the user
     * was asked to finish on. Returns false if the swipe was too far off to be useful.
     */
    @Synchronized
    fun record(context: Context, input: SwipeInput, target: PointF): Boolean {
        val n = input.coordinates.size
        if (n < 2) return false
        val end = input.coordinates[n - 1]
        // The engine adds touchYOffset to Y later, so the correction must account for it.
        val dx = target.x - end.x
        val dy = target.y - (end.y + touchYOffset)
        if (hypot(dx, dy) > MAX_RECORD_OFFSET_PX) return false
        lastOffsetX = dx
        lastOffsetY = dy
        samples.add(Sample(end.x, end.y, dx, dy))
        while (samples.size > MAX_SAMPLES) samples.removeAt(0)
        save(context)
        return true
    }

    private fun save(context: Context) {
        val arr = JSONArray()
        for (s in samples) {
            arr.put(JSONArray().put(s.ex.toDouble()).put(s.ey.toDouble()).put(s.dx.toDouble()).put(s.dy.toDouble()))
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SAMPLES, arr.toString()).apply()
    }

    /** Returns a swipe whose end section is shifted by the learned offset, or [input] unchanged. */
    @Synchronized
    fun correct(input: SwipeInput): SwipeInput {
        if (!enabled || samples.size < MIN_SAMPLES) return input
        val n = input.coordinates.size
        if (n < 4) return input
        val end = input.coordinates[n - 1]

        // Nearest saved samples by end position.
        val near = samples
            .map { s -> Pair(s, hypot(s.ex - end.x, s.ey - end.y)) }
            .filter { it.second <= MAX_LOOKUP_DIST_PX }
            .sortedBy { it.second }
            .take(NEAREST_K)
        if (near.size < MIN_SAMPLES) return input

        var wSum = 0f
        var dx = 0f
        var dy = 0f
        for ((s, d) in near) {
            val w = 1f / (d + 20f)
            wSum += w
            dx += s.dx * w
            dy += s.dy * w
        }
        dx /= wSum
        dy /= wSum

        // Shift only the final part of the trail, ramping up towards the end.
        val span = max(3, n / 5)
        val from = n - span
        val shifted = ArrayList<PointF>(n)
        for (i in 0 until n) {
            val p = input.coordinates[i]
            if (i < from) {
                shifted.add(p)
            } else {
                val w = (i - from + 1).toFloat() / span
                shifted.add(PointF(p.x + dx * w, p.y + dy * w))
            }
        }
        return SwipeInput(shifted, input.timestamps, input.touchedKeys)
    }
}
