package com.arrowy.solver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.min

class SolverService : AccessibilityService() {
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var btn: Button? = null
    private var running = false
    private var gamePkg: String? = null
    private var prevCount = -1

    // Ek round mein max kitne arrows, har tap ke beech gap, aur round ke baad ruknaa
    private val maxBatch = 12
    private val tapGapMs = 120L
    private val settleMs = 350L
    private var noProg = 0
    private var idleSince = 0L
    private var idleTicks = 0
    private var levels = 0
    private var grabFails = 0

    private val closeRe = Regex(
        "(?i)(^|[^a-z])(close|close ad|skip|skip ad|dismiss|no thanks|retry|continue|resume|done)([^a-z]|$)|^\\s*(x|ok|okay|\u2715|\u2716|\u00d7|\u2573)\\s*$"
    )

    override fun onServiceConnected() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val b = Button(this)
        b.text = "\u25b6 START"
        b.setOnClickListener { if (running) stop("Tumne rok diya") else start() }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.y = 40
        wm.addView(b, lp)
        btn = b
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun toast(t: String) = ui.post { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    private fun start() {
        gamePkg = rootInActiveWindow?.packageName?.toString()
        running = true
        prevCount = -1
        noProg = 0
        idleSince = 0L
        idleTicks = 0
        levels = 0
        grabFails = 0
        Solver.unlock()
        btn?.text = "\u25a0 STOP"
        ui.postDelayed({ cycle() }, 700)
    }

    private fun stop(why: String) {
        running = false
        btn?.text = "\u25b6 START"
        toast("Ruk gaya: $why")
    }

    private fun cycle() {
        if (!running) return
        worker.execute {
            val bmp = Capture.grab()
            if (bmp == null) {
                ui.post {
                    grabFails++
                    if (grabFails >= 10) stop("Screen capture ON nahi hai. Arrowy Solver app kholkar 'Screen capture shuru karo' dabao")
                    else afterTap(800)
                }
            } else {
                grabFails = 0
                process(bmp)
            }
        }
    }

    private fun process(bmp: Bitmap) {
        val sc = min(1.0, 720.0 / bmp.width)
        val w = (bmp.width * sc).toInt()
        val h = (bmp.height * sc).toInt()
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val res = Solver.analyze(px, w, h)
        val hasBoard = res != null && res.arrows.isNotEmpty() && res.arrows.none { it.bad } && res.bright
        val levelDone = !hasBoard && Solver.isLevelComplete(px, w, h)
        val retryDlg = !hasBoard && !levelDone && Solver.isRetryDialog(px, w, h)
        ui.post {
            if (!running) return@post
            when {
                hasBoard && res != null -> solveStep(res, sc)
                levelDone -> {
                    levels++
                    toast("Level complete! Agla level shuru ho raha hai ($levels)")
                    tapAt(bmp.width / 2f, bmp.height * 1222f / 1600f) { afterTap(1800) }
                    prevCount = -1
                    noProg = 0
                    idleSince = 0L
                    Solver.unlock()
                }
                retryDlg -> {
                    if (clickNode()) {
                        afterTap(1500)
                    } else {
                        tapAt(bmp.width / 2f, bmp.height * 980f / 1600f) { afterTap(1500) }
                    }
                }
                else -> handleOther(bmp)
            }
        }
    }

    private fun afterTap(delay: Long) { ui.postDelayed({ cycle() }, delay) }

    private fun solveStep(res: Res, sc: Double) {
        idleSince = 0L
        idleTicks = 0
        val total = res.arrows.size
        if (prevCount in 0..total) {
            noProg++
            if (noProg >= 15) { stop("Tap kaam nahi kar raha"); return }
            if (noProg >= 3) Solver.unlock()
        } else {
            noProg = 0
        }
        prevCount = total
        val list = Solver.order(res.arrows, res.nx, res.ny, maxBatch)
        if (list.isEmpty()) { Solver.unlock(); afterTap(600); return }
        val pts = list.map {
            val p = it.path[it.path.size / 2]
            floatArrayOf(((res.x0 + p[0] * res.s) / sc).toFloat(), ((res.y0 + p[1] * res.s) / sc).toFloat())
        }
        tapSeq(pts, 0)
    }

    /** Board nahi dikha: ad, dialog ya loading. Close/Skip dhundho, warna intezaar karo. */
    private fun handleOther(bmp: Bitmap) {
        val now = SystemClock.uptimeMillis()
        if (idleSince == 0L) { idleSince = now; idleTicks = 0 }
        idleTicks++
        val sec = (now - idleSince) / 1000
        if (sec > 300) { stop("5 minute se board nahi dikha, shayad atak gaya"); return }
        if (clickNode()) { afterTap(1500); return }
        val cur = rootInActiveWindow?.packageName?.toString()
        val away = gamePkg != null && cur != null && cur != gamePkg
        if (away && sec >= 6 && idleTicks % 4 == 0) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            afterTap(1500)
            return
        }
        if ((away || looksLikeAd()) && sec >= 8 && idleTicks % 3 == 0) {
            // Ad mein cross aam taur par upar ke kono mein hota hai: kabhi daayen, kabhi baayen
            val right = (idleTicks / 3) % 2 == 1
            val x = if (right) bmp.width - bmp.width * 0.09f else bmp.width * 0.09f
            tapAt(x, bmp.height * 0.065f) { afterTap(1200) }
            return
        }
        afterTap(1000)
    }

    private fun looksLikeAd(): Boolean {
        val root = rootInActiveWindow ?: return false
        val q = java.util.ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 400) {
            val n = q.removeFirst()
            seen++
            val cn = n.className?.toString() ?: ""
            val t = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).lowercase()
            if (cn.contains("WebView") || t.contains("advertisement") || t.contains("sponsored") || t.contains("install")) return true
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return false
    }

    /** Screen par "Close/Skip/OK/Retry" jaisa koi node mile to use dabata hai. */
    private fun clickNode(): Boolean {
        val root = rootInActiveWindow ?: return false
        val q = java.util.ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 500) {
            val n = q.removeFirst()
            seen++
            val t = (n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")
            if (t.isNotBlank() && t.length < 30 && n.isVisibleToUser && closeRe.containsMatchIn(t)) {
                var c: AccessibilityNodeInfo? = n
                while (c != null && !c.isClickable) c = c.parent
                if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) { tapAt(r.exactCenterX(), r.exactCenterY()) {}; return true }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return false
    }

    private fun tapAt(x: Float, y: Float, done: () -> Unit) {
        val path = Path()
        path.moveTo(x, y)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .build()
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { done() }
            override fun onCancelled(d: GestureDescription?) { done() }
        }, null)
    }

    private fun tapSeq(pts: List<FloatArray>, i: Int) {
        if (!running) return
        if (i >= pts.size) { afterTap(settleMs); return }
        tapAt(pts[i][0], pts[i][1]) { ui.postDelayed({ tapSeq(pts, i + 1) }, tapGapMs) }
    }
}

object Capture {
    private var latest: Image? = null

    @Synchronized
    fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        latest?.close()
        latest = img
    }

    @Synchronized
    fun clear() {
        latest?.close()
        latest = null
    }

    @Synchronized
    fun grab(): Bitmap? {
        val img = latest ?: return null
        return try {
            val p = img.planes[0]
            val buf = p.buffer
            buf.rewind()
            val rowPad = p.rowStride - p.pixelStride * img.width
            val wide = Bitmap.createBitmap(img.width + rowPad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            wide.copyPixelsFromBuffer(buf)
            Bitmap.createBitmap(wide, 0, 0, img.width, img.height)
        } catch (e: Exception) {
            null
        }
    }
}

class CaptureService : Service() {
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val nb: Notification.Builder
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("cap", "Screen capture", NotificationManager.IMPORTANCE_LOW))
            nb = Notification.Builder(this, "cap")
        } else {
            nb = Notification.Builder(this)
        }
        val n = nb.setContentTitle("Arrowy Solver")
            .setContentText("Screen capture chal raha hai")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }

        release()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        proj = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { release() }
        }, null)

        val dm = DisplayMetrics()
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val r = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ Capture.onImage(it) }, ui)
        reader = r
        vd = mp.createVirtualDisplay(
            "arrowy", dm.widthPixels, dm.heightPixels, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
        return START_NOT_STICKY
    }

    private val ui = Handler(Looper.getMainLooper())

    private fun release() {
        try { vd?.release() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { proj?.stop() } catch (e: Exception) {}
        vd = null; reader = null; proj = null
        Capture.clear()
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }
}
