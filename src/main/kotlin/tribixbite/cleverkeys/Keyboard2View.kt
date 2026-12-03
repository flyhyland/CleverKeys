package tribixbite.cleverkeys

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import android.inputmethodservice.InputMethodService
import android.os.Build.VERSION
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.util.Log
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import tribixbite.cleverkeys.customization.AvailableCommand
import tribixbite.cleverkeys.customization.CustomShortSwipeExecutor
import tribixbite.cleverkeys.customization.ShortSwipeCustomizationManager
import tribixbite.cleverkeys.customization.ShortSwipeMapping
import tribixbite.cleverkeys.customization.SwipeDirection
import tribixbite.cleverkeys.theme.ThemeProvider
import java.util.ArrayList

/**
 * Custom View that renders and manages the keyboard interface.
 *
 * This view is responsible for:
 * - **Rendering**: Draws keyboard keys, labels, modifiers, and visual feedback
 * - **Touch Handling**: Processes multi-touch input via [Pointers] system
 * - **Swipe Gestures**: Recognizes swipe typing gestures through [EnhancedSwipeGestureRecognizer]
 * - **Visual Feedback**: Shows swipe trails, key press animations, and modifier states
 * - **Layout Management**: Positions keys based on screen size and [KeyboardData] layout
 * - **Theme Support**: Applies colors and styles from [Theme] configuration
 * - **Modifier States**: Displays and manages Shift, Fn, Ctrl, Alt, and Meta key states
 *
 * ## Touch Processing Flow
 * 1. [onTouch] receives raw MotionEvent
 * 2. [Pointers] tracks individual finger positions and gestures
 * 3. [EnhancedSwipeGestureRecognizer] detects swipe typing patterns
 * 4. [IPointerEventHandler] callbacks notify parent ([CleverKeysService]) of key events
 *
 * ## Swipe Typing
 * When swipe typing is enabled, the view:
 * - Captures touch trajectory as [List]<[PointF]> coordinates
 * - Visualizes swipe trail in real-time during gesture
 * - Sends completed gesture to [WordPredictor] for neural network prediction
 * - Clears trail and resets state after prediction
 *
 * ## Performance Optimizations
 * - Reuses [Path] objects for swipe trail rendering (zero allocation during draw)
 * - Caches [Theme.Computed] instances in [LruCache] for fast theme lookups
 * - Batches canvas draw calls for efficient rendering
 * - Handles system insets (notches, nav bars) for proper key positioning
 *
 * @param context Android context for accessing resources and system services
 * @param attrs XML attributes for view inflation (nullable for programmatic creation)
 * @since v1.0 (migrated to Kotlin in v1.32.874)
 */
class Keyboard2View @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs), View.OnTouchListener, Pointers.IPointerEventHandler {

    private var _keyboard: KeyboardData? = null

    /** The key holding the shift key is used to set shift state from autocapitalisation. */
    private var _shift_kv: KeyValue? = null
    private var _shift_key: KeyboardData.Key? = null

    /** Used to add fake pointers. */
    private var _compose_kv: KeyValue? = null
    private var _compose_key: KeyboardData.Key? = null

    private lateinit var _pointers: Pointers

    private var _mods: Pointers.Modifiers = Pointers.Modifiers.EMPTY

    private lateinit var _config: Config

    private var _swipeRecognizer: EnhancedSwipeGestureRecognizer? = null
    private var _swipeTrailPaint: Paint? = null
    // Reusable Path object for swipe trail rendering (to avoid allocation every frame)
    private val _swipeTrailPath = Path()

    // Swipe typing integration
    private var _wordPredictor: WordPredictor? = null

    // CGR prediction storage
    private val _cgrPredictions = ArrayList<String>()
    private var _cgrFinalPredictions = false
    private var _keyboard2: CleverKeysService? = null

    // Custom short swipe executor for user-defined gesture mappings
    private val _customSwipeExecutor = CustomShortSwipeExecutor(context)

    // Custom short swipe mappings manager for visual display
    private val _shortSwipeManager: ShortSwipeCustomizationManager by lazy {
        ShortSwipeCustomizationManager.getInstance(context)
    }

    private var _keyWidth = 0f
    private var _mainLabelSize = 0f
    private var _subLabelSize = 0f
    private var _marginRight = 0f
    private var _marginLeft = 0f
    private var _marginBottom = 0f
    private var _insets_left = 0
    private var _insets_right = 0
    private var _insets_bottom = 0

    private lateinit var _theme: Theme
    private var _tc: Theme.Computed? = null
    private lateinit var _themeCache: LruCache<String, Theme.Computed>

    enum class Vertical {
        TOP, CENTER, BOTTOM
    }

    init {
        SwipeEndCorrector.onTrail = { postInvalidate() }
        AdaptiveLayout.load(context)
        // The "my layout" switch redraws the keyboard straight away.
        AdaptiveLayout.onChanged = { post { _baseKeyboard?.let { setKeyboard(it) } } }
        _config = Config.globalConfig()
        // Load theme: use ThemeProvider for runtime themes (decorative/custom),
        // otherwise use XML-based Theme constructor
        _theme = if (_config.isRuntimeTheme()) {
            ThemeProvider.getInstance(context).getTheme(_config.themeName)
        } else {
            Theme(getContext(), attrs)
        }
        // Fix #92: For runtime themes (custom/decorative), the XML attribute
        // ?attr/colorKeyboard resolves to the hardcoded base style (CleverKeysDark).
        // Override with the actual keyboard background from the Theme's color scheme.
        if (_config.isRuntimeTheme() && _theme.colorKeyboardBackground != 0) {
            setBackgroundColor(_theme.colorKeyboardBackground)
        }

        _pointers = Pointers(this, _config, getContext())
        _swipeRecognizer = _pointers._swipeRecognizer // Share the recognizer
        _themeCache = LruCache(5)

        refresh_navigation_bar(context)
        setOnTouchListener(this)
        val layout_id = attrs?.getAttributeResourceValue(null, "layout", 0) ?: 0
        if (layout_id != 0) {
            val kw = KeyboardData.load(resources, layout_id)
            if (kw != null)
                setKeyboard(kw)
        } else {
            reset()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Request insets callback
        requestApplyInsets()

        // FIX: If insets are 0, get nav bar height from system resources as fallback
        // This ensures keyboard is positioned correctly even before WindowInsets callback
        if (_insets_bottom == 0) {
            val navBarHeight = getNavigationBarHeight()
            if (navBarHeight > 0) {
                _insets_bottom = navBarHeight
                post { requestLayout() }
            }
        }
    }

    /**
     * Get navigation bar height from system resources.
     * Fallback for when WindowInsets aren't available yet.
     */
    private fun getNavigationBarHeight(): Int {
        // Check if device has navigation bar
        val hasNavBar = resources.getIdentifier("config_showNavigationBar", "bool", "android")
            .let { id -> id > 0 && resources.getBoolean(id) }

        // Also check for gesture navigation (no visible nav bar)
        val isGestureNav = if (android.os.Build.VERSION.SDK_INT >= 29) {
            val navMode = android.provider.Settings.Secure.getInt(
                context.contentResolver,
                "navigation_mode",
                0 // 0 = 3-button, 2 = gesture
            )
            navMode == 2
        } else false

        // If gesture nav, nav bar height is smaller (pill only)
        // If no nav bar at all, return 0
        if (!hasNavBar && !isGestureNav) {
            // Try to get height anyway - some devices report false but have nav bar
        }

        val resourceId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (resourceId > 0) {
            resources.getDimensionPixelSize(resourceId)
        } else {
            0
        }
    }

    private fun initSwipeTrailPaint() {
        val config = _config
        val density = resources.displayMetrics.density

        _swipeTrailPaint = Paint().apply {
            color = config?.swipe_trail_color ?: 0xFF9B59B6.toInt()
            strokeWidth = (config?.swipe_trail_width ?: 8.0f) * density
            style = Paint.Style.STROKE
            isAntiAlias = true
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND

            // Apply effect based on setting
            when (config?.swipe_trail_effect ?: "glow") {
                "glow" -> {
                    // GPU-efficient glow using blur mask filter
                    // Use SOLID blur type for crisp center with soft edges
                    val glowRadius = (config.swipe_trail_glow_radius ?: 8.0f) * density * 0.5f
                    maskFilter = android.graphics.BlurMaskFilter(
                        glowRadius.coerceAtLeast(1f),
                        android.graphics.BlurMaskFilter.Blur.SOLID // SOLID gives crisp center
                    )
                    alpha = 240 // More opaque for better visibility
                }
                "sparkle" -> {
                    // Sparkle effect uses glow base + particles
                    val glowRadius = (config.swipe_trail_glow_radius ?: 8.0f) * density * 0.5f
                    maskFilter = android.graphics.BlurMaskFilter(
                        glowRadius.coerceAtLeast(1f),
                        android.graphics.BlurMaskFilter.Blur.SOLID
                    )
                    alpha = 220
                }
                "solid" -> {
                    maskFilter = null
                    alpha = 255 // Fully opaque
                }
                "fade" -> {
                    maskFilter = null
                    alpha = 140 // More transparent
                }
                "rainbow" -> {
                    // Rainbow uses shader - will cycle colors during draw
                    maskFilter = null
                    alpha = 200
                }
                "none" -> {
                    alpha = 0 // Invisible
                }
                else -> {
                    maskFilter = null
                    alpha = 180
                }
            }
        }
    }

    private fun getParentWindow(context: Context): Window? {
        return when (context) {
            is InputMethodService -> context.window?.window
            is ContextWrapper -> getParentWindow(context.baseContext)
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    fun refresh_navigation_bar(context: Context) {
        if (VERSION.SDK_INT < 21)
            return
        val w = getParentWindow(context) ?: return

        // KEY FIX: Allow IME window to draw behind system bars
        // This is required for truly transparent nav bar in InputMethodService
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w, false)

        // FIX #1116: On Android 8-9 (API 26-28), transparent nav bar with light theme
        // causes white-on-white icons. Use theme's nav bar color instead.
        if (VERSION.SDK_INT < 29 && _theme.isLightNavBar) {
            // Use the theme's nav bar color (usually light gray or white)
            w.navigationBarColor = _theme.colorNavBar
            // For API 26-28: explicitly set light navigation bar flag for dark icons
            if (VERSION.SDK_INT >= 26) {
                val decorView = w.decorView
                var flags = decorView.systemUiVisibility
                flags = flags or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                decorView.systemUiVisibility = flags
            }
        } else {
            // Set transparent navigation bar color
            w.navigationBarColor = android.graphics.Color.TRANSPARENT
            // Clear light navigation bar flag for light icons on dark/transparent background
            if (VERSION.SDK_INT >= 26 && VERSION.SDK_INT < 29) {
                val decorView = w.decorView
                var flags = decorView.systemUiVisibility
                flags = flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                decorView.systemUiVisibility = flags
            }
        }

        // Disable navigation bar contrast enforcement on API 29+
        if (VERSION.SDK_INT >= 29) {
            w.isNavigationBarContrastEnforced = false
        }

        // Use modern WindowInsetsController for API 30+ (API 26-28 handled above with legacy flags)
        if (VERSION.SDK_INT >= 30) {
            val controller = androidx.core.view.ViewCompat.getWindowInsetsController(w.decorView)
            controller?.isAppearanceLightNavigationBars = _theme.isLightNavBar
        }
    }

    /** Get the current keyboard layout data (#9: used for swipe support check). */
    fun getKeyboard(): KeyboardData? = _keyboard

    /** The layout as it came from the layout manager, before "my layout" changes were applied. */
    private var _baseKeyboard: KeyboardData? = null

    fun setKeyboard(kwBase: KeyboardData) {
        _baseKeyboard = kwBase
        val portrait = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (AdaptiveLayout.blockTopUnits(kwBase) >= 0f && kwBase.rows.size >= 4) {
            // Only the ordinary typing layout (not emoji / clipboard / number pages) counts.
            AdaptiveLayout.lastLetterBase = kwBase
        }
        val kw = if (portrait) AdaptiveLayout.apply(kwBase) else kwBase
        _keyboard = kw
        val shiftKv = KeyValue.getKeyByName("shift")
        _shift_kv = shiftKv
        _shift_key = kw.findKeyWithValue(shiftKv)
        val composeKv = KeyValue.getKeyByName("compose")
        _compose_kv = composeKv
        _compose_key = kw.findKeyWithValue(composeKv)
        kw.modmap?.let { KeyModifier.set_modmap(it) }

        // Refresh swipe trail paint with latest config settings
        initSwipeTrailPaint()

        // CRITICAL FIX: Pre-calculate key width based on screen width
        // This ensures getKeyAtPosition works immediately for swipes before onMeasure() runs
        // Always recalculate because layout or screen dims might have changed (view reuse)
        run {
            val dm = resources.displayMetrics
            val screenWidth = dm.widthPixels
            val marginLeft = maxOf(_config.margin_left, _insets_left.toFloat())
            val marginRight = maxOf(_config.margin_right, _insets_right.toFloat())
            _keyWidth = (screenWidth - marginLeft - marginRight) / kw.keysWidth

            // Ensure theme cache is initialized for key detection
            // Include config.version to invalidate cache when any config changes (e.g., keyboard height)
            val cacheKey = "${kw.name ?: ""}_${_keyWidth}_${_config.version}"
            _tc = _themeCache.get(cacheKey) ?: run {
                val computed = Theme.Computed(_theme, _config, _keyWidth, kw)
                _themeCache.put(cacheKey, computed)
                computed
            }
        }

        // Initialize swipe recognizer if not already created
        if (_swipeRecognizer == null) {
            _swipeRecognizer = EnhancedSwipeGestureRecognizer()
        }

        // ENABLE PROBABILISTIC DETECTION:
        // Pass the keyboard layout to the recognizer so it can find "nearest keys"
        // instead of failing on gaps/misalignment (crucial for startup race condition)
        // NOTE: width is just the key area (excluding margins), marginLeft offsets key positions
        _swipeRecognizer?.let { recognizer ->
            val keyAreaWidth = _keyWidth * kw.keysWidth
            val estimatedHeight = _tc?.row_height?.times(kw.keysHeight) ?: 0f
            recognizer.setKeyboard(kw, keyAreaWidth, estimatedHeight, _marginLeft)
        }

        reset()
    }

    fun reset() {
        _mods = Pointers.Modifiers.EMPTY
        _pointers.clear()
        requestLayout()
        invalidate()
    }

    /**
     * Clear swipe typing state after suggestion selection
     */
    fun clearSwipeState() {
        // Clear any ongoing swipe gestures
        _pointers.clear()
        invalidate()
    }

    fun set_fake_ptr_latched(key: KeyboardData.Key?, kv: KeyValue?, latched: Boolean, lock: Boolean) {
        if (_keyboard == null || key == null || kv == null)
            return
        _pointers.set_fake_pointer_state(key, kv, latched, lock)
    }

    /** Called by auto-capitalisation. */
    fun set_shift_state(latched: Boolean, lock: Boolean) {
        val shiftKv = _shift_kv
        set_fake_ptr_latched(_shift_key, shiftKv, latched, lock)
        // CRITICAL: Update _mods so swipe typing can detect shift state
        _mods = _pointers.getModifiers()
        invalidate() // Redraw keyboard to show shift state
    }

    /**
     * Clears latched modifier state (e.g., shift) after swipe word insertion.
     * Called from InputCoordinator when a swipe word is committed.
     */
    fun clearLatchedModifiers() {
        _pointers.clearLatched()
        _mods = _pointers.getModifiers()
        _config.handler?.mods_changed(_mods)
        invalidate()
    }

    /**
     * Check if shift is currently locked (caps lock mode, not just latched).
     * Used for ALL CAPS swipe typing: caps lock + swipe = ENTIRE WORD UPPERCASE.
     * @return true if shift is locked (caps lock), false if just latched or not active
     */
    override fun isShiftLocked(): Boolean {
        val shiftKv = _shift_kv ?: return false
        val flags = _pointers.getKeyFlags(shiftKv)
        return flags != -1 && (flags and Pointers.FLAG_P_LOCKED) != 0
    }

    /** Called from [KeyEventHandler]. */
    fun set_compose_pending(pending: Boolean) {
        val composeKv = _compose_kv
        set_fake_ptr_latched(_compose_key, composeKv, pending, false)
    }

    /** Called from [CleverKeysService.onUpdateSelection]. */
    fun set_selection_state(selection_state: Boolean) {
        val selectionModeKv = KeyValue.getKeyByName("selection_mode")
        set_fake_ptr_latched(
            KeyboardData.Key.EMPTY,
            selectionModeKv,
            selection_state,
            true
        )
    }

    override fun modifyKey(k: KeyValue?, mods: Pointers.Modifiers): KeyValue? {
        return KeyModifier.modify(k, mods)
    }

    override fun onPointerDown(k: KeyValue?, isSwipe: Boolean) {
        updateFlags()
        _config.handler?.key_down(k, isSwipe)
        invalidate()
        vibrate()
    }

    override fun onPointerUp(k: KeyValue?, mods: Pointers.Modifiers) {
        // [key_up] must be called before [updateFlags]. The latter might disable flags.
        _config.handler?.key_up(k, mods)
        updateFlags()
        invalidate()
    }

    override fun onPointerHold(k: KeyValue, mods: Pointers.Modifiers) {
        _config.handler?.key_up(k, mods, isKeyRepeat = true)
        updateFlags()
    }

    override fun onPointerFlagsChanged(hapticEvent: HapticEvent?) {
        updateFlags()
        invalidate()
        if (hapticEvent != null) {
            vibrate(hapticEvent)
        }
    }

    private fun updateFlags() {
        _mods = _pointers.getModifiers()
        _config.handler?.mods_changed(_mods)
    }

    override fun onSwipeMove(x: Float, y: Float, recognizer: ImprovedSwipeGestureRecognizer) {
        val key = getKeyAtPosition(x, y)
        recognizer.addPoint(x, y, key)
        // Always invalidate to show visual trail, even before swipe typing confirmed
        invalidate()
    }

    override fun onSwipeEnd(recognizer: ImprovedSwipeGestureRecognizer) {
        if (recognizer.isSwipeTyping()) {
            val result = recognizer.endSwipe()
            if (_keyboard2 != null && result.keys != null && result.keys.isNotEmpty() &&
                result.path != null && result.timestamps != null) {
                // v1.2.8: Use shift state captured at swipe START, not END
                // This ensures autocap after period works correctly - shift was active when swipe began
                val wasShiftActive = recognizer.wasShiftActiveAtStart()
                val wasShiftLocked = recognizer.wasShiftLockedAtStart()

                // Pass full swipe data for ML collection
                _keyboard2!!.handleSwipeTyping(result.keys, result.path, result.timestamps, wasShiftActive, wasShiftLocked)
            }
        } else {
            recognizer.endSwipe() // Clean up even if not swipe typing
        }
        recognizer.reset()
        invalidate() // Clear the trail
    }

    override fun isPointWithinKey(x: Float, y: Float, key: KeyboardData.Key): Boolean {
        return isPointWithinKeyWithTolerance(x, y, key, 0.0f)
    }

    override fun isPointWithinKeyWithTolerance(x: Float, y: Float, key: KeyboardData.Key, tolerance: Float): Boolean {
        if (_keyboard == null) {
            if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
                android.util.Log.d("Keyboard2View", "isPointWithinKeyWithTolerance: key or keyboard is null")
            }
            return false
        }

        // Find the row containing this key
        var targetRow: KeyboardData.Row? = null
        for (row in _keyboard!!.rows) {
            for (k in row.keys) {
                if (k == key) {
                    targetRow = row
                    break
                }
            }
            if (targetRow != null) break
        }

        if (targetRow == null) {
            if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
                android.util.Log.d("Keyboard2View", "isPointWithinKeyWithTolerance: targetRow not found")
            }
            return false
        }

        // Calculate key bounds
        var keyX = _marginLeft
        for (k in targetRow.keys) {
            if (k == key) {
                val xLeft = keyX + key.shift * _keyWidth
                val xRight = xLeft + key.width * _keyWidth

                // Calculate row bounds - MUST use _tc.row_height to scale like rendering does
                val tc = _tc
                if (tc == null) {
                    if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
                        android.util.Log.d("Keyboard2View", "isPointWithinKeyWithTolerance: _tc is null")
                    }
                    return false
                }

                var rowTop = _config.marginTop.toFloat()
                for (row in _keyboard!!.rows) {
                    if (row == targetRow) break
                    rowTop += (row.height + row.shift) * tc.row_height
                }
                val rowBottom = rowTop + targetRow.height * tc.row_height

                // FIXED: Use radial (circular) tolerance instead of rectangular
                val keyWidth = key.width * _keyWidth
                val keyHeight = targetRow.height * tc.row_height

                // Calculate key center
                val keyCenterX = (xLeft + xRight) / 2
                val keyCenterY = (rowTop + rowBottom) / 2

                // Calculate distance from touch point to key center
                val dx = x - keyCenterX
                val dy = y - keyCenterY
                val distanceFromCenter = kotlin.math.sqrt(dx * dx + dy * dy)

                // Calculate max allowed distance
                val maxHorizontal = keyWidth * (0.5f + tolerance)
                val maxVertical = keyHeight * (0.5f + tolerance)
                val maxDistance = kotlin.math.sqrt(maxHorizontal * maxHorizontal + maxVertical * maxVertical)

                return distanceFromCenter <= maxDistance
            }
            keyX += k.width * _keyWidth
        }

        if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
            android.util.Log.d("Keyboard2View", "isPointWithinKeyWithTolerance: key not found in targetRow")
        }
        return false
    }

    override fun getKeyHypotenuse(key: KeyboardData.Key): Float {
        val keyboard = _keyboard ?: return 0f
        val tc = _tc ?: return 0f  // Need theme computed for actual pixel scaling

        // Find the row containing this key to get normalized height
        var normalizedRowHeight = 0f
        for (row in keyboard.rows) {
            for (k in row.keys) {
                if (k == key) {
                    normalizedRowHeight = row.height
                    break
                }
            }
            if (normalizedRowHeight > 0) break
        }

        if (normalizedRowHeight == 0f) return 0f

        // Convert to actual pixels: normalized * row_height scaling factor
        val keyHeightPx = normalizedRowHeight * tc.row_height
        val keyWidthPx = key.width * _keyWidth

        // Calculate hypotenuse in pixels: sqrt(width² + height²)
        return kotlin.math.sqrt(keyWidthPx * keyWidthPx + keyHeightPx * keyHeightPx)
    }

    override fun getKeyWidth(key: KeyboardData.Key): Float {
        return key.width * _keyWidth
    }

    /**
     * Execute a custom short swipe mapping defined by the user.
     * This is called from Pointers when a custom mapping is found for a short swipe gesture.
     */
    override fun onCustomShortSwipe(mapping: ShortSwipeMapping) {
        Log.d("Keyboard2View", "Executing custom short swipe: ${mapping.keyCode}:${mapping.direction} -> ${mapping.actionType}:${mapping.actionValue}")

        val service = _keyboard2
        if (service == null) {
            Log.w("Keyboard2View", "Cannot execute custom swipe: no service reference")
            return
        }

        val inputConnection = service.currentInputConnection
        val editorInfo = service.currentInputEditorInfo

        // Execute the mapping using the CustomShortSwipeExecutor
        val executed = _customSwipeExecutor.execute(mapping, inputConnection, editorInfo)

        if (!executed) {
            // Executor couldn't handle it - try KeyValue-based execution
            // This handles Event-type keys (settings, clipboard, voice, numeric) and
            // Editing-type keys (replaceText, textAssist) that require service/system handling
            val actionValue = mapping.actionValue
            val keyValue = KeyValue.getKeyByName(actionValue)

            // v1.2.0 custom commands - check before KeyValue to prevent String fallback interception
            val customCommandHandled = when (actionValue) {
                "primaryLangToggle" -> { togglePrimaryLanguage(); true }
                "secondaryLangToggle" -> { toggleSecondaryLanguage(); true }
                "textAssist" -> { launchTextAssistActivity(inputConnection); true }
                "replaceText" -> { launchReplaceTextActivity(inputConnection); true }
                "showTextMenu" -> { showTextContextMenu(inputConnection); true }
                else -> false
            }

            if (customCommandHandled) {
                return@onCustomShortSwipe
            }

            if (keyValue != null) {
                when (keyValue.getKind()) {
                    KeyValue.Kind.Event -> {
                        // Event-type commands require keyboard service handling
                        val event = keyValue.getEvent()
                        Log.d("Keyboard2View", "Executing Event command via service: $actionValue -> $event")
                        service.triggerKeyboardEvent(event)
                    }
                    KeyValue.Kind.Editing -> {
                        // Editing-type commands use context menu actions
                        val editing = keyValue.getEditing()
                        Log.d("Keyboard2View", "Executing Editing command: $actionValue -> $editing")
                        executeEditingCommand(editing, inputConnection)
                    }
                    KeyValue.Kind.String -> {
                        // String keys that aren't our custom commands - fall through to legacy handling
                        Log.d("Keyboard2View", "String KeyValue, falling through to legacy handler")
                    }
                    else -> {
                        Log.w("Keyboard2View", "Unhandled KeyValue kind for custom swipe: ${keyValue.getKind()}")
                    }
                }
            }

            // Fallback to legacy AvailableCommand handling for backward compatibility
            val command = mapping.getCommand()
            when (command) {
                AvailableCommand.SWITCH_IME -> {
                    Log.d("Keyboard2View", "Executing SWITCH_IME via InputMethodManager")
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showInputMethodPicker()
                }
                AvailableCommand.VOICE_INPUT -> {
                    Log.d("Keyboard2View", "Executing VOICE_INPUT via keyboard service")
                    service.triggerKeyboardEvent(KeyValue.Event.SWITCH_VOICE_TYPING)
                }
                AvailableCommand.SWITCH_FORWARD -> {
                    Log.d("Keyboard2View", "Executing SWITCH_FORWARD via keyboard service")
                    service.triggerKeyboardEvent(KeyValue.Event.SWITCH_FORWARD)
                }
                AvailableCommand.SWITCH_BACKWARD -> {
                    Log.d("Keyboard2View", "Executing SWITCH_BACKWARD via keyboard service")
                    service.triggerKeyboardEvent(KeyValue.Event.SWITCH_BACKWARD)
                }
                AvailableCommand.TEXT_ASSIST -> {
                    Log.d("Keyboard2View", "Executing TEXT_ASSIST")
                    launchTextAssistActivity(inputConnection)
                }
                AvailableCommand.REPLACE_TEXT -> {
                    Log.d("Keyboard2View", "Executing REPLACE_TEXT")
                    launchReplaceTextActivity(inputConnection)
                }
                AvailableCommand.SHOW_TEXT_MENU -> {
                    Log.d("Keyboard2View", "Executing SHOW_TEXT_MENU")
                    showTextContextMenu(inputConnection)
                }
                AvailableCommand.PRIMARY_LANG_TOGGLE -> {
                    Log.d("Keyboard2View", "Executing PRIMARY_LANG_TOGGLE")
                    togglePrimaryLanguage()
                }
                AvailableCommand.SECONDARY_LANG_TOGGLE -> {
                    Log.d("Keyboard2View", "Executing SECONDARY_LANG_TOGGLE")
                    toggleSecondaryLanguage()
                }
                else -> {
                    if (command != null) {
                        Log.w("Keyboard2View", "Custom swipe command failed to execute: ${mapping.actionValue}")
                    }
                }
            }
        }

        // Provide haptic feedback for successful gesture
        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /**
     * Execute an Editing-type command via InputConnection context menu actions or intents.
     */
    @android.annotation.SuppressLint("InlinedApi")
    private fun executeEditingCommand(editing: KeyValue.Editing, inputConnection: android.view.inputmethod.InputConnection?) {
        if (inputConnection == null) {
            Log.w("Keyboard2View", "Cannot execute editing command: no input connection")
            return
        }

        when (editing) {
            KeyValue.Editing.COPY -> inputConnection.performContextMenuAction(android.R.id.copy)
            KeyValue.Editing.PASTE -> inputConnection.performContextMenuAction(android.R.id.paste)
            KeyValue.Editing.CUT -> inputConnection.performContextMenuAction(android.R.id.cut)
            KeyValue.Editing.SELECT_ALL -> inputConnection.performContextMenuAction(android.R.id.selectAll)
            KeyValue.Editing.SHARE -> inputConnection.performContextMenuAction(android.R.id.shareText)
            KeyValue.Editing.PASTE_PLAIN -> inputConnection.performContextMenuAction(android.R.id.pasteAsPlainText)
            KeyValue.Editing.UNDO -> inputConnection.performContextMenuAction(android.R.id.undo)
            KeyValue.Editing.REDO -> inputConnection.performContextMenuAction(android.R.id.redo)
            KeyValue.Editing.REPLACE -> launchReplaceTextActivity(inputConnection)
            KeyValue.Editing.ASSIST -> launchTextAssistActivity(inputConnection)
            KeyValue.Editing.AUTOFILL -> inputConnection.performContextMenuAction(android.R.id.autofill)
            else -> Log.w("Keyboard2View", "Unhandled editing command: $editing")
        }
    }

    /**
     * Show a message indicating no text is selected for the given action.
     * Uses suggestion bar instead of Toast (suppressed on Android 13+ IME).
     */
    private fun showNoTextSelectedMessage(actionName: String) {
        _keyboard2?.showSuggestionBarMessage("No text selected for $actionName")
    }

    /**
     * Launch text assist activity using ACTION_PROCESS_TEXT intent.
     * This allows apps like Google Assistant, translation services, etc. to process selected text.
     */
    private fun launchTextAssistActivity(inputConnection: android.view.inputmethod.InputConnection) {
        // Get selected text
        val selectedText = inputConnection.getSelectedText(0)?.toString()
        if (selectedText.isNullOrEmpty()) {
            Log.d("Keyboard2View", "No text selected for text assist")
            showNoTextSelectedMessage("Text Assist")
            return
        }

        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_PROCESS_TEXT, selectedText)
                putExtra(android.content.Intent.EXTRA_PROCESS_TEXT_READONLY, false)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Create chooser to let user pick which app to use
            val chooser = android.content.Intent.createChooser(intent, "Process text with...")
            chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            Log.d("Keyboard2View", "Launched text assist chooser for: $selectedText")
        } catch (e: Exception) {
            Log.e("Keyboard2View", "Failed to launch text assist", e)
            // Fallback to context menu action
            inputConnection.performContextMenuAction(android.R.id.textAssist)
        }
    }

    /**
     * Launch replace text activity. Since most apps don't support android.R.id.replaceText,
     * we use ACTION_PROCESS_TEXT with a hint that this is for replacement.
     */
    private fun launchReplaceTextActivity(inputConnection: android.view.inputmethod.InputConnection) {
        // Get selected text
        val selectedText = inputConnection.getSelectedText(0)?.toString()
        if (selectedText.isNullOrEmpty()) {
            Log.d("Keyboard2View", "No text selected for replace")
            showNoTextSelectedMessage("Replace Text")
            return
        }

        try {
            // Use ACTION_PROCESS_TEXT which is more widely supported than replaceText context menu
            val intent = android.content.Intent(android.content.Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_PROCESS_TEXT, selectedText)
                putExtra(android.content.Intent.EXTRA_PROCESS_TEXT_READONLY, false) // Allow replacement
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val chooser = android.content.Intent.createChooser(intent, "Replace text with...")
            chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            Log.d("Keyboard2View", "Launched replace text chooser for: $selectedText")
        } catch (e: Exception) {
            Log.e("Keyboard2View", "Failed to launch replace text", e)
            // Fallback to context menu action
            inputConnection.performContextMenuAction(android.R.id.replaceText)
        }
    }

    /**
     * Show text context menu by selecting the word under cursor.
     * This triggers the native floating toolbar with cut/copy/paste/translate options.
     */
    private fun showTextContextMenu(inputConnection: android.view.inputmethod.InputConnection?) {
        if (inputConnection == null) {
            Log.w("Keyboard2View", "Cannot show text menu: no input connection")
            return
        }

        try {
            // Check if there's already a selection
            val existingSelection = inputConnection.getSelectedText(0)?.toString()
            if (!existingSelection.isNullOrEmpty()) {
                // Already have selection, show message indicating menu should appear
                Log.d("Keyboard2View", "Text already selected, toolbar should be visible")
                _keyboard2?.showSuggestionBarMessage("Selection menu available")
                return
            }

            // No selection - try to select the word at cursor to trigger toolbar
            // Get text around cursor
            val textBefore = inputConnection.getTextBeforeCursor(50, 0)?.toString() ?: ""
            val textAfter = inputConnection.getTextAfterCursor(50, 0)?.toString() ?: ""

            if (textBefore.isEmpty() && textAfter.isEmpty()) {
                _keyboard2?.showSuggestionBarMessage("No text to select")
                return
            }

            // Find word boundaries
            var startOffset = textBefore.length
            var endOffset = 0

            // Find start of word (go backwards from cursor)
            for (i in textBefore.lastIndex downTo 0) {
                if (!textBefore[i].isLetterOrDigit() && textBefore[i] != '\'') {
                    break
                }
                startOffset = i
            }

            // Find end of word (go forwards from cursor)
            for (i in textAfter.indices) {
                if (!textAfter[i].isLetterOrDigit() && textAfter[i] != '\'') {
                    break
                }
                endOffset = i + 1
            }

            // Calculate selection offsets relative to cursor
            val selectBackward = textBefore.length - startOffset
            val selectForward = endOffset

            if (selectBackward == 0 && selectForward == 0) {
                _keyboard2?.showSuggestionBarMessage("No word at cursor")
                return
            }

            // Get extracted text to find cursor position
            val extracted = inputConnection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            if (extracted != null) {
                val cursorPos = extracted.selectionStart
                val wordStart = cursorPos - selectBackward
                val wordEnd = cursorPos + selectForward

                // Select the word using absolute positions
                inputConnection.setSelection(wordStart, wordEnd)
                Log.d("Keyboard2View", "Selected word at positions: $wordStart to $wordEnd")
                _keyboard2?.showSuggestionBarMessage("Word selected")
            } else {
                // Fallback: try double-tap simulation via ctrl+shift+left then shift+right
                // Send Ctrl+Shift+Left to select word left
                val downTime = System.currentTimeMillis()
                val selectWordEvent = android.view.KeyEvent(
                    downTime, downTime,
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                    0,
                    android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_SHIFT_ON
                )
                inputConnection.sendKeyEvent(selectWordEvent)
                inputConnection.sendKeyEvent(android.view.KeyEvent(
                    downTime, downTime,
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                    0,
                    android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_SHIFT_ON
                ))
                _keyboard2?.showSuggestionBarMessage("Word selection attempted")
            }
        } catch (e: Exception) {
            Log.e("Keyboard2View", "Failed to show text menu", e)
            _keyboard2?.showSuggestionBarMessage("Could not select text")
        }
    }

    /**
     * Toggle between two primary languages.
     * Swaps the current primary language with the alternate primary language.
     */
    private fun togglePrimaryLanguage() {
        Log.d("Keyboard2View", "togglePrimaryLanguage() called")
        try {
            val prefs = DirectBootAwarePreferences.get_shared_preferences(context)
            val currentPrimary = prefs.getString("pref_primary_language", "en") ?: "en"
            val alternatePrimary = prefs.getString("pref_primary_language_alt", "es") ?: "es"
            Log.d("Keyboard2View", "Toggle primary: $currentPrimary -> $alternatePrimary")

            // Swap the languages
            prefs.edit()
                .putString("pref_primary_language", alternatePrimary)
                .putString("pref_primary_language_alt", currentPrimary)
                .commit() // Use commit() for synchronous save

            // Show feedback in suggestion bar (Toast suppressed on Android 13+ IME)
            val langName = getLanguageDisplayName(alternatePrimary)
            _keyboard2?.showSuggestionBarMessage("Primary: $langName")
            Log.d("Keyboard2View", "Primary language toggled to: $langName")
        } catch (t: Throwable) {
            // Catch Throwable (not just Exception) to prevent OOM/Error from killing IME
            Log.e("Keyboard2View", "Failed to toggle primary language", t)
            _keyboard2?.showSuggestionBarMessage("Language toggle failed")
        }
    }

    /**
     * Toggle between two secondary languages.
     * Swaps the current secondary language with the alternate secondary language.
     */
    private fun toggleSecondaryLanguage() {
        Log.d("Keyboard2View", "toggleSecondaryLanguage() called")
        try {
            val prefs = DirectBootAwarePreferences.get_shared_preferences(context)
            val currentSecondary = prefs.getString("pref_secondary_language", "none") ?: "none"
            val alternateSecondary = prefs.getString("pref_secondary_language_alt", "none") ?: "none"
            Log.d("Keyboard2View", "Toggle secondary: $currentSecondary -> $alternateSecondary")

            // Swap the languages
            prefs.edit()
                .putString("pref_secondary_language", alternateSecondary)
                .putString("pref_secondary_language_alt", currentSecondary)
                .apply()

            // Show feedback in suggestion bar (Toast suppressed on Android 13+ IME)
            val langName = if (alternateSecondary == "none") "None" else getLanguageDisplayName(alternateSecondary)
            _keyboard2?.showSuggestionBarMessage("Secondary: $langName")
            Log.d("Keyboard2View", "Secondary language toggled to: $langName")
            // PreferenceUIUpdateHandler will automatically reload dictionaries on preference change
        } catch (t: Throwable) {
            // Catch Throwable (not just Exception) to prevent OOM/Error from killing IME
            Log.e("Keyboard2View", "Failed to toggle secondary language", t)
            _keyboard2?.showSuggestionBarMessage("Language toggle failed")
        }
    }

    /**
     * Get display name for a language code.
     */
    private fun getLanguageDisplayName(langCode: String): String {
        return when (langCode) {
            "en" -> "English"
            "es" -> "Spanish"
            "fr" -> "French"
            "de" -> "German"
            "it" -> "Italian"
            "pt" -> "Portuguese"
            "nl" -> "Dutch"
            "id" -> "Indonesian"
            "ms" -> "Malay"
            "tl" -> "Tagalog"
            "sw" -> "Swahili"
            "none" -> "None"
            else -> langCode.uppercase()
        }
    }

    fun setSwipeTypingComponents(predictor: WordPredictor?, keyboard2: CleverKeysService?) {
        _wordPredictor = predictor
        _keyboard2 = keyboard2
    }

    /**
     * Extract real key positions for accurate coordinate mapping
     * Returns map of character to actual center coordinates
     */
    fun getRealKeyPositions(): Map<Char, PointF> {
        val keyPositions = mutableMapOf<Char, PointF>()

        val keyboard = _keyboard
        val tc = _tc
        if (keyboard == null || tc == null) {
            android.util.Log.w("Keyboard2View", "Cannot extract key positions - layout not ready")
            return keyPositions
        }

        var y = _config.marginTop.toFloat()

        for (row in keyboard.rows) {
            var x = _marginLeft

            for (key in row.keys) {
                val xLeft = x + key.shift * _keyWidth
                val xRight = xLeft + key.width * _keyWidth
                val yTop = y + row.shift * tc.row_height
                val yBottom = yTop + row.height * tc.row_height

                // Calculate center coordinates
                val centerX = (xLeft + xRight) / 2f
                val centerY = (yTop + yBottom) / 2f

                // Extract character from key (if alphabetic)
                try {
                    val keyString = key.toString()
                    if (keyString.length == 1 && Character.isLetter(keyString[0])) {
                        val keyChar = keyString.toLowerCase()[0]
                        keyPositions[keyChar] = PointF(centerX, centerY)
                    }
                } catch (e: Exception) {
                    // Skip keys that can't be extracted
                }

                x = xRight
            }

            y += (row.shift + row.height) * tc.row_height
        }

        return keyPositions
    }

    override fun onTouch(v: View?, event: MotionEvent?): Boolean {
        if (event == null) return false

        val action = event.actionMasked

        when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                _pointers.onTouchUp(event.getPointerId(event.actionIndex))
                if (_startShown) {
                    _startShown = false
                    invalidate()
                    // The suggestions take over; if no swipe came of it, tidy the letter away.
                    removeCallbacks(_clearStartHint)
                    postDelayed(_clearStartHint, 700)
                }
            }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(_clearStartHint) // a late "clear" from the last swipe must not wipe this one's hint
                if (SwipeEndCorrector.lastTrail != null) { SwipeEndCorrector.lastTrail = null; invalidate() }
                if (SwipeEndCorrector.showDebug && SwipeEndCorrector.debugText.isNotEmpty()) { SwipeEndCorrector.debugText = ""; invalidate() }
                val p = event.actionIndex
                val tx = event.getX(p)
                val ty = event.getY(p)
                val key = getKeyAtPosition(tx, ty)
                if (action == MotionEvent.ACTION_DOWN) {
                    // Remember which letter key was pressed: it is the first letter of a swipe, no matter what.
                    _startShown = false
                    SwipeEndCorrector.downLetter = null
                    val kv0 = key?.keys?.get(0)
                    if (kv0 != null && kv0.getKind() == KeyValue.Kind.Char) {
                        val c = kv0.getChar().lowercaseChar()
                        if (c in 'a'..'z') {
                            SwipeEndCorrector.downLetter = c; _downX = tx; _downY = ty
                            recordTapForLayout(c, tx, ty)
                        }
                    }
                }
                if (key != null)
                    _pointers.onTouchDown(tx, ty, event.getPointerId(p), key)
            }
            MotionEvent.ACTION_MOVE -> {
                // Android bundles several finger positions into one event, especially on fast swipes.
                // Feed those in-between positions too (oldest first), each with its real time.
                val recognizer = _pointers._swipeRecognizer
                val nowMs = System.currentTimeMillis()
                try {
                    for (h in 0 until event.historySize) {
                        recognizer?.timeOverrideMs = nowMs - (event.eventTime - event.getHistoricalEventTime(h))
                        for (p in 0 until event.pointerCount)
                            _pointers.onTouchMove(event.getHistoricalX(p, h), event.getHistoricalY(p, h), event.getPointerId(p))
                    }
                } finally {
                    recognizer?.timeOverrideMs = 0L
                }
                for (p in 0 until event.pointerCount)
                    _pointers.onTouchMove(event.getX(p), event.getY(p), event.getPointerId(p))
                _curX = event.getX(0); _curY = event.getY(0)
                // Once the finger is clearly swiping, show the letter it started on in the suggestion bar.
                val dl = SwipeEndCorrector.downLetter
                if (dl != null && event.pointerCount == 1) {
                    if (!_startShown && hypot(event.getX(0) - _downX, event.getY(0) - _downY) > 0.4f * _keyWidth) {
                        _startShown = true
                        _shownText = ""
                    }
                    if (_startShown) {
                        // "start -> key under the finger now": the word will begin and end with these.
                        val cur = getKeyAtPosition(event.getX(0), event.getY(0))?.keys?.get(0)
                        val cc = if (cur != null && cur.getKind() == KeyValue.Kind.Char) cur.getChar().lowercaseChar() else null
                        val text = if (cc != null && cc in 'a'..'z' && cc != dl) "$dl \u2192 $cc" else "$dl"
                        if (text != _shownText) {
                            _shownText = text
                            SwipeEndCorrector.onStartKey?.invoke(text)
                        }
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                _pointers.onTouchCancel()
            }
            else -> return false
        }
        return true
    }

    /**
     * Centre of every letter key, worked out with exactly the same geometry as touch handling
     * (getRowAtPosition / getKeyAtPosition), so swipe code and the visible keys always agree.
     */
    fun letterCenters(): Map<Char, PointF>? {
        val keyboard = _keyboard ?: return null
        val tc = _tc ?: return null
        if (_keyWidth <= 0f) return null
        val marginLeft = maxOf(_config.margin_left, _insets_left.toFloat())
        var y = _config.marginTop.toFloat()
        val out = HashMap<Char, PointF>()
        for (row in keyboard.rows) {
            val top = y + row.shift * tc.row_height
            val cy = top + row.height * tc.row_height / 2f
            var x = marginLeft
            for (key in row.keys) {
                val left = x + key.shift * _keyWidth
                val cx = left + key.width * _keyWidth / 2f
                val kv = key.keys[0]
                if (kv != null && kv.getKind() == KeyValue.Kind.Char) out[kv.getChar()] = PointF(cx, cy)
                x = left + key.width * _keyWidth
            }
            y = top + row.height * tc.row_height
        }
        return out
    }

    /** Remembers where this letter was pressed (in layout units) for "my layout". */
    private fun recordTapForLayout(c: Char, tx: Float, ty: Float) {
        if (!AdaptiveLayout.learnTaps) return
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return
        val tc = _tc ?: return
        if (_keyWidth <= 0f || tc.row_height <= 0f) return
        val block = AdaptiveLayout.blockTopUnits(_keyboard)
        if (block < 0f) return
        val marginLeft = maxOf(_config.margin_left, _insets_left.toFloat())
        val xu = (tx - marginLeft) / _keyWidth
        val yu = (ty - _config.marginTop.toFloat()) / tc.row_height - block
        AdaptiveLayout.recordTap(context, c, xu, yu)
    }

    private var _startShown = false
    private val _clearStartHint = Runnable { SwipeEndCorrector.onStartKey?.invoke(null) }
    private var _shownText = ""
    private var _downX = 0f
    private var _downY = 0f

    private fun getRowAtPosition(ty: Float): KeyboardData.Row? {
        val keyboard = _keyboard ?: return null
        val tc = _tc ?: return null

        var y = _config.marginTop.toFloat()

        if (ty < y) {
            return null
        }

        for (row in keyboard.rows) {
            val rowBottom = y + (row.shift + row.height) * tc.row_height

            if (ty < rowBottom) {
                return row
            }
            y = rowBottom
        }

        return null
    }

    private fun getKeyAtPosition(tx: Float, ty: Float): KeyboardData.Key? {
        val row = getRowAtPosition(ty)
        // CRITICAL FIX: Calculate margin dynamically to avoid stale _marginLeft from delayed onMeasure
        val currentMarginLeft = maxOf(_config.margin_left, _insets_left.toFloat())
        var x = currentMarginLeft

        if (row == null) {
            if (BuildConfig.ENABLE_VERBOSE_LOGGING) android.util.Log.e("SWIPE_LAG_DEBUG", "❌ No row found for y=$ty (marginTop=${_config.marginTop})")
            return null
        }

        // Check if this row contains 'a' and 'l' keys (middle letter row in QWERTY)
        val hasAAndLKeys = rowContainsAAndL(row)
        var aKey: KeyboardData.Key? = null
        var lKey: KeyboardData.Key? = null

        if (hasAAndLKeys) {
            // Find the 'a' and 'l' keys in this row
            for (key in row.keys) {
                if (isCharacterKey(key, 'a')) aKey = key
                if (isCharacterKey(key, 'l')) lKey = key
            }
        }

        // Check if touch is before the first key and we have 'a' key - extend its touch zone
        if (tx < x && aKey != null) {
            return aKey
        }

        if (tx < x) {
            return null
        }

        for (key in row.keys) {
            val xLeft = x + key.shift * _keyWidth
            val xRight = xLeft + key.width * _keyWidth

            // GAP FIX: If touch is in the gap before this key (xLeft),
            // consider it part of this key for swiping purposes.
            if (tx < xRight) {
                return key
            }
            x = xRight
        }

        // GAP FIX: If we reached here, tx > last key's right edge.
        // Return the last key in the row to handle right-margin slop.
        if (row.keys.isNotEmpty()) {
            return row.keys[row.keys.size - 1]
        }

        return null
    }

    /**
     * Check if this row contains both 'a' and 'l' keys (the middle QWERTY row)
     */
    private fun rowContainsAAndL(row: KeyboardData.Row): Boolean {
        var hasA = false
        var hasL = false
        for (key in row.keys) {
            if (isCharacterKey(key, 'a')) hasA = true
            if (isCharacterKey(key, 'l')) hasL = true
            if (hasA && hasL) return true
        }
        return false
    }

    /**
     * Check if a key represents the specified character
     */
    private fun isCharacterKey(key: KeyboardData.Key, character: Char): Boolean {
        val kv = key.keys[0] ?: return false
        return kv.getKind() == KeyValue.Kind.Char && kv.getChar() == character
    }

    private fun vibrate(event: HapticEvent = HapticEvent.KEY_PRESS) {
        VibratorCompat.vibrate(this, _config, event)
    }

    /**
     * Trigger haptic feedback from external components (e.g., SuggestionBridge).
     * @param event The haptic event type to trigger
     */
    fun triggerHaptic(event: HapticEvent) {
        vibrate(event)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val keyboard = _keyboard
        if (keyboard == null) {
            // CRITICAL: Must call setMeasuredDimension even when keyboard is null
            // to prevent IllegalStateException crash during theme changes
            setMeasuredDimension(0, 0)
            return
        }

        var width = MeasureSpec.getSize(wSpec)

        // CRITICAL FIX: If measure returns 0, preserve existing valid keyWidth
        if (width == 0 && _keyWidth > 0) {
            // Reconstruct width from existing keyWidth
            width = (_keyWidth * keyboard.keysWidth + _marginLeft + _marginRight).toInt()
        }

        // FIX: If insets haven't been applied yet, try to get them from root window
        // This fixes keyboard appearing behind nav bar on very first load
        if (_insets_bottom == 0 && android.os.Build.VERSION.SDK_INT >= 23) {
            rootWindowInsets?.let { wi ->
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val insets = wi.getInsets(android.view.WindowInsets.Type.systemBars())
                    _insets_bottom = insets.bottom
                    _insets_left = insets.left
                    _insets_right = insets.right
                } else if (android.os.Build.VERSION.SDK_INT >= 29) {
                    @Suppress("DEPRECATION")
                    val insets = wi.systemWindowInsets
                    _insets_bottom = insets.bottom
                    _insets_left = insets.left
                    _insets_right = insets.right
                } else {
                    // API 23-28: Use individual deprecated methods
                    @Suppress("DEPRECATION")
                    _insets_bottom = wi.systemWindowInsetBottom
                    @Suppress("DEPRECATION")
                    _insets_left = wi.systemWindowInsetLeft
                    @Suppress("DEPRECATION")
                    _insets_right = wi.systemWindowInsetRight
                }
            }
        }

        _marginLeft = maxOf(_config.margin_left, _insets_left.toFloat())
        _marginRight = maxOf(_config.margin_right, _insets_right.toFloat())
        _marginBottom = _config.margin_bottom + _insets_bottom.toFloat()

        // Only recalculate keyWidth if we have a valid new width
        if (width > 0) {
            _keyWidth = (width - _marginLeft - _marginRight) / keyboard.keysWidth
        }

        // Include config.version to invalidate cache when any config changes (e.g., keyboard height)
        val cacheKey = "${keyboard.name ?: ""}_${_keyWidth}_${_config.version}"
        _tc = _themeCache.get(cacheKey) ?: run {
            val computed = Theme.Computed(_theme, _config, _keyWidth, keyboard)
            _themeCache.put(cacheKey, computed)
            computed
        }

        val tc = _tc!!

        // Compute the size of labels
        val labelBaseSize = minOf(
            tc.row_height - tc.vertical_margin,
            (width / 10 - tc.horizontal_margin) * 3 / 2
        ) * _config.characterSize
        _mainLabelSize = labelBaseSize * _config.labelTextSize
        // #133: secondary (flick) labels scale independently of the primary
        // label via secondary_label_size_scale (default 1.0 = unchanged).
        _subLabelSize = labelBaseSize * _config.sublabelTextSize * _config.secondary_label_size_scale

        val height = (tc.row_height * keyboard.keysHeight + _config.marginTop + _marginBottom).toInt()
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (!changed)
            return
        if (VERSION.SDK_INT >= 29) {
            // Disable the back-gesture on the keyboard area
            val keyboard_area = Rect(
                left + _marginLeft.toInt(),
                top + _config.marginTop.toInt(),
                right - _marginRight.toInt(),
                bottom - _marginBottom.toInt()
            )
            systemGestureExclusionRects = listOf(keyboard_area)
        }

        // Push current layout's key positions to the autocorrect adjacency
        // model so non-QWERTY layouts (AZERTY, QWERTZ, Dvorak, Colemak,
        // user-custom) get adjacency-aware scoring. `getRealKeyPositions`
        // returns an empty map when the layout isn't ready yet — the
        // setter falls back to the QWERTY default in that case.
        try {
            val realPositions = getRealKeyPositions()
            val adjacencyPositions = realPositions.mapValues { (_, pt) -> pt.x to pt.y }
            tribixbite.cleverkeys.autocorrect.KeyAdjacency.setLayout(adjacencyPositions)
        } catch (e: Exception) {
            android.util.Log.w("Keyboard2View",
                "Failed to push layout to KeyAdjacency: ${e.message}")
        }
    }

    override fun onApplyWindowInsets(wi: WindowInsets?): WindowInsets? {
        if (wi == null) return wi

        val prevBottom = _insets_bottom
        val prevLeft = _insets_left
        val prevRight = _insets_right

        // API 30+: Use modern WindowInsets.Type API
        if (VERSION.SDK_INT >= 30) {
            val insets_types = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            val insets = wi.getInsets(insets_types)
            _insets_left = insets.left
            _insets_right = insets.right
            _insets_bottom = insets.bottom
        }
        // API 29: Use deprecated systemWindowInsets property (returns Insets)
        else if (VERSION.SDK_INT >= 29) {
            @Suppress("DEPRECATION")
            val insets = wi.systemWindowInsets
            _insets_left = insets.left
            _insets_right = insets.right
            _insets_bottom = insets.bottom
        }
        // API 21-28: Use individual deprecated methods (getSystemWindowInsets() not available)
        else if (VERSION.SDK_INT >= 21) {
            @Suppress("DEPRECATION")
            _insets_left = wi.systemWindowInsetLeft
            @Suppress("DEPRECATION")
            _insets_right = wi.systemWindowInsetRight
            @Suppress("DEPRECATION")
            _insets_bottom = wi.systemWindowInsetBottom
        }

        // CRITICAL: If insets changed, request re-layout to recalculate keyboard position
        // Without this, keyboard may appear below nav bar on first load
        if (_insets_bottom != prevBottom || _insets_left != prevLeft || _insets_right != prevRight) {
            requestLayout()
        }

        return WindowInsets.CONSUMED
    }

    override fun onDraw(canvas: Canvas) {
        val keyboard = _keyboard ?: return
        val tc = _tc ?: return

        // Set keyboard background opacity
        background?.alpha = _config.keyboardOpacity
        var y = tc.margin_top

        // Emoji pages: the top row (recently used) and the category row are tinted, and each of the
        // three sections is named in the small gap above it.
        val lastRowIdx = keyboard.rows.size - 1
        val emojiLayout = keyboard.rows.lastOrNull()?.keys?.any { isEmojiCatKey(it.keys[0]) } == true
        var rowIdx = -1

        for (row in keyboard.rows) {
            rowIdx++
            val gapTop = y
            y += row.shift * tc.row_height
            if (emojiLayout && row.shift > 0f) {
                drawSectionName(canvas, _marginLeft + tc.margin_left, gapTop, y,
                    when (rowIdx) { 0 -> "Recently used"; 1 -> "Emojis"; lastRowIdx -> "Categories"; else -> null })
            }
            var x = _marginLeft + tc.margin_left
            val keyH = row.height * tc.row_height - tc.vertical_margin

            for (k in row.keys) {
                x += k.shift * _keyWidth
                val keyW = _keyWidth * k.width - tc.horizontal_margin
                val isKeyDown = _pointers.isKeyDown(k)
                val tc_key = if (isKeyDown) tc.key_activated else tc.key

                var bg = samsungKeyColor(k.keys[0], isKeyDown)
                if (bg == 0 && emojiLayout && !isKeyDown) {
                    bg = when {
                        rowIdx == 0 -> 0xFF4A4023.toInt() // recently used: warm
                        rowIdx == lastRowIdx && isEmojiCatKey(k.keys[0]) -> 0xFF26364F.toInt() // categories: blue
                        else -> 0
                    }
                }
                drawKeyFrame(canvas, x, y, keyW, keyH, tc_key, bg)
                val mainKv = k.keys[0]
                if (mainKv != null && mainKv.getKind() == KeyValue.Kind.Char && mainKv.getChar() == ' ') {
                    // Samsung-style language name on the space bar
                    val sp = tc_key.label_paint(false, _theme.labelColor, scaleTextSize(mainKv, false))
                    canvas.drawText("English (UK)", keyW / 2f + x, (keyH - sp.ascent() - sp.descent()) / 2f + y, sp)
                } else if (mainKv != null && isEnterOrAction(mainKv) &&
                    _config.actionLabel?.equals("Search", ignoreCase = true) == true) {
                    drawSearchIcon(canvas, keyW / 2f + x, keyH / 2f + y, keyH)
                } else if (mainKv != null)
                    drawLabel(canvas, mainKv, keyW / 2f + x, y, keyH, isKeyDown, tc_key)
                for (i in 1..8) {
                    if (k.keys[i] != null)
                        drawSubLabel(canvas, k.keys[i]!!, x, y, keyW, keyH, i, isKeyDown, tc_key)
                }
                // Draw custom short swipe mappings (override existing sublabels with accent color)
                drawCustomMappings(canvas, k, x, y, keyW, keyH, tc)
                drawIndication(canvas, k, x, y, keyW, keyH, tc)
                x += _keyWidth * k.width
            }
            y += row.height * tc.row_height
        }

        // Draw swipe trail if swipe typing is enabled and active
        if (_config.swipe_typing_enabled && _swipeRecognizer != null && _swipeRecognizer!!.isSwipeTyping()) {
            drawSwipeTrail(canvas)
        } else {
            drawKeptTrail(canvas)
            drawSwipeDebug(canvas)
        }
        drawFingerHint(canvas)
    }

    private fun isEmojiCatKey(kv: KeyValue?): Boolean =
        kv != null && kv.getKind() == KeyValue.Kind.Event && kv.getEvent().name.startsWith("EMOJI_CAT")

    private val _sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }

    /** Small section name written in the gap between rows on the emoji pages. */
    private fun drawSectionName(canvas: Canvas, x: Float, top: Float, bottom: Float, text: String?) {
        if (text == null) return
        val h = bottom - top
        if (h < 8f) return
        _sectionPaint.textSize = h * 0.62f
        _sectionPaint.color = (_theme.labelColor and 0x00FFFFFF) or (0xB0 shl 24)
        val dens = resources.displayMetrics.density
        canvas.drawText(text, x + 6f * dens, top + h / 2f - (_sectionPaint.ascent() + _sectionPaint.descent()) / 2f, _sectionPaint)
    }

    private val _pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF21E1E1E.toInt(); style = Paint.Style.FILL }
    private val _pillEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF4285F4.toInt(); style = Paint.Style.STROKE }
    private val _pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); typeface = android.graphics.Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
    }

    /** "first letter -> current letter" in a small pill floating just above the finger while swiping. */
    private fun drawFingerHint(canvas: Canvas) {
        // The first letter -> current letter hint now lives in the suggestion bar (where you look while
        // swiping), so nothing is drawn above the finger any more.
        if (true) return
        if (!_startShown || _shownText.isEmpty()) return
        val dens = resources.displayMetrics.density
        _pillText.textSize = 24f * dens
        _pillEdge.strokeWidth = 2f * dens
        val tw = _pillText.measureText(_shownText)
        val padX = 14f * dens
        val h = 44f * dens
        val w = tw + 2 * padX
        var cx = _curX
        cx = cx.coerceIn(w / 2f + 2f * dens, (width - w / 2f - 2f * dens).coerceAtLeast(w / 2f))
        // Above the finger (clear of the fingertip), but never off the top of the keyboard.
        var top = _curY - 90f * dens - h
        if (top < 2f * dens) top = 2f * dens
        val r = h / 2f
        canvas.drawRoundRect(cx - w / 2f, top, cx + w / 2f, top + h, r, r, _pillBg)
        canvas.drawRoundRect(cx - w / 2f, top, cx + w / 2f, top + h, r, r, _pillEdge)
        canvas.drawText(_shownText, cx, top + h / 2f - (_pillText.ascent() + _pillText.descent()) / 2f, _pillText)
    }

    private var _curX = 0f
    private var _curY = 0f
    private val _gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val _hlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val _gradHsv = floatArrayOf(0f, 0.85f, 1f)

    /** Trail drawn in short pieces whose colour runs blue -> purple from start to end; later pieces sit on top. */
    private fun drawGradientPath(canvas: Canvas, pts: List<PointF>, width: Float) {
        val n = pts.size
        if (n < 2) return
        _gradPaint.strokeWidth = width
        for (i in 1 until n) {
            val t = i.toFloat() / (n - 1)
            // #4285F4 (the search-magnifier blue) fading into purple #9B3DD6
            val r = (0x42 + (0x9B - 0x42) * t).toInt()
            val g = (0x85 + (0x3D - 0x85) * t).toInt()
            val b = (0xF4 + (0xD6 - 0xF4) * t).toInt()
            _gradPaint.color = android.graphics.Color.argb(235, r, g, b)
            canvas.drawLine(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y, _gradPaint)
        }
    }

    /** While swiping: start key glows green, the key under the finger glows yellow. */
    private fun drawKeyHighlights(canvas: Canvas) {
        if (!SwipeEndCorrector.highlightKeys) return
        val lc = letterCenters() ?: return
        val q = lc['q']
        val a = lc['a']
        val halfH = (if (q != null && a != null) abs(a.y - q.y) else _keyWidth * 1.2f) / 2f * 0.94f
        val halfW = _keyWidth / 2f * 0.94f
        val r = 8f * resources.displayMetrics.density
        val start = SwipeEndCorrector.downLetter
        var cur: Char? = null
        for ((c, p) in lc) {
            if (c in 'a'..'z' && abs(_curX - p.x) <= _keyWidth / 2f && abs(_curY - p.y) <= halfH / 0.94f) { cur = c; break }
        }
        fun glow(c: Char?, argb: Int) {
            val p = if (c != null) lc[c] else null
            if (p == null) return
            _hlPaint.color = argb
            canvas.drawRoundRect(p.x - halfW, p.y - halfH, p.x + halfW, p.y + halfH, r, r, _hlPaint)
        }
        glow(start, 0x7030D158)
        if (cur != null && cur != start) glow(cur, 0x80FFD60A.toInt())
    }

    private val _dbgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFF00.toInt(); typeface = android.graphics.Typeface.MONOSPACE }
    private val _dbgBg = Paint().apply { color = 0xCC000000.toInt() }

    /** Debug overlay (Swipe Training screen -> show swipe debug): what the swipe logic decided. */
    private fun drawSwipeDebug(canvas: Canvas) {
        // The debug text now lives in a strip above the keyboard (see SuggestionBarInitializer), not on the keys.
        if (true) return
        if (!SwipeEndCorrector.showDebug) return
        val text = SwipeEndCorrector.debugText.ifEmpty { "swipe debug on (build ${SwipeEndCorrector.BUILD_TAG}) - swipe a word" }
        val dens = resources.displayMetrics.density
        _dbgPaint.textSize = 10f * dens
        val lines = text.split('\n').filter { it.isNotEmpty() }
        val lh = _dbgPaint.textSize * 1.2f
        canvas.drawRect(0f, 0f, width.toFloat(), lh * lines.size + 6f * dens, _dbgBg)
        lines.forEachIndexed { i, l -> canvas.drawText(l, 4f * dens, lh * (i + 1), _dbgPaint) }
    }

    /** Last swipe's trail, kept visible until the next touch (setting lives on the Swipe Training screen). */
    private fun drawKeptTrail(canvas: Canvas) {
        if (!SwipeEndCorrector.keepTrail) return
        val pts = SwipeEndCorrector.lastTrail ?: return
        if (pts.size < 2) return
        val paint = _swipeTrailPaint ?: return
        _swipeTrailPath.rewind()
        _swipeTrailPath.moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) _swipeTrailPath.lineTo(pts[i].x, pts[i].y)
        if (SwipeEndCorrector.gradientTrail) drawGradientPath(canvas, pts, paint.strokeWidth)
        else canvas.drawPath(_swipeTrailPath, paint)
        val dens = resources.displayMetrics.density

        // Green arrowhead where the swipe started, red where it ended.
        drawArrowHead(canvas, pts[0].x, pts[0].y, pts, 0, 16f * dens, _arrowStartPaint, true)
        drawArrowHead(canvas, pts[pts.size - 1].x, pts[pts.size - 1].y, pts, pts.size - 2, 16f * dens, _arrowEndPaint)
    }

    /** Chevron at (x, y) pointing along the trail, direction taken from a short stretch around index [i]. */
    private fun drawArrowHead(canvas: Canvas, x: Float, y: Float, pts: List<PointF>, i: Int, size: Float, paint: Paint, pointBack: Boolean = false) {
        var j = i + 1
        var from = i.coerceAtLeast(0)
        // Look ahead to a point a little way along, so tiny jitters don't spin the arrow.
        while (j < pts.size - 1 && hypot(pts[j].x - x, pts[j].y - y) < size) j++
        j = j.coerceAtMost(pts.size - 1)
        if (j == from) from = (j - 1).coerceAtLeast(0)
        var dx = pts[j].x - pts[from].x
        var dy = pts[j].y - pts[from].y
        val len = hypot(dx, dy)
        if (len <= 0f) return
        dx /= len
        dy /= len
        val ang = 0.5f // about 28 degrees each side
        val c = kotlin.math.cos(ang)
        val sn = kotlin.math.sin(ang)
        // Rotate the reversed direction by +/- ang to get the two chevron arms.
        // The end marker points the way the finger went; the start marker points back at the key it started on.
        val bx = if (pointBack) dx else -dx
        val by = if (pointBack) dy else -dy
        canvas.drawLine(x, y, x + (bx * c - by * sn) * size, y + (bx * sn + by * c) * size, paint)
        canvas.drawLine(x, y, x + (bx * c + by * sn) * size, y + (-bx * sn + by * c) * size, paint)
    }

    private fun arrowPaintOf(argb: Int, widthDp: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = argb
        style = Paint.Style.STROKE
        strokeWidth = widthDp * Resources.getSystem().displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val _arrowStartPaint = arrowPaintOf(0xFF30D158.toInt(), 5f)
    private val _arrowEndPaint = arrowPaintOf(0xFFFF453A.toInt(), 5f)

    private val _arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f * Resources.getSystem().displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }

    private val _startDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD60A.toInt()
        style = Paint.Style.FILL
    }

    /**
     * Draw swipe trail without allocations.
     * Reuses _swipeTrailPath and directly accesses swipe path to avoid copying.
     * Supports glow, solid, fade, rainbow, and none effects.
     */
    private fun drawSwipeTrail(canvas: Canvas) {
        // Check if trail is enabled
        if (_config?.swipe_trail_enabled == false) return

        val recognizer = _swipeRecognizer ?: return
        val swipePath = recognizer.getSwipePath()
        if (swipePath.size < 2)
            return

        // Reuse the path object - reset it instead of allocating new one
        _swipeTrailPath.rewind()

        val firstPoint = swipePath[0]
        _swipeTrailPath.moveTo(firstPoint.x, firstPoint.y)

        for (i in 1 until swipePath.size) {
            val point = swipePath[i]
            _swipeTrailPath.lineTo(point.x, point.y)
        }

        val paint = _swipeTrailPaint ?: return

        // Handle rainbow effect with cycling colors
        if (_config?.swipe_trail_effect == "rainbow") {
            val hue = (System.currentTimeMillis() % 3600) / 10f // 0-360 cycling
            paint.color = android.graphics.Color.HSVToColor(200, floatArrayOf(hue, 0.8f, 1.0f))
        }

        if (SwipeEndCorrector.gradientTrail) drawGradientPath(canvas, swipePath, paint.strokeWidth)
        else canvas.drawPath(_swipeTrailPath, paint)

        // Handle sparkle effect
        if (_config?.swipe_trail_effect == "sparkle") {
            val time = System.currentTimeMillis()
            val originalColor = paint.color
            val originalStrokeWidth = paint.strokeWidth
            val originalAlpha = paint.alpha
            
            paint.color = android.graphics.Color.WHITE
            paint.style = Paint.Style.FILL
            
            // Draw sparkles along the path ("Twinkly fairy dust")
            // High density on trail, fading out to create "emanating" effect
            val maxSpread = 40 // Max reach, but heavily concentrated at center
            
            for (i in 0 until swipePath.size) {
                val point = swipePath[i]
                
                // Draw 3 particles per point for dense core
                for (j in 0..2) {
                    // Stable position based on index so particles stick to trail
                    val posSeed = (i * 31337) + (j * 719)
                    
                    // Generate pseudo-random -1.0 to 1.0
                    val rX = ((posSeed % 200) - 100) / 100f
                    val rY = (((posSeed / 100) % 200) - 100) / 100f
                    
                    // Apply concentration (signed square): pushes values much closer to 0 (center)
                    // This ensures "mostly present on the trail" while allowing occasional outliers
                    val offsetX = rX * kotlin.math.abs(rX) * maxSpread
                    val offsetY = rY * kotlin.math.abs(rY) * maxSpread
                    
                    // Calculate distance factor (0.0 at center, 1.0 at edge)
                    val distFactor = (kotlin.math.abs(rX) + kotlin.math.abs(rY)) / 2f
                    
                    // Pulse animation (Slower)
                    val pulseSpeed = 0.002f
                    val pulsePhase = (i * 5 + j * 100).toFloat()
                    val pulse = (kotlin.math.sin(time * pulseSpeed + pulsePhase) + 1f) / 2f
                    
                    // Size: Larger at center (up to ~3.5px), tiny at edges (~0.5px)
                    val baseSize = 2.8f * (1f - distFactor * 0.8f)
                    val size = (baseSize * (0.7f + pulse * 0.6f)).coerceAtLeast(0.5f)
                    
                    // Alpha: High at center (core), fading out edges to avoid "heavy footprint"
                    val baseAlpha = 220 * (1f - distFactor) 
                    paint.alpha = (baseAlpha * (0.5f + pulse * 0.5f)).toInt().coerceIn(0, 255)
                    
                    canvas.drawCircle(point.x + offsetX, point.y + offsetY, size, paint)
                }
            }
            
            // Restore paint
            paint.color = originalColor
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = originalStrokeWidth
            paint.alpha = originalAlpha
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        SwipeEndCorrector.lastTrail = null
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // Keyboard hidden: forget the kept swipe trail.
        if (visibility != View.VISIBLE) SwipeEndCorrector.lastTrail = null
    }

    /** Draw borders and background of the key. */
    private val _searchIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF3E91FF.toInt()
    }

    private fun isEnterOrAction(kv: KeyValue): Boolean =
        (kv.getKind() == KeyValue.Kind.Keyevent && kv.getKeyevent() == android.view.KeyEvent.KEYCODE_ENTER) ||
        (kv.getKind() == KeyValue.Kind.Event && kv.getEvent() == KeyValue.Event.ACTION)

    /** Blue magnifying glass, drawn centred on (cx, cy). */
    private fun drawSearchIcon(canvas: Canvas, cx: Float, cy: Float, keyH: Float) {
        val r = keyH * 0.17f
        _searchIconPaint.strokeWidth = keyH * 0.07f
        canvas.drawCircle(cx - r * 0.3f, cy - r * 0.3f, r, _searchIconPaint)
        canvas.drawLine(cx + r * 0.45f, cy + r * 0.45f, cx + r * 1.35f, cy + r * 1.35f, _searchIconPaint)
    }

    /** Samsung look: darker (#171717) shift/backspace/switch keys, blue enter/action key. 0 = default colour. */
    private fun samsungKeyColor(kv: KeyValue?, isKeyDown: Boolean): Int {
        if (kv == null || isKeyDown) return 0
        return when (kv.getKind()) {
            KeyValue.Kind.Modifier -> 0xFF171717.toInt()
            KeyValue.Kind.Event -> when (kv.getEvent()) {
                KeyValue.Event.ACTION -> 0xFF171717.toInt()
                KeyValue.Event.SWITCH_NUMERIC -> 0xFF171717.toInt()
                else -> 0
            }
            KeyValue.Kind.Keyevent -> when (kv.getKeyevent()) {
                android.view.KeyEvent.KEYCODE_DEL -> 0xFF171717.toInt()
                android.view.KeyEvent.KEYCODE_ENTER -> 0xFF171717.toInt()
                else -> 0
            }
            else -> 0
        }
    }

    private fun drawKeyFrame(canvas: Canvas, x: Float, y: Float, keyW: Float, keyH: Float, tc: Theme.Computed.Key, bgOverride: Int = 0) {
        if (bgOverride != 0) {
            val saved = tc.bg_paint.color
            tc.bg_paint.color = bgOverride
            drawKeyFrameInner(canvas, x, y, keyW, keyH, tc)
            tc.bg_paint.color = saved
        } else drawKeyFrameInner(canvas, x, y, keyW, keyH, tc)
    }

    private fun drawKeyFrameInner(canvas: Canvas, x: Float, y: Float, keyW: Float, keyH: Float, tc: Theme.Computed.Key) {
        val r = tc.border_radius
        val w = tc.border_width
        val padding = w / 2f
        _tmpRect.set(x + padding, y + padding, x + keyW - padding, y + keyH - padding)
        canvas.drawRoundRect(_tmpRect, r, r, tc.bg_paint)
        if (w > 0f) {
            canvas.drawRoundRect(_tmpRect, r, r, tc.border_paint)
        }
    }

    private fun labelColor(k: KeyValue, isKeyDown: Boolean, sublabel: Boolean): Int {
        if (isKeyDown) {
            val flags = _pointers.getKeyFlags(k)
            if (flags != -1) {
                if ((flags and Pointers.FLAG_P_LOCKED) != 0)
                    return _theme.lockedColor
                return _theme.activatedColor
            }
        }
        // Samsung look: shift / backspace / enter icons are bright, not dimmed like secondary labels.
        if (!sublabel && samsungKeyColor(k, false) != 0) return _theme.labelColor
        // Page / layout switch keys (!#1, 1/2, 2/2, ABC, arrows) are bright too.
        if (!sublabel && k.getKind() == KeyValue.Kind.Event) return _theme.labelColor
        if (k.hasFlagsAny(KeyValue.FLAG_SECONDARY or KeyValue.FLAG_GREYED)) {
            if (k.hasFlagsAny(KeyValue.FLAG_GREYED))
                return _theme.greyedLabelColor
            return _theme.secondaryLabelColor
        }
        return if (sublabel) _theme.subLabelColor else _theme.labelColor
    }

    private fun drawLabel(canvas: Canvas, kv: KeyValue, x: Float, y: Float, keyH: Float, isKeyDown: Boolean, tc: Theme.Computed.Key) {
        val modifiedKv = modifyKey(kv, _mods) ?: return
        val textSize = scaleTextSize(modifiedKv, true)
        val p = tc.label_paint(modifiedKv.hasFlagsAny(KeyValue.FLAG_KEY_FONT), labelColor(modifiedKv, isKeyDown, false), textSize)
        canvas.drawText(modifiedKv.getString(), x, (keyH - p.ascent() - p.descent()) / 2f + y, p)
    }

    private fun drawSubLabel(canvas: Canvas, kv: KeyValue, x: Float, y: Float, keyW: Float, keyH: Float, sub_index: Int, isKeyDown: Boolean, tc: Theme.Computed.Key) {
        val a = LABEL_POSITION_H[sub_index]
        val v = LABEL_POSITION_V[sub_index]
        val modifiedKv = modifyKey(kv, _mods) ?: return
        val textSize = scaleTextSize(modifiedKv, false)
        val p = tc.sublabel_paint(modifiedKv.hasFlagsAny(KeyValue.FLAG_KEY_FONT), labelColor(modifiedKv, isKeyDown, true), textSize, a)
        val subPadding = _config.keyPadding
        var yPos = y
        var xPos = x

        yPos += when (v) {
            Vertical.CENTER -> (keyH - p.ascent() - p.descent()) / 2f
            Vertical.TOP -> subPadding - p.ascent()
            Vertical.BOTTOM -> keyH - subPadding - p.descent()
        }

        xPos += when (a) {
            Paint.Align.CENTER -> keyW / 2f
            Paint.Align.LEFT -> subPadding
            Paint.Align.RIGHT -> keyW - subPadding
        }

        val label = modifiedKv.getString()
        var label_len = label.length
        // Limit the label of string keys to 3 characters
        if (label_len > 3 && modifiedKv.getKind() == KeyValue.Kind.String)
            label_len = 3
        canvas.drawText(label, 0, label_len, xPos, yPos, p)
    }

    /**
     * Draw custom short swipe mappings for a key.
     * Custom mappings are drawn with accent color to distinguish from built-in mappings.
     */
    private fun drawCustomMappings(
        canvas: Canvas,
        k: KeyboardData.Key,
        x: Float,
        y: Float,
        keyW: Float,
        keyH: Float,
        tc: Theme.Computed
    ) {
        // Get the key identifier from the main key (index 0)
        val mainKey = k.keys[0] ?: return
        val keyCode = mainKey.getString().lowercase()

        // Skip if empty or too long (likely a special key)
        if (keyCode.isEmpty() || keyCode.length > 4) return

        // Get custom mappings for this key
        val customMappings = _shortSwipeManager.getMappingsForKey(keyCode)
        if (customMappings.isEmpty()) return

        // Use same color as default sublabels for visual consistency
        val sublabelColor = _theme.subLabelColor

        for ((direction, mapping) in customMappings) {
            val subIndex = directionToSubIndex(direction)
            if (subIndex < 1 || subIndex > 8) continue

            // Draw the custom mapping label (matches default sublabel font size and color)
            drawCustomSubLabel(
                canvas,
                mapping.displayText,
                x, y, keyW, keyH,
                subIndex,
                sublabelColor,
                tc.key,
                mapping.useKeyFont
            )
        }
    }

    /**
     * Convert SwipeDirection to sublabel index (1-8).
     * Layout: 1=NW, 2=NE, 3=SW, 4=SE, 5=W, 6=E, 7=N, 8=S
     */
    private fun directionToSubIndex(direction: SwipeDirection): Int {
        return when (direction) {
            SwipeDirection.NW -> 1
            SwipeDirection.NE -> 2
            SwipeDirection.SW -> 3
            SwipeDirection.SE -> 4
            SwipeDirection.W -> 5
            SwipeDirection.E -> 6
            SwipeDirection.N -> 7
            SwipeDirection.S -> 8
        }
    }

    /**
     * Draw a custom sublabel with specific color (for custom short swipe mappings).
     * @param useKeyFont Whether to use the special keyboard icon font
     */
    private fun drawCustomSubLabel(
        canvas: Canvas,
        label: String,
        x: Float,
        y: Float,
        keyW: Float,
        keyH: Float,
        sub_index: Int,
        color: Int,
        tc_key: Theme.Computed.Key,
        useKeyFont: Boolean = false
    ) {
        val a = LABEL_POSITION_H[sub_index]
        val v = LABEL_POSITION_V[sub_index]
        // Apply smaller font scaling for icon-font labels (0.75f) to match built-in sublabels with FLAG_SMALLER_FONT
        val textSize = if (useKeyFont) _subLabelSize * 0.75f else _subLabelSize

        // Use the theme's sublabel_paint for consistent font selection
        val paint = tc_key.sublabel_paint(useKeyFont, color, textSize, a)

        val subPadding = _config.keyPadding
        var yPos = y
        var xPos = x

        yPos += when (v) {
            Vertical.CENTER -> (keyH - paint.ascent() - paint.descent()) / 2f
            Vertical.TOP -> subPadding - paint.ascent()
            Vertical.BOTTOM -> keyH - subPadding - paint.descent()
        }

        xPos += when (a) {
            Paint.Align.CENTER -> keyW / 2f
            Paint.Align.LEFT -> subPadding
            Paint.Align.RIGHT -> keyW - subPadding
        }

        // Limit label length for display
        val displayLen = minOf(label.length, 4)
        canvas.drawText(label, 0, displayLen, xPos, yPos, paint)
    }

    private fun drawIndication(canvas: Canvas, k: KeyboardData.Key, x: Float, y: Float, keyW: Float, keyH: Float, tc: Theme.Computed) {
        if (k.indication.isNullOrEmpty())
            return
        val p = tc.indication_paint
        p.textSize = _subLabelSize
        canvas.drawText(k.indication, 0, k.indication.length,
            x + keyW / 2f, (keyH - p.ascent() - p.descent()) * 4 / 5 + y, p)
    }

    private fun scaleTextSize(k: KeyValue, main_label: Boolean): Float {
        val smaller_font = if (k.hasFlagsAny(KeyValue.FLAG_SMALLER_FONT)) 0.75f else 1f
        val label_size = if (main_label) _mainLabelSize else _subLabelSize
        return label_size * smaller_font
    }

    fun getTheme(): Theme {
        return _theme
    }

    /**
     * Find the key at the given coordinates
     */
    private fun getKeyAt(x: Float, y: Float): KeyboardData.Key? {
        val keyboard = _keyboard ?: return null
        val tc = _tc ?: return null

        var yPos = tc.margin_top
        for (row in keyboard.rows) {
            yPos += row.shift * tc.row_height
            val keyH = row.height * tc.row_height - tc.vertical_margin

            // Check if y coordinate is within this row
            if (y >= yPos && y < yPos + keyH) {
                var xPos = _marginLeft + tc.margin_left
                for (key in row.keys) {
                    xPos += key.shift * _keyWidth
                    val keyW = _keyWidth * key.width - tc.horizontal_margin

                    // Check if x coordinate is within this key
                    if (x >= xPos && x < xPos + keyW) {
                        return key
                    }
                    xPos += _keyWidth * key.width
                }
                break // Y is in this row but X didn't match any key
            }
            yPos += row.height * tc.row_height
        }
        return null
    }

    /**
     * CGR Prediction Support Methods
     */

    /**
     * Store CGR predictions and immediately display them
     */
    private fun storeCGRPredictions(predictions: List<String>?, isFinal: Boolean) {
        _cgrPredictions.clear()
        if (predictions != null) {
            _cgrPredictions.addAll(predictions)
        }
        _cgrFinalPredictions = isFinal

        if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
            android.util.Log.d("Keyboard2View", "Stored ${_cgrPredictions.size} CGR predictions (final: $isFinal): $_cgrPredictions")
        }

        // Immediately trigger display update
        post {
            try {
                // Find the parent CleverKeysService service and update predictions
                var context: Context = getContext()
                while (context is ContextWrapper && context !is CleverKeysService) {
                    context = context.baseContext
                }
                if (context is CleverKeysService) {
                    context.checkCGRPredictions()
                }
            } catch (e: Exception) {
                android.util.Log.e("Keyboard2View", "Failed to update CGR predictions: ${e.message}")
            }
        }
    }

    /**
     * Clear CGR predictions
     */
    private fun clearCGRPredictions() {
        _cgrPredictions.clear()
        _cgrFinalPredictions = false
        if (BuildConfig.ENABLE_VERBOSE_LOGGING) {
            android.util.Log.d("Keyboard2View", "Cleared CGR predictions")
        }
    }

    /**
     * Get current CGR predictions (for access by keyboard service)
     */
    fun getCGRPredictions(): List<String> {
        return ArrayList(_cgrPredictions)
    }

    /**
     * Check if CGR predictions are final (persisting)
     */
    fun areCGRPredictionsFinal(): Boolean {
        return _cgrFinalPredictions
    }

    companion object {
        private var _currentWhat = 0
        private val _tmpRect = RectF()

        /** Horizontal and vertical position of the 9 indexes. */
        val LABEL_POSITION_H = arrayOf(
            Paint.Align.CENTER, Paint.Align.LEFT, Paint.Align.RIGHT, Paint.Align.LEFT,
            Paint.Align.RIGHT, Paint.Align.LEFT, Paint.Align.RIGHT,
            Paint.Align.CENTER, Paint.Align.CENTER
        )

        val LABEL_POSITION_V = arrayOf(
            Vertical.CENTER, Vertical.TOP, Vertical.TOP, Vertical.BOTTOM,
            Vertical.BOTTOM, Vertical.CENTER, Vertical.CENTER, Vertical.TOP,
            Vertical.BOTTOM
        )
    }
}
