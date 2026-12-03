package tribixbite.cleverkeys

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import tribixbite.cleverkeys.gif.Gif
import tribixbite.cleverkeys.gif.GifAssetManager
import tribixbite.cleverkeys.gif.GifGridManager
import tribixbite.cleverkeys.gif.GifGroupButtonsBar

/**
 * Handles keyboard events and state changes for CleverKeysService.
 *
 * This class centralizes logic for:
 * - Keyboard event handling (special keys, layout switching)
 * - View state management (shift, compose, selection)
 * - Layout switching (text, numeric, emoji, clipboard)
 * - Input method switching
 * - Clipboard and emoji pane management
 *
 * Responsibilities:
 * - Handle special key events (CONFIG, SWITCH_TEXT, SWITCH_NUMERIC, etc.)
 * - Manage keyboard view state updates
 * - Coordinate with managers for layout, clipboard, and input operations
 * - Bridge between KeyEventHandler and CleverKeysService
 *
 * NOT included (remains in CleverKeysService):
 * - InputMethodService lifecycle methods
 * - Manager initialization
 * - Configuration management
 *
 * This class is extracted from CleverKeysService.java for better separation of concerns
 * and testability (v1.32.368).
 */
class KeyboardReceiver(
    private val context: Context,
    private val keyboard2: CleverKeysService,
    private val keyboardView: Keyboard2View,
    private val layoutManager: LayoutManager,
    private val clipboardManager: ClipboardManager,
    private val contextTracker: PredictionContextTracker,
    private val inputCoordinator: InputCoordinator,
    private val subtypeManager: SubtypeManager,
    private val handler: Handler
) : KeyEventHandler.IReceiver {

    // View references
    private var emojiPane: ViewGroup? = null
    private var contentPaneContainer: android.widget.FrameLayout? = null
    private var topPane: android.widget.FrameLayout? = null
    private var scrollView: android.widget.HorizontalScrollView? = null
    private var suggestionBarHeight: Int = 0
    private var contentPaneHeight: Int = 0

    // Track if content pane is showing (to reset on keyboard hide)
    private var isContentPaneShowing: Boolean = false
    private var lastKeyboardHeight: Int = 0

    // Track which pane is currently visible for toggle behavior
    private var currentPaneType: PaneType = PaneType.NONE

    private enum class PaneType { NONE, EMOJI, CLIPBOARD, GIF }

    // Emoji-on-the-keys mode: the keyboard's own keys become emoji, page by page.
    // The bottom row has one key per category. On every page the top row is the 10 emoji you use most in that category.
    private var emojiKeysActive: Boolean = false
    private var emojiPage: Int = 0
    private var categoryItems: List<List<String>>? = null

    private fun canDrawEmoji(paint: android.graphics.Paint, s: String): Boolean =
        Build.VERSION.SDK_INT < 23 || paint.hasGlyph(s)

    /** Every emoji this phone can draw, by category, in the emoji list's own order (skin-tone copies left out). */
    private fun buildCategoryItems(): List<List<String>> {
        categoryItems?.let { return it }
        Emoji.init(keyboard2.resources)
        val paint = android.graphics.Paint()
        val result = ArrayList<List<String>>()
        // Groups: 0 smileys, 1 people & body, 2 animals, 3 food, 4 travel, 5 activities, 6 objects, 7 symbols, 8 flags.
        // Later groups (a few brand-new emoji and text emoticons like :-) ) are left out.
        val usedGroups = minOf(Emoji.getNumGroups(), 9)
        for (g in 0 until usedGroups) {
            val items = ArrayList<String>()
            val seen = HashSet<String>()
            for (e in Emoji.getEmojisByGroup(g)) {
                val s = e.kv().getString()
                var tone = false
                var ci = 0
                while (ci < s.length) {
                    val cp = s.codePointAt(ci)
                    if (cp in 0x1F3FB..0x1F3FF) { tone = true; break }
                    ci += Character.charCount(cp)
                }
                if (tone) continue
                if (!canDrawEmoji(paint, s)) continue
                if (seen.add(s)) items.add(s)
            }
            result.add(items)
        }
        categoryItems = result
        return result
    }

    /** Shown in the flags "recently used" row until you have used some: CA, US, UK, AU, NZ, Anguilla, crossed, white, black, pirate. */
    private val FLAG_DEFAULTS = listOf(
        "\uD83C\uDDE8\uD83C\uDDE6", "\uD83C\uDDFA\uD83C\uDDF8", "\uD83C\uDDEC\uD83C\uDDE7",
        "\uD83C\uDDE6\uD83C\uDDFA", "\uD83C\uDDF3\uD83C\uDDFF", "\uD83C\uDDE6\uD83C\uDDEE",
        "\uD83C\uDF8C", "\uD83C\uDFF3\uFE0F", "\uD83C\uDFF4", "\uD83C\uDFF4\u200D\u2620\uFE0F"
    )

    /** Pages for all categories (top row = your most used in that category) and where each category starts. */
    private fun buildPages(): Pair<List<List<String>>, IntArray> {
        val cats = buildCategoryItems()
        val pages = ArrayList<List<String>>()
        val starts = IntArray(cats.size)
        for ((c, items) in cats.withIndex()) {
            starts[c] = pages.size
            val top = EmojiUsage.topOf(items, 10, if (c == 8) FLAG_DEFAULTS else emptyList())
            val rest = items.filter { it !in top }
            if (rest.isEmpty()) { pages.add(top); continue }
            var i = 0
            while (i < rest.size) {
                pages.add(top + rest.subList(i, minOf(i + 26, rest.size)))
                i += 26
            }
        }
        return Pair(pages, starts)
    }

    /** Shows the current emoji page on the keyboard's own keys. */
    private fun showEmojiKeys(): Boolean {
        EmojiUsage.init(context)
        EmojiUsage.activeCheck = { emojiKeysActive }
        val (pages, starts) = buildPages()
        if (pages.isEmpty()) return false
        emojiPage = ((emojiPage % pages.size) + pages.size) % pages.size
        val items = pages[emojiPage]
        // Page numbers count inside the current category: "‹2" goes back to its page 2, "4›" on to its page 4.
        val cat = starts.indexOfLast { it <= emojiPage }.coerceAtLeast(0)
        val catStart = starts[cat]
        val catEnd = if (cat + 1 < starts.size) starts[cat + 1] else pages.size
        val catCount = maxOf(1, catEnd - catStart)
        val n = emojiPage - catStart
        val prevNum = (n - 1 + catCount) % catCount + 1
        val nextNum = (n + 1) % catCount + 1
        val sb = StringBuilder()
        sb.append("<keyboard bottom_row=\"false\" locale_extra_keys=\"false\" embedded_number_row=\"false\">")
        var idx = 0
        // A small gap above each of the three sections (the keyboard view writes their names in the gaps):
        // row 0 = recently used, rows 1-3 = emojis, last row = categories.
        // Rows of 10, 10, 10, then 6 between the back/forward keys and backspace (36 per page).
        for (r in 0 until 4) {
            val count = if (r == 3) 6 else 10
            sb.append(when (r) { 0 -> "<row height=\"0.88\" shift=\"0.2\">"; 1 -> "<row shift=\"0.2\">"; else -> "<row>" })
            if (r == 3) {
                sb.append("<key width=\"1\" key0=\"\u2039").append(prevNum).append(":switch_backward\"/>")
                sb.append("<key width=\"1\" key0=\"").append(nextNum).append("\u203A:switch_forward\"/>")
            }
            for (c in 0 until count) {
                if (idx < items.size) sb.append("<key key0=\"").append(items[idx]).append("\"/>")
                idx++
            }
            if (r == 3) sb.append("<key width=\"2\" key0=\"backspace\"/>")
            sb.append("</row>")
        }
        // Bottom row: ABC, one jump key per category, enter.
        val icons = listOf("\uD83D\uDE00", "\uD83D\uDC4B", "\uD83D\uDC36", "\uD83C\uDF54", "\u2708\uFE0F",
            "\u26BD", "\uD83D\uDCA1", "\uD83D\uDD23", "\uD83C\uDFF3\uFE0F")
        sb.append("<row shift=\"0.2\">")
        sb.append("<key width=\"1.1\" key0=\"ABC:switch_text\"/>")
        for (i in icons.indices) sb.append("<key width=\"0.85\" key0=\"").append(icons[i]).append(":emoji_cat_").append(i).append("\"/>")
        sb.append("<key width=\"1.25\" key0=\"enter\"/>")
        sb.append("</row></keyboard>")
        val kb = KeyboardData.load_string(sb.toString()) ?: return false
        emojiKeysActive = true
        clipKeysActive = false
        keyboardView.setKeyboard(layoutManager.setSpecialLayout(kb))
        return true
    }

    /** Moves [delta] pages inside the current emoji category (wraps round). */
    private fun stepEmojiPage(delta: Int) {
        val (pages, starts) = buildPages()
        if (pages.isEmpty()) return
        val cur = ((emojiPage % pages.size) + pages.size) % pages.size
        val cat = starts.indexOfLast { it <= cur }.coerceAtLeast(0)
        val catStart = starts[cat]
        val catEnd = if (cat + 1 < starts.size) starts[cat + 1] else pages.size
        val count = maxOf(1, catEnd - catStart)
        emojiPage = catStart + (((cur - catStart) + delta) % count + count) % count
        showEmojiKeys()
    }

    /** Jumps to the first page of category [i]. */
    private fun jumpEmojiCategory(i: Int) {
        val (_, starts) = buildPages()
        if (i !in starts.indices) return
        emojiPage = starts[i]
        showEmojiKeys()
    }

    // ---- Clipboard on the keyboard's own keys (like the emoji keys) ----
    private var clipKeysActive: Boolean = false
    private var clipPage: Int = 0
    private var clipSkipKeys: Boolean = false
    private val clipOnPage = ArrayList<ClipboardEntry>()

    private fun clipLabel(e: ClipboardEntry, pinned: Boolean): String {
        var t = if (e.isMedia) {
            when {
                e.isImage -> "\uD83D\uDDBC Image"
                e.isVideo -> "\uD83C\uDF9E Video"
                e.isPdf -> "\uD83D\uDCC4 PDF"
                else -> "\uD83D\uDCCE File"
            }
        } else e.content.replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) t = "(blank)"
        if (t.length > 20) t = t.substring(0, 19).trimEnd() + "\u2026"
        if (pinned) t = "\uD83D\uDCCC " + t
        // A colon would end the label in the key definition, so a look-alike is used.
        return t.replace(':', '\u2236')
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }

    /** Shows clipboard history on the keyboard's own keys: tap a clip to paste it. Returns false if it can't. */
    private fun showClipboardKeys(): Boolean {
        val svc = try { ClipboardHistoryService.get_service(context) } catch (e: Exception) { null } ?: return false
        val pinned = try { svc.getPinnedEntries() } catch (e: Exception) { emptyList() }
        val history = try { svc.clearExpiredAndGetHistory() } catch (e: Exception) { emptyList() }
        val pinnedSet = HashSet<String>()
        val all = ArrayList<ClipboardEntry>()
        for (e in pinned) { pinnedSet.add(e.content); all.add(e) }
        for (e in history) if (e.content !in pinnedSet) all.add(e)

        val perPage = 8
        val pageCount = maxOf(1, (all.size + perPage - 1) / perPage)
        clipPage = ((clipPage % pageCount) + pageCount) % pageCount
        val prevNum = (clipPage - 1 + pageCount) % pageCount + 1
        val nextNum = (clipPage + 1) % pageCount + 1

        clipOnPage.clear()
        for (i in clipPage * perPage until minOf(all.size, clipPage * perPage + perPage)) clipOnPage.add(all[i])

        val sb = StringBuilder()
        sb.append("<keyboard bottom_row=\"false\" locale_extra_keys=\"false\" embedded_number_row=\"false\">")
        if (clipOnPage.isEmpty()) {
            sb.append("<row height=\"0.88\"><key width=\"10\" key0=\"Nothing copied yet:clip_more\"/></row>")
            sb.append("<row><key width=\"10\" key0=\"Copy some text and it will show up here:clip_more\"/></row>")
        } else {
            for (r in 0 until 4) {
                val first = r * 2
                if (first >= clipOnPage.size) break
                sb.append(if (r == 0) "<row height=\"0.88\">" else "<row>")
                for (j in 0 until 2) {
                    val i = first + j
                    if (i >= clipOnPage.size) break
                    val e = clipOnPage[i]
                    sb.append("<key width=\"5\" key0=\"").append(clipLabel(e, e.content in pinnedSet)).append(":clip_").append(i).append("\"/>")
                }
                sb.append("</row>")
            }
        }
        sb.append("<row>")
        sb.append("<key width=\"1.5\" key0=\"ABC:switch_text\"/>")
        sb.append("<key width=\"1.5\" key0=\"\u2039").append(prevNum).append(":switch_backward\"/>")
        sb.append("<key width=\"1.5\" key0=\"").append(nextNum).append("\u203A:switch_forward\"/>")
        sb.append("<key width=\"2.5\" key0=\"Manage:clip_more\"/>")
        sb.append("<key width=\"1.5\" key0=\"backspace\"/>")
        sb.append("<key width=\"1.5\" key0=\"enter\"/>")
        sb.append("</row></keyboard>")
        val kb = KeyboardData.load_string(sb.toString()) ?: return false
        clipKeysActive = true
        emojiKeysActive = false
        keyboardView.setKeyboard(layoutManager.setSpecialLayout(kb))
        return true
    }

    /** Pastes the clip on key [i] of the current page, then goes back to the letters. */
    private fun pasteClipKey(i: Int) {
        if (!clipKeysActive) return
        val e = clipOnPage.getOrNull(i) ?: return
        try {
            val path = e.mediaPath
            if (e.isMedia && path != null) ClipboardHistoryService.pasteMedia(e.mimeType, path)
            else ClipboardHistoryService.paste(e.content)
        } catch (ex: Exception) {
            android.util.Log.w("KeyboardReceiver", "Clip paste failed", ex)
        }
        clipKeysActive = false
        keyboardView.setKeyboard(layoutManager.clearSpecialLayout())
    }

    // #41: Emoji search manager (uses suggestion bar for status display)
    private var emojiSearchManager: EmojiSearchManager? = null

    // GIF search: reference to search EditText for key routing
    private var gifSearchInput: EditText? = null
    // GIF search active flag — like EmojiSearchManager.searchActive / ClipboardManager.searchMode
    private var gifSearchActive: Boolean = false

    /**
     * Sets references to views for content pane management.
     *
     * @param emojiPane Emoji pane view
     * @param contentPaneContainer Container for emoji/clipboard panes
     * @param topPane The FrameLayout that holds either scrollView or contentPaneContainer
     * @param scrollView The HorizontalScrollView containing suggestion bar
     * @param suggestionBarHeight Height of suggestion bar in pixels
     * @param contentPaneHeight Height of content pane in pixels
     */
    fun setViewReferences(
        emojiPane: ViewGroup?,
        contentPaneContainer: android.widget.FrameLayout?,
        topPane: android.widget.FrameLayout? = null,
        scrollView: android.widget.HorizontalScrollView? = null,
        suggestionBarHeight: Int = 0,
        contentPaneHeight: Int = 0
    ) {
        this.emojiPane = emojiPane
        this.contentPaneContainer = contentPaneContainer
        this.topPane = topPane
        this.scrollView = scrollView
        this.suggestionBarHeight = suggestionBarHeight
        this.contentPaneHeight = contentPaneHeight

        // Set up clipboard close button callback to trigger SWITCH_BACK_CLIPBOARD event
        clipboardManager.setOnCloseCallback {
            handle_event_key(KeyValue.Event.SWITCH_BACK_CLIPBOARD)
        }
    }

    /**
     * Show content pane and hide suggestion bar.
     * Uses simple view swapping in topPane.
     */
    private fun showContentPane(height: Int = contentPaneHeight, coverKeys: Boolean = false) {
        val top = topPane ?: return
        val content = contentPaneContainer ?: return
        val scroll = scrollView ?: return

        SuggestionBarInitializer.switchToContentPaneMode(top, content, scroll, height)
        // The emoji pane takes over the key area; other panes sit above the keys.
        keyboardView.visibility = if (coverKeys) View.GONE else View.VISIBLE
        isContentPaneShowing = true
    }

    /**
     * Hide content pane and show suggestion bar.
     * Uses simple view swapping in topPane.
     */
    private fun hideContentPane() {
        // CRITICAL: Always reset state flag, even if views are null
        // Otherwise toggle logic will think pane is still showing
        isContentPaneShowing = false
        keyboardView.visibility = View.VISIBLE

        val top = topPane
        val content = contentPaneContainer
        val scroll = scrollView

        if (top == null || content == null || scroll == null) {
            return
        }

        SuggestionBarInitializer.switchToSuggestionBarMode(top, content, scroll, suggestionBarHeight)
    }

    /**
     * Reset content pane state when keyboard hides (e.g., app switch).
     * Call this from CleverKeysService.onFinishInputView().
     */
    fun resetContentPaneState() {
        // CRITICAL: Always reset state, even if views are null
        // This prevents stale state after app switches
        if (isContentPaneShowing) {
            hideContentPane()  // This now always resets isContentPaneShowing
        }

        // Always reset pane type to prevent toggle issues
        currentPaneType = PaneType.NONE
        if (emojiKeysActive || clipKeysActive) {
            emojiKeysActive = false
            clipKeysActive = false
            layoutManager.clearSpecialLayout()
        }
        emojiSearchManager?.onPaneClosed()
        clipboardManager.resetSearchOnHide()
        // Clear GIF search state so isGifPaneOpen() returns false
        gifSearchActive = false
        gifSearchInput = null
    }

    /**
     * #41: Sets the emoji search manager.
     * Called from CleverKeysService after initialization.
     */
    fun setEmojiSearchManager(manager: EmojiSearchManager) {
        this.emojiSearchManager = manager
    }

    override fun handle_event_key(ev: KeyValue.Event) {
        when (ev) {
            KeyValue.Event.CONFIG -> {
                val intent = Intent(context, SettingsActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }

            KeyValue.Event.SWITCH_TEXT -> {
                emojiKeysActive = false
                clipKeysActive = false
                keyboardView.setKeyboard(layoutManager.clearSpecialLayout())
            }

            KeyValue.Event.SWITCH_NUMERIC -> {
                emojiKeysActive = false
                clipKeysActive = false
                val resId = keyboard2.resources.getIdentifier("numeric", "raw", keyboard2.packageName)
                val numpad = layoutManager.loadNumpad(resId)
                if (numpad != null) {
                    keyboardView.setKeyboard(numpad)
                }
            }

            KeyValue.Event.SWITCH_EMOJI -> {
                clipKeysActive = false
                // Emoji key again while emoji keys are showing: back to letters.
                if (emojiKeysActive) {
                    emojiKeysActive = false
                    keyboardView.setKeyboard(layoutManager.clearSpecialLayout())
                    return
                }
                // The keyboard's own keys become emoji. The old pane below is only a fallback.
                if (currentPaneType == PaneType.NONE && showEmojiKeys()) return

                // Toggle behavior: if emoji pane already visible, close it
                if (currentPaneType == PaneType.EMOJI && isContentPaneShowing) {
                    handle_event_key(KeyValue.Event.SWITCH_BACK_EMOJI)
                    return
                }

                // Always inflate fresh to avoid stale view issues after app switch
                emojiPane = keyboard2.inflate_view(R.layout.emoji_pane) as ViewGroup

                // The emoji pane replaces the keys, so it gets the pane height plus the keyboard height.
                if (keyboardView.height > 0) lastKeyboardHeight = keyboardView.height
                val emojiTotalHeight = contentPaneHeight + (if (lastKeyboardHeight > 0) lastKeyboardHeight else contentPaneHeight)

                // Capture for null safety
                val pane = emojiPane

                // Show emoji pane in content container (keyboard stays visible below)
                contentPaneContainer?.let { container ->
                    container.removeAllViews()
                    // Detach pane from any existing parent first
                    (pane?.parent as? ViewGroup)?.removeView(pane)
                    // Set pane with explicit height
                    pane?.layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        emojiTotalHeight
                    )
                    container.addView(pane)
                    showContentPane(emojiTotalHeight, true)
                } ?: run {
                    // Fallback for when predictions disabled (no container)
                    if (pane != null) {
                        keyboard2.setInputView(pane)
                    }
                }

                currentPaneType = PaneType.EMOJI

                // #41 v4: Initialize emoji search manager with the pane and notify pane opened
                emojiPane?.let { pane ->
                    emojiSearchManager?.initialize(pane)
                    // Auto-detect context word for initial search query
                    val textBeforeCursor = keyboard2.currentInputConnection
                        ?.getTextBeforeCursor(100, 0)
                    val contextWord = emojiSearchManager?.extractWordBeforeCursor(textBeforeCursor)
                    emojiSearchManager?.onPaneOpened(contextWord)

                    // Wire up search manager to category buttons
                    pane.findViewById<EmojiGroupButtonsBar>(R.id.emoji_group_buttons)
                        ?.setSearchManager(emojiSearchManager!!)

                    // #41 v8: Wire up search manager to emoji grid for selection bypass
                    pane.findViewById<EmojiGridView>(R.id.emoji_grid)?.let { grid ->
                        grid.setSearchManager(emojiSearchManager!!)
                        // #41 v10: Wire up service for suggestion bar messages on long-press
                        grid.setService(keyboard2)
                    }

                    // #41 v10: Close button callback to return to keyboard
                    emojiSearchManager?.setOnCloseCallback {
                        handle_event_key(KeyValue.Event.SWITCH_BACK_EMOJI)
                    }

                    // Bottom row: ABC (back to letters) and backspace (holds to repeat).
                    val keyBg = { GradientDrawable().apply {
                        setColor(0xFF171717.toInt())
                        cornerRadius = 8f * keyboard2.resources.displayMetrics.density
                    } }
                    // Tapping the search box brings the letter keys back so you can type a search.
                    pane.findViewById<View>(R.id.emoji_search_input)?.setOnTouchListener { _, ev ->
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                            pane.findViewById<View>(R.id.emoji_bottom_bar)?.visibility = View.GONE
                            pane.layoutParams = android.widget.FrameLayout.LayoutParams(
                                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                                contentPaneHeight
                            )
                            showContentPane(contentPaneHeight, false)
                        }
                        false
                    }
                    pane.findViewById<View>(R.id.emoji_abc_button)?.let { abc ->
                        abc.background = keyBg()
                        abc.setOnClickListener { handle_event_key(KeyValue.Event.SWITCH_BACK_EMOJI) }
                    }
                    pane.findViewById<View>(R.id.emoji_backspace_button)?.let { back ->
                        back.background = keyBg()
                        val searchBox = pane.findViewById<EditText>(R.id.emoji_search_input)
                        val deleteOnce = {
                            if (searchBox?.text?.isNotEmpty() == true) {
                                // Something typed in the emoji search: delete from that first.
                                emojiSearchManager?.backspaceSearch()
                            } else {
                                keyboard2.currentInputConnection?.let { ic ->
                                    ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL))
                                    ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL))
                                }
                            }
                        }
                        val repeatHandler = Handler(android.os.Looper.getMainLooper())
                        val repeatDelete = object : Runnable {
                            override fun run() {
                                deleteOnce()
                                repeatHandler.postDelayed(this, 60)
                            }
                        }
                        back.setOnTouchListener { _, ev ->
                            when (ev.actionMasked) {
                                android.view.MotionEvent.ACTION_DOWN -> {
                                    deleteOnce()
                                    repeatHandler.postDelayed(repeatDelete, 400)
                                }
                                android.view.MotionEvent.ACTION_UP,
                                android.view.MotionEvent.ACTION_CANCEL -> repeatHandler.removeCallbacks(repeatDelete)
                            }
                            true
                        }
                    }
                }
            }

            KeyValue.Event.SWITCH_CLIPBOARD -> {
                // Clipboard button again while the clipboard keys are showing: back to letters.
                if (clipKeysActive) {
                    clipKeysActive = false
                    keyboardView.setKeyboard(layoutManager.clearSpecialLayout())
                    return
                }
                // The keyboard's own keys become your clips. The old pane (pin, delete, search) is "Manage".
                if (!clipSkipKeys && currentPaneType == PaneType.NONE &&
                    !DirectBootManager.getInstance(context).isDeviceLocked && showClipboardKeys()) return
                emojiKeysActive = false
                // Toggle behavior: if clipboard pane already visible, close it
                if (currentPaneType == PaneType.CLIPBOARD && isContentPaneShowing) {
                    handle_event_key(KeyValue.Event.SWITCH_BACK_CLIPBOARD)
                    return
                }

                // SECURITY: Block clipboard access on lock screen (contains PII)
                if (DirectBootManager.getInstance(context).isDeviceLocked) {
                    return
                }

                // Get clipboard pane from manager (lazy initialization)
                val clipboardPane = clipboardManager.getClipboardPane(keyboard2.layoutInflater)

                // Reset search mode and clear any previous search when showing clipboard pane
                clipboardManager.resetSearchOnShow()

                // Show clipboard pane in content container (keyboard stays visible below)
                contentPaneContainer?.let { container ->
                    container.removeAllViews()
                    // Detach pane from any existing parent first
                    (clipboardPane.parent as? ViewGroup)?.removeView(clipboardPane)
                    // Set pane with explicit height
                    clipboardPane.layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        contentPaneHeight
                    )
                    container.addView(clipboardPane)
                    showContentPane()
                } ?: run {
                    // Fallback for when predictions disabled (no container)
                    keyboard2.setInputView(clipboardPane)
                }

                currentPaneType = PaneType.CLIPBOARD
            }

            KeyValue.Event.SWITCH_GIF -> {
                // GIF panel is opt-in — ignore key if disabled in settings
                if (!Config.globalConfig().gif_enabled) return

                // Toggle behavior: if GIF pane already visible, close it
                if (gifSearchActive) {
                    handle_event_key(KeyValue.Event.SWITCH_BACK_GIF)
                    return
                }

                // Inflate fresh GIF pane layout
                val gifPaneView = keyboard2.inflate_view(R.layout.gif_pane) as ViewGroup

                // Show GIF pane in content container (keyboard stays visible below)
                contentPaneContainer?.let { container ->
                    container.removeAllViews()
                    (gifPaneView.parent as? ViewGroup)?.removeView(gifPaneView)
                    gifPaneView.layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        contentPaneHeight
                    )
                    container.addView(gifPaneView)
                    showContentPane()
                } ?: run {
                    // Fallback for when predictions disabled (no container)
                    keyboard2.setInputView(gifPaneView)
                }

                currentPaneType = PaneType.GIF

                // Wire up GIF grid with RecyclerView + Coil
                val recyclerView = gifPaneView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.gif_grid)
                val gifColumns = Config.globalConfig().gif_thumbnail_columns
                val gifGrid = recyclerView?.let { GifGridManager(context, it, gifColumns) }
                gifGrid?.onGifSelected = { gif ->
                    // Tap inserts the Giphy URL as text into the input field
                    val url = gif.getGiphyUrl()
                    val ic = keyboard2.currentInputConnection
                    android.util.Log.d("GifPanel", "onGifSelected: url=$url ic=${ic != null} searchText='${gif.searchText}'")
                    if (url != null && ic != null) {
                        val ok = ic.commitText(url, 1)
                        android.util.Log.d("GifPanel", "commitText result=$ok")
                    } else {
                        // Fallback: if commitText can't work, copy URL to clipboard
                        if (url != null) {
                            val clip = android.content.ClipData.newPlainText("GIF URL", url)
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(clip)
                            Toast.makeText(context, "URL copied", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "No URL for this GIF", Toast.LENGTH_SHORT).show()
                        }
                    }
                    // Record usage and close GIF pane
                    handle_event_key(KeyValue.Event.SWITCH_BACK_GIF)
                }

                // Long press: IME-safe PopupWindow with title + copy actions
                // (PopupMenu fails in IME context — no window token)
                gifGrid?.onGifLongPress = { gif, anchor ->
                    showGifPopup(gif, anchor)
                }

                // Wire up search bar — store reference and activate routing flag
                // (same pattern as EmojiSearchManager.searchActive / ClipboardManager.searchMode)
                val searchInput = gifPaneView.findViewById<EditText>(R.id.gif_search_input)
                gifSearchInput = searchInput
                gifSearchActive = true
                searchInput?.requestFocus()
                val searchClear = gifPaneView.findViewById<ImageButton>(R.id.gif_search_clear)
                val noResults = gifPaneView.findViewById<TextView>(R.id.gif_no_results)

                searchInput?.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val query = s?.toString()?.trim() ?: ""
                        searchClear?.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                        gifGrid?.search(query)
                        // Show/hide no results message
                        val count = gifGrid?.getResultCount() ?: 0
                        noResults?.visibility = if (query.isNotEmpty() && count == 0) View.VISIBLE else View.GONE
                    }
                })

                searchClear?.setOnClickListener {
                    searchInput?.text?.clear()
                }

                // Wire up close button
                gifPaneView.findViewById<ImageButton>(R.id.gif_close_button)?.setOnClickListener {
                    handle_event_key(KeyValue.Event.SWITCH_BACK_GIF)
                }

                // Wire up pagination controls
                val paginationBar = gifPaneView.findViewById<android.widget.LinearLayout>(R.id.gif_pagination_bar)
                val pageInfo = gifPaneView.findViewById<TextView>(R.id.gif_page_info)
                val pagePrev = gifPaneView.findViewById<TextView>(R.id.gif_page_prev)
                val pageNext = gifPaneView.findViewById<TextView>(R.id.gif_page_next)

                gifGrid?.onPaginationChanged = { needsPagination, currentPage, totalPages ->
                    paginationBar?.visibility = if (needsPagination) View.VISIBLE else View.GONE
                    pageInfo?.text = "$currentPage / $totalPages"
                    pagePrev?.alpha = if (gifGrid.hasPreviousPage()) 1.0f else 0.3f
                    pageNext?.alpha = if (gifGrid.hasNextPage()) 1.0f else 0.3f
                }

                pagePrev?.setOnClickListener { gifGrid?.previousPage() }
                pageNext?.setOnClickListener { gifGrid?.nextPage() }

                // Wire up category buttons — clear search + switch grid category
                val groupButtons = gifPaneView.findViewById<GifGroupButtonsBar>(R.id.gif_group_buttons)
                groupButtons?.setOnCategorySelectedListener {
                    searchInput?.text?.clear()
                }
                groupButtons?.onCategoryChanged = { category ->
                    gifGrid?.setCategory(category)
                }
            }

            KeyValue.Event.SWITCH_BACK_EMOJI,
            KeyValue.Event.SWITCH_BACK_CLIPBOARD,
            KeyValue.Event.SWITCH_BACK_GIF -> {
                // Exit clipboard search mode when switching back
                clipboardManager.resetSearchOnHide()

                // #41 v4: Notify emoji search manager pane is closing
                emojiSearchManager?.onPaneClosed()

                // Clear GIF search state when pane closes
                gifSearchActive = false
                gifSearchInput = null

                // Reset pane tracking
                currentPaneType = PaneType.NONE

                // Swap back: hide content pane, show suggestion bar, resize wrapper
                hideContentPane()

                // Fallback for when predictions disabled
                if (contentPaneContainer == null) {
                    keyboard2.setInputView(keyboardView)
                }
            }

            KeyValue.Event.CHANGE_METHOD_PICKER -> {
                subtypeManager.inputMethodManager.showInputMethodPicker()
            }

            KeyValue.Event.CHANGE_METHOD_AUTO -> {
                if (Build.VERSION.SDK_INT < 28) {
                    keyboard2.getConnectionToken()?.let { token ->
                        subtypeManager.inputMethodManager.switchToLastInputMethod(token)
                    }
                } else {
                    keyboard2.switchToNextInputMethod(false)
                }
            }

            KeyValue.Event.ACTION -> {
                keyboard2.currentInputConnection?.performEditorAction(keyboard2.actionId)
            }

            KeyValue.Event.SWITCH_FORWARD -> {
                if (emojiKeysActive) { stepEmojiPage(1); return }
                if (clipKeysActive) { clipPage++; showClipboardKeys(); return }
                if (layoutManager.getLayoutCount() > 1) {
                    keyboardView.setKeyboard(layoutManager.incrTextLayout(1))
                }
            }

            KeyValue.Event.SWITCH_BACKWARD -> {
                if (emojiKeysActive) { stepEmojiPage(-1); return }
                if (clipKeysActive) { clipPage--; showClipboardKeys(); return }
                if (layoutManager.getLayoutCount() > 1) {
                    keyboardView.setKeyboard(layoutManager.incrTextLayout(-1))
                }
            }

            KeyValue.Event.SWITCH_GREEKMATH -> {
                emojiKeysActive = false
                clipKeysActive = false
                val greekmath = layoutManager.loadNumpad(R.xml.greekmath)
                if (greekmath != null) {
                    keyboardView.setKeyboard(greekmath)
                }
            }

            KeyValue.Event.CLIP_0 -> pasteClipKey(0)
            KeyValue.Event.CLIP_1 -> pasteClipKey(1)
            KeyValue.Event.CLIP_2 -> pasteClipKey(2)
            KeyValue.Event.CLIP_3 -> pasteClipKey(3)
            KeyValue.Event.CLIP_4 -> pasteClipKey(4)
            KeyValue.Event.CLIP_5 -> pasteClipKey(5)
            KeyValue.Event.CLIP_6 -> pasteClipKey(6)
            KeyValue.Event.CLIP_7 -> pasteClipKey(7)
            KeyValue.Event.CLIP_MORE -> {
                // The full clipboard screen (pin, delete, search).
                clipKeysActive = false
                keyboardView.setKeyboard(layoutManager.clearSpecialLayout())
                clipSkipKeys = true
                try { handle_event_key(KeyValue.Event.SWITCH_CLIPBOARD) } finally { clipSkipKeys = false }
            }

            KeyValue.Event.EMOJI_CAT_0 -> { if (emojiKeysActive) jumpEmojiCategory(0) }
            KeyValue.Event.EMOJI_CAT_1 -> { if (emojiKeysActive) jumpEmojiCategory(1) }
            KeyValue.Event.EMOJI_CAT_2 -> { if (emojiKeysActive) jumpEmojiCategory(2) }
            KeyValue.Event.EMOJI_CAT_3 -> { if (emojiKeysActive) jumpEmojiCategory(3) }
            KeyValue.Event.EMOJI_CAT_4 -> { if (emojiKeysActive) jumpEmojiCategory(4) }
            KeyValue.Event.EMOJI_CAT_5 -> { if (emojiKeysActive) jumpEmojiCategory(5) }
            KeyValue.Event.EMOJI_CAT_6 -> { if (emojiKeysActive) jumpEmojiCategory(6) }
            KeyValue.Event.EMOJI_CAT_7 -> { if (emojiKeysActive) jumpEmojiCategory(7) }
            KeyValue.Event.EMOJI_CAT_8 -> { if (emojiKeysActive) jumpEmojiCategory(8) }
            KeyValue.Event.EMOJI_CAT_9 -> { if (emojiKeysActive) jumpEmojiCategory(9) }

            KeyValue.Event.CAPS_LOCK -> {
                set_shift_state(true, true)
            }

            KeyValue.Event.SWITCH_VOICE_TYPING -> {
                if (!VoiceImeSwitcher.switch_to_voice_ime(
                        keyboard2,
                        subtypeManager.inputMethodManager,
                        Config.globalPrefs()
                    )
                ) {
                    keyboard2.getConfig()?.shouldOfferVoiceTyping = false
                }
            }

            KeyValue.Event.SWITCH_VOICE_TYPING_CHOOSER -> {
                VoiceImeSwitcher.choose_voice_ime(
                    keyboard2,
                    subtypeManager.inputMethodManager,
                    Config.globalPrefs()
                )
            }

            else -> {} // Unhandled events
        }
    }

    /**
     * Show an IME-safe popup for GIF long-press.
     * Uses PopupWindow (not PopupMenu) because IME views lack a window token
     * for standard menus. Same approach as EmojiTooltipManager.
     */
    private fun showGifPopup(gif: Gif, anchor: View) {
        val density = context.resources.displayMetrics.density
        val padding = (12 * density).toInt()
        val cornerRadius = 8 * density

        val background = GradientDrawable().apply {
            setColor(0xEE222222.toInt())
            this.cornerRadius = cornerRadius
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            this.background = background
        }

        // Title: display name of the GIF
        val titleView = TextView(context).apply {
            text = gif.getDisplayName()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            maxWidth = (220 * density).toInt()
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        container.addView(titleView)

        val popup = PopupWindow(
            container,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            isFocusable = false // Must be false — focusable popup steals focus from content pane
            isTouchable = true
            isOutsideTouchable = true
            elevation = 8f
        }

        // Helper to create a tappable action row
        fun addAction(label: String, onClick: () -> Unit) {
            val actionView = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(0xFF90CAF9.toInt()) // Light blue
                setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                setOnClickListener {
                    onClick()
                    popup.dismiss()
                }
            }
            container.addView(actionView)
        }

        // "Copy URL" — copies the Giphy animated GIF URL
        val url = gif.getGiphyUrl()
        if (url != null) {
            addAction("Copy URL") {
                val clip = android.content.ClipData.newPlainText("GIF URL", url)
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(clip)
                Toast.makeText(context, "URL copied", Toast.LENGTH_SHORT).show()
            }
        }

        // "Copy GIF" — only shown when full animated file exists on device
        val fullGifFile = java.io.File(context.filesDir, gif.getFullPath())
        if (fullGifFile.exists()) {
            addAction("Copy GIF") {
                try {
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        fullGifFile
                    )
                    val clip = android.content.ClipData.newUri(
                        context.contentResolver,
                        gif.getDisplayName(),
                        uri
                    )
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(clip)
                    Toast.makeText(context, "GIF copied", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    android.util.Log.w("KeyboardReceiver", "Copy GIF failed: ${e.message}")
                }
            }
        }

        // "Copy keywords"
        val keywords = gif.getKeywords()
        if (keywords.isNotEmpty()) {
            addAction("Copy keywords") {
                val clip = android.content.ClipData.newPlainText("GIF keywords", keywords.joinToString(", "))
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(clip)
                Toast.makeText(context, "Keywords copied", Toast.LENGTH_SHORT).show()
            }
        }

        // Show anchored above the tapped cell (same positioning as EmojiTooltipManager)
        try {
            container.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val popupWidth = container.measuredWidth
            val popupHeight = container.measuredHeight
            val offsetX = (anchor.width - popupWidth) / 2
            val offsetY = -anchor.height - popupHeight - (8 * density).toInt()
            popup.showAsDropDown(anchor, offsetX, offsetY, Gravity.TOP or Gravity.START)
        } catch (e: Exception) {
            android.util.Log.w("KeyboardReceiver", "GIF popup failed: ${e.message}")
        }
    }

    override fun set_shift_state(state: Boolean, lock: Boolean) {
        keyboardView.set_shift_state(state, lock)
    }

    override fun set_compose_pending(pending: Boolean) {
        keyboardView.set_compose_pending(pending)
    }

    override fun selection_state_changed(selectionIsOngoing: Boolean) {
        keyboardView.set_selection_state(selectionIsOngoing)
    }

    override fun getCurrentInputConnection(): InputConnection? {
        return keyboard2.currentInputConnection
    }

    override fun getCurrentEditorInfo(): EditorInfo? {
        return keyboard2.currentInputEditorInfo
    }

    override fun getContext(): Context {
        return context
    }

    override fun getHandler(): Handler {
        return handler
    }

    override fun handle_text_typed(text: String) {
        // Reset swipe tracking when regular typing occurs
        contextTracker.setWasLastInputSwipe(false)
        inputCoordinator.resetSwipeData()
        keyboard2.handleRegularTyping(text)
    }

    override fun handle_backspace() {
        keyboard2.handleBackspace()
    }

    override fun handle_delete_last_word() {
        keyboard2.handleDeleteLastWord()
    }

    override fun isClipboardSearchMode(): Boolean {
        return clipboardManager.isInSearchMode()
    }

    override fun appendToClipboardSearch(text: String) {
        clipboardManager.appendToSearch(text)
    }

    override fun backspaceClipboardSearch() {
        clipboardManager.deleteFromSearch()
    }

    override fun exitClipboardSearchMode() {
        clipboardManager.clearSearch()
    }

    // Clipboard tag dialog mode — highest priority modal (checked before edit)
    override fun isClipboardTagMode(): Boolean {
        return clipboardManager.isInTagMode()
    }

    override fun insertToClipboardTag(text: String) {
        clipboardManager.insertToTag(text)
    }

    override fun backspaceClipboardTag() {
        clipboardManager.backspaceFromTag()
    }

    // Clipboard edit mode — delegates to ClipboardManager → ClipboardHistoryView
    override fun isClipboardEditMode(): Boolean {
        return clipboardManager.isInEditMode()
    }

    override fun insertToClipboardEdit(text: String) {
        clipboardManager.insertToEdit(text)
    }

    override fun backspaceClipboardEdit() {
        clipboardManager.backspaceFromEdit()
    }

    override fun pasteToClipboardEdit() {
        clipboardManager.pasteToEdit()
    }

    override fun cutFromClipboardEdit() {
        clipboardManager.cutFromEdit()
    }

    override fun selectAllClipboardEdit() {
        clipboardManager.selectAllInEdit()
    }

    override fun dispatchKeyToClipboardEdit(keyCode: Int) {
        clipboardManager.dispatchKeyToEdit(keyCode)
    }

    // #41 v5: Emoji search routes typing to visible EditText (IME can't type into own views)
    override fun isEmojiPaneOpen(): Boolean {
        return emojiSearchManager?.isEmojiPaneOpen() ?: false
    }

    override fun appendToEmojiSearch(text: String) {
        emojiSearchManager?.appendToSearch(text)
    }

    override fun backspaceEmojiSearch() {
        emojiSearchManager?.backspaceSearch()
    }

    // GIF search routing — uses dedicated boolean flag like emoji/clipboard
    // (searchActive flag is independent of content pane state flags which get
    // reset by resetContentPaneState() on onFinishInputView)
    override fun isGifPaneOpen(): Boolean {
        return gifSearchActive
    }

    override fun appendToGifSearch(text: String) {
        // Use setText + setSelection (same pattern as EmojiSearchManager.appendToSearch)
        // EditText.append() doesn't reliably work when the IME owns the view
        val input = gifSearchInput ?: return
        val current = input.text?.toString() ?: ""
        val newText = current + text
        input.setText(newText)
        input.setSelection(newText.length)
    }

    override fun backspaceGifSearch() {
        val input = gifSearchInput ?: return
        val current = input.text?.toString() ?: ""
        if (current.isNotEmpty()) {
            val newText = current.dropLast(1)
            input.setText(newText)
            input.setSelection(newText.length)
        }
    }

    // #110: Backspace undo swipe — expose swipe state to KeyEventHandler
    override fun wasLastInputSwipe(): Boolean = contextTracker.wasLastInputSwipe()
    override fun getLastAutoInsertedWord(): String? = contextTracker.getLastAutoInsertedWord()
    override fun clearSwipeUndoState() {
        contextTracker.setWasLastInputSwipe(false)
        contextTracker.clearLastAutoInsertedWord()
        inputCoordinator.resetSwipeData()
    }

    // #110: Backspace undo autocorrect — expose autocorrect state to KeyEventHandler
    override fun getLastAutocorrectOriginalWord(): String? = contextTracker.getLastAutocorrectOriginalWord()
    override fun clearAutocorrectUndoState() {
        contextTracker.clearAutocorrectTracking()
        contextTracker.clearLastAutoInsertedWord()
        inputCoordinator.resetSwipeData()
    }
}
