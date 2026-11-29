package tribixbite.cleverkeys

/**
 * Remembers recent autocorrections (what you typed -> what it became) until the keyboard closes,
 * so pressing backspace right after a corrected word turns it back into what you typed, even if
 * you've typed or deleted a bit further since. Matching is by the text just before the cursor,
 * so it only fires at the exact spot where the correction was made.
 */
object AutocorrectHistory {
    private class Fix(
        val original: String,
        val corrected: String,
        val suffix: String,
        val tail: String
    )

    private val fixes = ArrayList<Fix>()

    /** Call right after a correction was committed; [textBeforeCursor] is read after the commit. */
    @JvmStatic
    fun record(original: String, corrected: String, suffix: String, textBeforeCursor: CharSequence?) {
        val t = textBeforeCursor?.toString() ?: return
        if (t.isEmpty()) return
        fixes.add(Fix(original, corrected, suffix, t.takeLast(80)))
        if (fixes.size > 30) fixes.removeAt(0)
    }

    @JvmStatic
    fun clear() {
        fixes.clear()
    }

    /**
     * If the cursor is exactly after a remembered correction, returns
     * (characters to delete, text to put back) and forgets that correction and any later ones.
     */
    @JvmStatic
    fun takeRevertFor(textBeforeCursor: CharSequence): Pair<Int, String>? {
        val t = textBeforeCursor.toString()
        for (i in fixes.indices.reversed()) {
            val f = fixes[i]
            if (t.length >= f.tail.length && t.takeLast(f.tail.length) == f.tail) {
                while (fixes.size > i) fixes.removeAt(fixes.size - 1)
                return Pair(f.corrected.length + f.suffix.length, f.original + f.suffix)
            }
        }
        return null
    }
}
