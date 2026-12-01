package com.nex.fps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewConfiguration
import android.widget.Toast
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max

/**
 * Layanan latar depan: mengukur secara berkala dan menampilkan overlay hanya saat salah satu
 * aplikasi terpilih berada di layar.
 *
 * Posisi kiri/tengah/kanan atas: jendela tembus sentuhan (tidak mengganggu game).
 * Posisi Bebas: jendela menerima sentuhan supaya panel bisa digeser langsung dengan jari.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.nex.fps.action.STOP"
        private const val CHANNEL_ID = "nex_fps_overlay"
        private const val NOTIF_ID = 1001

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running

        const val EXTRA_BUBBLE = "com.nex.fps.extra.BUBBLE"

        /** bubble = true: mode bubble mengambang (hasil tekan-tahan tombol Mulai). */
        fun start(context: Context, bubble: Boolean = false) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, OverlayService::class.java).putExtra(EXTRA_BUBBLE, bubble)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var freeMode = false
    private lateinit var recorder: SessionRecorder
    private var view: OverlayView? = null
    private var shown = false
    private var lastKey = ""

    // status geser (posisi Bebas)
    private var currentLp: WindowManager.LayoutParams? = null
    private var lastScr = intArrayOf(0, 0)
    private var lastSize = intArrayOf(0, 0)
    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0

    // mode bubble (tekan-tahan tombol Mulai)
    private var bubbleMode = false
    @Volatile private var bubbleRecording = false
    @Volatile private var resetSampler = false
    private val recLock = Any()
    private var bubbleView: BubbleView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var bubbleMoved = false
    private var bubbleDownX = 0f
    private var bubbleDownY = 0f
    private var bubbleStartX = 0
    private var bubbleStartY = 0
    // Selama belum digeser, bubble selalu di tengah layar (portrait maupun landscape).
    // Setelah digeser, posisinya (piksel) tetap sama di kedua orientasi.
    private var bubbleUserMoved = false
    private var bubbleSavedX = 0
    private var bubbleSavedY = 0
    private var bubbleDragging = false

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        SessionStore.init(this)
        recorder = SessionRecorder(applicationContext)
        ShizukuHelper.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Overlay FPS", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        bubbleMode = intent?.getBooleanExtra(EXTRA_BUBBLE, false) == true
        bubbleRecording = false
        _running.value = true
        if (bubbleMode) showBubble()
        startLoop()
        return START_NOT_STICKY
    }

    private fun startLoop() {
        job?.cancel()
        var sampler = Sampler(applicationContext)
        job = scope.launch {
            while (isActive) {
                val loaded = prefs.load()
                if (bubbleMode && !bubbleRecording) {
                    // Mode bubble siaga: tidak mengukur, HUD tersembunyi.
                    withContext(Dispatchers.Main) { hide(); syncBubble() }
                    delay(300L)
                    continue
                }
                if (resetSampler) {
                    resetSampler = false
                    sampler = Sampler(applicationContext)
                }
                // Mode bubble: rekam selalu aktif selama bubble hijau.
                val cfg = if (bubbleMode) loaded.copy(record = true) else loaded
                val tick = try {
                    sampler.tick(cfg)
                } catch (e: Exception) {
                    Sampler.Tick(false, false, Snapshot())
                }
                try {
                    if (bubbleMode) {
                        synchronized(recLock) { if (bubbleRecording) recorder.onTick(cfg, tick) }
                    } else {
                        recorder.onTick(cfg, tick)
                    }
                } catch (e: Exception) {
                }
                withContext(Dispatchers.Main) {
                    if (bubbleMode && !bubbleRecording) hide() else render(cfg, tick)
                    syncBubble()
                }
                delay(if (tick.active) 1000L else 2000L)
            }
        }
    }

    private fun render(cfg: OverlayConfig, t: Sampler.Tick) {
        if (!t.active || !cfg.anyMetric) {
            hide()
            return
        }
        val v = view ?: createView()
        v.configure(cfg.showFps, cfg.showCpu, cfg.showGpu, cfg.showRam, cfg.style, cfg.showPwr, cfg.showTemp, cfg.showBat, cfg.showGraph)

        v.update(t.data)
        val scr = screenSize()
        freeMode = cfg.position == OverlayConfig.POS_FREE
        v.limitWidth(scr[0] - dp(8f) * 2)
        val size = measured(v)
        lastSize = size
        lastScr = scr
        val key = "${cfg.style}|${cfg.position}|${cfg.freeX}|${cfg.freeY}|${scr[0]}x${scr[1]}|${size[0]}x${size[1]}"
        if (!shown) {
            val lp = params(cfg, size[0], size[1], scr)
            try {
                wm.addView(v, lp)
                currentLp = lp
                shown = true
                lastKey = key
            } catch (e: Exception) {
                shown = false
            }
        } else if (key != lastKey && !dragging) {
            val lp = params(cfg, size[0], size[1], scr)
            try {
                wm.updateViewLayout(v, lp)
                currentLp = lp
                lastKey = key
            } catch (e: Exception) {
            }
        }
    }

    // ---- bubble mengambang ---------------------------------------------------

    private fun showBubble() {
        if (bubbleView != null) return
        val v = BubbleView(this)
        val size = dp(BubbleView.SIZE_DP)
        val scr = screenSize()
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = max(0, scr[0] - size) / 2   // awal: tepat di tengah layar
        lp.y = max(0, scr[1] - size) / 2
        lp.alpha = 0.75f               // hanya bubble yang agak transparan
        lp.title = "NexFpsBubble"
        v.setOnTouchListener { _, e -> onBubbleTouch(e) }
        try {
            wm.addView(v, lp)
            bubbleView = v
            bubbleLp = lp
        } catch (e: Exception) {
            stopSelf()
        }
    }

    /** Tempatkan ulang bubble setelah layar berputar: tengah bila belum digeser, atau posisi yang sama. */
    private fun syncBubble() {
        val lp = bubbleLp ?: return
        val v = bubbleView ?: return
        if (bubbleDragging) return
        val scr = screenSize()
        val maxX = max(0, scr[0] - lp.width)
        val maxY = max(0, scr[1] - lp.height)
        // Sudah digeser: posisi persis sama (tanpa dihitung ulang dari ukuran layar).
        val nx = if (bubbleUserMoved) bubbleSavedX else maxX / 2
        val ny = if (bubbleUserMoved) bubbleSavedY else maxY / 2
        if (nx != lp.x || ny != lp.y) {
            lp.x = nx
            lp.y = ny
            try {
                wm.updateViewLayout(v, lp)
            } catch (e: Exception) {
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        bubbleView?.post { syncBubble() }
    }

    private fun removeBubble() {
        val v = bubbleView ?: return
        try {
            wm.removeViewImmediate(v)
        } catch (e: Exception) {
        }
        bubbleView = null
        bubbleLp = null
    }

    /** Geser bebas ke mana saja; sentuhan singkat tanpa bergeser dianggap klik. */
    private fun onBubbleTouch(e: MotionEvent): Boolean {
        val lp = bubbleLp ?: return false
        val v = bubbleView ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                bubbleDragging = true
                bubbleMoved = false
                bubbleDownX = e.rawX
                bubbleDownY = e.rawY
                val scr0 = screenSize()
                bubbleStartX = lp.x.coerceIn(0, max(0, scr0[0] - lp.width))
                bubbleStartY = lp.y.coerceIn(0, max(0, scr0[1] - lp.height))
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - bubbleDownX
                val dy = e.rawY - bubbleDownY
                if (!bubbleMoved && hypot(dx, dy) > ViewConfiguration.get(this).scaledTouchSlop) bubbleMoved = true
                if (bubbleMoved) {
                    val scr = screenSize()
                    lp.x = (bubbleStartX + dx).toInt().coerceIn(0, max(0, scr[0] - lp.width))
                    lp.y = (bubbleStartY + dy).toInt().coerceIn(0, max(0, scr[1] - lp.height))
                    try {
                        wm.updateViewLayout(v, lp)
                    } catch (ex: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                bubbleDragging = false
                if (bubbleMoved) {
                    bubbleUserMoved = true
                    bubbleSavedX = lp.x
                    bubbleSavedY = lp.y
                } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                    onBubbleClick()
                }
            }
        }
        return true
    }

    private fun onBubbleClick() {
        val b = bubbleView ?: return
        if (!bubbleRecording) {
            // Mode rekam di tab Riwayat harus aktif dulu; bila belum, bubble tetap merah.
            if (!prefs.load().record) {
                Toast.makeText(this, "Aktifkan rekam dulu di Riwayat", Toast.LENGTH_SHORT).show()
                return
            }
            // Mulai: hijau + ikon Play, mulai rekam, HUD muncul lewat loop.
            resetSampler = true
            bubbleRecording = true
            b.setRecording(true)
        } else {
            // Berhenti: merah polos, HUD hilang, rekam dihentikan dan disimpan.
            val before = SessionStore.items.value.firstOrNull()?.id
            synchronized(recLock) {
                bubbleRecording = false
                recorder.finish()
            }
            b.setRecording(false)
            hide()
            val saved = SessionStore.items.value.firstOrNull()?.id != before
            Toast.makeText(
                this,
                if (saved) "Riwayat telah tersimpan" else "Sesi terlalu singkat, tidak disimpan",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun createView(): OverlayView {
        val v = OverlayView(this)
        // Hanya menerima sentuhan saat posisi Bebas (jendela lain tembus sentuhan).
        v.setOnTouchListener { _, e -> onDragTouch(e) }
        view = v
        return v
    }

    /** Geser panel dengan jari; posisi disimpan sebagai pecahan layar saat jari diangkat. */
    private fun onDragTouch(e: MotionEvent): Boolean {
        if (!freeMode) return false   // posisi Kiri/Tengah/Kanan tidak bisa digeser
        val lp = currentLp ?: return false
        val v = view ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                downRawX = e.rawX
                downRawY = e.rawY
                startX = lp.x
                startY = lp.y
            }
            MotionEvent.ACTION_MOVE -> {
                val maxX = max(0, lastScr[0] - lastSize[0])
                val maxY = max(0, lastScr[1] - lastSize[1])
                lp.x = (startX + (e.rawX - downRawX)).toInt().coerceIn(0, maxX)
                lp.y = (startY + (e.rawY - downRawY)).toInt().coerceIn(0, maxY)
                try {
                    wm.updateViewLayout(v, lp)
                } catch (ex: Exception) {
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val rx = max(1, lastScr[0] - lastSize[0])
                val ry = max(1, lastScr[1] - lastSize[1])
                prefs.setFree(lp.x.toFloat() / rx, lp.y.toFloat() / ry)
            }
        }
        return true
    }

    private fun hide() {
        val v = view
        if (shown && v != null) {
            try {
                wm.removeViewImmediate(v)
            } catch (e: Exception) {
            }
            shown = false
            dragging = false
        }
    }

    private fun measured(v: OverlayView): IntArray {
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        v.measure(spec, spec)
        return intArrayOf(v.measuredWidth, v.measuredHeight)
    }

    private fun screenSize(): IntArray {
        val b = wm.currentWindowMetrics.bounds
        return intArrayOf(b.width(), b.height())
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun params(cfg: OverlayConfig, vw: Int, vh: Int, scr: IntArray): WindowManager.LayoutParams {
        val free = cfg.position == OverlayConfig.POS_FREE
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        // Landscape: koordinat layar penuh (termasuk area poni) agar posisi Tengah benar-benar di tengah layar.
        val land = scr[0] > scr[1]
        // Android 12+ membatasi opasitas jendela overlay yang NOT_TOUCHABLE hingga 0,8 (warna jadi pucat).
        // Gaya bar memakai jendela biasa (seperti mode Bebas) agar alpha 1,0 berlaku di semua posisi;
        // area bar menerima sentuhan, bagian layar lainnya tetap diteruskan ke game.
        val bar = cfg.style == OverlayConfig.STYLE_BAR
        val noTouch = if (bar) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val flags = if (free) {
            base or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN   // dapat disentuh, koordinat layar penuh
        } else if (land) {
            base or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or noTouch
        } else {
            base or noTouch      // tembus sentuhan (kecuali gaya bar)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        if (free || land) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val topY = if (cfg.style == OverlayConfig.STYLE_BAR) 0 else dp(6f)
        if (!free && land) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = when (cfg.position) {
                OverlayConfig.POS_CENTER -> max(0, (scr[0] - vw) / 2)
                OverlayConfig.POS_RIGHT -> max(0, scr[0] - vw - dp(8f))
                else -> dp(8f)
            }
            lp.y = topY
            lp.alpha = if (cfg.style == OverlayConfig.STYLE_BAR) 1f else 0.8f
            lp.title = "NexFpsOverlay"
            return lp
        }
        when (cfg.position) {
            OverlayConfig.POS_FREE -> {
                lp.gravity = Gravity.TOP or Gravity.START
                lp.x = (cfg.freeX.coerceIn(0f, 1f) * max(0, scr[0] - vw)).toInt()
                lp.y = (cfg.freeY.coerceIn(0f, 1f) * max(0, scr[1] - vh)).toInt()
            }
            OverlayConfig.POS_CENTER -> {
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                lp.x = 0
                lp.y = if (cfg.style == OverlayConfig.STYLE_BAR) 0 else dp(6f)
            }
            OverlayConfig.POS_RIGHT -> {
                lp.gravity = Gravity.TOP or Gravity.END
                lp.x = dp(8f)
                lp.y = if (cfg.style == OverlayConfig.STYLE_BAR) 0 else dp(6f)
            }
            else -> {
                lp.gravity = Gravity.TOP or Gravity.START
                lp.x = dp(8f)
                lp.y = if (cfg.style == OverlayConfig.STYLE_BAR) 0 else dp(6f)
            }
        }
        // Android 12+: sentuhan hanya diteruskan ke aplikasi di bawah bila opasitas jendela <= 0.8.
        lp.alpha = if (cfg.style == OverlayConfig.STYLE_BAR) 1f else 0.8f
        lp.title = "NexFpsOverlay"
        return lp
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fps)
            .setContentTitle("Nex Fps Overlay aktif")
            .setContentText("Overlay muncul saat aplikasi terpilih dibuka")
            .setContentIntent(open)
            .addAction(0, "Hentikan", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        recorder.finish()
        hide()
        removeBubble()
        _running.value = false
        super.onDestroy()
    }
}
