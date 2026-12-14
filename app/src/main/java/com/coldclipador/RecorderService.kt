package com.coldclipador

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.coldclipador.START"
        const val ACTION_SAVE = "com.coldclipador.SAVE"
        const val ACTION_STOP = "com.coldclipador.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_SECONDS = "seconds"
        const val EXTRA_VERTICAL = "vertical"
        const val EXTRA_MIC = "mic"
        const val EXTRA_FLOAT = "float"

        @Volatile var running = false

        private const val TAG = "ColdClipador"
        private const val CHANNEL = "recorder"
        private const val NOTIF_ID = 1
        private const val AUDIO_RATE = 44100
    }

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var vEncoder: MediaCodec? = null
    private var aEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var vThread: Thread? = null
    private var aThread: Thread? = null
    private var buffer: ReplayBuffer? = null
    private var floatView: View? = null

    @Volatile private var active = false
    @Volatile private var saving = false
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_SAVE -> {
                saveClip()
                if (!running) stopSelf()
            }
            ACTION_STOP -> stopAll()
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ início

    private fun start(intent: Intent) {
        val mic = intent.getBooleanExtra(EXTRA_MIC, false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (mic && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

        // 1) O serviço em primeiro plano TEM que subir ANTES de pegar o MediaProjection (Android 14+).
        createChannel()
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)

        if (running) return

        try {
            val code = intent.getIntExtra(EXTRA_CODE, 0)
            val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
                ?: error("Sem dados de permissão de captura")
            val seconds = intent.getIntExtra(EXTRA_SECONDS, 15)
            val vertical = intent.getBooleanExtra(EXTRA_VERTICAL, false)

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(code, data)
            // 2) Android 14+: callback obrigatório antes de criar o VirtualDisplay.
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopAll() }
                }
            }, main)
            projection = proj

            val buf = ReplayBuffer(seconds * 1_000_000L)
            buffer = buf

            // Tamanho do vídeo: lado menor 720 (ou menos), múltiplos de 16, mantendo a proporção da tela.
            val dm = resources.displayMetrics
            val long0 = max(dm.widthPixels, dm.heightPixels)
            val short0 = min(dm.widthPixels, dm.heightPixels)
            val shortT = min(short0, 720) / 16 * 16
            val longT = (shortT.toLong() * long0 / short0).toInt() / 16 * 16
            val w = if (vertical) shortT else longT
            val h = if (vertical) longT else shortT

            // ---- vídeo
            val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // Tela parada: repete o último frame pra não ficar buraco no tempo.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            val venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            venc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = venc.createInputSurface()
            venc.start()
            vEncoder = venc

            display = proj.createVirtualDisplay(
                "ColdClipador", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null
            )

            active = true
            running = true

            vThread = Thread({
                val info = MediaCodec.BufferInfo()
                try {
                    while (active) {
                        drain(venc, info, 10_000,
                            { buf.videoFormat = it },
                            { buf.addVideo(it) })
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "video thread end: ${e.message}")
                }
            }, "video-drain").also { it.start() }

            // ---- áudio (microfone)
            if (mic) startAudio(buf)

            if (intent.getBooleanExtra(EXTRA_FLOAT, false)) showFloat()
        } catch (e: Exception) {
            Log.e(TAG, "falha ao iniciar", e)
            toast("Erro ao iniciar: ${e.message}")
            stopAll()
        }
    }

    private fun startAudio(buf: ReplayBuffer) {
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, AUDIO_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            toast("Microfone indisponível, gravando só o vídeo")
            return
        }
        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aenc.start()
        rec.startRecording()
        aEncoder = aenc
        audioRecord = rec

        aThread = Thread({
            val pcm = ByteArray(4096)
            val info = MediaCodec.BufferInfo()
            // Mesma base de tempo (monotônica) que o vídeo usa.
            val baseUs = System.nanoTime() / 1000
            var totalSamples = 0L
            try {
                while (active) {
                    val n = rec.read(pcm, 0, pcm.size)
                    if (n > 0) {
                        val idx = aenc.dequeueInputBuffer(10_000)
                        if (idx >= 0) {
                            val inb = aenc.getInputBuffer(idx)!!
                            inb.clear()
                            inb.put(pcm, 0, n)
                            val pts = baseUs + totalSamples * 1_000_000L / AUDIO_RATE
                            aenc.queueInputBuffer(idx, 0, n, pts, 0)
                            totalSamples += n / 2
                        }
                    }
                    drain(aenc, info, 0,
                        { buf.audioFormat = it },
                        { buf.addAudio(it) })
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio thread end: ${e.message}")
            }
        }, "audio-drain").also { it.start() }
    }

    /** Tira tudo que o encoder já tem pronto e entrega como [Sample]. */
    private fun drain(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        timeoutUs: Long,
        onFormat: (MediaFormat) -> Unit,
        onSample: (Sample) -> Unit
    ) {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, timeoutUs)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onFormat(codec.outputFormat)
                continue
            }
            if (i < 0) return
            val out = codec.getOutputBuffer(i)
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (out != null && info.size > 0 && !isConfig) {
                out.position(info.offset)
                out.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                out.get(bytes)
                onSample(Sample(bytes, info.presentationTimeUs, info.flags))
            }
            codec.releaseOutputBuffer(i, false)
        }
    }

    // ------------------------------------------------------------------ salvar

    private fun saveClip() {
        val b = buffer
        if (!running || b == null) {
            toast("Comece a gravar primeiro")
            return
        }
        if (saving) return
        val snap = b.snapshot()
        val vf = b.videoFormat
        if (snap == null || vf == null) {
            toast("Ainda não há vídeo gravado")
            return
        }
        val af = b.audioFormat
        saving = true
        Thread({
            try {
                writeClip(snap, vf, af)
                toast("Clipe salvo em Filmes/ReplayClip")
            } catch (e: Exception) {
                Log.e(TAG, "falha ao salvar", e)
                toast("Erro ao salvar: ${e.message}")
            } finally {
                saving = false
            }
        }, "save").start()
    }

    private fun writeClip(snap: ReplayBuffer.Snapshot, vf: MediaFormat, af: MediaFormat?) {
        val name = "clip_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayClip")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("O MediaStore recusou criar o arquivo")
        try {
            resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val vTrack = muxer.addTrack(vf)
                val aTrack = if (af != null && snap.audio.isNotEmpty()) muxer.addTrack(af) else -1
                muxer.start()

                val origin = snap.video.first().ptsUs
                val info = MediaCodec.BufferInfo()
                fun write(track: Int, s: Sample) {
                    info.set(0, s.data.size, (s.ptsUs - origin).coerceAtLeast(0), s.flags)
                    muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
                }

                var ai = 0
                for (v in snap.video) {
                    while (aTrack >= 0 && ai < snap.audio.size && snap.audio[ai].ptsUs <= v.ptsUs) {
                        write(aTrack, snap.audio[ai++])
                    }
                    write(vTrack, v)
                }
                while (aTrack >= 0 && ai < snap.audio.size) write(aTrack, snap.audio[ai++])

                muxer.stop()
                muxer.release()
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    // ------------------------------------------------------------------ parar

    private fun stopAll() {
        if (stopping) return
        stopping = true
        active = false
        running = false
        removeFloat()

        runCatching { vThread?.join(500) }
        runCatching { aThread?.join(500) }
        runCatching { display?.release() }
        runCatching { vEncoder?.stop() }
        runCatching { vEncoder?.release() }
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        runCatching { aEncoder?.stop() }
        runCatching { aEncoder?.release() }
        runCatching { projection?.stop() }

        display = null; vEncoder = null; aEncoder = null
        audioRecord = null; projection = null; buffer = null

        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    // ------------------------------------------------------------------ botão flutuante

    private fun showFloat() {
        if (!Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WindowManager::class.java)
        val size = (48 * resources.displayMetrics.density).toInt()

        val v = TextView(this).apply {
            text = "●"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x99D32F2F.toInt())
            }
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 16
            y = 400
        }

        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx
                    val dy = e.rawY - sy
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    lp.x = ox + dx.toInt()
                    lp.y = oy + dy.toInt()
                    wm.updateViewLayout(v, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) saveClip()
                    true
                }
                else -> false
            }
        }
        wm.addView(v, lp)
        floatView = v
    }

    private fun removeFloat() {
        val v = floatView ?: return
        runCatching { getSystemService(WindowManager::class.java).removeView(v) }
        floatView = null
    }

    // ------------------------------------------------------------------ notificação / util

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Gravação", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun pending(action: String, req: Int): PendingIntent =
        PendingIntent.getService(
            this, req,
            Intent(this, RecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Cold Clipador gravando")
            .setContentText("Toque em \"Salvar clipe\" para guardar os últimos segundos")
            .setOngoing(true)
            .addAction(0, "Salvar clipe", pending(ACTION_SAVE, 1))
            .addAction(0, "Parar", pending(ACTION_STOP, 2))
            .build()

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }
}
