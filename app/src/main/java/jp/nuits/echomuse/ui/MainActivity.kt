package jp.nuits.echomuse.ui

import android.Manifest
import jp.nuits.echomuse.R
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.TransitionDrawable
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.ChatTargets
import jp.nuits.muse.protocol.CommandFailure
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.service.CallPhase
import jp.nuits.echomuse.service.CommandPermissions
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseService
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.ErrorSeverity
import jp.nuits.echomuse.service.MediaAccessService
import jp.nuits.echomuse.service.ScreenStage
import jp.nuits.echomuse.service.WakeTest
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.GadgetStateStore
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class PerimeterFrameView(context: android.content.Context) : View(context) {
    enum class SignalMode {
        OFF,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        WARNING,
        ERROR,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val strokeWidthPx = dp(9f)
    private var mode: SignalMode = SignalMode.OFF
    private var dimFactor: Float = 1f
    private var countdownEnd = 0L
    private val border = Path()
    private val remainingBorder = Path()
    private val measure = PathMeasure()
    private var phaseStartMs = System.currentTimeMillis()

    fun setCountdown(seconds: Int) {
        if (seconds == 0 && countdownEnd == 0L) return
        if (seconds > 0 && countdownEnd != 0L) return
        countdownEnd = if (seconds == 0) 0L else android.os.SystemClock.uptimeMillis() + seconds * 1000L
        invalidate()
    }

    fun setSignal(newMode: SignalMode, nightDim: Boolean) {
        val changed = mode != newMode || dimFactor != (if (nightDim) 0.55f else 1f)
        mode = newMode
        dimFactor = if (nightDim) 0.55f else 1f
        if (changed) {
            phaseStartMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == SignalMode.OFF) return

        val now = System.currentTimeMillis()
        val t = (now - phaseStartMs) / 1000.0
        val half = strokeWidthPx / 2f
        rect.set(half, half, width - half, height - half)

        val baseColor = when (mode) {
            SignalMode.OFF -> return
            SignalMode.CONNECTING -> 0xFF38BDF8.toInt()
            SignalMode.LISTENING -> 0xFF00D4FF.toInt()
            SignalMode.THINKING -> 0xFFA78BFA.toInt()
            SignalMode.SPEAKING -> 0xFF34D399.toInt()
            SignalMode.WARNING -> 0xFFF59E0B.toInt()
            SignalMode.ERROR -> 0xFFEF4444.toInt()
        }

        val pulse = when (mode) {
            SignalMode.CONNECTING -> (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 2 * PI / 1.4))).toFloat()
            SignalMode.SPEAKING -> (0.65 + 0.35 * (0.5 + 0.5 * sin(t * 2 * PI / 0.9))).toFloat()
            SignalMode.THINKING -> 0.55f
            else -> 0.95f
        }
        val alpha = (255 * pulse * dimFactor).toInt().coerceIn(40, 255)
        strokePaint.strokeWidth = strokeWidthPx
        strokePaint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
        if (countdownEnd != 0L && mode == SignalMode.LISTENING) {
            val fraction = ((countdownEnd - android.os.SystemClock.uptimeMillis()) / 5000f).coerceIn(0f, 1f)
            border.rewind()
            border.addRoundRect(rect, dp(10f), dp(10f), Path.Direction.CW)
            measure.setPath(border, true)
            remainingBorder.rewind()
            measure.getSegment(0f, measure.length * fraction, remainingBorder, true)
            strokePaint.color = 0x40FFD38A
            canvas.drawPath(border, strokePaint)
            strokePaint.color = 0xFFFFD38A.toInt()
            canvas.drawPath(remainingBorder, strokePaint)
            if (fraction > 0f) postInvalidateDelayed(33L)
            return
        }
        canvas.drawRoundRect(rect, dp(10f), dp(10f), strokePaint)

        if (mode == SignalMode.THINKING) {
            val cycle = ((t % 1.2) / 1.2).toFloat()
            val pos = if (cycle < 0.5f) cycle * 2f else (1f - cycle) * 2f
            val bandW = width * 0.28f
            val left = pos * (width - bandW)
            sweepPaint.color = (0xFFC4B5FD.toInt() and 0x00FFFFFF) or ((240 * dimFactor).toInt() shl 24)
            canvas.drawRoundRect(left, 0f, left + bandW, strokeWidthPx * 1.15f, dp(4f), dp(4f), sweepPaint)
        }

        if (mode == SignalMode.CONNECTING || mode == SignalMode.THINKING || mode == SignalMode.SPEAKING) {
            postInvalidateDelayed(33L)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class StageVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase: CallPhase = CallPhase.LISTENING
    private var smoothedLevel = 0.15f

    fun updateState(callPhase: CallPhase, micRms: Int) {
        phase = callPhase
        val norm = (micRms / 1800f).coerceIn(0.08f, 1.0f)
        smoothedLevel = smoothedLevel * 0.55f + norm * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val t = System.currentTimeMillis() / 1000.0

        when (phase) {
            CallPhase.LISTENING -> {
                paint.color = Color.WHITE
                val barW = dp(9f)
                val gap = dp(9f)
                val maxH = dp(112f).coerceAtMost(height * 0.78f)
                val minH = dp(22f)
                val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.82f, 0.52f)
                val totalW = weights.size * barW + (weights.size - 1) * gap
                var x = cx - totalW / 2f
                for (i in weights.indices) {
                    val wave = (0.85 + 0.15 * sin(t * 7.0 + i * 0.9)).toFloat()
                    val h = (minH + (maxH - minH) * smoothedLevel * weights[i] * wave).coerceIn(minH, maxH)
                    canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f, barW / 2f, barW / 2f, paint)
                    x += barW + gap
                }
                postInvalidateDelayed(40L)
            }
            CallPhase.THINKING -> {
                val r = dp(12f)
                val gap = dp(34f)
                for (i in -1..1) {
                    val pulse = (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 5.0 - i * 0.85))).toFloat()
                    val alpha = (255 * pulse).toInt().coerceIn(60, 255)
                    paint.color = (0xFFA78BFA.toInt() and 0x00FFFFFF) or (alpha shl 24)
                    val radius = r * (0.8f + 0.3f * pulse)
                    canvas.drawCircle(cx + i * gap, cy, radius, paint)
                }
                postInvalidateDelayed(40L)
            }
            else -> {
                val r = dp(24f)
                val pulse = (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 4.0))).toFloat()
                paint.color = (0xFF38BDF8.toInt() and 0x00FFFFFF) or ((220 * pulse).toInt() shl 24)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.2f * pulse), paint)
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var clockJob: Job? = null

    private lateinit var rootFrame: FrameLayout
    private var commandBanner: TextView? = null
    private lateinit var perimeterView: PerimeterFrameView
    private lateinit var dimScrimView: View

    private lateinit var standbyContainer: FrameLayout
    private lateinit var suspendedPanel: FrameLayout
    private lateinit var callContainer: FrameLayout
    private lateinit var setupContainer: FrameLayout
    private lateinit var settingsOverlay: FrameLayout
    private lateinit var settingsList: FrameLayout

    private lateinit var micState: TextView
    private lateinit var talk: TextView
    private lateinit var walk: StandbyMotion
    private lateinit var standbyScenery: ImageView
    private lateinit var standbyPictureShade: View
    private lateinit var suspendedScenery: ImageView
    private lateinit var callScenery: ImageView
    private var backgroundChoice = ""
    private var backgroundPicture: File? = null
    private var backgroundDue = Long.MAX_VALUE
    private var backgroundJob: Job? = null
    private lateinit var clockTextView: TextView
    private lateinit var dateTextView: TextView
    private lateinit var pinnedNoticeView: TextView
    private lateinit var standbyNightBtn: TextView
    private lateinit var standbyPrimaryCard: FrameLayout
    private lateinit var standbyAvatarImage: ImageView
    private lateinit var standbyAvatarVideo: TextureView
    private lateinit var standbyPrimaryTitle: TextView

    private lateinit var callHeaderText: TextView
    private lateinit var callLiveVideoView: TextureView
    private lateinit var callLiveVideoCover: View
    private lateinit var callAvatarImage: ImageView
    private lateinit var stageVisualizer: StageVisualizerView
    private lateinit var captionScrollView: ScrollView
    private lateinit var captionTextView: TextView
    private lateinit var jumpLatestBtn: TextView
    private lateinit var bargeInBtn: TextView
    private lateinit var callName: TextView
    private lateinit var callMode: TextView

    private var loadedStillKey: String? = null
    private var loadedStillBitmap: Bitmap? = null
    private lateinit var callAvatarVideo: TextureView
    private var clipPlayer: MediaPlayer? = null
    private var clipTarget: TextureView? = null
    private var playingClip: File? = null
    private var playingAssets: AvatarAssets? = null
    private var resumed = false
    private var callLiveSurface: Surface? = null
    private var lastLiveVideoW: Int = 0
    private var lastLiveVideoH: Int = 0

    private lateinit var setupStepHeader: TextView
    private lateinit var setupCloseBtn: TextView
    private lateinit var setupTitle: TextView
    private lateinit var setupStatus: TextView
    private lateinit var setupPrimaryBtn: TextView
    private lateinit var setupSecondaryBtn: TextView
    private lateinit var setupHelpTitle: TextView
    private lateinit var setupHelp: TextView

    private lateinit var tokenStatus: TextView
    private lateinit var pairStatus: TextView
    private lateinit var wakeSwitch: android.widget.Switch
    private lateinit var chatButton: TextView
    private lateinit var chatLabel: TextView
    private var chatDialog: AlertDialog? = null
    private lateinit var modeButtons: List<TextView>
    private lateinit var sensitivityRow: LinearLayout
    private lateinit var sensitivityValue: TextView
    private lateinit var backgroundValue: TextView
    private lateinit var tuning: WakeTuning
    private lateinit var backgroundPicker: BackgroundPicker
    private val presets = mapOf(
        WakeTest.LOW to R.string.settings_sensitivity_low,
        WakeTest.DEFAULT to R.string.settings_sensitivity_default,
        WakeTest.HIGH to R.string.settings_sensitivity_high,
    )

    private var userScrolledUp = false
    private var lastAutoScrollResetJob: Job? = null
    private var lastRenderedTranscript = ""

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
        private const val REQ_PERMISSIONS = 2001
        private const val REQ_PICTURES = 2002
        private const val SCENERY_WIDTH = 1094
        private const val SCENERY_HEIGHT = 548
        private const val BACKGROUND_INTERVAL_MS = 5 * 60_000L
        private const val BACKGROUND_RETRY_MS = 60_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureScreenUnlockedAndAwake()

        EchoMuseRuntime.initialize(this)
        EchoMuseService.start(this)

        buildLayout()
        applyImmersiveFullscreen()
        window.decorView.post { applyImmersiveFullscreen() }
        requestRuntimePermissionsIfNeeded()

        uiScope.launch {
            EchoMuseRuntime.state.collect { st ->
                renderState(st)
            }
        }
        clockJob = uiScope.launch {
            while (isActive) {
                updateClockText()
                refreshBackground(EchoMuseRuntime.state.value)
                walk.tick(standbyContainer.isShown && hasWindowFocus() && settingsOverlay.visibility != View.VISIBLE,
                    EchoMuseRuntime.state.value.nightDimEnabled)
                delay(1000L)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        ensureScreenUnlockedAndAwake()
        applyImmersiveFullscreen()
    }

    private fun ensureScreenUnlockedAndAwake() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        renderState(EchoMuseRuntime.state.value)
        applyImmersiveFullscreen()
        EchoMuseRuntime.refreshPermissions()
        val permissions = EchoMuseRuntime.commandPermissions
        permissions.openSettings = ::openCommandSettings
        val command = permissions.takeOnReturn() ?: return
        uiScope.launch {
            val message = withContext(Dispatchers.IO) {
                command.retry(SystemClock.elapsedRealtime(), this@MainActivity) { name, params, owner ->
                    EchoMuseRuntime.executeDeviceCommand(name, params, owner)
                }
            }
            showCommandResult(message)
        }
    }

    private fun openCommandSettings(command: CommandPermissions.Pending): Boolean {
        val intent = if (command.brightness) {
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MediaAccessService::class.java).flattenToString(),
            )
        }
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun showCommandResult(message: String) {
        commandBanner?.let { rootFrame.removeView(it) }
        val banner = label(message, 23, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 25f)
            setPadding(24, 12, 24, 12)
            maxWidth = 864
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        commandBanner = banner
        val layout = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        layout.bottomMargin = 32
        rootFrame.addView(banner, layout)
        banner.postDelayed({
            if (commandBanner === banner) {
                rootFrame.removeView(banner)
                commandBanner = null
            }
        }, 5_000L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::settingsOverlay.isInitialized && settingsOverlay.visibility == View.VISIBLE) {
            if (tuning.visibility == View.VISIBLE) EchoMuseRuntime.endWakeTuning()
            else if (backgroundPicker.visibility == View.VISIBLE) backgroundPicker.back()
            else settingsOverlay.visibility = View.GONE
            return
        }
        val st = EchoMuseRuntime.state.value
        when (st.effectiveStage) {
            ScreenStage.CALL -> {
                EchoMuseRuntime.hangupCall("back_button")
                return
            }
            ScreenStage.SETUP -> {
                if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
                    EchoMuseRuntime.openSetupStep(null)
                    return
                }
            }
            ScreenStage.STANDBY -> {
                // Ignore Back on STANDBY so the resident display never leaves the screen.
                return
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() {
        if (EchoMuseRuntime.state.value.wakeTuning) EchoMuseRuntime.endWakeTuning()
        EchoMuseRuntime.commandPermissions.openSettings = null
        resumed = false
        super.onPause()
        walk.stop()
        releaseClip()
    }

    override fun onDestroy() {
        releaseClip()
        EchoMuseRuntime.attachVideoSurface(null)
        callLiveSurface?.release()
        callLiveSurface = null
        clockJob?.cancel()
        chatDialog?.dismiss()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        val needed = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PICTURES) backgroundPicker.refresh()
        EchoMuseRuntime.refreshPermissions()
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
        }

        standbyContainer = buildStandbyLayout()
        callContainer = buildCallLayout()
        setupContainer = buildSetupLayout()
        suspendedPanel = buildSuspendedLayout()
        settingsList = buildSettingsList()
        tuning = WakeTuning()
        backgroundPicker = BackgroundPicker()
        settingsOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            addView(settingsList, MATCH_PARENT, MATCH_PARENT)
            addView(tuning, MATCH_PARENT, MATCH_PARENT)
            addView(backgroundPicker, MATCH_PARENT, MATCH_PARENT)
        }

        perimeterView = PerimeterFrameView(this)
        dimScrimView = View(this).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = false
        }

        rootFrame.addView(standbyContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(callContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(setupContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(suspendedPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(settingsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(perimeterView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(dimScrimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(rootFrame)
        updateClockText()
    }

    private val mint = 0xFF9AF4E3.toInt()
    private val ink = 0xFF072E36.toInt()

    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun TextView.icon(id: Int, size: Int, color: Int = Color.WHITE) {
        val image = getDrawable(id)!!.mutate()
        image.setTint(color)
        image.setBounds(0, 0, size, size)
        compoundDrawablePadding = 10
        setCompoundDrawables(image, null, null, null)
    }

    // Pixel coordinates match the fixed 960x480 Echo Show panel.
    private fun FrameLayout.place(view: View, x: Int, y: Int, w: Int, h: Int) {
        addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
    }

    private fun roundButton(id: Int, description: String, action: () -> Unit) = label("", 1).apply {
        background = roundedBg(0x12FFFFFF, 27f, 0x2BFFFFFF, 1)
        icon(id, 26)
        setPadding(14, 0, 14, 0)
        contentDescription = description
        setOnClickListener { action() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) walk.touch(true)
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            walk.touch(false)
        }
        return handled
    }

    private fun buildSuspendedLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        suspendedScenery = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        addView(suspendedScenery, MATCH_PARENT, MATCH_PARENT)
        addView(View(context).apply { setBackgroundColor(0xB509152D.toInt()) }, MATCH_PARENT, MATCH_PARENT)
        place(label(getString(R.string.app_name), 24, true).apply {
            icon(R.drawable.ic_wave, 34, mint)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }, 36, 24, 240, 54)
        place(roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            openSettings()
        }, 866, 24, 54, 54)
        place(label(getString(R.string.suspended_title), 46, true), 0, 91, 960, 66)
        place(label(getString(R.string.suspended_subtitle), 30), 0, 170, 960, 54)
        place(label("muse.ai", 88, true).apply { setTextColor(mint) }, 0, 230, 960, 114)
        place(label(getString(R.string.suspended_footer), 24), 0, 383, 960, 48)
    }

    private fun buildStandbyLayout() = FrameLayout(this).apply {
        standbyScenery = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.FIT_XY
            translationX = 55f
        }
        place(standbyScenery, -67, -34, SCENERY_WIDTH, SCENERY_HEIGHT)
        // Pictures can be bright, so darken them behind the white clock.
        standbyPictureShade = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0x000A1536, 0x9E0A1536.toInt(), 0xBB0B1639.toInt()))
            visibility = View.GONE
        }
        place(standbyPictureShade, 0, 0, 720, 480)
        val shade = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x000A1536, 0x9E0A1536.toInt(), 0xBB0B1639.toInt()))
            alpha = 0f
        }
        place(shade, 240, 0, 720, 480)
        val panel = FrameLayout(context).apply { clipChildren = false }
        addView(panel, MATCH_PARENT, MATCH_PARENT)
        val brand = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            chatLabel = label(getString(R.string.app_name), 24, true).apply {
                icon(R.drawable.ic_wave, 34, mint)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(chatLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            micState = label("", 17, true).apply { setPadding(12, 0, 0, 0) }
            addView(micState)
        }
        panel.place(brand, 40, 28, 310, 54)
        standbyNightBtn = roundButton(R.drawable.ic_moon, getString(R.string.cd_night_mode)) { EchoMuseRuntime.toggleNightDim() }
        panel.place(standbyNightBtn, 356, 28, 54, 54)
        val gear = roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            walk.stop()
            openSettings()
        }
        panel.place(gear, 424, 28, 54, 54)
        val clock = FrameLayout(context).apply {
            clockTextView = label("", 144).apply {
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                letterSpacing = -0.04f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            place(clockTextView, 0, 0, 420, 170)
            dateTextView = label("", 26).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            place(dateTextView, 9, 157, 410, 42)
            pinnedNoticeView = label("", 17).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            place(pinnedNoticeView, 9, 200, 426, 56)
        }
        panel.place(clock, 35, 105, 440, 256)
        clock.pivotY = 105f
        clock.pivotX = 172f
        val portrait = FrameLayout(context).apply {
            background = roundedBg(0x17FFFFFF, 224f)
        }
        panel.place(portrait, 496, 16, 448, 448)
        val rim = View(context).apply { background = roundedBg(0x75FFFFFF, 214f) }
        portrait.place(rim, 10, 10, 428, 428)
        standbyPrimaryCard = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    kotlin.math.hypot(event.x - width / 2f, event.y - height / 2f) > width / 2f) return false
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            background = roundedBg(Color.WHITE, 210f)
            outlineProvider = roundedOutline(210f)
            clipToOutline = true
            contentDescription = getString(R.string.cd_talk_with_muse)
        }
        portrait.place(standbyPrimaryCard, 14, 14, 420, 420)
        standbyAvatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        standbyPrimaryCard.place(standbyAvatarImage, 19, 38, 382, 382)
        standbyAvatarVideo = avatarVideo()
        standbyPrimaryCard.place(standbyAvatarVideo, 19, 38, 382, 382)
        standbyPrimaryTitle = label("", 23, true).apply {
            setTextColor(ink)
            setPadding(44, 0, 44, 0)
        }
        standbyPrimaryCard.addView(standbyPrimaryTitle, MATCH_PARENT, MATCH_PARENT)
        talk = label("", 25, true).apply {
            setTextColor(ink)
            maxLines = 1
            setOnClickListener { standbyPrimaryCard.performClick() }
        }
        panel.place(talk, 40, 372, 438, 74)
        walk = StandbyMotion(panel, standbyScenery, shade, standbyPictureShade, portrait, clock, talk, listOf(gear, standbyNightBtn, brand))
    }

    private fun buildCallLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        callScenery = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.FIT_XY
        }
        place(callScenery, -67, -34, SCENERY_WIDTH, SCENERY_HEIGHT)
        // Captions are read for longer than the clock, so this is darker than the standby shade.
        val captionShade = View(context).apply {
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                setColors(intArrayOf(0x000A1536, 0xB40A1536.toInt(), 0xD80B1639.toInt()), floatArrayOf(0f, .33f, 1f))
            }
        }
        place(captionShade, 240, 0, 720, 480)
        callName = label("", 24, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            icon(R.drawable.ic_wave, 34, mint)
        }
        place(callName, 484, 28, 236, 54)
        callMode = label("", 18).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        place(callMode, 724, 28, 196, 54)
        val orb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = 396f
            setGradientCenter(.65f, .28f)
            colors = intArrayOf(0xFFD3FFF7.toInt(), 0xFF47C9D6.toInt(), 0xFF6158C7.toInt(), 0xFFFFABAF.toInt())
        }
        val callBodyFrame = FrameLayout(context).apply {
            outlineProvider = roundedOutline(210f)
            clipToOutline = true
        }
        place(callBodyFrame, 30, 30, 420, 420)
        callLiveVideoView = TextureView(context).apply {
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    callLiveSurface?.release()
                    val surf = Surface(st)
                    callLiveSurface = surf
                    EchoMuseRuntime.attachVideoSurface(surf)
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    EchoMuseRuntime.attachVideoSurface(null)
                    callLiveSurface?.release()
                    callLiveSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        val videoBackdrop = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(videoBackdrop, MATCH_PARENT, MATCH_PARENT)
        callBodyFrame.place(callLiveVideoView, 35, 35, 350, 350)
        callLiveVideoCover = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(callLiveVideoCover, MATCH_PARENT, MATCH_PARENT)
        callAvatarImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
        }
        callBodyFrame.place(callAvatarImage, 19, 38, 382, 382)
        callAvatarVideo = avatarVideo()
        callBodyFrame.place(callAvatarVideo, 19, 38, 382, 382)
        stageVisualizer = StageVisualizerView(context).apply { background = orb }
        callBodyFrame.addView(stageVisualizer, MATCH_PARENT, MATCH_PARENT)
        callHeaderText = label("", 23, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(mint)
        }
        place(callHeaderText, 484, 88, 436, 58)
        captionScrollView = ScrollView(context).apply {
            setPadding(0, 6, 0, 6)
            isVerticalScrollBarEnabled = true
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_MOVE || ev.action == MotionEvent.ACTION_DOWN) {
                    userScrolledUp = true
                    jumpLatestBtn.visibility = View.VISIBLE
                    scheduleAutoScrollResume()
                }
                false
            }
            captionTextView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setLineSpacing(dp(6).toFloat(), 1.15f)
                setTextColor(0xFFFFFFFF.toInt())
            }
            addView(captionTextView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        place(captionScrollView, 484, 146, 436, 220)
        jumpLatestBtn = TextView(context).apply {
            text = getString(R.string.call_jump_latest)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF0B0E14.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(0xFF38BDF8.toInt(), dp(20).toFloat())
            visibility = View.GONE
            setOnClickListener {
                userScrolledUp = false
                visibility = View.GONE
                captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
        place(jumpLatestBtn, 739, 308, 176, 54)
        bargeInBtn = label(getString(R.string.call_barge_in), 22, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 32f)
            setOnClickListener {
                if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) EchoMuseRuntime.bargeInCall()
            }
        }
        place(bargeInBtn, 484, 382, 190, 64)
        val hangup = label(getString(R.string.call_hangup), 23, true).apply {
            background = roundedBg(0xFFFA686D.toInt(), 32f)
            setTextColor(0xFF240D14.toInt())
            icon(R.drawable.ic_phone, 26, 0xFF240D14.toInt())
            setPadding(30, 0, 30, 0)
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        place(hangup, 766, 382, 154, 64)
    }

    private fun buildSetupLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setupStepHeader = label("", 30, true).apply { gravity = Gravity.CENTER_VERTICAL }
        place(setupStepHeader, 40, 28, 750, 54)
        setupCloseBtn = roundButton(R.drawable.ic_close, getString(R.string.cd_back_to_standby)) { EchoMuseRuntime.openSetupStep(null) }
        place(setupCloseBtn, 866, 28, 54, 54)
        setupTitle = label("", 26, true)
        place(setupTitle, 40, 94, 880, 44)
        setupStatus = label("", 20).apply { setTextColor(mint) }
        place(setupStatus, 40, 140, 880, 74)
        setupHelpTitle = label("", 20, true)
        place(setupHelpTitle, 40, 218, 880, 36)
        setupHelp = label("", 19).apply {
            setTextColor(0xFFD4DAEF.toInt())
            setLineSpacing(6f, 1f)
        }
        place(setupHelp, 40, 256, 880, 108)
        val actions = LinearLayout(context).apply { gravity = Gravity.CENTER }
        setupSecondaryBtn = label("", 20, true).apply {
            background = roundedBg(0x12FFFFFF, 30f, 0x2BFFFFFF, 1)
            setPadding(26, 0, 26, 0)
        }
        actions.addView(setupSecondaryBtn, LinearLayout.LayoutParams(WRAP_CONTENT, 60).apply { marginEnd = 16 })
        setupPrimaryBtn = label("", 20, true).apply {
            setTextColor(ink)
            setPadding(30, 0, 30, 0)
        }
        actions.addView(setupPrimaryBtn, WRAP_CONTENT, 60)
        place(actions, 40, 380, 880, 60)
    }

    private fun settingsButtonBackground() = roundedBg(0xFF415576.toInt(), 24f, 0xFF7389A9.toInt(), 2)
    private fun settingsPanel() = FrameLayout(this).apply { background = roundedBg(0xFF253555.toInt(), 22f) }

    private fun buildSettingsList() = FrameLayout(this).apply {
        setBackgroundColor(0xFF0B1123.toInt())
        isClickable = true
        place(label(getString(R.string.settings_title), 30, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }, 40, 11, 400, 54)
        place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) {
            settingsOverlay.visibility = View.GONE
        }.apply { background = roundedBg(0xFF314161.toInt(), 27f) }, 866, 11, 54, 54)
        fun group(title: Int, image: Int, y: Int, rows: Int = 2): FrameLayout {
            val panel = settingsPanel()
            panel.place(label(getString(title), 24, true).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(mint)
                icon(image, 32, mint)
                compoundDrawablePadding = 12
            }, 20, 0, 208, 8 + rows * 48)
            place(panel, 20, y, 920, 8 + rows * 48)
            return panel
        }
        fun FrameLayout.row(title: Int, index: Int): LinearLayout {
            val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            line.addView(label(getString(title), 22).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, 48, 1f))
            place(line, 240, 4 + index * 48, 660, 48)
            return line
        }
        fun LinearLayout.option(name: String, action: () -> Unit): TextView {
            val button = label(name, 19, true).apply {
                setPadding(24, 0, 24, 0)
                background = settingsButtonBackground()
                setOnClickListener { action() }
            }
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, 44).apply { marginStart = 14 })
            return button
        }
        val conversation = group(R.string.settings_group_chat, R.drawable.ic_chat, 72)
        chatButton = conversation.row(R.string.settings_row_chat, 0).option("") { showChatPicker() }.apply {
            minWidth = 128
            maxWidth = 416
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val modes = conversation.row(R.string.settings_row_call_mode, 1)
        modeButtons = listOf(getString(R.string.settings_mode_voice), getString(R.string.settings_mode_video)).mapIndexed { index, name ->
            modes.option(name) {
                if (EchoMuseRuntime.state.value.videoCallEnabled != (index == 1)) EchoMuseRuntime.toggleVideoCallMode()
            }
        }
        val wake = group(R.string.settings_group_wake, R.drawable.ic_wave, 186)
        wakeSwitch = android.widget.Switch(context).apply {
            contentDescription = getString(R.string.cd_wake_listening)
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xFF338881.toInt(), 0xFF65718B.toInt()))
            switchMinWidth = 70
            setOnClickListener { EchoMuseRuntime.setWakeWordEnabled(isChecked) }
        }
        wake.row(R.string.settings_row_wake, 0).addView(wakeSwitch, 80, 48)
        sensitivityRow = wake.row(R.string.settings_row_sensitivity, 1)
        sensitivityValue = label("", 19, true).apply {
            minWidth = 128
            setPadding(24, 0, 14, 0)
            background = settingsButtonBackground()
            val chevron = getDrawable(R.drawable.ic_next)!!.mutate().apply {
                setTint(mint)
                setBounds(0, 0, 26, 26)
            }
            compoundDrawablePadding = 12
            setCompoundDrawables(null, null, chevron, null)
        }
        sensitivityRow.addView(sensitivityValue, WRAP_CONTENT, 44)
        sensitivityRow.setOnClickListener {
            if (!EchoMuseRuntime.beginWakeTuning()) {
                Toast.makeText(context, R.string.tune_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        val connection = group(R.string.settings_group_link, R.drawable.ic_link, 300)
        val pairing = connection.row(R.string.settings_row_pairing, 0)
        pairStatus = label("", 16).apply {
            setTextColor(0xFFDFE9FF.toInt())
            maxWidth = 264
            maxLines = 2
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
        }
        pairing.addView(pairStatus)
        pairing.option(getString(R.string.settings_action_repair)) {
            settingsOverlay.visibility = View.GONE
            EchoMuseRuntime.openSetupStep(2)
        }.minWidth = 166
        val token = connection.row(R.string.settings_row_token, 1)
        tokenStatus = label("", 18).apply { setTextColor(0xFFDFE9FF.toInt()) }
        token.addView(tokenStatus)
        token.option(getString(R.string.settings_action_change)) {
            settingsOverlay.visibility = View.GONE
            showTokenInputDialog()
        }.minWidth = 166
        val display = group(R.string.settings_group_display, R.drawable.ic_sun, 414, rows = 1)
        backgroundValue = display.row(R.string.settings_row_background, 0).option("") { backgroundPicker.open() }.apply {
            minWidth = 128
            maxWidth = 416
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
    }

    private fun openSettings() {
        backgroundPicker.visibility = View.GONE
        renderSettings(EchoMuseRuntime.state.value)
        settingsOverlay.visibility = View.VISIBLE
    }

    private inner class BackgroundPicker : FrameLayout(this@MainActivity) {
        private inner class Cell(val name: String, val thumbnail: File?, val selected: Boolean, val action: () -> Unit)

        private val root = BackgroundPictures.root()
        private var folder = root
        private var cells = emptyList<Cell>()
        private var listing: Job? = null
        private val thumbnails = LruCache<String, Bitmap>(48)
        private val decoding = Dispatchers.IO.limitedParallelism(2)
        private val title = label("", 30, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        private val note = label("", 22).apply { setTextColor(0xFFDFE9FF.toInt()) }
        private val adapter = object : BaseAdapter() {
            override fun getCount() = cells.size
            override fun getItem(position: Int) = cells[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, old: View?, parent: ViewGroup): View {
                val view = old as? CellView ?: CellView()
                view.show(cells[position])
                return view
            }
        }
        private val grid = GridView(context).apply {
            numColumns = 4
            horizontalSpacing = 12
            verticalSpacing = 12
            clipToPadding = false
            setPadding(0, 0, 0, 16)
            adapter = this@BackgroundPicker.adapter
            setOnItemClickListener { _, _, position, _ -> cells.getOrNull(position)?.action?.invoke() }
        }

        init {
            visibility = View.GONE
            isClickable = true
            setBackgroundColor(0xFF0B1123.toInt())
            place(roundButton(R.drawable.ic_back, getString(R.string.background_back)) { back() }
                .apply { background = roundedBg(0xFF314161.toInt(), 27f) }, 40, 11, 54, 54)
            place(title, 112, 8, 808, 60)
            place(grid, 20, 76, 920, 404)
            place(note, 40, 260, 880, 120)
        }

        private inner class CellView : FrameLayout(this@MainActivity) {
            private val picture = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
            private val name = label("", 18, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(10, 0, 10, 0)
            }
            private var job: Job? = null

            init {
                layoutParams = android.widget.AbsListView.LayoutParams(MATCH_PARENT, 150)
                outlineProvider = roundedOutline(18f)
                clipToOutline = true
                // The rounded corners let a little of this color through around the picture, so keep it dark.
                setBackgroundColor(0xFF253555.toInt())
                addView(picture, LayoutParams(MATCH_PARENT, 112))
                addView(name, LayoutParams(MATCH_PARENT, 38, Gravity.BOTTOM))
            }

            fun show(cell: Cell) {
                job?.cancel()
                name.text = cell.name
                name.setTextColor(if (cell.selected) ink else Color.WHITE)
                isSelected = cell.selected
                name.setBackgroundColor(if (cell.selected) mint else Color.TRANSPARENT)
                val file = cell.thumbnail
                if (file == null) {
                    picture.setImageResource(R.drawable.lake)
                    return
                }
                val key = "${file.path}|${file.lastModified()}"
                val cached = thumbnails[key]
                picture.setImageBitmap(cached)
                if (cached != null) return
                job = uiScope.launch {
                    val bitmap = withContext(decoding) { BackgroundPictures.decode(file, 224, 112) } ?: return@launch
                    thumbnails.put(key, bitmap)
                    picture.setImageBitmap(bitmap)
                }
            }
        }

        fun open() {
            val choice = EchoMuseRuntime.state.value.standbyBackground
            folder = File(root, choice.substringBeforeLast('/', "")).takeIf { it.isDirectory } ?: root
            visibility = View.VISIBLE
            if (checkSelfPermission(picturePermission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(picturePermission), REQ_PICTURES)
            }
            refresh()
        }

        fun refresh() {
            reload()
            scanPictures(root) { runOnUiThread { if (visibility == View.VISIBLE) reload() } }
        }

        fun back() {
            if (folder == root) visibility = View.GONE else enter(folder.parentFile ?: root)
        }

        private fun enter(target: File) {
            folder = target
            reload()
            grid.setSelection(0)
        }

        private fun choose(choice: String) {
            // Load again even if the choice is the same, because the picture itself may have been replaced.
            backgroundChoice = ""
            backgroundPicture = null
            backgroundDue = 0L
            EchoMuseRuntime.setStandbyBackground(choice)
            refreshBackground(EchoMuseRuntime.state.value)
            visibility = View.GONE
        }

        private fun reload() {
            val folder = folder
            val choice = EchoMuseRuntime.state.value.standbyBackground
            title.text = if (folder == root) getString(R.string.background_title) else folder.relativeTo(root).path
            listing?.cancel()
            listing = uiScope.launch {
                val found = withContext(Dispatchers.IO) {
                    val content = BackgroundPictures.list(folder)
                    content to content.folders.map { it to BackgroundPictures.list(it) }
                }
                val (content, folders) = found
                cells = buildList {
                    if (folder == root) {
                        add(Cell(getString(R.string.background_default), null, choice.isEmpty()) { choose("") })
                    } else if (content.pictures.isNotEmpty()) {
                        val all = folder.relativeTo(root).path + "/"
                        add(Cell(getString(R.string.background_all, content.pictures.size), content.pictures[0], choice == all) {
                            choose(all)
                        })
                    }
                    folders.filter { (_, inside) -> inside.pictures.isNotEmpty() || inside.folders.isNotEmpty() }
                        .forEach { (file, inside) ->
                            val name = getString(R.string.background_folder, file.name, inside.pictures.size)
                            val selected = choice.startsWith(file.relativeTo(root).path + "/")
                            add(Cell(name, inside.pictures.firstOrNull(), selected) { enter(file) })
                        }
                    content.pictures.forEach { file ->
                        val path = file.relativeTo(root).path
                        add(Cell(file.name, file, choice == path) { choose(path) })
                    }
                }
                adapter.notifyDataSetChanged()
                note.text = when {
                    checkSelfPermission(picturePermission) != PackageManager.PERMISSION_GRANTED ->
                        getString(R.string.background_permission)
                    folder == root && cells.size == 1 -> getString(R.string.background_empty)
                    else -> ""
                }
            }
        }
    }

    private val picturePermission = if (Build.VERSION.SDK_INT >= 33) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    // Android 11 hides files from other apps until they are indexed, which some ways of copying do not trigger.
    private fun scanPictures(folder: File, done: () -> Unit = {}) {
        MediaScannerConnection.scanFile(applicationContext, arrayOf(folder.path), null) { _, _ -> done() }
    }

    /** Loads the chosen background when it changes, and the next picture of a folder when it is due. */
    private fun refreshBackground(st: EchoMuseUiState) {
        val choice = st.standbyBackground
        val changed = choice != backgroundChoice
        if (!changed && (SystemClock.elapsedRealtime() < backgroundDue || !standbyContainer.isShown)) return
        val current = backgroundPicture.takeUnless { changed }
        backgroundChoice = choice
        backgroundDue = Long.MAX_VALUE
        backgroundJob?.cancel()
        if (choice.isEmpty()) {
            showBackground(null, null)
            return
        }
        backgroundJob = uiScope.launch {
            val found = withContext(Dispatchers.IO) {
                val file = File(BackgroundPictures.root(), choice)
                val files = if (choice.endsWith("/")) {
                    BackgroundPictures.candidates(BackgroundPictures.list(file).pictures, current)
                } else {
                    listOf(file)
                }
                // A folder with one picture comes back to the picture already on screen.
                files.firstNotNullOfOrNull { next ->
                    if (next == current) next to null
                    else BackgroundPictures.decode(next, SCENERY_WIDTH, SCENERY_HEIGHT)?.let { next to it }
                }
            }
            if (found == null) {
                showBackground(null, null)
            } else if (found.second != null) {
                showBackground(found.first, found.second)
            }
            // Index pictures copied meanwhile, so that the next change finds them.
            if (choice.endsWith("/")) scanPictures(File(BackgroundPictures.root(), choice))
            // Storage may not be ready right after boot, so a missing picture is tried again.
            backgroundDue = when {
                found == null -> SystemClock.elapsedRealtime() + BACKGROUND_RETRY_MS
                choice.endsWith("/") -> SystemClock.elapsedRealtime() + BACKGROUND_INTERVAL_MS
                else -> Long.MAX_VALUE
            }
        }
    }

    private fun showBackground(file: File?, bitmap: Bitmap?) {
        if (file == null && backgroundPicture == null && standbyPictureShade.visibility == View.GONE) return
        backgroundPicture = file
        fun image(): Drawable = bitmap?.let { BitmapDrawable(resources, it) } ?: getDrawable(R.drawable.lake)!!
        val shown = standbyScenery.drawable.let { if (it is TransitionDrawable) it.getDrawable(1) else it }
        standbyScenery.setImageDrawable(TransitionDrawable(arrayOf(shown, image())).apply { startTransition(800) })
        suspendedScenery.setImageDrawable(image())
        callScenery.setImageDrawable(image())
        standbyPictureShade.visibility = if (file == null) View.GONE else View.VISIBLE
    }

    private inner class WakeTuning : FrameLayout(this@MainActivity) {
        private val secondary = 0xFFDFE9FF.toInt()
        private val amber = 0xFFFFCF87.toInt()
        private var draft = WakeTest.DEFAULT
        private val status = label("", 25, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        private val hint = caption()
        private val score = label("", 26, true)
        private val thresholdTitle = caption(Gravity.END)
        private val threshold = label("", 27, true)
        private val chart = WakeScoreChart(context)
        private val raw = caption(Gravity.END)
        private val current = label("", 26, true)
        private val note = caption()
        private val save = button(getString(R.string.tune_save)) { EchoMuseRuntime.endWakeTuning(draft) }
        private val test = button("") { EchoMuseRuntime.startWakeTest(draft) }
        private val choices = presets.mapValues { (cutoff, title) ->
            button(getString(title)) { changeTo(cutoff) }
        }
        private val decrease = button("−", 30) { changeTo(draft - 1) }
        private val increase = button("+", 30) { changeTo(draft + 1) }

        private fun caption(align: Int = Gravity.START) = label("", 17).apply {
            gravity = align or Gravity.CENTER_VERTICAL
            setTextColor(secondary)
        }

        private fun button(title: String, size: Int = 20, action: () -> Unit) = label(title, size, true).apply {
            background = settingsButtonBackground()
            maxLines = 1
            setOnClickListener { action() }
        }

        init {
            visibility = View.GONE
            isClickable = true
            setBackgroundColor(0xFF0B1123.toInt())
            place(roundButton(R.drawable.ic_back, getString(R.string.tune_back)) {
                EchoMuseRuntime.endWakeTuning()
            }.apply { background = roundedBg(0xFF314161.toInt(), 27f) }, 40, 11, 54, 54)
            place(label(getString(R.string.tune_title), 30, true).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, 112, 8, 650, 60)
            save.selectOption(true)
            place(save, 808, 12, 112, 52)

            val trial = settingsPanel()
            place(trial, 20, 76, 376, 236)
            trial.place(status, 20, 20, 336, 52)
            trial.place(hint, 20, 72, 336, 56)
            // Wrap the icon and translated text together, with equal space on both sides.
            test.icon(R.drawable.ic_mic, 26)
            test.setPadding(32, 0, 32, 0)
            trial.addView(test, FrameLayout.LayoutParams(WRAP_CONTENT, 58, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = 149
            })

            val results = settingsPanel()
            place(results, 408, 76, 532, 236)
            results.place(caption().apply {
                text = getString(R.string.tune_score)
                setTextColor(mint)
            }, 20, 10, 94, 40)
            results.place(score, 114, 10, 100, 40)
            thresholdTitle.setTextColor(amber)
            results.place(thresholdTitle, 222, 10, 210, 40)
            results.place(threshold, 434, 10, 82, 40)
            results.place(chart, 20, 55, 492, 129)
            results.place(caption().apply { text = getString(R.string.tune_mean) }, 20, 189, 280, 36)
            results.place(raw, 300, 189, 212, 36)

            val adjustment = settingsPanel()
            place(adjustment, 20, 324, 920, 136)
            adjustment.place(label(getString(R.string.tune_sensitivity), 22, true).apply {
                setTextColor(mint)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, 20, 18, 116, 56)
            choices.values.forEachIndexed { i, choice -> adjustment.place(choice, 144 + 108 * i, 20, 96, 52) }
            adjustment.place(label(getString(R.string.tune_threshold), 22, true).apply {
                setTextColor(mint)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, 480, 18, 184, 56)
            decrease.contentDescription = getString(R.string.tune_decrease)
            increase.contentDescription = getString(R.string.tune_increase)
            adjustment.place(decrease, 684, 18, 56, 56)
            adjustment.place(current, 740, 18, 104, 56)
            adjustment.place(increase, 844, 18, 56, 56)
            adjustment.place(note, 20, 82, 880, 44)
        }

        private fun TextView.enable(enabled: Boolean) {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
        }

        private fun changeTo(cutoff: Int) {
            draft = cutoff
            render(EchoMuseRuntime.state.value)
        }

        fun render(st: EchoMuseUiState) {
            if (visibility != View.VISIBLE) {
                draft = st.wakeThreshold
                visibility = View.VISIBLE
            }
            val trial = st.wakeTest
            val running = trial?.running == true
            val failed = trial?.failed == true
            val result = trial?.takeUnless { running || failed }
            val changed = result != null && result.threshold != draft
            val color = if (failed || result?.detected == false) amber else mint
            status.setTextColor(color)
            status.setText(when {
                running -> R.string.tune_speak
                failed -> R.string.tune_failed
                result == null -> R.string.tune_ready
                result.detected -> R.string.tune_hit
                else -> R.string.tune_miss
            })
            status.icon(when {
                failed || result?.detected == false -> R.drawable.ic_missed
                result?.detected == true -> R.drawable.ic_detected
                else -> R.drawable.ic_mic
            }, 32, color)
            hint.setText(when {
                failed -> R.string.tune_failed_hint
                changed -> R.string.tune_changed
                else -> R.string.tune_hint
            })
            test.setText(when {
                running -> R.string.tune_testing
                trial == null -> R.string.tune_start
                else -> R.string.tune_retry
            })
            val testedThreshold = result?.threshold ?: draft
            score.text = result?.let { String.format(Locale.ROOT, "%.4f", it.peakMean) } ?: "—"
            raw.text = getString(R.string.tune_raw, result?.let { String.format(Locale.ROOT, "%.3f", it.peakScore) } ?: "—")
            thresholdTitle.setText(if (changed) R.string.tune_previous else R.string.tune_threshold)
            threshold.text = formatThreshold(testedThreshold)
            chart.show(result?.means.orEmpty(), testedThreshold)
            current.text = formatThreshold(draft)
            choices.forEach { (level, choice) ->
                choice.selectOption(level == draft)
                choice.enable(!running)
            }
            test.enable(!running)
            save.enable(!running)
            decrease.enable(!running && draft > WakeTest.MIN_THRESHOLD)
            increase.enable(!running && draft < WakeTest.MAX_THRESHOLD)
            val sensitive = draft < WakeTest.HIGH
            note.setTextColor(if (sensitive) amber else secondary)
            note.icon(R.drawable.ic_info, 22, if (sensitive) amber else secondary)
            note.setText(if (sensitive) R.string.tune_warning else R.string.tune_note)
        }
    }

    private fun AlertDialog.Builder.showChatDialog() {
        chatDialog = show().apply {
            getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(mint)
            getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Color.WHITE)
            getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(mint)
            setOnDismissListener { if (chatDialog === it) chatDialog = null }
        }
    }

    private fun showChatPicker() {
        val state = EchoMuseRuntime.state.value
        val chats = state.chats ?: return
        val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
        val mainLabel = getString(R.string.chat_main)
        val labels = (listOf(mainLabel) + chats.threads.keys.map {
            if (it == mainLabel) "$it (${getString(R.string.chat_side_label)})" else it
        }).toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_chat_picker_title))
            .setSingleChoiceItems(labels, keys.indexOf(chats.selected)) { dialog, index ->
                dialog.dismiss()
                applyChat(state.pairedOwnerKey, keys[index])
            }
            .setNeutralButton(getString(R.string.dialog_chat_new_button)) { _, _ -> showNewChat(state.pairedOwnerKey) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun showNewChat(owner: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_new_chat_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_new_chat_title))
            .setMessage(getString(R.string.dialog_new_chat_message, getString(R.string.chat_first_message)))
            .setView(FrameLayout(this).apply {
                setPadding(24, 8, 24, 0)
                addView(input, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.dialog_new_chat_confirm)) { _, _ -> applyChat(owner, input.text.toString(), ChatAction.CREATE_AND_SELECT) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun applyChat(owner: String, name: String, action: ChatAction = ChatAction.SELECT) {
        uiScope.launch {
            try {
                EchoMuseRuntime.changeChat(owner, name, action)
            } catch (e: CommandFailure) {
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTokenInputDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        val counterText = TextView(this).apply {
            text = getString(R.string.dialog_token_counter_initial)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF94A3B8.toInt())
        }
        val input = EditText(this).apply {
            hint = "mgst_..."
            setText("mgst_")
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString()?.trim() ?: ""
                    val ok = GadgetStateStore.isValidSdkToken(str)
                    counterText.text = getString(
                        if (ok) R.string.dialog_token_counter_valid else R.string.dialog_token_counter_progress,
                        str.length,
                    )
                    counterText.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
                }
            })
        }
        container.addView(counterText)
        container.addView(input)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_token_title))
            .setView(container)
            .setPositiveButton(getString(R.string.dialog_save)) { _, _ ->
                val res = EchoMuseRuntime.setSdkToken(input.text.toString())
                if (res.isFailure) {
                    val errMsg = when (val ex = res.exceptionOrNull()) {
                        is IllegalArgumentException, null -> getString(R.string.dialog_token_error_fallback)
                        else -> ex.message ?: getString(R.string.dialog_token_error_fallback)
                    }
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(getString(R.string.dialog_token_error_title))
                        .setMessage(errMsg)
                        .setPositiveButton(getString(R.string.dialog_retry_input)) { _, _ -> showTokenInputDialog() }
                        .setNegativeButton(getString(R.string.dialog_cancel), null)
                        .show()
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    private fun updateClockText() {
        if (!::clockTextView.isInitialized) return
        val now = LocalDateTime.now()
        val timeText = TIME_FMT.format(now)
        val dateText = DateTimeFormatter.ofPattern(getString(R.string.standby_date_pattern), Locale.getDefault()).format(now)
        if (clockTextView.text.toString() != timeText) {
            clockTextView.text = timeText
        }
        if (dateTextView.text.toString() != dateText) {
            dateTextView.text = dateText
        }
    }

    private fun scheduleAutoScrollResume() {
        lastAutoScrollResetJob?.cancel()
        lastAutoScrollResetJob = uiScope.launch {
            delay(4000L)
            userScrolledUp = false
            jumpLatestBtn.visibility = View.GONE
            captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private var lastAppliedDimBrightness: Boolean? = null
    private var lastRenderedStage: ScreenStage? = null

    private fun renderState(st: EchoMuseUiState) {
        val stage = st.effectiveStage
        if (stage != ScreenStage.STANDBY || !st.isPaired) {
            chatDialog?.dismiss()
            settingsOverlay.visibility = View.GONE
            if (st.wakeTuning) EchoMuseRuntime.endWakeTuning()
        }
        if (stage != lastRenderedStage) {
            lastRenderedStage = stage
            applyImmersiveFullscreen()
            if (stage == ScreenStage.CALL) {
                userScrolledUp = false
                jumpLatestBtn.visibility = View.GONE
                lastLiveVideoW = 0
                lastLiveVideoH = 0
            }
        }
        val applyLowBrightness = st.nightDimEnabled && stage != ScreenStage.CALL
        dimScrimView.visibility = if (applyLowBrightness) View.VISIBLE else View.GONE
        if (lastAppliedDimBrightness != applyLowBrightness) {
            lastAppliedDimBrightness = applyLowBrightness
            val lp = window.attributes
            lp.screenBrightness = if (applyLowBrightness) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }

        val sig = when {
            st.callPhase == CallPhase.CONNECTING || st.callPhase == CallPhase.WAKING_VM ->
                PerimeterFrameView.SignalMode.CONNECTING
            st.callPhase == CallPhase.LISTENING -> PerimeterFrameView.SignalMode.LISTENING
            st.callPhase == CallPhase.THINKING -> PerimeterFrameView.SignalMode.THINKING
            st.callPhase == CallPhase.SPEAKING -> PerimeterFrameView.SignalMode.SPEAKING
            st.errorSeverity == ErrorSeverity.AUTH_REQUIRED -> PerimeterFrameView.SignalMode.ERROR
            st.errorSeverity == ErrorSeverity.NETWORK_WARNING -> PerimeterFrameView.SignalMode.WARNING
            else -> PerimeterFrameView.SignalMode.OFF
        }
        perimeterView.setSignal(sig, applyLowBrightness)
        perimeterView.setCountdown(if (sig == PerimeterFrameView.SignalMode.LISTENING) st.hangupSeconds else 0)

        val showSuspended = stage == ScreenStage.STANDBY && st.suspendedVmId != null
        suspendedPanel.visibility = if (showSuspended) View.VISIBLE else View.GONE
        standbyContainer.visibility = if (stage == ScreenStage.STANDBY && !showSuspended) View.VISIBLE else View.GONE
        callContainer.visibility = if (stage == ScreenStage.CALL) View.VISIBLE else View.GONE
        setupContainer.visibility = if (stage == ScreenStage.SETUP) View.VISIBLE else View.GONE

        if (stage != ScreenStage.STANDBY || showSuspended) walk.stop()
        // Live H.264 and avatar clips share the hardware decoder, so release the clip first.
        if (stage == ScreenStage.SETUP || (stage == ScreenStage.CALL && st.videoCallEnabled)) releaseClip()
        ensureStillBitmapLoaded(st.avatarAssets)

        when (stage) {
            ScreenStage.STANDBY -> if (!showSuspended) renderStandby(st) else releaseClip()
            ScreenStage.CALL -> renderCall(st)
            ScreenStage.SETUP -> renderSetup(st)
        }
        if (settingsOverlay.visibility == View.VISIBLE) renderSettings(st)
    }

    private fun renderStandby(st: EchoMuseUiState) {
        val label = when (val selected = st.chats?.selected) {
            ChatTargets.MAIN -> getString(R.string.app_name)
            null -> getString(R.string.standby_chat_load_error)
            else -> selected
        }
        if (chatLabel.text != label) chatLabel.text = label
        val muted = st.hardwareMicMuted
        val blocked = muted && st.errorSeverity == ErrorSeverity.NONE
        standbyPrimaryCard.isEnabled = !blocked
        talk.isEnabled = !blocked
        val action = when (st.errorSeverity) {
            ErrorSeverity.AUTH_REQUIRED -> getString(R.string.standby_action_repair)
            ErrorSeverity.NETWORK_WARNING -> getString(R.string.standby_action_reconnect)
            else -> if (blocked) getString(R.string.standby_action_unmute_top) else getString(R.string.standby_action_tap_to_talk)
        }
        if (talk.text != action) {
            talk.text = action
            val inset = if (blocked || st.errorSeverity != ErrorSeverity.NONE) 16 else 96
            talk.setPadding(inset, 0, inset, 0)
            talk.background = roundedBg(if (blocked) 0x20FFFFFF else mint, 37f)
            talk.setTextColor(if (blocked) Color.WHITE else ink)
            if (blocked || st.errorSeverity != ErrorSeverity.NONE) talk.setCompoundDrawables(null, null, null, null)
            else talk.icon(R.drawable.ic_mic, 30, ink)
        }
        if (micState.tag != muted) {
            micState.tag = muted
            micState.text = if (muted) getString(R.string.standby_mic_off) else ""
            micState.contentDescription = if (muted) getString(R.string.cd_mic_off) else getString(R.string.cd_mic_on)
            micState.setTextColor(0xFFFF949A.toInt())
            micState.icon(if (muted) R.drawable.ic_muted else R.drawable.ic_mic, 25,
                if (muted) 0xFFFF949A.toInt() else mint)
        }
        if (standbyNightBtn.tag != st.nightDimEnabled) {
            standbyNightBtn.tag = st.nightDimEnabled
            standbyNightBtn.icon(if (st.nightDimEnabled) R.drawable.ic_sun else R.drawable.ic_moon, 26)
            standbyNightBtn.contentDescription = if (st.nightDimEnabled) getString(R.string.cd_normal_brightness) else getString(R.string.cd_night_mode)
        }
        pinnedNoticeView.text = st.pinnedNotice.ifEmpty { if (!st.linkConnected) st.linkStatusText else "" }
        val hasAvatar = st.errorSeverity == ErrorSeverity.NONE && st.avatarAssets.hasAnyMedia
        standbyPrimaryTitle.visibility = if (hasAvatar) View.GONE else View.VISIBLE
        if (hasAvatar) {
            if (loadedStillBitmap != null) {
                standbyAvatarImage.setImageBitmap(loadedStillBitmap)
                standbyAvatarImage.visibility = View.VISIBLE
            } else {
                standbyAvatarImage.visibility = View.GONE
            }
            showClip(standbyAvatarVideo, st.avatarAssets.idleClip, st.avatarAssets)
            standbyPrimaryCard.setOnClickListener {
                EchoMuseRuntime.startVoiceCall()
            }
            standbyPrimaryCard.setOnLongClickListener(null)
        } else {
            releaseClip()
            standbyAvatarVideo.visibility = View.GONE
            standbyAvatarImage.visibility = View.GONE
            standbyPrimaryTitle.text = st.errorMessage.ifEmpty { st.museName } +
                if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) getString(R.string.standby_long_press_wifi) else ""
            standbyPrimaryCard.setOnClickListener {
                when (st.errorSeverity) {
                    ErrorSeverity.AUTH_REQUIRED -> EchoMuseRuntime.openSetupStep(2)
                    ErrorSeverity.NETWORK_WARNING -> EchoMuseRuntime.reconnectNow()
                    else -> EchoMuseRuntime.startVoiceCall()
                }
            }
            standbyPrimaryCard.setOnLongClickListener(null)
            if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) {
                standbyPrimaryCard.setOnLongClickListener {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    true
                }
            }
        }
    }

    private fun renderCall(st: EchoMuseUiState) {
        // The scenery stays where the standby screen left it.
        callScenery.translationX = standbyScenery.translationX
        callName.text = st.museName
        callMode.text = when {
            !st.videoCallEnabled -> getString(R.string.call_mode_voice)
            st.liveVideoActive -> getString(R.string.call_mode_video_live)
            else -> getString(R.string.call_mode_video)
        }
        val countdown = st.callPhase == CallPhase.LISTENING && st.hangupSeconds > 0
        callHeaderText.setTextColor(if (countdown) 0xFFFFD38A.toInt() else mint)
        callHeaderText.text = when (st.callPhase) {
            CallPhase.CONNECTING -> getString(R.string.call_phase_connecting)
            CallPhase.WAKING_VM -> getString(R.string.call_phase_waking)
            CallPhase.LISTENING -> if (countdown) getString(R.string.call_phase_countdown, st.hangupSeconds) else getString(R.string.call_phase_listening)
            CallPhase.THINKING -> getString(R.string.call_phase_thinking)
            CallPhase.SPEAKING -> getString(R.string.call_phase_speaking, st.museName)
            CallPhase.IDLE -> ""
        }
        // TextureView only creates its surface while VISIBLE, so a cover hides it until live video starts.
        val live = st.videoCallEnabled && st.liveVideoActive
        callLiveVideoView.visibility = if (st.videoCallEnabled) View.VISIBLE else View.GONE
        callLiveVideoCover.visibility = if (live) View.GONE else View.VISIBLE
        if (live && st.liveVideoWidth > 0 && st.liveVideoHeight > 0 &&
            (st.liveVideoWidth != lastLiveVideoW || st.liveVideoHeight != lastLiveVideoH)) {
            lastLiveVideoW = st.liveVideoWidth
            lastLiveVideoH = st.liveVideoHeight
            applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
        }
        val assets = st.avatarAssets
        val clip = if (st.videoCallEnabled) null else when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip
            CallPhase.THINKING -> assets.workingClip
            else -> assets.idleClip
        }
        showClip(callAvatarVideo, clip, assets)
        val still = !live && loadedStillBitmap != null
        if (still) callAvatarImage.setImageBitmap(loadedStillBitmap)
        callAvatarImage.visibility = if (still) View.VISIBLE else View.GONE
        val visualize = !live && !still && clip == null
        stageVisualizer.visibility = if (visualize) View.VISIBLE else View.GONE
        if (visualize) stageVisualizer.updateState(st.callPhase, st.micRms)
        val transcript = st.transcriptText.ifBlank {
            if (st.callPhase == CallPhase.LISTENING) getString(R.string.call_prompt_speak) else ""
        }
        if (transcript != lastRenderedTranscript) {
            lastRenderedTranscript = transcript
            captionTextView.text = transcript
            if (!userScrolledUp) captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
        bargeInBtn.visibility = if (st.callPhase == CallPhase.SPEAKING) View.VISIBLE else View.GONE
    }

    private fun renderSetup(st: EchoMuseUiState) {
        val step = st.effectiveSetupStep
        setupCloseBtn.visibility = if (st.hasSdkToken && st.isPaired) View.VISIBLE else View.GONE

        setupPrimaryBtn.background = roundedBg(if (step == 2 && st.pairingWindowOpen) 0xFFF59E0B.toInt() else mint, 30f)
        when (step) {
            1 -> {
                setupStepHeader.text = getString(R.string.setup_step1_header)
                setupTitle.text = getString(R.string.setup_step1_title)
                setupStatus.text = if (st.hasSdkToken) {
                    getString(R.string.setup_step1_registered, st.sdkTokenMasked, st.sdkTokenFingerprint)
                } else {
                    getString(R.string.setup_step1_prompt)
                }
                if (st.hasSdkToken) {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_next)
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    setupSecondaryBtn.visibility = View.VISIBLE
                    setupSecondaryBtn.text = getString(R.string.settings_action_change)
                    setupSecondaryBtn.setOnClickListener { showTokenInputDialog() }
                } else {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_enter_on_screen)
                    setupPrimaryBtn.setOnClickListener { showTokenInputDialog() }
                    setupSecondaryBtn.visibility = View.GONE
                }

                setupHelpTitle.text = getString(R.string.setup_step1_help_title)
                setupHelp.text = getString(R.string.setup_step1_help_body)
            }
            2 -> {
                setupStepHeader.text = getString(R.string.setup_step2_header)
                setupTitle.text = "${st.bleName}"
                if (st.pairingWindowOpen) {
                    val mm = st.pairingRemainingSec / 60
                    val ss = st.pairingRemainingSec % 60
                    setupStatus.text = getString(R.string.setup_step2_open_status, mm, ss, st.pairingStatusText)
                    setupPrimaryBtn.text = getString(R.string.setup_step2_stop)

                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.stopBlePairing() }
                } else {
                    setupStatus.text = st.pairingStatusText.ifEmpty {
                        if (st.needsPairingRepair) getString(R.string.setup_step2_repair_notice)
                        else getString(R.string.setup_step2_idle_notice)
                    }
                    setupPrimaryBtn.text = getString(
                        if (st.isPaired || st.needsPairingRepair) R.string.setup_step2_start_repair else R.string.setup_step2_start,
                    )
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.startBlePairing(force = st.isPaired) }
                }
                setupSecondaryBtn.visibility = View.VISIBLE
                setupSecondaryBtn.text = getString(R.string.setup_step2_back_token)
                setupSecondaryBtn.setOnClickListener {
                    EchoMuseRuntime.stopBlePairing()
                    EchoMuseRuntime.openSetupStep(1)
                }

                setupHelpTitle.text = getString(R.string.setup_step2_help_title)
                setupHelp.text = getString(R.string.setup_step2_help_body)
            }
            else -> {
                setupStepHeader.text = getString(R.string.setup_step3_header)
                setupTitle.text = getString(R.string.setup_step3_title, st.museName)
                setupStatus.text = getString(R.string.setup_step3_status, st.nodeId, st.linkStatusText)
                setupPrimaryBtn.text = getString(R.string.setup_step3_start)

                setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                setupSecondaryBtn.visibility = View.GONE

                setupHelpTitle.text = getString(R.string.setup_step3_help_title)
                setupHelp.text = getString(R.string.setup_step3_help_body)
            }
        }
    }

    private fun TextView.selectOption(selected: Boolean) {
        if (tag == selected) return
        tag = selected
        isSelected = selected
        setTextColor(if (selected) ink else Color.WHITE)
        background = if (selected) roundedBg(mint, 24f) else settingsButtonBackground()
    }

    private fun formatThreshold(value: Int) = String.format(Locale.ROOT, "%.2f", value / 100f)

    private fun renderSettings(st: EchoMuseUiState) {
        settingsList.visibility = if (st.wakeTuning) View.GONE else View.VISIBLE
        if (st.wakeTuning) {
            tuning.render(st)
            return
        }
        tuning.visibility = View.GONE
        val selectedChat = st.chats?.selected
        chatButton.text = when (selectedChat) {
            null -> getString(R.string.settings_chat_load_error)
            ChatTargets.MAIN -> getString(R.string.chat_main) + "  ▾"
            else -> selectedChat + "  ▾"
        }
        chatButton.isEnabled = st.isPaired && st.chats != null
        wakeSwitch.isChecked = st.wakeWordEnabled
        sensitivityRow.isEnabled = st.wakeWordEnabled
        sensitivityRow.alpha = if (st.wakeWordEnabled) 1f else 0.45f
        sensitivityValue.text = presets[st.wakeThreshold]?.let { getString(it) }
            ?: getString(R.string.settings_sensitivity_custom, formatThreshold(st.wakeThreshold))
        val background = st.standbyBackground
        val backgroundName = background.trimEnd('/').substringAfterLast('/')
        backgroundValue.text = when {
            background.isEmpty() -> getString(R.string.background_default)
            background.endsWith("/") -> getString(R.string.background_rotating, backgroundName)
            else -> backgroundName
        } + "  ▾"
        modeButtons.forEachIndexed { i, button -> button.selectOption((i == 1) == st.videoCallEnabled) }
        tokenStatus.text = if (st.hasSdkToken) getString(R.string.settings_token_registered) else getString(R.string.settings_token_unregistered)
        pairStatus.text = st.bleName + " • " + if (st.isPaired) st.linkStatusText else getString(R.string.settings_pair_disconnected)
    }

    private fun stillCacheKey(assets: AvatarAssets): String? {
        val file = assets.stillFile?.takeIf { it.isFile } ?: return null
        return "${assets.ownerKey}|${file.absolutePath}|${assets.revision}|${assets.stillVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun ensureStillBitmapLoaded(assets: AvatarAssets) {
        val key = stillCacheKey(assets)
        if (key == loadedStillKey) return
        loadedStillKey = key
        val path = assets.stillFile?.takeIf { it.isFile }?.absolutePath
        loadedStillBitmap = if (path != null) {
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private fun avatarVideo() = TextureView(this).apply {
        visibility = View.GONE
        isOpaque = false
        val view = this
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (resumed && view.isShown) renderState(EchoMuseRuntime.state.value)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                if (view === clipTarget) clipPlayer?.let { applyAspectFitMatrix(view, it.videoWidth, it.videoHeight) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (view === clipTarget) releaseClip()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun showClip(view: TextureView, file: File?, assets: AvatarAssets) {
        view.visibility = if (file == null) View.GONE else View.VISIBLE
        if (view === clipTarget && playingClip == file && playingAssets == assets) return
        releaseClip()
        if (!resumed || file == null) return
        val texture = view.surfaceTexture ?: return
        val player = MediaPlayer()
        clipPlayer = player
        clipTarget = view
        playingClip = file
        playingAssets = assets
        try {
            player.setDataSource(file.absolutePath)
            val surface = Surface(texture)
            try {
                player.setSurface(surface)
            } finally {
                surface.release()
            }
            player.setVolume(0f, 0f)
            player.isLooping = true
            player.setOnVideoSizeChangedListener { mp, w, h ->
                if (mp === clipPlayer) applyAspectFitMatrix(view, w, h)
            }
            player.setOnPreparedListener { if (it === clipPlayer) it.start() }
            player.setOnErrorListener { mp, _, _ ->
                if (mp === clipPlayer) releaseClip()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            releaseClip()
        }
    }

    private fun releaseClip() {
        val player = clipPlayer
        clipPlayer = null
        clipTarget = null
        playingClip = null
        playingAssets = null
        player?.release()
    }

    private fun applyAspectFitMatrix(view: TextureView, videoW: Int, videoH: Int) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val m = Matrix()
        m.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
        view.setTransform(m)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
