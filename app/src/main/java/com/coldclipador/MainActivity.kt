package com.coldclipador

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

class MainActivity : Activity() {

    private val secsValues = intArrayOf(10, 15, 30, 60)
    private lateinit var spSecs: Spinner
    private lateinit var spOri: Spinner
    private lateinit var cbMic: CheckBox
    private lateinit var cbOverlay: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnSave: Button
    private lateinit var btnPerm: Button
    private lateinit var btnBatt: Button
    private val ui = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tv(s: String, sp: Float, bold: Boolean = false, top: Int = 0): TextView {
        val t = TextView(this)
        t.text = s
        t.textSize = sp
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        t.setPadding(0, dp(top), 0, 0)
        return t
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(24), dp(32), dp(24), dp(24))

        root.addView(tv("Cold Clipador", 28f, true))
        root.addView(tv("Grava a tela em segundo plano e salva só os últimos segundos quando você pedir.", 15f, false, 4))

        root.addView(tv("Duração do clipe", 14f, false, 20))
        spSecs = Spinner(this)
        spSecs.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("10 segundos", "15 segundos", "30 segundos", "60 segundos")
        )
        spSecs.setSelection(secsValues.indexOf(prefs.getInt("secs", 15)).coerceAtLeast(0))
        root.addView(spSecs)

        root.addView(tv("Formato da gravação", 14f, false, 12))
        spOri = Spinner(this)
        spOri.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Horizontal (jogos)", "Vertical")
        )
        spOri.setSelection(if (prefs.getBoolean("landscape", true)) 0 else 1)
        root.addView(spOri)

        cbMic = CheckBox(this)
        cbMic.text = "Gravar também o microfone"
        cbMic.isChecked = prefs.getBoolean("mic", false)
        root.addView(cbMic)

        cbOverlay = CheckBox(this)
        cbOverlay.text = "Mostrar botão flutuante para salvar"
        cbOverlay.isChecked = prefs.getBoolean("overlay", true)
        root.addView(cbOverlay)

        btnPerm = Button(this)
        btnPerm.text = "Permitir botão flutuante"
        btnPerm.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        root.addView(btnPerm)

        btnBatt = Button(this)
        btnBatt.text = "Não deixar o Android fechar o app (bateria)"
        btnBatt.setOnClickListener {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        root.addView(btnBatt)

        btnStart = Button(this)
        btnStart.setOnClickListener {
            if (RecorderService.running) {
                startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
                ui.postDelayed({ refresh() }, 500)
            } else {
                begin()
            }
        }
        root.addView(btnStart)

        btnSave = Button(this)
        btnSave.text = "Salvar clipe agora"
        btnSave.setOnClickListener {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_SAVE))
        }
        root.addView(btnSave)

        root.addView(
            tv(
                "Os clipes ficam em Filmes/ReplayClip. O som do jogo só é gravado se o jogo permitir. " +
                    "O botão flutuante aparece pequeno dentro do vídeo; se incomodar, use o botão “Salvar clipe” " +
                    "da notificação.",
                13f, false, 16
            )
        )

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        btnStart.text = if (RecorderService.running) "Parar gravação" else "Começar a gravar"
        btnSave.isEnabled = RecorderService.running
        btnPerm.visibility = if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
        val pm = getSystemService(PowerManager::class.java)
        btnBatt.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
    }

    private fun savePrefs() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
            .putInt("secs", secsValues[spSecs.selectedItemPosition])
            .putBoolean("landscape", spOri.selectedItemPosition == 0)
            .putBoolean("mic", cbMic.isChecked)
            .putBoolean("overlay", cbOverlay.isChecked)
            .apply()
    }

    private fun begin() {
        savePrefs()
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 2) else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) askCapture()
    }

    private fun askCapture() {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mgr.createScreenCaptureIntent(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, RecorderService::class.java)
                .setAction(RecorderService.ACTION_START)
                .putExtra(RecorderService.EXTRA_CODE, resultCode)
                .putExtra(RecorderService.EXTRA_DATA, data)
            startForegroundService(i)
            ui.postDelayed({ refresh() }, 800)
            moveTaskToBack(true)
        }
    }
}
