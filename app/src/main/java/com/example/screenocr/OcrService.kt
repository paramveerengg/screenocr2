package com.example.screenocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.util.concurrent.Executors

class OcrService : Service() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vDisplay: VirtualDisplay? = null
    private var screenW = 0
    private var screenH = 0
    private var screenDpi = 0

    private var floatingButton: TextView? = null
    private var panel: View? = null
    private var resultText: TextView? = null

    private var tess: TessBaseAPI? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data")
        }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)

        setupCapture()
        showFloatingButton()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("ocr", "Screen OCR", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, OcrService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = Notification.Builder(this, "ocr")
            .setContentTitle("Screen OCR is running")
            .setContentText("Tap this notification to stop")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(stopIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun setupCapture() {
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        screenDpi = dm.densityDpi

        reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        vDisplay = projection?.createVirtualDisplay(
            "ScreenOCR", screenW, screenH, screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        )
    }

    // ---------- Floating button ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, gravity: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }
    }

    private fun showFloatingButton() {
        val size = dp(56)
        val params = overlayParams(size, size, Gravity.TOP or Gravity.START).apply {
            x = dp(8)
            y = dp(240)
        }
        val btn = TextView(this).apply {
            text = "OCR"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE61565C0.toInt())
            }
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        btn.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = ev.rawX; touchY = ev.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    wm.updateViewLayout(btn, params)
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) captureAndRead()
                }
            }
            true
        }
        floatingButton = btn
        wm.addView(btn, params)
    }

    // ---------- Capture ----------

    private fun captureAndRead() {
        removePanel()
        floatingButton?.visibility = View.INVISIBLE
        handler.postDelayed({ grabFrame(0) }, 400)
    }

    private fun grabFrame(attempt: Int) {
        val img: Image? = try {
            reader?.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img == null) {
            if (attempt < 6) {
                handler.postDelayed({ grabFrame(attempt + 1) }, 250)
            } else {
                floatingButton?.visibility = View.VISIBLE
                Toast.makeText(this, "Could not capture the screen. Try again.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val bmp = imageToBitmap(img)
        img.close()
        floatingButton?.visibility = View.VISIBLE

        showPanel("Reading text...")
        executor.execute {
            val text = runOcr(bmp)
            handler.post { resultText?.text = text }
        }
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * img.width
        val full = Bitmap.createBitmap(
            img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888
        )
        full.copyPixelsFromBuffer(plane.buffer)
        return Bitmap.createBitmap(full, 0, 0, img.width, img.height)
    }

    // ---------- OCR ----------

    private fun ensureTessData() {
        val dir = File(filesDir, "tessdata")
        dir.mkdirs()
        for (name in listOf("eng", "hin", "pan")) {
            val f = File(dir, "$name.traineddata")
            if (!f.exists()) {
                assets.open("tessdata/$name.traineddata").use { input ->
                    f.outputStream().use { out -> input.copyTo(out) }
                }
            }
        }
    }

    // Runs on the background executor thread
    private fun runOcr(bmp: Bitmap): String {
        return try {
            if (tess == null) {
                ensureTessData()
                val api = TessBaseAPI()
                if (!api.init(filesDir.absolutePath, "eng+hin+pan")) {
                    api.recycle()
                    return "OCR engine failed to start."
                }
                tess = api
            }
            val api = tess!!
            api.setImage(bmp)
            val out = api.getUTF8Text()?.trim().orEmpty()
            if (out.isEmpty()) "No text found." else out
        } catch (e: Exception) {
            "OCR error: ${e.message}"
        }
    }

    // ---------- Result panel ----------

    private fun showPanel(initialText: String) {
        removePanel()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xFF999999.toInt())
            }
        }

        val tv = TextView(this).apply {
            text = initialText
            textSize = 16f
            setTextColor(Color.BLACK)
            setTextIsSelectable(true)
        }
        resultText = tv

        val scroll = ScrollView(this)
        scroll.addView(tv)
        box.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (screenH * 0.38).toInt()
        ))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val copy = Button(this).apply {
            text = "Copy"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ocr", resultText?.text ?: ""))
                Toast.makeText(this@OcrService, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        val close = Button(this).apply {
            text = "Close"
            setOnClickListener { removePanel() }
        }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(copy, lp)
        row.addView(close, LinearLayout.LayoutParams(lp))
        box.addView(row)

        val params = overlayParams(
            screenW - dp(24), WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { y = dp(24) }

        panel = box
        wm.addView(box, params)
    }

    private fun removePanel() {
        panel?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        panel = null
        resultText = null
    }

    // ---------- Cleanup ----------

    override fun onDestroy() {
        removePanel()
        floatingButton?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        floatingButton = null
        vDisplay?.release()
        reader?.close()
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        executor.execute {
            tess?.recycle()
            tess = null
        }
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.example.screenocr.STOP"
    }
}
