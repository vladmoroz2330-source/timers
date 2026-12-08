package com.example.gametimer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class GameTimerService : Service() {

    companion object {
        @Volatile var running = false
        private const val CHANNEL = "timer"
        private const val EVENT_ACTIVITY_DESTROYED = 24 // игра закрыта (в т.ч. смахнута из недавних)
        private const val RESUME_WINDOW_MS = 5 * 60_000L // вернулся в игру за 5 мин — таймер продолжается
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var overlay: TextView? = null

    private var current: String? = null
    private var lastQuery = 0L
    private var sessionMs = 0L
    private var tickAt = 0L
    private var leftAt = 0L
    private var counting = false
    private var startTime = 0L
    private var closePkg: String? = null
    private var closeAt = 0L

    private val loop = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Таймер игры", NotificationManager.IMPORTANCE_LOW)
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Таймер игры работает")
            .setContentText("Покажу время, когда ты зайдёшь в игру")
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, 1, n,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )

        running = true
        startTime = System.currentTimeMillis()
        // Просматриваем события за последний час, чтобы понять, какая игра уже открыта
        lastQuery = System.currentTimeMillis() - 60 * 60_000L
        handler.post(loop)
    }

    override fun onDestroy() {
        handler.removeCallbacks(loop)
        hideOverlay()
        running = false
        super.onDestroy()
    }

    // ---------- Логика ----------

    private fun tick() {
        val now = System.currentTimeMillis()
        pollForeground(now)

        // Игра закрыта и не вернулась на экран в течение 3 секунд
        val cp = closePkg
        if (cp != null && now - closeAt > 3000 && current != cp) {
            closePkg = null
            onGameClosed()
        }
        val inGame = current?.let { isTarget(it) } == true

        if (inGame) {
            if (!counting) {
                if (now - leftAt > RESUME_WINDOW_MS) sessionMs = 0
                counting = true
                tickAt = now
                showOverlay()
            }
            val d = now - tickAt
            tickAt = now
            sessionMs += d
            Util.addToday(this, d)
            overlay?.text = Util.fmt(sessionMs)
            syncDot()
        } else if (counting) {
            counting = false
            leftAt = now
            hideOverlay()
        }
    }

    @Suppress("DEPRECATION")
    private fun pollForeground(now: Long) {
        val usm = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        val events = usm.queryEvents(lastQuery, now)
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val p = e.packageName
            if (p == packageName || p == "com.android.systemui") continue
            when (e.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    current = p
                    if (closePkg == p) closePkg = null
                }
                UsageEvents.Event.MOVE_TO_BACKGROUND -> if (current == p) current = null
                EVENT_ACTIVITY_DESTROYED ->
                    // старые события (до запуска таймера) игнорируем
                    if (e.timeStamp >= startTime && isTarget(p)) {
                        closePkg = p
                        closeAt = now
                    }
            }
        }
        lastQuery = now - 500
    }

    @Suppress("DEPRECATION")
    private fun isTarget(pkg: String): Boolean {
        val sp = Prefs.sp(this)
        if (sp.getString("mode", "all") == "one") return pkg == sp.getString("pkg", "")
        if (pkg in Util.PUBG) return true
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            ai.category == ApplicationInfo.CATEGORY_GAME ||
                (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        } catch (e: Exception) {
            false
        }
    }

    private fun onGameClosed() {
        counting = false
        sessionMs = 0
        leftAt = 0
        hideOverlay()
        if (Prefs.sp(this).getBoolean("auto_off", true)) stopSelf()
    }

    // ---------- Плавающий таймер ----------

    private fun showOverlay() {
        if (overlay != null || !Settings.canDrawOverlays(this)) return

        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(24, 10, 24, 10)
            background = GradientDrawable().apply {
                setColor(0xAA000000.toInt())
                cornerRadius = 40f
            }
            text = Util.fmt(sessionMs)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 40
        }

        // Таймер можно перетаскивать пальцем
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        tv.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { sx = params.x; sy = params.y; tx = ev.rawX; ty = ev.rawY }
                MotionEvent.ACTION_MOVE -> {
                    params.x = sx + (ev.rawX - tx).toInt()
                    params.y = sy + (ev.rawY - ty).toInt()
                    wm.updateViewLayout(tv, params)
                }
            }
            true
        }

        wm.addView(tv, params)
        overlay = tv
    }

    private fun hideOverlay() {
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        overlay = null
        hideDot()
    }

    // ---------- Точка-прицел по центру ----------

    private var dot: View? = null
    private var dotKey = ""

    private fun syncDot() {
        val sp = Prefs.sp(this)
        val on = sp.getBoolean("dot_on", false)
        val size = sp.getInt("dot_size", 4)
        val color = sp.getInt("dot_color", 0xFFFF0000.toInt())
        val key = "$on/$size/$color"
        if (key == dotKey) return
        hideDot()
        dotKey = key
        if (!on || !Settings.canDrawOverlays(this)) return

        val px = (size * resources.displayMetrics.density).toInt().coerceAtLeast(2)
        val v = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }
        val params = WindowManager.LayoutParams(
            px, px,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        wm.addView(v, params)
        dot = v
    }

    private fun hideDot() {
        dot?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        dot = null
        dotKey = ""
    }
}
