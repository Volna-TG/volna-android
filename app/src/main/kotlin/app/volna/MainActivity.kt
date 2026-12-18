package app.volna

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.*
import android.view.animation.PathInterpolator
import android.widget.*
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)
    private lateinit var screen: FrameLayout
    private var screenAnimation: ValueAnimator? = null
    private lateinit var pageScroll: RoutePage
    private lateinit var deck: PageDeck
    private lateinit var header: FrameLayout
    private lateinit var headerAction: FrameLayout
    private val pageOffsets = IntArray(2)
    private val weights = android.util.SparseArray<Typeface>()
    private var lesson: Lesson? = null
    private var lessonDialog: Dialog? = null
    private var snowClock = WinterSnow.Clock()
    private var page = 0
    private var visible = false
    private var releaseWhenIdle = false
    private var winterSnow: WinterSnow? = null
    private var openingTelegram = false
    private var telegramDeadline = 0L
    private var lastStage: ConnectionStage? = null
    private var lastConnected = false
    private var lastPaused = false
    private var lastBackup = false
    private var dark = false
    private var background = 0
    private var surface = 0
    private var ink = 0
    private var muted = 0
    private var line = 0
    private var accent = 0
    private var tint = 0
    private var stateText: TextView? = null
    private var supportingText: TextView? = null
    private var statusChip: TextView? = null
    private var actionLabel: TextView? = null
    private var actionButton: FrameLayout? = null
    private var powerIcon: ImageView? = null
    private var errorAction: TextView? = null
    private var selectedRoute: TextView? = null
    private var telegramButton: LinearLayout? = null
    private val renderPending = java.util.concurrent.atomic.AtomicBoolean()
    private val renderConnection = Runnable {
        renderPending.set(false)
        if (visible) {
            updateConnection()
            if (openingTelegram && LinkService.live?.isRunning() == true) {
                cancelTelegramWait()
                launchTelegram()
            }
        }
    }
    private val connectionChanged = Runnable {
        if (renderPending.compareAndSet(false, true) && !handler.post(renderConnection)) renderPending.set(false)
    }
    private val telegramTimeout = Runnable {
        if (!visible) return@Runnable
        cancelTelegramWait()
        if (visible) toast("Не удалось запустить соединение")
    }
    private var activeDialog: Dialog? = null
    private var notificationPromptHandled = false
    private var openUpdateFromNotice = false
    private var openTelegramFromWidget = false
    private var updateWave: ValueAnimator? = null
    private var brandTaps = 0
    private var lastBrandTap = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        openTelegramFromWidget = fromWidget(intent) && opensTelegram(intent)
        if (openTelegramFromWidget) intent.action = null
        openUpdateFromNotice = intent.action == UpdateCheckJob.OPEN_UPDATE || state?.getBoolean("open_update") == true
        if (intent.action == UpdateCheckJob.OPEN_UPDATE) intent.action = null
        UpdateCheckJob.schedule(this)
        telegramDeadline = state?.getLong("telegram_deadline") ?: 0L
        openingTelegram = telegramDeadline > SystemClock.uptimeMillis()
        pendingInstall = state?.getBoolean("pending_install") == true
        readyToInstall = state?.getBoolean("ready_install") == true
        val showConnection = fromWidget(intent) && intent.action == VolnaWidget.OPEN_CONNECTION
        if (showConnection) intent.action = null
        page = if (showConnection) 0 else (state?.getInt("page", 0) ?: 0).coerceIn(0, 1)
        state?.getIntArray("offsets")?.takeIf { it.size == pageOffsets.size }?.copyInto(pageOffsets)
        if (showConnection) pageOffsets[0] = 0
        notificationPromptHandled = state?.getBoolean("notification_prompt_handled") ?: false
        val prefs = Prefs.get(this)
        if (prefs.contains("vless_profile") || prefs.contains("builtin_route")) {
            prefs.edit().remove("vless_profile").remove("builtin_route").apply()
        }
        java.io.File(noBackupFilesDir, "xray-runtime.json").delete()
        snowClock.elapsed = state?.getLong("snow_elapsed") ?: 0L
        screen = FrameLayout(this)
        setContentView(screen)
        applyPalette()
        render()
        if (!showConnection && !openTelegramFromWidget && !openUpdateFromNotice && state?.containsKey("guide_index") == true) {
            showLesson(Lesson(state.getBoolean("guide_import"), state.getInt("guide_index")))
        }
        if (state == null && !showConnection && Prefs.get(this).getBoolean("open_start", false) && LinkService.live == null) startConnection()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        releaseWhenIdle = false
        winterSnow?.setPlaying(motionEnabled())
        LinkService.addListener(connectionChanged)
        if (catalogUiDirty) {
            catalogUiDirty = false
            refreshPage()
        } else updateConnection()
        if (openTelegramFromWidget) {
            openTelegramFromWidget = false
            openTelegram()
        }
        resumeTelegramWait()
        syncCatalog(false)
        if (activeDialog == null) maybeRequestNotifications()
        if (!showDeferredUpdate() && openUpdateFromNotice) {
            showRequestedUpdate()
        } else if (activeDialog == null && !updateBusy) {
            autoCheckUpdates()
        }
    }

    private fun fromWidget(intent: Intent) = intent.component?.className == "$packageName.WidgetEntry"

    private fun opensTelegram(intent: Intent) =
        intent.action == VolnaWidget.OPEN_TELEGRAM || intent.action == LinkService.OPEN_TELEGRAM

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        if (fromWidget(newIntent) && opensTelegram(newIntent)) {
            if (visible) openTelegram() else openTelegramFromWidget = true
        } else if (fromWidget(newIntent) && newIntent.action == VolnaWidget.OPEN_CONNECTION) {
            if (!updateBusy && !importingProfiles) activeDialog?.dismiss()
            navigate(0)
            updateConnection()
        } else if (newIntent.action == UpdateCheckJob.OPEN_UPDATE) {
            openUpdateFromNotice = true
            if (visible) showRequestedUpdate()
        }
    }

    private fun showRequestedUpdate() {
        if (updateBusy) return
        openUpdateFromNotice = false
        UpdateCheckJob.clearNotification(this)
        checkUpdates(true)
    }

    private fun maybeRequestNotifications() {
        if (!visible || isFinishing || isDestroyed || notificationPromptHandled) return
        notificationPromptHandled = true
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    override fun onPause() {
        visible = false
        winterSnow?.setPlaying(false)
        handler.removeCallbacks(telegramTimeout)
        LinkService.removeListener(connectionChanged)
        handler.removeCallbacks(renderConnection)
        renderPending.set(false)
        updateWave?.end()
        deck.finish()
        screenAnimation?.end()
        powerIcon?.let { image ->
            (image.drawable as? AnimationDrawable)?.let { wave ->
                wave.stop()
                image.setImageResource(R.drawable.widget_wave_start)
            }
        }
        brandTaps = 0
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyPalette()
        refreshPage()
        val current = lesson
        if (current != null && lessonDialog?.isShowing == true) showLesson(current)
        else activeDialog?.window?.setLayout(dialogWidth(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!visible && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            releaseWhenIdle = true
            releaseHiddenScreen()
        }
    }

    override fun onStop() {
        super.onStop()
        releaseHiddenScreen()
    }

    private fun releaseHiddenScreen() {
        if (releaseWhenIdle && !visible && page == 0 && !isFinishing && !isDestroyed &&
            deferredRelease == null && !openUpdateFromNotice &&
            activeDialog == null && !isChangingConfigurations && !openingTelegram &&
            !importingProfiles && !updateBusy && !pendingInstall && !readyToInstall &&
            !catalogBusy && LinkService.live?.isRunning() == true) finish()
    }

    override fun onDestroy() {
        updateWorker.shutdownNow()
        LinkService.removeListener(connectionChanged)
        deck.finish()
        screenAnimation?.cancel()
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("page", page)
        pageOffsets[page] = pageScroll.offset
        out.putIntArray("offsets", pageOffsets.copyOf())
        out.putLong("snow_elapsed", winterSnow?.elapsedMillis() ?: snowClock.elapsed)
        if (lessonDialog?.isShowing == true) lesson?.let {
            out.putBoolean("guide_import", it.importing)
            out.putInt("guide_index", it.index)
        }
        out.putLong("telegram_deadline", telegramDeadline)
        out.putBoolean("open_update", openUpdateFromNotice)
        out.putBoolean("pending_install", pendingInstall)
        out.putBoolean("ready_install", readyToInstall)
        out.putBoolean("notification_prompt_handled", notificationPromptHandled)
        super.onSaveInstanceState(out)
    }

    @Deprecated("Compatibility with Android 8–12")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (page != 0) navigate(0)
        else super.onBackPressed()
    }

    private fun dp(value: Float) = (value * resources.displayMetrics.density).roundToInt()
    private fun dp(value: Int) = dp(value.toFloat())
    private fun lp(width: Int = -1, height: Int = -2) = LinearLayout.LayoutParams(width, height)
    private fun color(value: String) = Color.parseColor(value)
    @Suppress("DEPRECATION")
    private fun applyPalette() {
        val theme = Prefs.get(this).getString("appearance", "system")
        dark = theme == "dark" || (theme == "system" && (resources.configuration.uiMode and 0x30) == 0x20)
        background = color(if (dark) "#0D1016" else "#F7F8FA")
        surface = color(if (dark) "#171C25" else "#FFFFFF")
        ink = color(if (dark) "#F1F4F9" else "#152033")
        muted = color(if (dark) "#A9B6C9" else "#596B83")
        line = color(if (dark) "#2D3747" else "#DFE6EF")
        accent = color(if (dark) "#8CB5FF" else "#285CE8")
        tint = color(if (dark) "#243654" else "#EAF0FF")
        window.statusBarColor = background
        window.navigationBarColor = surface
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        } else {
            window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }
    private fun shape(fill: Int, radius: Int = 18, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun ripple(fill: Int, radius: Int = 18, stroke: Int = 0) = RippleDrawable(ColorStateList.valueOf(if (dark) 0x228CB5FF else 0x18285CE8), shape(fill, radius, stroke), shape(Color.WHITE, radius))
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun text(value: String, size: Float = 15f, textColor: Int = ink, weight: Int = 400) = TextView(this).apply {
        this.text = value; setTextSize(size); setTextColor(textColor)
        typeface = weights[weight] ?: (if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, weight, false)
            else if (weight >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT).also { weights.put(weight, it) }
        includeFontPadding = false
        setLineSpacing(dp(3).toFloat(), 1f)
    }
    private fun add(parent: LinearLayout, child: View, params: LinearLayout.LayoutParams = lp()) { parent.addView(child, params) }
    private fun space(parent: LinearLayout, height: Int) { add(parent, View(this), lp(1, dp(height))) }
    private fun icon(resource: Int, color: Int = muted, size: Int = 22) = ImageView(this).apply {
        setImageResource(resource); imageTintList = ColorStateList.valueOf(color); scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = lp(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun motionEnabled() = Prefs.get(this).getBoolean("motion", true) && ValueAnimator.areAnimatorsEnabled() &&
                !getSystemService(android.os.PowerManager::class.java).isPowerSaveMode
    private fun respond(view: View, action: () -> Unit) {
        view.isClickable = true; view.isFocusable = true
        view.setOnClickListener {
            if (motionEnabled()) view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).withEndAction {
                view.animate().scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(easing).start()
            }.start()
            action()
        }
    }
    private fun iconButton(resource: Int, label: String, action: () -> Unit) = FrameLayout(this).apply {
        layoutParams = lp(dp(48), dp(48)); background = ripple(surface, 16)
        contentDescription = label; addView(icon(resource, ink), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        respond(this, action)
    }

    private fun navigate(destination: Int) {
        if (destination == page) return
        brandTaps = 0
        screenAnimation?.end()
        pageOffsets[page] = pageScroll.offset
        pageScroll.stopNestedScroll()
        page = destination
        updateHeader()
        pageScroll = deck.existing(page) ?: createPage()
        deck.show(pageScroll, visible && motionEnabled())
        updateConnection()
    }

    private fun onBrandTap() {
        if (!visible || activeDialog != null) return
        val now = SystemClock.uptimeMillis()
        if (now - lastBrandTap > 350L) brandTaps = 0
        lastBrandTap = now
        brandTaps++
        if (brandTaps == 5) {
            brandTaps = 0
            openWave()
        }
    }

    private fun openWave() {
        val animated = motionEnabled()
        val options = android.app.ActivityOptions.makeCustomAnimation(this,
            if (animated) android.R.anim.fade_in else 0, if (animated) android.R.anim.fade_out else 0)
        startActivity(Intent(this, WaveEasterEggActivity::class.java), options.toBundle())
    }

    private fun clearConnectionViews() {
        (powerIcon?.drawable as? AnimationDrawable)?.stop()
        lastStage = null
        stateText = null
        statusChip = null
        supportingText = null
        actionButton = null
        selectedRoute = null
        powerIcon = null
        actionLabel = null
        errorAction = null
        telegramButton = null
    }

    private fun pageInset(): Int {
        val width = resources.configuration.screenWidthDp
        return dp(maxOf(if (width < 380) 16 else 22, (width - 560) / 2))
    }

    private fun makeHeader(): FrameLayout {
        val winter = winterEnabled(this)
        val compact = compactLandscape()
        val bar = row().apply {
            val inset = pageInset()
            setPadding(inset, if (compact) 0 else dp(8), inset, if (compact) 0 else dp(5))
        }
        val brand = row().apply { minimumHeight = dp(if (compact) 48 else 56) }
        val mark = FrameLayout(this)
        mark.addView(icon(R.drawable.ic_wave, accent, 28), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        if (winter) {
            val hat = ImageView(this).apply {
                setImageResource(R.drawable.ic_winter_hat)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            mark.addView(hat, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.START))
        }
        add(brand, mark, lp(dp(30), dp(44)))
        val brandName = text("Волна", if (compact) 21f else 25f, ink, 650).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val brandLp = lp(-2, -2).apply { leftMargin = dp(10) }; add(brand, brandName, brandLp)
        brand.contentDescription = "Волна"
        brandName.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        brand.isFocusable = true
        brand.isSoundEffectsEnabled = false
        brand.setOnClickListener { onBrandTap() }
        add(bar, brand, lp(0, -2).apply { weight = 1f })
        headerAction = iconButton(R.drawable.ic_settings_2, "Настройки") { navigate(1 - page) }
        add(bar, headerAction, lp(dp(48), dp(48)))
        return FrameLayout(this).apply { addView(bar, FrameLayout.LayoutParams(-1, -2)) }
    }

    private fun updateHeader() {
        val home = page == 0
        headerAction.contentDescription = if (home) "Настройки" else "Закрыть настройки"
        val image = headerAction.getChildAt(0) as ImageView
        image.setImageResource(if (home) R.drawable.ic_settings_2 else R.drawable.ic_x)
        winterSnow?.let {
            it.setPlaying(false)
            header.removeView(it)
        }
        winterSnow = if (home && !snowClock.finished && motionEnabled() && winterEnabled(this))
            WinterSnow(this, accent, snowClock).also {
                header.addView(it, 0, FrameLayout.LayoutParams(-1, -1))
                it.setPlaying(visible)
            } else null
    }

    private fun createPage(): RoutePage {
        val inset = pageInset()
        val content = column().apply { setPadding(inset, dp(10), inset, dp(28)) }
        if (page == 0) connectionPage(content) else settingsPage(content)
        return RoutePage(this, page, pageOffsets[page]).apply { addView(content) }
    }

    private fun makeTabs(): TabStrip {
        val compact = compactLandscape()
        val inset = (pageInset() - dp(4)).coerceAtLeast(dp(10))
        val vertical = dp(if (compact) 3 else 7)
        val tabs = TabStrip(this, tint).apply {
            setBackgroundColor(surface)
            setPadding(inset, vertical, inset, vertical)
            isBaselineAligned = false
        }
        val colors = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(accent, muted))
        for (index in 0..1) {
            val label = if (index == 0) "Подключение" else "Настройки"
            val item = (if (compact) row() else column()).apply {
                minimumHeight = dp(if (compact) 48 else 58)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                background = ripple(Color.TRANSPARENT, 17)
                contentDescription = label
                id = if (index == 0) R.id.tab_connection else R.id.tab_settings
                isFocusable = true
                setOnClickListener { navigate(index) }
            }
            val image = icon(if (index == 0) R.drawable.ic_link else R.drawable.ic_sliders_horizontal)
            image.imageTintList = colors
            add(item, image, lp(dp(22), dp(22)))
            val caption = text(label, 12f, muted, 550).apply {
                gravity = Gravity.CENTER
                setTextColor(colors)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            add(item, caption, lp(-2, -2).apply {
                if (compact) marginStart = dp(8) else topMargin = dp(4)
            })
            add(tabs, item, lp(0, -1).apply {
                weight = 1f
                if (index == 0) marginEnd = dp(8)
            })
        }
        return tabs
    }

    private fun render(revealTheme: Boolean = false) {
        if (::deck.isInitialized) deck.finish()
        screenAnimation?.end()
        val previous = screen.getChildAt(0)
        clearConnectionViews()
        winterSnow?.setPlaying(false)
        winterSnow = null
        val next = column().apply { setBackgroundColor(this@MainActivity.background) }
        header = makeHeader()
        updateHeader()
        add(next, header)
        val tabs = makeTabs()
        deck = PageDeck(this, tabs) { if (it == 1) clearConnectionViews() }
        pageScroll = createPage()
        deck.show(pageScroll, false)
        add(next, deck, lp(-1, 0).apply { weight = 1f })
        add(next, View(this).apply { setBackgroundColor(line) }, lp(-1, 1))
        add(next, tabs)
        updateConnection()
        if (previous == null || !visible || !revealTheme || !motionEnabled() || screen.height == 0) {
            screen.removeAllViews()
            screen.addView(next)
            return
        }
        previous.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val height = screen.height
        val clip = android.graphics.Rect(0, height, screen.width, height)
        next.clipBounds = clip
        screen.addView(next)
        val transition = ValueAnimator.ofInt(height, 0).apply {
            duration = 320L
            interpolator = easing
            addUpdateListener {
                clip.top = it.animatedValue as Int
                next.clipBounds = clip
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    next.clipBounds = null
                    screen.removeView(previous)
                    if (screenAnimation === animation) screenAnimation = null
                }
            })
        }
        screenAnimation = transition
        transition.start()
    }

    private fun refreshPage(revealTheme: Boolean = false) {
        pageOffsets[page] = pageScroll.offset
        render(revealTheme)
    }

    private fun connectionPage(content: LinearLayout) {
        val hero = column().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(10), 0, dp(10)) }
        statusChip = text("Не подключено", 12f, muted, 550).apply {
            gravity = Gravity.CENTER; setPadding(dp(14), dp(7), dp(14), dp(7)); background = shape(surface, 40)
        }
        add(hero, statusChip!!, lp(-2, -2)); space(hero, 18)
        stateText = text("Готово к работе", 24f, ink, 650).apply {
            gravity = Gravity.CENTER
            maxWidth = dp(310)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(hero, stateText!!); space(hero, 12)
        supportingText = text("Включите соединение, затем откройте Telegram.", 14f, muted).apply { gravity = Gravity.CENTER; maxWidth = dp(300) }
        add(hero, supportingText!!); space(hero, 24)
        actionButton = FrameLayout(this).apply {
            id = R.id.proxy_toggle; background = ripple(tint, 40, if (dark) line else color("#D8E3FF")); elevation = dp(1).toFloat()
            contentDescription = "Подключиться"
        }
        powerIcon = icon(R.drawable.ic_power, accent, 48)
        actionButton!!.addView(powerIcon, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        respond(actionButton!!) { if (LinkService.live == null) startConnection() else stopConnection() }
        add(hero, actionButton!!, lp(dp(112), dp(112)))
        actionLabel = text("Подключиться", 15f, accent, 650).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { actionButton?.performClick() }
        }
        add(hero, actionLabel!!, lp(-2, -2))
        errorAction = text("Переподключиться", 14f, accent, 550).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(12), dp(16), dp(12)); background = ripple(this@MainActivity.background, 12); visibility = View.GONE
            respond(this) { startConnection(true) }
        }
        add(hero, errorAction!!, lp(-2, -2))
        add(content, hero)
        val route = row().apply { setPadding(dp(16), dp(16), dp(12), dp(16)); background = ripple(surface, 20, line) }
        route.addView(icon(R.drawable.ic_wifi, accent))
        val routeTexts = column(); add(routeTexts, text("Профиль", 12f, muted)); space(routeTexts, 4)
        selectedRoute = text(routeLabel(), 15f, ink, 550); add(routeTexts, selectedRoute!!)
        add(route, routeTexts, lp(0, -2).apply { weight = 1f; leftMargin = dp(12) })
        route.addView(icon(R.drawable.ic_chevron_right, muted, 20)); respond(route) { chooseRoute() }; add(content, route)
        space(content, 12)
        telegramButton = row().apply { minimumHeight = dp(58); gravity = Gravity.CENTER; setPadding(dp(16), dp(17), dp(16), dp(17)); background = ripple(if (dark) color("#3468CE") else color("#285CE8"), 18); id = R.id.open_telegram; contentDescription = "Открыть Telegram" }
        telegramButton!!.addView(icon(R.drawable.ic_send, Color.WHITE, 20))
        add(telegramButton!!, text("Открыть Telegram", 15f, Color.WHITE, 600).apply { gravity = Gravity.CENTER }, lp(-2, -2).apply { leftMargin = dp(10) })
        respond(telegramButton!!) { openTelegram() }; add(content, telegramButton!!)
        space(content, 16)
        add(content, modalButton("Как пользоваться Волной", run = ::openHelp))
        add(content, text("Telegram проекта", 13f, accent, 550).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER; setPadding(dp(10), dp(10), dp(10), dp(10))
            background = ripple(this@MainActivity.background, 12); respond(this) { openProjectTelegram() }
        })
    }

    private fun routeLabel() = Profiles.selected(this)?.name ?: "Добавить профиль"

    private fun dialogStyle() = if (dark) R.style.VolnaDialogDark else R.style.VolnaDialog

    private class ModalAction(val label: String, val run: () -> Unit) {
        var validate: (() -> Boolean)? = null
    }

    private fun wideLesson() = resources.configuration.screenWidthDp >= 540 &&
        resources.configuration.screenHeightDp < 520

    private fun compactLandscape() = resources.configuration.let {
        it.screenHeightDp <= 400 && it.screenWidthDp >= 500
    }

    private fun dialogWidth() = minOf(dp(if (compactLandscape()) 620 else 440),
        resources.displayMetrics.widthPixels - dp(32))

    private fun modal(
        title: String,
        message: String? = null,
        primary: ModalAction? = null,
        secondary: ModalAction? = null,
        dismissible: Boolean = true,
        onDismiss: (() -> Unit)? = null,
        guideFooter: View? = null,
        back: (() -> Unit)? = null,
        choiceList: ListView? = null,
        choiceFilter: View? = null,
        body: (LinearLayout, Dialog) -> Unit = { _, _ -> }
    ): Dialog {
        activeDialog?.dismiss()
        val modal = object : Dialog(this, dialogStyle()) {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onBackPressed() {
                if (back != null) back() else super.onBackPressed()
            }
        }
        val panel = column().apply {
            background = shape(surface, 24, line)
            clipToOutline = true
            setPadding(dp(18), dp(12), dp(18), dp(16))
            isFocusableInTouchMode = true
            if (Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = title
        }
        val header = row()
        val heading = text(title, 22f, ink, 650).apply {
            setPadding(dp(4), dp(10), dp(8), dp(10))
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        add(header, heading, lp(0, -2).apply { weight = 1f })
        if (dismissible) add(header, iconButton(R.drawable.ic_x, "Закрыть диалог") { modal.dismiss() }, lp(dp(48), dp(48)))
        add(panel, header)
        if (choiceFilter != null) {
            add(panel, choiceFilter)
            space(panel, 6)
        }

        val scroller = choiceList ?: ScrollView(this).apply {
            val contents = column().apply { setPadding(dp(4), dp(4), dp(4), 0) }
            if (message != null) add(contents, text(message, 14f, muted))
            body(contents, modal)
            if (message != null) isScrollbarFadingEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(contents)
        }
        add(panel, scroller, lp(-1, if (guideFooter == null) -2 else 0).apply { weight = 1f })
        if (guideFooter != null) {
            space(panel, 8)
            add(panel, guideFooter)
        }
        if (secondary != null || primary != null) {
            space(panel, 14)
            fun button(action: ModalAction) = modalButton(action.label, action === primary) {
                if (action.validate?.invoke() != false) {
                    modal.dismiss()
                    action.run()
                }
            }
            if (primary != null && secondary != null) {
                val actions = object : LinearLayout(this@MainActivity) {
                    private var inline: Boolean? = null

                    override fun onMeasure(width: Int, height: Int) {
                        val wide = compactLandscape() && MeasureSpec.getSize(width) >= dp(390)
                        if (inline != wide) {
                            inline = wide
                            orientation = if (wide) HORIZONTAL else VERTICAL
                            gravity = Gravity.CENTER_VERTICAL
                            for (i in 0..1) {
                                val p = getChildAt(i).layoutParams as LinearLayout.LayoutParams
                                p.width = if (wide) 0 else LayoutParams.MATCH_PARENT
                                p.weight = if (wide) 1f else 0f
                                p.leftMargin = if (wide && i == 1 && layoutDirection != LAYOUT_DIRECTION_RTL) dp(8) else 0
                                p.rightMargin = if (wide && i == 1 && layoutDirection == LAYOUT_DIRECTION_RTL) dp(8) else 0
                                p.topMargin = if (!wide && i == 1) dp(6) else 0
                            }
                        }
                        super.onMeasure(width, height)
                    }
                }
                add(actions, button(primary))
                add(actions, button(secondary))
                add(panel, actions)
            } else {
                add(panel, button(primary ?: checkNotNull(secondary)))
            }
        }
        modal.setContentView(panel)
        modal.setCancelable(dismissible)
        modal.setCanceledOnTouchOutside(dismissible)
        modal.setOnDismissListener {
            if (activeDialog === modal) activeDialog = null
            onDismiss?.invoke()
            handler.post { showDeferredUpdate() }
        }
        activeDialog = modal
        modal.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(if (dark) 0.65f else 0.43f)
            setWindowAnimations(if (motionEnabled()) R.style.VolnaDialogMotion else 0)
            @Suppress("DEPRECATION")
            val keyboardMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            setSoftInputMode(keyboardMode)
        }
        modal.show()
        val wide = guideFooter != null && wideLesson()
        modal.window?.setLayout(
            if (wide) minOf(dp(760), resources.displayMetrics.widthPixels - dp(24)) else dialogWidth(),
            when {
                wide -> minOf(dp(360), resources.displayMetrics.heightPixels - dp(36))
                guideFooter != null -> minOf(dp(516), resources.displayMetrics.heightPixels - dp(48))
                else -> ViewGroup.LayoutParams.WRAP_CONTENT
            }
        )
        panel.requestFocus()
        return modal
    }

    private fun modalButton(label: String, primary: Boolean = false, run: () -> Unit) =
        text(label, 14f, if (primary) Color.WHITE else accent, 600).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = ripple(if (primary) color("#285CE8") else tint, 14)
            respond(this, run)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
        }

    private fun choices(
        title: String,
        labels: List<String>,
        selected: Int? = null,
        primary: ModalAction? = null,
        secondary: ModalAction? = null,
        mainProfile: Int = -1,
        onChoice: (Int) -> Unit
    ) {
        val list = ListView(ContextThemeWrapper(this, dialogStyle())).apply {
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(6)
            selector = ColorDrawable(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            setPadding(dp(4), dp(4), dp(6), 0)
        }
        val positions = if (labels.size > 16) IntArray(labels.size) { it } else null
        val items = object : BaseAdapter() {
            private var matches = labels.size
            fun filter(query: String) {
                if (positions == null) return
                matches = 0
                for (i in labels.indices) {
                    if (query.isEmpty() || labels[i].contains(query, ignoreCase = true)) positions[matches++] = i
                }
                notifyDataSetChanged()
                list.setSelection(0)
            }

            fun original(position: Int) = if (position in 0 until matches) positions?.get(position) ?: position else -1
            override fun getCount() = if (matches == 0 && positions != null) 1 else matches
            override fun getItem(position: Int) = labels.getOrNull(original(position)) ?: "Профили не найдены"
            override fun getItemId(position: Int) = original(position).toLong()
            override fun areAllItemsEnabled() = mainProfile < 0 && positions == null
            override fun isEnabled(position: Int) = original(position).let { it >= 0 && it != mainProfile }
            override fun getViewTypeCount() = 4
            override fun getItemViewType(position: Int) = when (original(position)) {
                -1 -> 3
                mainProfile -> 2
                selected -> 1
                else -> 0
            }

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val index = original(position)
                if (index < 0) return convertView ?: text(getItem(position), 14f, muted).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(52)
                    isEnabled = false
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                val checked = index == selected
                val locked = index == mainProfile
                val option = convertView as? LinearLayout ?: row().apply {
                    minimumHeight = dp(52)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = if (locked) shape(this@MainActivity.background, 14, line)
                        else ripple(if (checked) tint else surface, 14, if (checked) 0 else line)
                    isEnabled = !locked
                    val label = text("", 15f, if (locked) muted else if (checked) accent else ink,
                        if (checked) 600 else 450).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tag = label
                    if (locked) {
                        val details = column()
                        add(details, label)
                        space(details, 4)
                        add(details, text("Основной · нельзя выбрать запасным", 13f, muted).apply {
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        })
                        add(this, details)
                    } else {
                        add(this, label, lp(0, -2).apply { weight = 1f })
                        if (selected == null || checked)
                            addView(icon(if (checked) R.drawable.ic_check else R.drawable.ic_chevron_right, if (checked) accent else muted, 20))
                    }
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = if (selected == null) Button::class.java.name else RadioButton::class.java.name
                            info.isCheckable = selected != null
                            info.isChecked = checked
                        }
                    }
                }
                val label = labels[index]
                (option.tag as TextView).text = label
                option.contentDescription = if (locked) "$label. Основной профиль, недоступен для резерва" else label
                return option
            }
        }
        list.adapter = items
        val filter = if (positions == null) null else profileSearch(items::filter)
        val dialog = modal(title, primary = primary, secondary = secondary, choiceList = list, choiceFilter = filter)
        if (positions != null && selected != null && selected > 0) list.setSelection(selected)
        list.setOnItemClickListener { _, _, position, id ->
            val index = items.original(position)
            if (index in labels.indices && index.toLong() == id && index != mainProfile && dialog.isShowing) {
                dialog.dismiss()
                onChoice(index)
            }
        }
    }

    private fun profileSearch(filter: (String) -> Unit): View {
        val field = EditText(this).apply {
            hint = "Найти профиль"
            setTextSize(15f)
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(14), 0, dp(4), 0)
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                getDrawable(R.drawable.ic_search)?.mutate()?.apply { setTint(muted) }, null, null, null)
            compoundDrawablePadding = dp(8)
            background = null
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val clear = FrameLayout(this).apply {
            contentDescription = "Очистить поиск"
            background = ripple(Color.TRANSPARENT, 14)
            addView(icon(R.drawable.ic_x, muted, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            respond(this) { field.text.clear() }
            visibility = View.GONE
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable) {
                clear.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
                filter(s.toString().trim())
            }
        })
        return row().apply {
            background = shape(this@MainActivity.background, 14, line)
            add(this, field, lp(0, -2).apply { weight = 1f })
            add(this, clear, lp(dp(48), dp(48)))
        }
    }

    private fun chooseRoute() {
        val entries = Profiles.list(this)
        val active = Profiles.selected(this)
        choices(
            "Профили", entries.map { it.name }, entries.indexOfFirst { it.id == active?.id },
            primary = ModalAction("Добавить профиль", ::importProfiles),
            secondary = ModalAction("Управление профилями", ::manageProfiles)
        ) { index ->
            if (entries[index].id != active?.id || runningProfileDiffers(entries[index])) {
                if (!selectCurrentProfile(entries[index].id)) return@choices
                VolnaWidget.refresh(this)
                if (LinkService.live != null) startConnection(true)
                refreshPage()
            }
        }
    }

    private fun selectCurrentProfile(id: String): Boolean {
        if (Profiles.select(this, id)) return true
        toast("Профиль больше недоступен. Выберите другой.")
        refreshPage()
        return false
    }

    private fun runningProfileDiffers(profile: Profiles.Entry): Boolean {
        val service = LinkService.live ?: return false
        val actual = service.activeProfile() ?: return true
        return actual.id != profile.id || actual.link != profile.link
    }

    private fun quickConnectProfiles() {
        val profiles = Profiles.list(this).filter { it.link.isNotEmpty() }
        if (profiles.isEmpty()) {
            importProfiles()
            return
        }
        choices("Быстрое подключение", profiles.map { it.name },
            primary = ModalAction("Добавить профиль", ::importProfiles),
            secondary = ModalAction("Управление профилями", ::manageProfiles)) { index ->
            val profile = profiles[index]
            val restart = runningProfileDiffers(profile) || LinkService.live?.isBackupActive() == true
            if (!selectCurrentProfile(profile.id)) return@choices
            if (page != 0) navigate(0) else refreshPage()
            startConnection(restart)
        }
    }

    private fun manageProfiles() {
        val entries = Profiles.list(this).filter { !it.managed() }
        if (entries.isEmpty()) {
            modal("Управление профилями", "Добавленные вручную профили и подписки появятся здесь.",
                primary = ModalAction("Добавить профиль", ::importProfiles))
            return
        }
        choices("Управление профилями", entries.map { it.name }, secondary = ModalAction("Назад", ::chooseRoute)) { index ->
            val entry = entries[index]
            val subscribed = entry.source.isNotEmpty()
            val actions = mutableListOf<String>()
            if (subscribed) actions.add("Обновить подписку")
            if (Profiles.canRollback(this, entry.source)) actions.add("Вернуть предыдущие профили")
            val delete = if (subscribed) "Удалить подписку" else "Удалить профиль"
            actions.add(delete)
            choices(entry.name, actions, secondary = ModalAction("Назад") { manageProfiles() }) { index ->
                when (actions[index]) {
                    "Обновить подписку" -> loadProfiles(entry.source, manual = false)
                    "Вернуть предыдущие профили" -> confirmRollback(entry.source)
                    else -> modal(
                        "$delete?",
                        message = if (subscribed) "Будут удалены все профили из этой подписки." else null,
                        primary = ModalAction("Удалить") {
                            val app = applicationContext
                            updateWorker.execute {
                                val result = runCatching { Profiles.remove(app, entry) }
                                runOnUiThread {
                                    if (!isDestroyed && !isFinishing) {
                                        if (result.isSuccess) profilesChanged()
                                        else toast("Не удалось удалить профиль")
                                    }
                                }
                            }
                        },
                        secondary = ModalAction("Отмена") { manageProfiles() }
                    )
                }
            }
        }
    }

    private fun chooseBackup() {
        val primary = Profiles.selected(this)?.id
        val entries = Profiles.list(this)
        val backup = Profiles.backup(this)
        val main = entries.indexOfFirst { it.id == primary }
        choices("Запасной профиль", listOf("Выключен") + entries.map { it.name },
            entries.indexOfFirst { it.id == backup?.id } + 1, mainProfile = if (main == -1) -1 else main + 1) { index ->
            if (!Profiles.setBackup(this, if (index == 0) "" else entries[index - 1].id)) {
                modal("Список изменился", "Выберите запасной профиль ещё раз.",
                    primary = ModalAction("ОК", ::chooseBackup))
            }
            refreshPage()
        }
    }

    private fun confirmRollback(source: String? = null) {
        modal("Вернуть предыдущие профили?",
            message = "Восстановится версия, сохранённая до последнего обновления.",
            primary = ModalAction("Восстановить") {
                updateWorker.execute {
                    val result = runCatching {
                        if (source == null) ProfileCatalog.rollback(applicationContext)
                        else Profiles.rollback(applicationContext, source)
                    }
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            if (result.getOrDefault(false)) {
                                profilesChanged()
                                toast("Предыдущие профили восстановлены")
                            } else toast("Предыдущая версия недоступна")
                        }
                    }
                }
            }, secondary = ModalAction("Отмена") {})
    }

    private fun showCrashReport(report: String) {
        modal("Отчёт о сбое",
            message = report,
            primary = ModalAction("Скопировать") {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Отчёт о сбое Волны", report))
                toast("Отчёт скопирован")
            }, secondary = ModalAction("Удалить отчёт") {
                CrashReport.remove(this)
                refreshPage()
            })
    }

    private fun importProfiles() = importProfiles("")

    private fun importProfiles(draft: String, editOffset: Int = -1) {
        val field = EditText(ContextThemeWrapper(this, dialogStyle())).apply {
            hint = "https://… или vless://…"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            if (draft.isNotEmpty()) setText(draft)
            maxLines = 5
            minLines = 2
            setTextColor(ink)
            setHintTextColor(muted)
            setTextSize(15f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = shape(this@MainActivity.background, 12, line)
        }
        modal(
            "Импорт профилей", "Вставьте одну HTTPS-подписку или ссылки VLESS и Hysteria 2, каждую с новой строки.",
            primary = ModalAction("Импортировать") { loadProfiles(field.text.toString(), manual = true) },
            secondary = ModalAction("Отмена", ::chooseRoute)
        ) { body, _ ->
            space(body, 14)
            add(body, field)
        }
        if (editOffset in draft.indices) {
            field.requestFocus()
            field.setSelection(editOffset)
            field.post {
                if (field.isAttachedToWindow && field.selectionStart == editOffset) field.bringPointIntoView(editOffset)
            }
        }
    }

    private var importingProfiles = false

    private fun importProblem(message: String, draft: String?, editOffset: Int = -1) {
        val edit = { if (draft != null) importProfiles(draft, editOffset) }
        modal("Не удалось импортировать", message, primary = ModalAction("ОК", edit),
            dismissible = false, back = { activeDialog?.dismiss(); edit() })
    }

    private fun loadProfiles(input: String, manual: Boolean) {
        if (importingProfiles) return
        if (input.isBlank()) {
            importProblem("Вставьте ссылку на профиль или HTTPS-подписку.", "")
            return
        }
        importingProfiles = true
        val progress = modal("Загружаем профили…", dismissible = false) { body, _ ->
            if (motionEnabled()) add(body, ProgressBar(this).apply {
                indeterminateTintList = ColorStateList.valueOf(accent)
                contentDescription = "Идёт загрузка"
            }, lp(dp(28), dp(28)))
        }
        val context = applicationContext
        Thread({
            val result = runCatching { Profiles.importProfiles(context, input) }
            runOnUiThread {
                importingProfiles = false
                if (!isDestroyed && !isFinishing) {
                    progress.dismiss()
                    result.onSuccess {
                        profilesChanged()
                        if (it.skipped == 0) toast("Профилей в импорте: ${it.count}")
                        else modal("Часть ссылок пропущена",
                            "Принято — ${it.count}, пропущено — ${it.skipped}.\n${it.firstProblem}",
                            primary = ModalAction("ОК") {},
                            secondary = if (manual) ModalAction("Исправить") { importProfiles(input, it.editOffset) } else null)
                    }.onFailure {
                        importProblem(ProfileProblem.describe(it), if (manual) input else null,
                            (it as? ProfileProblem)?.editOffset ?: -1)
                    }
                }
            }
        }, "volna-profile-import").start()
    }

    private fun profilesChanged() {
        if (LinkService.live == null) VolnaWidget.refresh(this)
        refreshPage()
    }

    private fun LinearLayout.section(title: String): LinearLayout {
        space(this, 21)
        add(this, text(title, 14f, accent, 600).apply {
            setPadding(dp(4), 0, 0, dp(9))
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        val card = column().apply {
            background = shape(surface, 20).apply { setStroke(1, line) }
            clipToOutline = true
        }
        add(this, card)
        return card
    }
    private fun showRowIcons() = resources.configuration.let { it.screenWidthDp / it.fontScale >= 265f }
    private fun textInset() = dp(if (showRowIcons()) 57 else 13)

    private fun rowFeedback() = RippleDrawable(
        ColorStateList.valueOf(if (dark) 0x228CB5FF else 0x18285CE8), null, ColorDrawable(Color.WHITE)
    )

    private fun settingRow(parent: LinearLayout, resource: Int, title: String, caption: String? = null,
                           endIcon: Int = R.drawable.ic_chevron_right, action: (() -> Unit)? = null): LinearLayout {
        val item = row().apply {
            minimumHeight = dp(58)
            setPadding(dp(13), dp(14), dp(14), dp(14))
            background = rowFeedback()
        }
        if (showRowIcons()) {
            val symbol = icon(resource, accent).apply {
                background = shape(tint, 11)
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            add(item, symbol, lp(dp(33), dp(33)))
        }
        val words = column()
        add(words, text(title, 15f, ink, 550))
        if (caption != null) {
            space(words, 4)
            add(words, text(caption, 12.5f, muted).apply { setLineSpacing(dp(2).toFloat(), 1f) })
        }
        add(item, words, lp(0, -2).apply {
            weight = 1f
            marginStart = if (showRowIcons()) dp(11) else 0
            marginEnd = dp(10)
        })
        if (action != null) {
            item.addView(icon(endIcon, muted, 18))
            item.isFocusable = true
            item.setOnClickListener { action() }
        }
        add(parent, item)
        return item
    }

    private fun divider(parent: LinearLayout) = add(parent, View(this).apply { setBackgroundColor(line) },
        lp(-1, 1).apply { marginStart = textInset(); marginEnd = dp(14) })

    private fun toggle(parent: LinearLayout, resource: Int, title: String, hint: String, key: String, default: Boolean) {
        val item = settingRow(parent, resource, title, hint)
        val switch = Switch(this).apply {
            showText = false
            splitTrack = false
            switchMinWidth = dp(46)
            thumbTextPadding = 0
            val rim = dp(3)
            val dot = shape(Color.WHITE, 10).apply { setSize(dp(20), dp(20)) }
            thumbDrawable = android.graphics.drawable.LayerDrawable(arrayOf(dot)).apply {
                setLayerInset(0, 0, rim, 0, rim)
            }
            val track = shape(Color.WHITE, 13).apply { setSize(dp(46), dp(26)) }
            trackDrawable = android.graphics.drawable.LayerDrawable(arrayOf(track)).apply {
                setPadding(rim, 0, rim, 0)
            }
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(color(if (dark) "#477FF1" else "#285CE8"), color(if (dark) "#52617A" else "#8292AB"))
            )
            isChecked = Prefs.get(this@MainActivity).getBoolean(key, default)
            contentDescription = title
            setOnCheckedChangeListener { _, checked ->
                Prefs.get(this@MainActivity).edit().putBoolean(key, checked).apply()
                if (key == "motion" && checked) snowClock = WinterSnow.Clock()
                if (!motionEnabled()) post { jumpDrawablesToCurrentState() }
            }
        }
        switch.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        switch.isFocusable = false
        item.addView(switch)
        item.contentDescription = "$title. $hint"
        item.isFocusable = true
        item.setOnClickListener { switch.toggle() }
        item.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = switch.isChecked
            }
        }
    }

    private val updateWorker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 10L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()
    ).apply { allowCoreThreadTimeOut(true) }
    private var updateBusy = false
    private var pendingInstall = false
    private var readyToInstall = false
    private var deferredRelease: Updates.Release? = null
    private var catalogUiDirty = false

    private fun showDeferredUpdate(): Boolean {
        if (!visible || isFinishing || isDestroyed || updateBusy || activeDialog != null) return false
        if (pendingInstall) {
            pendingInstall = false
            if (packageManager.canRequestPackageInstalls() && Updates.apk(this).isFile) {
                offerInstall()
                return true
            }
        }
        if (readyToInstall && Updates.apk(this).isFile) {
            offerInstall()
            return true
        }
        val release = deferredRelease ?: return false
        deferredRelease = null
        if (release.origin != Updates.site(this)) return false
        showUpdate(release)
        return true
    }

    private var catalogBusy = false
    private var catalogRefreshPending = false

    private fun stableSiteInPreview(manual: Boolean): Boolean {
        if (!Updates.previewOnStableSite(this)) return false
        if (manual) {
            modal("Тестовая версия",
                "На сайте опубликованы обновления для обычной «Волны». У тестовой версии другая подпись. Встроенные профили уже доступны.",
                primary = ModalAction("Открыть сайт") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Endpoints.site()))) }
                    catch (_: ActivityNotFoundException) { toast("Установите браузер") }
                },
                secondary = ModalAction("Закрыть") {})
        }
        return true
    }

    private fun syncCatalog(manual: Boolean) {
        if (stableSiteInPreview(manual)) return
        val app = applicationContext
        val prefs = Prefs.get(app)
        val now = System.currentTimeMillis()
        val next = prefs.getLong("catalog_next", 0)
        val site = Updates.site(app)
        if (site.isEmpty()) {
            if (manual) chooseWebsite()
            return
        }
        if (catalogBusy) {
            catalogRefreshPending = catalogRefreshPending || manual
            return
        }
        if (!manual && site == prefs.getString("catalog_checked_site", null) && next - now in 1..43_200_000L) return
        catalogBusy = true
        updateWorker.execute {
            val result = runCatching { ProfileCatalog.refresh(app, site) }
            val delay = if (result.isSuccess) 43_200_000L else 900_000L
            synchronized(ProfileCatalog::class.java) {
                if (site == Updates.site(app)) prefs.edit()
                    .putString("catalog_checked_site", site).putLong("catalog_next", System.currentTimeMillis() + delay).apply()
            }
            runOnUiThread {
                catalogBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (catalogRefreshPending) {
                    catalogRefreshPending = false
                    syncCatalog(true)
                }
                if (site != Updates.site(app)) return@runOnUiThread
                if (result.getOrDefault(false)) {
                    if (visible) profilesChanged()
                    else {
                        catalogUiDirty = true
                        if (LinkService.live == null) VolnaWidget.refresh(app)
                    }
                }
                if (!visible) {
                    releaseHiddenScreen()
                    return@runOnUiThread
                }
                if (manual) toast(result.fold(
                    { if (it) "Профили обновлены" else "Установлены актуальные профили" },
                    { "Каталог недоступен. Сохранённые профили доступны." }))
            }
        }
    }

    private fun chooseLocalPort() {
        val port = Prefs.localPort(this)
        val field = EditText(ContextThemeWrapper(this, dialogStyle())).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            hint = "1024–65535"
            if (port != 0) setText(String.format(java.util.Locale.ROOT, "%d", port))
            selectAll()
        }
        modal("Порт прокси", "Этот порт используется для всех профилей. Если его изменить, примените новый прокси в Telegram.",
            primary = ModalAction("Сохранить") {
                val value = field.text.toString().toInt()
                val service = LinkService.live
                if (service != null) {
                    service.changePort(value) { saved ->
                        if (!isDestroyed && !isFinishing) {
                            if (saved) {
                                refreshPage()
                                if (value != port) toast("Порт изменён. Откройте Telegram через «Волну».")
                            } else toast("Не удалось применить порт. Проверьте, свободен ли он.")
                        }
                    }
                } else {
                    Prefs.get(this).edit().putInt("local_proxy_port", value).apply()
                    refreshPage()
                }
            }.apply {
                validate = {
                    val valid = field.text.toString().toIntOrNull()?.let { it in 1024..65535 } ?: false
                    if (!valid) field.error = "Введите порт от 1024 до 65535"
                    valid
                }
            }) { body, _ -> add(body, field) }
    }

    private fun chooseWebsite() {
        val field = EditText(ContextThemeWrapper(this, dialogStyle())).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(Updates.site(this@MainActivity))
            selectAll()
        }
        modal("Адрес сайта", "Адрес для получения профилей и обновлений приложения.",
            primary = ModalAction("Сохранить") {
                UpdateCheckJob.schedule(this)
                refreshPage()
                syncCatalog(true)
            }.apply {
                validate = {
                    try {
                        Updates.changeSite(this@MainActivity, field.text.toString())
                        true
                    } catch (_: Exception) {
                        field.error = "Введите HTTPS-адрес сайта без пути"
                        false
                    }
                }
            },
            secondary = ModalAction("Вернуть исходный адрес") {
                Updates.changeSite(this, "")
                UpdateCheckJob.schedule(this)
                refreshPage()
                syncCatalog(true)
            }) { body, _ -> add(body, field) }
    }

    private fun autoCheckUpdates() {
        if (Updates.due(this, System.currentTimeMillis())) checkUpdates(false)
    }

    private fun checkUpdates(manual: Boolean) {
        if (stableSiteInPreview(manual)) return
        val origin = Updates.site(this)
        if (origin.isEmpty()) {
            if (manual) chooseWebsite()
            return
        }
        if (updateBusy) {
            if (manual) toast("Проверка уже идёт")
            return
        }
        updateBusy = true
        val checking = if (manual) modal("Проверка обновлений", dismissible = false) { body, _ ->
            if (motionEnabled()) {
                val indicator = ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(accent) }
                add(body, indicator, lp(dp(30), dp(30)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                space(body, 14)
            }
            add(body, text("Проверяем версию на сайте «Волны»…", 14f, muted))
        } else null
        val app = applicationContext
        updateWorker.execute {
            val result = runCatching { Updates.check(app) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateBusy = false
                checking?.dismiss()
                if (origin != Updates.site(app)) return@runOnUiThread
                Updates.recordCheck(app, origin, result.isSuccess, System.currentTimeMillis())
                result.onSuccess { release ->
                    deferredRelease = release?.takeIf { it.origin == origin }
                }
                if (!visible) {
                    releaseHiddenScreen()
                    return@runOnUiThread
                }
                if (openUpdateFromNotice) {
                    showRequestedUpdate()
                    return@runOnUiThread
                }
                if (!manual && activeDialog?.isShowing == true) return@runOnUiThread
                result.onSuccess { release ->
                    if (release == null) {
                        if (manual) modal("У тебя последняя версия", "Установлена «Волна» ${Updates.version(this)}.")
                    } else {
                        showDeferredUpdate()
                    }
                }.onFailure {
                    if (manual) updateFailure("Обновление недоступно", it, origin)
                }
            }
        }
    }

    private fun updateFailure(title: String, error: Throwable?, origin: String) {
        val link = if (UpdateSources.hasMirror(origin) && !UpdateSources.noSpace(error))
            ModalAction("Открыть GitHub") {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateSources.RELEASES))) }
                catch (_: ActivityNotFoundException) { toast("Не удалось открыть браузер") }
            } else null
        modal(title, UpdateSources.message(error),
            primary = ModalAction("Повторить") { checkUpdates(true) }, secondary = link)
    }

    private fun showUpdate(release: Updates.Release) {
        val size = android.text.format.Formatter.formatShortFileSize(this, if (release.patchSize > 0) release.patchSize else release.apkSize)
        val wave = WaveArtwork(this).apply {
            background = shape(color("#0E1931"), 16)
            clipToOutline = true
        }
        modal(
            "Доступна «Волна» ${release.version}",
            primary = ModalAction("Скачать обновление") { downloadUpdate(release) },
            secondary = ModalAction("Позже") {},
            onDismiss = {
                updateWave?.cancel()
                updateWave = null
            }
        ) { body, _ ->
            add(body, wave, lp(-1, dp(164)))
            space(body, 12)
            add(body, text("Размер загрузки · $size", 14f, muted, 500))
        }
        if (motionEnabled()) {
            val animation = ValueAnimator.ofFloat(.18f, 1f).apply {
                duration = 2900
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { wave.seek(it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (updateWave === animation) updateWave = null
                    }
                })
            }
            updateWave = animation
            animation.start()
        }
    }

    private fun downloadUpdate(release: Updates.Release) {
        if (updateBusy) return
        updateBusy = true
        var usingPatch = release.patchSize > 0
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(line)
        }
        val phase = text(if (usingPatch) "Загрузка патча" else "Загрузка APK", 14f, muted)
        val amount = text("0%", 14f, accent, 600)
        var task: java.util.concurrent.Future<*>? = null
        var cancelled = false
        val progress = modal(
            "Волна ${release.version}",
            dismissible = false,
            secondary = ModalAction("Отменить") {
                cancelled = true
                task?.cancel(true)
                updateBusy = false
            }
        ) { body, _ ->
            val labels = row()
            add(labels, phase, lp(0, -2).apply { weight = 1f })
            add(labels, amount, lp(-2, -2))
            add(body, labels)
            space(body, 10)
            add(body, bar, lp(-1, dp(8)))
        }
        val app = applicationContext
        task = updateWorker.submit {
            val result = runCatching {
                Updates.prepare(app, release, object : Updates.Progress {
                    override fun fallbackToApk() = runOnUiThread {
                        usingPatch = false
                        if (progress.isShowing) {
                            phase.setText(R.string.download_apk)
                            bar.setProgress(0, false)
                            amount.text = "0%"
                        }
                    }

                    override fun mirror() = runOnUiThread {
                        if (progress.isShowing) {
                            phase.setText(R.string.download_github)
                            bar.setProgress(0, false)
                            amount.text = "0%"
                        }
                    }

                    override fun downloading(percent: Int) = runOnUiThread {
                        if (progress.isShowing) {
                            bar.setProgress(percent, visible && motionEnabled())
                            amount.text = getString(R.string.download_percent, percent)
                        }
                    }

                    override fun verifying() = runOnUiThread {
                        if (progress.isShowing) {
                            phase.text = if (usingPatch) "Собираем и проверяем APK" else "Проверяем APK"
                            bar.setProgress(100, visible && motionEnabled())
                            amount.text = ""
                        }
                    }
                })
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || cancelled) return@runOnUiThread
                updateBusy = false
                if (activeDialog === progress) activeDialog = null
                progress.dismiss()
                if (release.origin != Updates.site(app)) return@runOnUiThread
                if (result.isSuccess) {
                    readyToInstall = true
                    showDeferredUpdate()
                } else if (visible && activeDialog == null) {
                    updateFailure("Не удалось подготовить обновление", result.exceptionOrNull(), release.origin)
                }
            }
        }
    }

    private fun offerInstall() {
        modal("Обновление готово", "Android попросит подтвердить установку.",
            primary = ModalAction("Установить") { installUpdate() },
            onDismiss = { readyToInstall = false })
    }

    private fun installUpdate() {
        if (!Updates.apk(this).isFile) {
            toast("Обновление нужно скачать заново")
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            modal(
                "Разрешение на установку",
                "Разреши установку из «Волны» в настройках Android. После этого вернись в приложение.",
                primary = ModalAction("Открыть настройки") {
                    try {
                        pendingInstall = true
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (_: ActivityNotFoundException) {
                        pendingInstall = false
                        toast("Настройки установки недоступны")
                    }
                }
            )
            return
        }
        val uri = Uri.parse("content://${packageName}.updates/${Updates.APK_NAME}")
        val install = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("Волна", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(install) }
        catch (_: ActivityNotFoundException) { toast("Не удалось открыть установщик Android") }
        catch (_: SecurityException) { toast("Android запретил запуск установщика. Проверь разрешение на установку.") }
    }

    private fun settingsPage(content: LinearLayout) {
        add(content, text("Настройки", 30f, ink, 650)); space(content, 14)

        add(content, modalButton("Как пользоваться Волной", run = ::openHelp))
        val appearance = content.section("Внешний вид")
        settingRow(appearance, R.drawable.ic_sun_moon, "Тема", when (Prefs.get(this).getString("appearance", "system")) { "light" -> "Светлая"; "dark" -> "Тёмная"; else -> "Как на устройстве" }) { chooseTheme() }
        divider(appearance); toggle(appearance, R.drawable.ic_sliders_horizontal, "Анимации", "Переходы и отклики интерфейса", "motion", true)
        divider(appearance)
        val winterPrefs = Prefs.get(this)
        val winterMode = when {
            !winterPrefs.getBoolean("winter", true) -> 2
            winterPrefs.getBoolean("winter_always", false) -> 1
            else -> 0
        }
        val winterModes = listOf("Зимой", "Весь год", "Выключено")
        settingRow(appearance, R.drawable.ic_winter_hat, "Снежинки", winterModes[winterMode]) {
            choices("Снежинки", winterModes, winterMode) { index ->
                if (index != winterMode) snowClock = WinterSnow.Clock()
                winterPrefs.edit().putBoolean("winter", index != 2)
                    .putBoolean("winter_always", index == 1).apply()
                refreshPage()
                VolnaWidget.refresh(this)
            }
        }
        val connection = content.section("Подключение")
        settingRow(connection, R.drawable.ic_wifi, "Профиль", routeLabel()) { chooseRoute() }
        divider(connection); settingRow(connection, R.drawable.ic_shield_check, "Запасной профиль",
            Profiles.backup(this)?.name ?: "Выключен", action = ::chooseBackup)
        divider(connection); toggle(connection, R.drawable.ic_refresh_cw, "Перебирать профили",
            "Если резерв не отвечает, пробовать другие профили из списка", "rotate_profiles", false)
        divider(connection); settingRow(connection, R.drawable.ic_wifi, "Диагностика прокси",
            "Последняя попытка подключения", action = ::proxyDiagnostics)
        val port = Prefs.localPort(this)
        divider(connection); settingRow(connection, R.drawable.ic_link, "Порт прокси",
            if (port == 0) "Выберется при запуске" else port.toString(), action = ::chooseLocalPort)
        divider(connection); settingRow(connection, R.drawable.ic_power, "Мои профили", "Быстрое подключение") { quickConnectProfiles() }
        divider(connection); settingRow(connection, R.drawable.ic_sliders_horizontal, "Управление профилями",
            "Удалить профиль или обновить подписку", action = ::manageProfiles)
        divider(connection); settingRow(connection, R.drawable.ic_shield_check, "Пароль прокси", "Свой для каждой установки") {
            showPassword()
        }
        divider(connection); settingRow(connection, R.drawable.ic_link, "Скопировать ссылку Telegram") {
            try { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Волна", Prefs.link(this)).apply {
                description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            }); toast("Ссылка скопирована") } catch (_: IllegalStateException) { toast("Сначала запустите подключение") }
        }
        val battery = content.section("Работа в фоне")
        toggle(battery, R.drawable.ic_smartphone, "Запуск при открытии", "Подключаться при запуске", "open_start", false)
        divider(battery); toggle(battery, R.drawable.ic_refresh_cw, "После перезагрузки", "Возобновлять работу, если прокси был включён", "boot", false)
        divider(battery); toggle(battery, R.drawable.ic_shield_check, "Напрямую через VPN", "Через VPN телефона вместо профиля", "sleep_vpn", false)
        divider(battery); settingRow(battery, R.drawable.ic_battery, "Расход батареи", "Разрешить фоновую работу", action = ::showBatterySettings)
        val updates = content.section("Обновления")
        val site = Uri.parse(Updates.site(this)).host?.replace("-", "-\u200B")?.replace(".", ".\u200B") ?: "Укажите адрес для обновлений"
        settingRow(updates, R.drawable.ic_link, "Адрес сайта", site, action = ::chooseWebsite)
        divider(updates)
        settingRow(updates, R.drawable.ic_refresh_cw, "Обновить профили", "Каталог сайта «Волны»") { syncCatalog(true) }
        if (ProfileCatalog.canRollback(this)) {
            divider(updates)
            settingRow(updates, R.drawable.ic_refresh_cw, "Вернуть прошлый каталог", "Профили до последнего обновления") { confirmRollback() }
        }
        divider(updates)
        settingRow(updates, R.drawable.ic_refresh_cw, "Проверить обновления", "Версия ${Updates.version(this)}") { checkUpdates(true) }
        CrashReport.read(this)?.let { report ->
            val recovery = content.section("После сбоя")
            settingRow(recovery, R.drawable.ic_link, "Отчёт о сбое", "Просмотреть и скопировать") { showCrashReport(report) }
        }
        val support = content.section("Поддержать проект")
        settingRow(support, R.drawable.ic_link, "Пожертвование", "ВТБ · 2200 2460 2273 3045") { copyDonationCard() }
        divider(support); settingRow(support, R.drawable.ic_send, "Telegram проекта", "@TgUnlock2026", endIcon = R.drawable.ic_arrow_up_right) { openProjectTelegram() }
        space(content, 24); add(content, text("Волна ${Updates.version(this)}", 13f, muted, 550).apply { gravity = Gravity.CENTER })
    }
    private fun proxyDiagnostics() {
        val detail = when (LinkService.live?.lastProxyStep()) {
            null -> "Прокси не запущен. Включи его на главном экране."
            LocalProxy.Step.WAITING -> "Запросов ещё не было. Открой Telegram из этой версии «Волны» и подтверди SOCKS5. Проверь, что выбрана новая запись."
            LocalProxy.Step.ACCEPTED -> "Локальное соединение было, но запрос SOCKS5 не получен. Проверь, что выбран SOCKS5."
            LocalProxy.Step.CREDENTIALS -> "Запрос SOCKS5 получен. Данные для входа ещё не приняты."
            LocalProxy.Step.REJECTED -> "Прокси отклонил вход. Открой Telegram из этой версии «Волны» и подтверди новую запись SOCKS5."
            LocalProxy.Step.AUTHENTICATED -> "Пароль принят. Запрос на подключение ещё не получен или не распознан."
            LocalProxy.Step.UNSUPPORTED -> "Пароль принят. «Стандарт» не распознал адрес или порт Telegram. Попробуй другой профиль."
            LocalProxy.Step.ROUTING -> "Пароль принят. Соединение с выбранным маршрутом пока не подтверждено."
            LocalProxy.Step.FAILED -> "Прокси не смог открыть соединение. Повтори попытку или выбери другой профиль."
            LocalProxy.Step.HANDSHAKE -> "Маршрут открыт. Начальные данные Telegram ещё не получены или не распознаны."
            LocalProxy.Step.FORWARDED -> "Запрос передан дальше. Получение ответа можно проверить по статусу на главном экране."
        }
        modal("Последняя попытка", detail, primary = ModalAction("Открыть Telegram", ::openTelegram))
    }

    private fun showPassword() {
        modal("Пароль SOCKS5",
            "Пароль свой у каждой установки. Смена профиля, порта и обновление приложения его сохраняют. После очистки данных или переустановки создаётся новый пароль.",
            primary = ModalAction("Сменить пароль") {
                modal("Сменить пароль прокси?",
                    "Старая ссылка и текущие подключения перестанут работать. Профили сохранятся. После смены нажмите «Открыть Telegram» и подтвердите новую ссылку.",
                    primary = ModalAction("Создать новый пароль") {
                        LinkService.rotatePassword(applicationContext) { saved ->
                            if (!isDestroyed && !isFinishing) {
                                if (saved) modal("Пароль изменён", "Подтвердите новый прокси в Telegram.",
                                    primary = ModalAction("Открыть Telegram", ::openTelegram))
                                else toast("Не удалось сохранить новый пароль")
                            }
                        }
                    }, secondary = ModalAction("Отмена", ::showPassword))
            })
    }

    private fun showBatterySettings() {
        val samsung = Build.MANUFACTURER.equals("samsung", true)
        val xiaomi = listOf("xiaomi", "redmi", "poco").any {
            it.equals(Build.MANUFACTURER, true) || it.equals(Build.BRAND, true)
        }
        val hint = when {
            samsung -> "Если связь пропадает ночью, добавьте «Волну» в список приложений, которые никогда не переводятся в спящий режим. В One UI он находится в настройках батареи → Ограничения в фоновом режиме. Если открылась карточка «Волны», выберите Батарея → Без ограничений."
            xiaomi -> "Если связь пропадает, откройте в карточке «Волны» Батарея → Контроль активности → Без ограничений. Названия зависят от версии MIUI или HyperOS."
            else -> "Если связь пропадает в фоне, откройте в карточке «Волны» раздел батареи и разрешите фоновую работу. Если открылся список оптимизации, выберите «Все приложения» → «Волна» → «Не оптимизировать»."
        }
        modal("Работа в фоне", "$hint Если сообщения приходят вовремя, оставьте текущий режим.",
            primary = ModalAction("Открыть настройки") {
                val targets = mutableListOf<Intent>()
                if (samsung) targets.add(Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY")
                    .setPackage("com.samsung.android.lool").putExtra("activity_type", 2))
                targets.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                targets.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                for (target in targets) {
                    try {
                        startActivity(target)
                        return@ModalAction
                    } catch (_: ActivityNotFoundException) {
                    } catch (_: SecurityException) {
                    }
                }
                toast("Удерживайте значок «Волны» → О приложении → Батарея")
            })
    }

    private fun openHelp() {
        val topics = listOf("Подключить Telegram", "Добавить профиль", "Связь ночью и разрешения",
            "Сменить пароль прокси", "Установить обновление", "Как работает резерв")
        modal("Помощь") { body, dialog ->
            add(body, text("Нажимайте на кнопки в примере. Уроки не меняют настройки и не отправляют сообщения.", 14f, muted))
            val icons = intArrayOf(R.drawable.ic_send, R.drawable.ic_link, R.drawable.ic_battery,
                R.drawable.ic_shield_check, R.drawable.ic_refresh_cw, R.drawable.ic_wifi)
            topics.forEachIndexed { topic, label ->
                if (topic == 2) {
                    space(body, 18)
                    add(body, text("Частые вопросы", 16f, ink, 600))
                }
                if (topic < 2) space(body, 10) else if (topic > 2) divider(body)
                val hint = when (topic) {
                    0 -> "Интерактивный урок · 6 шагов"
                    1 -> "Интерактивный урок · 3 шага"
                    else -> null
                }
                val item = settingRow(body, icons[topic], label, hint) {
                    dialog.dismiss()
                    when (topic) {
                        0, 1 -> showLesson(Lesson(topic == 1))
                        2 -> modal(topics[topic], "Когда Telegram закрыт, прокси продолжает работать. Если Android отзывает разрешения, откройте карточку «Волны» и проверьте пункт «Приостанавливать работу, если не используется». Уведомления о сообщениях включаются отдельно в самом Telegram.",
                            ModalAction("Настройки батареи", ::showBatterySettings), ModalAction("К темам", ::openHelp))
                        3 -> showPassword()
                        4 -> modal(topics[topic], "В настройках нажмите «Проверить обновления». Для установки через «Волну» Android может попросить разрешение «Установка неизвестных приложений». Разрешите для «Волны», вернитесь и подтвердите установку. Для обычной работы прокси это разрешение не требуется.",
                            ModalAction("Проверить обновления") { checkUpdates(true) }, ModalAction("К темам", ::openHelp))
                        5 -> modal(topics[topic], "Выберите запасной профиль в настройках. После двух сбоев Волна попробует резерв. Через 5 минут она проверит основной маршрут. При повторных неудачах интервал вырастет до 20 минут.",
                            ModalAction("Выбрать запасной профиль", ::chooseBackup), ModalAction("К темам", ::openHelp))
                    }
                }
                if (topic < 2) item.background = ripple(tint, 16)
            }
        }
    }

    private fun showLesson(flow: Lesson) {
        lesson = flow
        val footer = row()
        lateinit var dialog: Dialog
        lateinit var show: () -> Unit
        fun move(forward: Boolean) {
            if (!dialog.isShowing || lessonDialog !== dialog) return
            if (flow.move(forward)) show()
            else if (!forward) openHelp()
            else modal("Тренировка завершена",
                if (flow.importing) "Теперь можно добавить свой профиль." else "Теперь можно подключить Telegram. Учебное сообщение осталось в примере.",
                primary = if (flow.importing) ModalAction("Добавить свой профиль", ::importProfiles)
                    else ModalAction("Открыть Telegram", ::openTelegram),
                secondary = ModalAction("К темам", ::openHelp))
        }
        val prev = modalButton("К темам") { move(false) }
        val next = modalButton("Далее", true) { move(true) }
        add(footer, prev, lp(0, -2).apply { weight = 1f; rightMargin = dp(8) })
        add(footer, next, lp(0, -2).apply { weight = 1f })
        dialog = modal(if (flow.importing) "Свой профиль" else "Подключение",
            guideFooter = footer, back = { move(false) }, onDismiss = {
                if (lessonDialog === dialog) {
                    lessonDialog = null
                    lesson = null
                }
            }) { body, _ ->
            val wide = wideLesson()
            val details = if (wide) column() else body
            val segments = row()
            repeat(flow.size) { i ->
                add(segments, View(this), lp(0, dp(4)).apply { weight = 1f; if (i > 0) leftMargin = dp(5) })
            }
            add(details, segments)
            val toolbar = row()
            val progress = text("", 13f, accent, 600).apply {
                minHeight = dp(44)
                gravity = Gravity.CENTER_VERTICAL
            }
            add(toolbar, progress, lp(0, -2).apply { weight = 1f })
            val replay = text("Повторить", 13f, accent, 550).apply {
                minHeight = dp(48)
                gravity = Gravity.CENTER
                setPadding(dp(6), 0, dp(6), 0)
                background = ripple(surface, 12)
                setCompoundDrawablesRelativeWithIntrinsicBounds(getDrawable(R.drawable.ic_refresh_cw)?.mutate()?.apply {
                    setTint(accent)
                }, null, null, null)
                compoundDrawablePadding = dp(5)
            }
            add(toolbar, replay, lp(-2, -2))
            add(details, toolbar)
            val title = text("", 19f, ink, 650).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val hint = text("", 15f, muted)
            add(details, title)
            val frame = FrameLayout(this)
            if (wide) {
                val split = row().apply { gravity = Gravity.TOP }
                add(split, details, lp(0, -2).apply { weight = 1f; rightMargin = dp(14) })
                add(split, frame, lp(0, -2).apply { weight = 1f })
                add(body, split)
            } else {
                space(body, 12)
                add(body, frame)
            }
            space(details, if (wide) 6 else 12)
            add(details, hint)
            space(details, 8)
            var lastStep = flow.index
            show = {
                val step = flow.current
                val position = flow.index
                progress.text = getString(R.string.guide_progress, position + 1, flow.size)
                if (resources.configuration.fontScale > 1.25f) {
                    replay.text = ""
                    replay.compoundDrawablePadding = 0
                    replay.minWidth = dp(48)
                    replay.setPadding(dp(12), 0, dp(12), 0)
                    replay.contentDescription = "Повторить анимацию"
                }
                for (i in 0 until flow.size) segments.getChildAt(i).background = shape(if (i <= position) accent else line, 4)
                title.text = step.title
                hint.text = step.hint
                prev.text = if (position == 0) "К темам" else "Назад"
                next.text = if (flow.last) "Готово" else "Далее"
                val preview = lessonScene(step) { if (flow.index == position) move(true) }
                frame.removeAllViews()
                frame.addView(preview, FrameLayout.LayoutParams(-1, -2))
                val animate = motionEnabled()
                if (animate && lastStep != position) {
                    preview.translationX = dp(if (position > lastStep) 16 else -16).toFloat()
                    preview.alpha = 0.65f
                    preview.animate().translationX(0f).alpha(1f).setInterpolator(easing).setDuration(210L).start()
                }
                lastStep = position
                replay.visibility = if (animate) View.VISIBLE else View.GONE
                replay.setOnClickListener { preview.replay() }
                (body.parent as? ScrollView)?.scrollTo(0, 0)
            }
        }
        lessonDialog = dialog
        show()
    }

    private fun lessonScene(step: GuideStep, advance: () -> Unit): GuidePreview {
        val chat = step == GuideStep.SEND || step == GuideStep.SENT || step == GuideStep.READ
        val telegram = chat || step == GuideStep.PROXY
        val compact = wideLesson() || resources.configuration.screenHeightDp < 620
        val scene = column().apply {
            background = shape(this@MainActivity.background, 20, line)
            setPadding(dp(14), dp(if (compact) 9 else 14), dp(14), dp(if (compact) 16 else 22))
            minimumHeight = dp(if (compact) 142 else 190)
        }
        val header = row()
        header.addView(icon(if (telegram) R.drawable.ic_send else R.drawable.ic_wave, accent, 20))
        val caption = when {
            chat -> "Личный чат"
            telegram -> "Telegram"
            step == GuideStep.ADD -> "Профили"
            step == GuideStep.IMPORT -> "Импорт профилей"
            else -> "Волна"
        }
        add(header, text(caption, 14f, ink, 600), lp(0, -2).apply { weight = 1f; leftMargin = dp(7) })
        add(header, text("Пример", 12f, muted, 500), lp(-2, -2))
        add(scene, header)
        space(scene, if (compact) 8 else 18)
        var input: GuideInput? = null
        fun demoText(value: String) = GuideInput(this, value).apply {
            setTextColor(ink)
            setTextSize(15f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            minHeight = dp(48)
            background = shape(surface, if (chat) 25 else 12, line)
            input = this
        }
        fun button(label: String) = modalButton(label, true, advance).also { add(scene, it) }
        val target = when (step) {
            GuideStep.POWER -> {
                val group = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
                val size = dp(if (compact) 64 else 78)
                val key = FrameLayout(this).apply {
                    background = ripple(tint, 28, line)
                    addView(icon(R.drawable.ic_power, accent), FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
                }
                add(group, key, lp(size, size))
                space(group, 8)
                add(group, text("Подключиться", 15f, accent, 600).apply { gravity = Gravity.CENTER })
                group.contentDescription = "Подключиться"
                respond(group, advance)
                add(scene, group)
                key
            }
            GuideStep.PROFILE -> {
                val card = row().apply {
                    background = ripple(surface, 16, line)
                    setPadding(dp(12), dp(14), dp(10), dp(14))
                }
                card.addView(icon(R.drawable.ic_wifi, accent))
                val words = column()
                add(words, text("Профиль", 12f, muted))
                space(words, 4)
                add(words, text("Стандарт", 15f, ink, 550))
                add(card, words, lp(0, -2).apply { weight = 1f; leftMargin = dp(10) })
                card.addView(icon(R.drawable.ic_chevron_right))
                respond(card, advance)
                add(scene, card)
                card
            }
            GuideStep.ADD, GuideStep.OPEN -> {
                val info = row().apply { gravity = Gravity.CENTER }
                info.addView(icon(R.drawable.ic_check, accent, 20))
                add(info, text(if (step == GuideStep.ADD) "Стандарт" else "Ждём Telegram", 15f, ink, 550),
                    lp(-2, -2).apply { leftMargin = dp(6) })
                add(scene, info)
                space(scene, 20)
                if (step == GuideStep.ADD) button("Добавить профиль") else button("Открыть Telegram").apply {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_send, 0, 0, 0)
                    compoundDrawablePadding = dp(6)
                }
            }
            GuideStep.PROXY -> {
                add(scene, text("Прокси SOCKS5", 16f, ink, 600))
                space(scene, 6)
                add(scene, text("Сервер   127.0.0.1", 14f, muted))
                space(scene, if (compact) 8 else 18)
                button("Подключить прокси")
            }
            GuideStep.IMPORT -> {
                add(scene, demoText("https://example.org/sub"))
                space(scene, if (compact) 6 else 12)
                button("Импортировать")
            }
            GuideStep.SEND -> {
                space(scene, 32)
                val compose = row()
                add(compose, demoText("Привет!"), lp(0, -2).apply { weight = 1f })
                val send = FrameLayout(this).apply {
                    background = ripple(color("#285CE8"), 24)
                    contentDescription = "Отправить пример"
                    addView(icon(R.drawable.ic_send, Color.WHITE), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                    respond(this, advance)
                }
                add(compose, send, lp(dp(48), dp(48)).apply { leftMargin = dp(6) })
                add(scene, compose)
                send
            }
            GuideStep.SENT, GuideStep.READ -> {
                space(scene, 28)
                val read = step == GuideStep.READ
                val bubble = row().apply {
                    minimumHeight = dp(52)
                    setPadding(dp(16), dp(10), dp(12), dp(10))
                    background = ripple(tint, 20)
                    contentDescription = if (read) "Привет! Прочитано. Завершить" else "Привет! Отправлено. Показать прочтение"
                    respond(this, advance)
                }
                add(bubble, text("Привет!", 16f, ink), lp(-2, -2))
                add(bubble, text(if (read) "✓✓" else "✓", 15f, accent, 650), lp(-2, -2).apply { leftMargin = dp(10) })
                add(scene, bubble, lp(-2, -2).apply { gravity = Gravity.END })
                bubble
            }
        }
        return GuidePreview(this, scene, target, input, ::motionEnabled)
    }

    private fun chooseTheme() {
        val values = listOf("system", "light", "dark")
        val prefs = Prefs.get(this)
        val selected = values.indexOf(prefs.getString("appearance", "system")).coerceAtLeast(0)
        choices("Тема приложения", listOf("Как на устройстве", "Светлая", "Тёмная"), selected) { index ->
            if (index != selected) {
                val previousDark = dark
                prefs.edit().putString("appearance", values[index]).apply()
                applyPalette()
                refreshPage(revealTheme = previousDark != dark)
            }
        }
    }

    private fun copyDonationCard() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Карта ВТБ", "2200246022733045"))
        toast("Номер карты скопирован")
    }
    private fun openProjectTelegram() {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/TgUnlock2026"))) }
        catch (_: ActivityNotFoundException) { toast("Не удалось открыть Telegram проекта") }
    }
    private fun updateConnection() {
        if (page != 0 || stateText == null) return
        val service = LinkService.live
        val stage = ConnectionStage.current(this)
        val backup = service?.isBackupActive() == true
        val route = service?.activeProfile()?.name ?: routeLabel()
        val label = if (backup) "Резерв · $route" else route
        if (selectedRoute?.text != label) selectedRoute?.text = label
        val detail = when (stage) {
            ConnectionStage.OFF -> "Включите прокси, затем откройте Telegram."
            ConnectionStage.STARTING -> "Запускаем выбранный профиль."
            ConnectionStage.ROUTING -> if (service?.needsTelegramSetup() == false)
                "Telegram переподключится к сохранённому адресу прокси." else "Подбираем маршрут для Telegram."
            ConnectionStage.WAITING -> if (backup) "Резерв включён. Если Telegram не подключился, проверьте настройки прокси."
                else if (service?.paused == true) "Через VPN телефона. Откройте Telegram и подтвердите подключение."
                else "Откройте Telegram и подтвердите прокси, если приложение попросит."
            ConnectionStage.ACTIVE -> if (service?.paused == true) "Последние данные получены через VPN телефона."
                else "Прокси недавно получил данные для Telegram."
            ConnectionStage.IDLE -> "Данные уже прошли через прокси. Сейчас новых данных нет."
            ConnectionStage.ERROR -> service?.error?.takeIf { it.isNotBlank() }
                ?: Prefs.get(this).getString("last_error", "")?.takeIf { it.isNotBlank() }
                ?: "Проверьте выбранный профиль."
        }
        val connected = service != null
        val paused = service?.paused == true
        if (lastStage == stage && lastConnected == connected && lastPaused == paused &&
            lastBackup == backup && supportingText?.text == detail) return
        val animateState = visible && lastStage != null && lastStage != stage && motionEnabled()
        val playWave = stage == ConnectionStage.STARTING && animateState
        lastStage = stage
        lastConnected = connected
        lastPaused = paused
        lastBackup = backup
        stateText?.text = if (stage == ConnectionStage.OFF) "Готово к работе" else stage.label
        supportingText?.text = detail
        statusChip?.text = when {
            backup -> "Запасной профиль"
            service?.paused == true -> "Через VPN"
            stage == ConnectionStage.ROUTING -> "Подбор маршрута"
            stage == ConnectionStage.ACTIVE || stage == ConnectionStage.IDLE || stage == ConnectionStage.WAITING -> "Прокси запущен"
            stage == ConnectionStage.STARTING -> "Подключение"
            stage == ConnectionStage.ERROR -> "Сбой подключения"
            else -> "Прокси выключен"
        }
        actionLabel?.text = if (service == null) "Подключиться" else "Отключиться"
        actionButton?.contentDescription = actionLabel?.text
        powerIcon?.let { image ->
            (image.drawable as? AnimationDrawable)?.stop()
            val wave = stage == ConnectionStage.STARTING
            val size = dp(if (wave) 88 else 48)
            image.imageTintList = if (wave) null else ColorStateList.valueOf(accent)
            if (image.layoutParams.width != size || image.layoutParams.height != size) {
                image.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            }
            image.setImageResource(when (stage) {
                ConnectionStage.STARTING -> if (playWave) R.drawable.connect_wave else R.drawable.widget_wave_start
                ConnectionStage.ACTIVE, ConnectionStage.WAITING, ConnectionStage.IDLE -> R.drawable.ic_check
                else -> R.drawable.ic_power
            })
            if (playWave) (image.drawable as? AnimationDrawable)?.start()
        }
        errorAction?.visibility = if (stage == ConnectionStage.ERROR) View.VISIBLE else View.GONE
        if (animateState) for (view in listOfNotNull(stateText, supportingText, statusChip, powerIcon)) {
            view.animate().cancel()
            view.alpha = 0.55f
            view.translationY = dp(5).toFloat()
            view.animate().alpha(1f).translationY(0f).setDuration(210).setInterpolator(easing).start()
        }
    }
    private fun startConnection(restart: Boolean = false): Boolean {
        if (Profiles.selected(this) == null) {
            importProfiles()
            return false
        }
        return try {
            val intent = Intent(this, LinkService::class.java)
            if (restart) intent.action = LinkService.RESTART
            startForegroundService(intent)
            true
        } catch (_: Exception) {
            toast("Не удалось начать подключение")
            false
        }
    }
    private fun stopConnection() {
        cancelTelegramWait()
        Prefs.get(this).edit().putBoolean("wanted", false).apply()
        val service = Intent(this, LinkService::class.java)
        stopService(service)
    }
    private fun openTelegram() {
        if (openingTelegram) return
        if (LinkService.live?.isRunning() == true) { launchTelegram(); return }
        if (startConnection()) {
            openingTelegram = true
            telegramDeadline = SystemClock.uptimeMillis() + 16_000
            resumeTelegramWait()
        }
    }
    private fun resumeTelegramWait() {
        if (!openingTelegram || !visible) return
        if (LinkService.live?.isRunning() == true) {
            cancelTelegramWait()
            launchTelegram()
        } else {
            handler.removeCallbacks(telegramTimeout)
            handler.postAtTime(telegramTimeout, telegramDeadline)
        }
    }

    private fun cancelTelegramWait() {
        openingTelegram = false
        telegramDeadline = 0
        handler.removeCallbacks(telegramTimeout)
    }
    private fun launchTelegram() {
        val uri = try { Uri.parse(Prefs.link(this)) }
        catch (_: IllegalStateException) { toast("Сначала запустите подключение"); return }
        for (client in listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(client))
                releaseWhenIdle = true
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        toast("Откройте настройки прокси в Telegram и добавьте ссылку вручную")
    }
    private fun toast(value: String) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show() }
}
