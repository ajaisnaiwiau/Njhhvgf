package com.coldclipador

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

class MainActivity : Activity() {

    private var secs = 15

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply { text = "Cold Clipador"; textSize = 28f })
        root.addView(TextView(this).apply {
            text = "Escolha a duração e toque em Iniciar. Depois, toque no botão flutuante para salvar os últimos segundos."
            setPadding(0, pad / 2, 0, pad)
        })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(15, 30, 60).forEach { s ->
            group.addView(RadioButton(this).apply { id = s; text = "$s s"; isChecked = (s == 15) })
        }
        group.setOnCheckedChangeListener { _, id -> secs = id }
        root.addView(group)
        root.addView(Button(this).apply { text = "Iniciar"; setOnClickListener { start() } })
        root.addView(Button(this).apply {
            text = "Parar"
            setOnClickListener { stopService(Intent(this@MainActivity, RecorderService::class.java)) }
        })
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Permita \"Sobrepor a outros apps\" e volte aqui", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 1)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, RecorderService::class.java)
                .putExtra("code", resultCode)
                .putExtra("secs", secs)
                .putExtra("data", data)
            startForegroundService(i)
            finish()
        }
    }
}

class RecorderService : Service() {

    private class Frame(val data: ByteArray, val pts: Long, val flags: Int)

    private val frames = ArrayDeque<Frame>()
    @Volatile private var clipUs = 15_000_000L
    @Volatile private var running = false
    @Volatile private var outFormat: MediaFormat? = null
    private var projection: MediaProjection? = null
    private var encoder: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private var worker: Thread? = null
    private var button: View? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java)
        else intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        clipUs = (intent?.getIntExtra("secs", 15) ?: 15) * 1_000_000L

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("clip", "Gravação", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = Notification.Builder(this, "clip")
            .setSmallIcon(R.drawable.logo)
            .setContentTitle("Cold Clipador gravando")
            .setContentText("Toque no botão flutuante para salvar os últimos ${clipUs / 1_000_000} s")
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        startCapture(code, data)
        addButton()
        return START_NOT_STICKY
    }

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)

        val dm = resources.displayMetrics
        val scale = min(1f, 720f / min(dm.widthPixels, dm.heightPixels))
        val w = (dm.widthPixels * scale).toInt() and 1.inv()
        val h = (dm.heightPixels * scale).toInt() and 1.inv()

        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000)
        }
        val enc = MediaCodec.createEncoderByType("video/avc")
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = enc.createInputSurface()
        enc.start()
        encoder = enc

        display = p.createVirtualDisplay(
            "ColdClipador", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )
        running = true
        worker = Thread { drain(enc) }.also { it.start() }
    }

    private fun drain(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = enc.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = enc.outputFormat
                    idx >= 0 -> {
                        val buf = enc.getOutputBuffer(idx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (buf != null && info.size > 0 && !isConfig) {
                            val bytes = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(bytes)
                            val f = Frame(bytes, info.presentationTimeUs, info.flags)
                            synchronized(frames) {
                                frames.addLast(f)
                                while (frames.first().pts < f.pts - (clipUs + 3_000_000L)) frames.removeFirst()
                            }
                        }
                        enc.releaseOutputBuffer(idx, false)
                    }
                }
            }
        } catch (_: Exception) { }
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    private fun saveClip() {
        val fmt = outFormat
        val snap = synchronized(frames) { frames.toList() }
        if (fmt == null || snap.isEmpty()) { toast("Buffer ainda vazio"); return }

        val target = snap.last().pts - clipUs
        var start = snap.indexOfLast { it.pts <= target && (it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }
        if (start < 0) start = snap.indexOfFirst { (it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }
        if (start < 0) { toast("Buffer ainda vazio"); return }

        Thread {
            try {
                val name = "clip_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ColdClipador")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    val track = mux.addTrack(fmt)
                    mux.start()
                    val base = snap[start].pts
                    val bi = MediaCodec.BufferInfo()
                    for (i in start until snap.size) {
                        val f = snap[i]
                        bi.set(0, f.data.size, f.pts - base, f.flags)
                        mux.writeSampleData(track, ByteBuffer.wrap(f.data), bi)
                    }
                    mux.stop()
                    mux.release()
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                toast("Clipe salvo em Movies/ColdClipador")
            } catch (e: Exception) {
                toast("Erro ao salvar: ${e.message}")
            }
        }.start()
    }

    private fun addButton() {
        val wm = getSystemService(WindowManager::class.java)
        val size = (64 * resources.displayMetrics.density).toInt()
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.logo)
            alpha = 0.9f
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 0; y = 300 }

        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        iv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt(); val dy = (e.rawY - ty).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    if (moved) { lp.x = sx + dx; lp.y = sy + dy; wm.updateViewLayout(v, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!moved) saveClip(); true }
                else -> false
            }
        }
        wm.addView(iv, lp)
        button = iv
    }

    override fun onDestroy() {
        running = false
        try { worker?.join(1000) } catch (_: Exception) { }
        try { display?.release() } catch (_: Exception) { }
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) { }
        try { projection?.stop() } catch (_: Exception) { }
        button?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) { } }
        super.onDestroy()
    }
}
