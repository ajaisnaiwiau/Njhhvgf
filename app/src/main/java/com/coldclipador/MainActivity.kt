package com.coldclipador

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private var secs = 15
    private lateinit var micBox: CheckBox
    private lateinit var landBox: CheckBox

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

        micBox = CheckBox(this).apply { text = "Gravar microfone (minha voz)"; isChecked = true }
        landBox = CheckBox(this).apply { text = "Gravar deitado (jogos)"; isChecked = true }
        root.addView(micBox)
        root.addView(landBox)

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
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) askCapture()   // se negou o áudio, grava só o vídeo
    }

    private fun askCapture() {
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
                .putExtra("mic", micBox.isChecked)
                .putExtra("land", landBox.isChecked)
                .putExtra("data", data)
            startForegroundService(i)
            finish()
        }
    }
}

class RecorderService : Service() {

    private class Sample(val pts: Long, val flags: Int, val data: ByteArray)
    private class Snap(val v: List<Sample>, val a: List<Sample>, val vf: MediaFormat?, val af: MediaFormat?)

    companion object {
        const val VIDEO_SHORT = 480          // lado curto do vídeo (480 = leve; 720 = mais nítido)
        const val VIDEO_BITRATE = 2_500_000
        const val VIDEO_FPS = 30
        const val AUDIO_RATE = 44100
        const val AUDIO_BITRATE = 96_000
    }

    private val lock = Any()
    private val video = ArrayDeque<Sample>()
    private val audio = ArrayDeque<Sample>()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    @Volatile private var running = false
    @Volatile private var clipUs = 15_000_000L
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var display: VirtualDisplay? = null
    private var overlay: View? = null
    private val ui = Handler(Looper.getMainLooper())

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
        val wantMic = intent?.getBooleanExtra("mic", true) ?: true
        val landscape = intent?.getBooleanExtra("land", true) ?: true
        val hasAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("clip", "Gravação", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = Notification.Builder(this, "clip")
            .setSmallIcon(R.drawable.logo)
            .setContentTitle("Cold Clipador gravando")
            .setContentText("Toque no botão flutuante para salvar os últimos ${clipUs / 1_000_000} s")
            .build()
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (hasAudio && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(1, n, type)

        try {
            startCapture(code, data, hasAudio, wantMic && hasAudio, landscape)
            addButton()
        } catch (e: Exception) {
            toast("Não foi possível iniciar: ${e.message}")
            shutdown()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun toast(msg: String) = ui.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }

    private fun startCapture(code: Int, data: Intent, audioOn: Boolean, wantMic: Boolean, landscape: Boolean) {
        synchronized(lock) { video.clear(); audio.clear(); videoFormat = null; audioFormat = null }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        projection = p
        val cb = object : MediaProjection.Callback() {
            override fun onStop() { ui.post { toast("Captura encerrada"); shutdown(); stopSelf() } }
        }
        callback = cb
        p.registerCallback(cb, ui)

        val dm = resources.displayMetrics
        val shortPx = min(dm.widthPixels, dm.heightPixels)
        val longPx = max(dm.widthPixels, dm.heightPixels)
        val vLong = (longPx * VIDEO_SHORT.toFloat() / shortPx).toInt() / 16 * 16
        val w = if (landscape) vLong else VIDEO_SHORT
        val h = if (landscape) VIDEO_SHORT else vLong

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val cbr = try {
            enc.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        } catch (e: Exception) { false }
        if (cbr) fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = enc.createInputSurface()
        enc.start()

        display = p.createVirtualDisplay(
            "ColdClipador", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )
        running = true

        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            drainVideo(enc, surface)
        }.start()
        if (audioOn) Thread { audioLoop(p, wantMic) }.start()
    }

    private fun drainVideo(enc: MediaCodec, surface: android.view.Surface) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = enc.dequeueOutputBuffer(info, 100_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) { videoFormat = enc.outputFormat }
                } else if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && info.size > 0 && !isConfig) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(bytes)
                        addSample(video, Sample(info.presentationTimeUs, info.flags, bytes))
                    }
                    enc.releaseOutputBuffer(idx, false)
                }
            }
        } catch (e: Exception) {
            if (running) { toast("Erro na gravação: ${e.message}"); ui.post { shutdown(); stopSelf() } }
        } finally {
            try { enc.stop(); enc.release() } catch (e: Exception) { }
            try { surface.release() } catch (e: Exception) { }
        }
    }

    private fun addSample(q: ArrayDeque<Sample>, s: Sample) {
        synchronized(lock) {
            q.addLast(s)
            val cutoff = s.pts - clipUs - 4_000_000L
            while (q.isNotEmpty() && q.first().pts < cutoff) q.removeFirst()
        }
    }

    private fun buildMic(): AudioRecord? = try {
        val mono = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AUDIO_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val min = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(mono)
            .setBufferSizeInBytes(min * 2)
            .build()
        if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
    } catch (e: Exception) { null }

    // Áudio interno do celular + microfone, misturados e codificados em AAC.
    private fun audioLoop(proj: MediaProjection, wantMic: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var sys: AudioRecord? = null
        var mic: AudioRecord? = null
        var aenc: MediaCodec? = null
        try {
            val stereo = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val s = AudioRecord.Builder()
                .setAudioFormat(stereo)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            sys = s
            val m: AudioRecord? = if (wantMic) buildMic() else null
            mic = m
            if (wantMic && m == null) toast("Microfone indisponível. Gravando só o áudio interno.")

            val afmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(afmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            aenc = enc

            s.startRecording()
            m?.startRecording()

            val chunk = 2048
            val sBuf = ShortArray(chunk)
            val mBuf = ShortArray(chunk / 2)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            var base = -1L

            while (running) {
                val n = s.read(sBuf, 0, chunk)
                if (n < 0) { toast("O áudio interno parou"); break }
                if (n == 0) continue
                val fc = n / 2

                if (m != null) {
                    val got = m.read(mBuf, 0, fc)
                    for (k in 0 until max(got, 0)) {
                        val l = (sBuf[2 * k] + mBuf[k]).coerceIn(-32768, 32767)
                        val r = (sBuf[2 * k + 1] + mBuf[k]).coerceIn(-32768, 32767)
                        sBuf[2 * k] = l.toShort()
                        sBuf[2 * k + 1] = r.toShort()
                    }
                }

                if (base < 0) base = System.nanoTime() / 1000 - fc * 1_000_000L / AUDIO_RATE
                val pts = base + frames * 1_000_000L / AUDIO_RATE
                frames += fc

                val ii = enc.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    val ib = enc.getInputBuffer(ii)!!
                    ib.clear()
                    ib.order(ByteOrder.nativeOrder())
                    ib.asShortBuffer().put(sBuf, 0, n)
                    enc.queueInputBuffer(ii, 0, n * 2, pts, 0)
                }

                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { audioFormat = enc.outputFormat }
                    } else if (o >= 0) {
                        val ob = enc.getOutputBuffer(o)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (ob != null && info.size > 0 && !isConfig) {
                            val bytes = ByteArray(info.size)
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            ob.get(bytes)
                            addSample(audio, Sample(info.presentationTimeUs, info.flags, bytes))
                        }
                        enc.releaseOutputBuffer(o, false)
                    } else break
                }
            }
        } catch (e: Exception) {
            toast("Sem áudio: ${e.message}")
        } finally {
            try { sys?.stop(); sys?.release() } catch (e: Exception) { }
            try { mic?.stop(); mic?.release() } catch (e: Exception) { }
            try { aenc?.stop(); aenc?.release() } catch (e: Exception) { }
        }
    }

    private fun saveClip() {
        if (!running) { toast("Comece a gravar primeiro."); return }
        val snap = synchronized(lock) { Snap(video.toList(), audio.toList(), videoFormat, audioFormat) }
        Thread { writeClip(snap) }.start()
    }

    private fun writeClip(s: Snap) {
        try {
            val vf = s.vf
            if (vf == null || s.v.isEmpty()) { toast("Buffer ainda vazio"); return }
            val key = MediaCodec.BUFFER_FLAG_KEY_FRAME
            val target = s.v.last().pts - clipUs
            var start = s.v.indexOfLast { it.pts <= target && (it.flags and key) != 0 }
            if (start < 0) start = s.v.indexOfFirst { (it.flags and key) != 0 }
            if (start < 0) { toast("Buffer ainda vazio"); return }
            val t0 = s.v[start].pts
            val vs = s.v.subList(start, s.v.size)
            val af = s.af
            val aList = if (af != null) s.a.filter { it.pts >= t0 } else emptyList()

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
                val vt = mux.addTrack(vf)
                val at = if (af != null && aList.isNotEmpty()) mux.addTrack(af) else -1
                mux.start()
                val bi = MediaCodec.BufferInfo()
                var i = 0
                var j = 0
                val al = if (at >= 0) aList else emptyList()
                while (i < vs.size || j < al.size) {
                    val takeVideo = j >= al.size || (i < vs.size && vs[i].pts <= al[j].pts)
                    val smp = if (takeVideo) vs[i++] else al[j++]
                    bi.set(0, smp.data.size, max(0L, smp.pts - t0), smp.flags)
