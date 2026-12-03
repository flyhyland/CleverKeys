package tribixbite.cleverkeys

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Swipe training screen: shows a word, the user swipes it on the CleverKeys keyboard, and the
 * distance between where the swipe ended and the centre of the word's last key is saved
 * (see [SwipeEndCorrector]). Separate from the built-in calibration; it only touches its own data.
 */
class SwipeEndTrainingActivity : Activity() {

    // At least two words ending in each letter (q has one).
    private val allWords = listOf(
        "data", "idea", "web", "club", "music", "topic", "good", "world", "have", "time",
        "off", "chief", "thing", "going", "with", "much", "taxi", "ski", "raj", "haj",
        "back", "work", "all", "well", "from", "them", "when", "then", "also", "video",
        "help", "stop", "iraq", "for", "year", "this", "was", "that", "but", "you",
        "menu", "dev", "rev", "now", "how", "box", "six", "very", "only", "quiz", "buzz"
    )

    private lateinit var wordView: TextView
    private lateinit var statusView: TextView
    private lateinit var input: EditText
    private var queue = ArrayList<String>()
    private var pass = 1
    private var current = ""
    private var savedThisSession = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SwipeEndCorrector.load(this)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "Swipe the word below on the CleverKeys keyboard. Swipe it the way you normally would."
            textSize = 16f
        })

        wordView = TextView(this).apply {
            textSize = 40f
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        root.addView(wordView)

        input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            hint = "Swipe here"
        }
        root.addView(input)

        statusView = TextView(this).apply { textSize = 14f; setPadding(0, pad, 0, pad) }
        root.addView(statusView)

        root.addView(Button(this).apply {
            text = "Skip this word"
            setOnClickListener { nextWord() }
        })

        root.addView(Switch(this).apply {
            text = "Use my correction when typing"
            isChecked = SwipeEndCorrector.enabled
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setEnabled(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "Fast mode: answer straight away when sure, skipping the slow step"
            isChecked = SwipeEndCorrector.fastMode
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setFastMode(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "Keep the swipe trail on screen until I touch the keyboard again"
            isChecked = SwipeEndCorrector.keepTrail
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setKeepTrail(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "After an autocorrect, backspace puts back what I typed (off: it only deletes a character, and what I typed shows highlighted in the suggestion bar to tap)"
            isChecked = SwipeEndCorrector.backspaceRevert
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setBackspaceRevert(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "After I type an opening ' or \" and paste, close the quote after the pasted text"
            isChecked = SwipeEndCorrector.closeQuoteOnPaste
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setCloseQuoteOnPaste(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "Backspace straight after a paste removes the whole paste"
            isChecked = SwipeEndCorrector.backspaceUndoPaste
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setBackspaceUndoPaste(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(TextView(this).apply { text = "Learning from what you type (no training needed)" })
        root.addView(android.widget.RadioGroup(this).apply {
            val labels = listOf("Off", "Learn until each letter has 60 swipes, then stop (default)", "Keep adapting (replace the oldest)")
            labels.forEachIndexed { i, l ->
                addView(android.widget.RadioButton(this@SwipeEndTrainingActivity).apply { text = l; id = 7000 + i })
            }
            check(7000 + SwipeEndCorrector.learnMode.coerceIn(0, 2))
            setOnCheckedChangeListener { _, id -> SwipeEndCorrector.setLearnMode(this@SwipeEndTrainingActivity, id - 7000) }
        })

        root.addView(Switch(this).apply {
            text = "Swipe trail fades from blue (start) to purple (end)"
            isChecked = SwipeEndCorrector.gradientTrail
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setGradientTrail(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(TextView(this).apply {
            text = "\nMY KEYBOARD SHAPE"
            textSize = 16f
        })
        val layoutStatus = TextView(this)
        fun refreshLayoutStatus() {
            layoutStatus.text = "Letters with enough taps: ${AdaptiveLayout.lettersReady()} of 26 " +
                "(needs ${AdaptiveLayout.MIN_TAPS} each). Taps saved: ${AdaptiveLayout.totalTaps()}." +
                (if (AdaptiveLayout.hasSnapshot()) "\nA layout has been built." else "\nNo layout built yet.")
        }
        refreshLayoutStatus()
        root.addView(layoutStatus)
        root.addView(Switch(this).apply {
            text = "Learn where I press the letter keys"
            isChecked = AdaptiveLayout.learnTaps
            setOnCheckedChangeListener { _, on -> AdaptiveLayout.setLearnTaps(this@SwipeEndTrainingActivity, on) }
        })
        root.addView(Button(this).apply {
            text = "Build my layout from my taps"
            setOnClickListener {
                val msg = AdaptiveLayout.buildSnapshot(this@SwipeEndTrainingActivity) ?: "Not enough taps yet."
                refreshLayoutStatus()
                android.app.AlertDialog.Builder(this@SwipeEndTrainingActivity)
                    .setTitle("My layout").setMessage(msg).setPositiveButton("OK", null).show()
            }
        })
        root.addView(Button(this).apply {
            text = "Export my layout and taps (share / save)"
            setOnClickListener {
                val json = AdaptiveLayout.exportJson()
                if (json == null) {
                    Toast.makeText(this@SwipeEndTrainingActivity, "Nothing saved yet", Toast.LENGTH_SHORT).show()
                } else {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_SUBJECT, "My keyboard layout")
                        putExtra(android.content.Intent.EXTRA_TEXT, json)
                    }
                    startActivity(android.content.Intent.createChooser(send, "Export my keyboard layout"))
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Copy my layout and taps to clipboard"
            setOnClickListener {
                val json = AdaptiveLayout.exportJson()
                if (json == null) {
                    Toast.makeText(this@SwipeEndTrainingActivity, "Nothing saved yet", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("keyboard layout", json))
                    Toast.makeText(this@SwipeEndTrainingActivity, "Copied", Toast.LENGTH_SHORT).show()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Import my layout and taps from clipboard (replaces what's saved)"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@SwipeEndTrainingActivity)?.toString() ?: ""
                val n = AdaptiveLayout.importJson(this@SwipeEndTrainingActivity, t)
                refreshLayoutStatus()
                Toast.makeText(this@SwipeEndTrainingActivity,
                    if (n < 0) "Clipboard doesn't hold an exported layout" else "Restored ($n letters in the layout)", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(Switch(this).apply {
            text = "Use my layout (switch back any time)"
            isChecked = AdaptiveLayout.useLayout
            setOnCheckedChangeListener { _, on ->
                if (on && !AdaptiveLayout.hasSnapshot()) {
                    isChecked = false
                    Toast.makeText(this@SwipeEndTrainingActivity, "Build a layout first", Toast.LENGTH_SHORT).show()
                } else AdaptiveLayout.setUseLayout(this@SwipeEndTrainingActivity, on)
            }
        })
        root.addView(Button(this).apply {
            text = "Delete my tap data and layout"
            setOnClickListener {
                AdaptiveLayout.clearSnapshot(this@SwipeEndTrainingActivity)
                AdaptiveLayout.clearTaps(this@SwipeEndTrainingActivity)
                refreshLayoutStatus()
                Toast.makeText(this@SwipeEndTrainingActivity, "Deleted", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Switch(this).apply {
            text = "Long swipes: allow a word ending on the key next to where I lifted"
            isChecked = SwipeEndCorrector.longSwipeLenient
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setLongSwipeLenient(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Switch(this).apply {
            text = "Show swipe debug on the keyboard (for finding why a word was picked)"
            isChecked = SwipeEndCorrector.showDebug
            setOnCheckedChangeListener { _, on -> SwipeEndCorrector.setShowDebug(this@SwipeEndTrainingActivity, on) }
        })

        root.addView(Button(this).apply {
            text = "Export training data (share / save)"
            setOnClickListener {
                if (SwipeEndCorrector.count() == 0) {
                    Toast.makeText(this@SwipeEndTrainingActivity, "No training data saved yet", Toast.LENGTH_SHORT).show()
                } else {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_SUBJECT, "Swipe training data")
                        putExtra(android.content.Intent.EXTRA_TEXT, SwipeEndCorrector.exportJson())
                    }
                    startActivity(android.content.Intent.createChooser(send, "Export swipe training data"))
                }
            }
        })

        root.addView(Button(this).apply {
            text = "Copy training data to clipboard"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("swipe training", SwipeEndCorrector.exportJson()))
                Toast.makeText(this@SwipeEndTrainingActivity, "Copied (${SwipeEndCorrector.count()} swipes)", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Button(this).apply {
            text = "Import training data from clipboard (adds to what's saved)"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@SwipeEndTrainingActivity)?.toString() ?: ""
                val n = SwipeEndCorrector.importJson(this@SwipeEndTrainingActivity, t)
                updateStatus()
                Toast.makeText(this@SwipeEndTrainingActivity,
                    if (n == -2) "That backup is from an older version (measured against wrong key positions) - not imported" else if (n < 0) "Clipboard doesn't hold exported training data" else "Added $n swipes", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Button(this).apply {
            text = "Import an OLD backup and convert it (adds to what's saved)"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@SwipeEndTrainingActivity)?.toString() ?: ""
                SwipeEndCorrector.importOldJson(this@SwipeEndTrainingActivity, t)
                updateStatus()
                val tv = TextView(this@SwipeEndTrainingActivity).apply {
                    text = SwipeEndCorrector.lastImportReport
                    setTextIsSelectable(true)
                    setPadding(48, 32, 48, 0)
                }
                android.app.AlertDialog.Builder(this@SwipeEndTrainingActivity)
                    .setTitle("Conversion result")
                    .setView(tv)
                    .setPositiveButton("OK", null)
                    .show()
            }
        })

        root.addView(Button(this).apply {
            text = "Delete all saved training data"
            setOnClickListener {
                SwipeEndCorrector.clear(this@SwipeEndTrainingActivity)
                savedThisSession = 0
                updateStatus()
                Toast.makeText(this@SwipeEndTrainingActivity, "Training data deleted", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Button(this).apply {
            text = "Delete only the swipes it learned from my typing"
            setOnClickListener {
                SwipeEndCorrector.clearKind(this@SwipeEndTrainingActivity, true)
                updateStatus()
                Toast.makeText(this@SwipeEndTrainingActivity, "Learned swipes deleted", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Button(this).apply {
            text = "Delete only my deliberate training swipes"
            setOnClickListener {
                SwipeEndCorrector.clearKind(this@SwipeEndTrainingActivity, false)
                savedThisSession = 0
                updateStatus()
                Toast.makeText(this@SwipeEndTrainingActivity, "Training swipes deleted", Toast.LENGTH_SHORT).show()
            }
        })

        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        nextWord()
    }

    override fun onResume() {
        super.onResume()
        SwipeEndCorrector.listener = { swipe -> runOnUiThread { onSwipe(swipe) } }
        input.requestFocus()
        input.post {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onPause() {
        super.onPause()
        SwipeEndCorrector.listener = null
    }

    private fun onSwipe(swipe: SwipeInput) {
        try {
            val keys = SwipeEndCorrector.keyPositions
            val target = keys?.get(current.last())
            if (target == null) {
                Toast.makeText(this, "Keyboard not ready, try again", Toast.LENGTH_SHORT).show()
                return
            }
            if (SwipeEndCorrector.record(this, swipe, current.last(), target)) savedThisSession++
            else Toast.makeText(this, "That swipe ended too far from the last letter, not saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not save that swipe", Toast.LENGTH_SHORT).show()
        }
        input.postDelayed({ input.setText("") }, 400)
        nextWord()
    }

    private fun nextWord() {
        if (queue.isEmpty()) {
            queue = ArrayList(allWords.shuffled())
            if (current.isNotEmpty()) pass++
        }
        current = queue.removeAt(0)
        wordView.text = current
        updateStatus()
    }

    private fun updateStatus() {
        val st = SwipeEndCorrector.stats()
        val extra = if (st == null) "" else
            "\nTypical miss from the key centre: %.0f px (scatter %.0f px).".format(st[0], st[1]) +
            "\nLast swipe: x %.0f px, y %.0f px from the key centre.".format(SwipeEndCorrector.lastOffsetX, SwipeEndCorrector.lastOffsetY)
        statusView.text = "Round $pass. Words left this round: ${queue.size}\n" +
            "Saved this session: $savedThisSession. Total saved: ${SwipeEndCorrector.count()} (trained ${SwipeEndCorrector.count() - SwipeEndCorrector.learnedCount()}, learned ${SwipeEndCorrector.learnedCount()})\n" +
            "Letters learned: ${SwipeEndCorrector.lettersLearned()} of 26 (needs 3 swipes each), full banks (60): ${SwipeEndCorrector.fullBanks()} of 26" + extra
    }
}
