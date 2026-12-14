package com.coldclipador

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var spDuration: Spinner
    private lateinit var spFormat: Spinner
    private lateinit var cbMic: CheckBox
    private lateinit var cbFloat: CheckBox

    private val seconds = listOf(15, 30, 60)

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == RESULT_OK && data != null) startRecorder(r.resultCode, data)
            else toast("Permissão de captura negada")
        }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            checkOverlayThenAsk()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        fun label(t: String) = TextView(this).apply {
            text = t
            setPadding(0, pad, 0, 0)
        }

        root.addView(TextView(this).apply { text = "Cold Clipador"; textSize = 26f })
        root.addView(TextView(this).apply {
            text = "Grava a tela em segundo plano e salva só os últimos segundos quando você pedir."
        })

        root.addView(label("Duração do clipe"))
        spDuration = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                seconds.map { "$it segundos" }
            )
        }
        root.addView(spDuration)

        root.addView(label("Formato da gravação"))
        spFormat = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Horizontal (jogos)", "Vertical")
            )
        }
        root.addView(spFormat)

        cbMic = CheckBox(this).apply { text = "Gravar também o microfone"; isChecked = true }
        cbFloat = CheckBox(this).apply { text = "Mostrar botão flutuante para salvar"; isChecked = true }
        root.addView(cbMic)
        root.addView(cbFloat)

        root.addView(Button(this).apply {
            text = "COMEÇAR A GRAVAR"
            setOnClickListener { onStartClick() }
        })
        root.addView(Button(this).apply {
            text = "SALVAR CLIPE AGORA"
            setOnClickListener {
                if (!RecorderService.running) toast("Comece a gravar primeiro")
                else startService(
                    Intent(this@MainActivity, RecorderService::class.java)
                        .setAction(RecorderService.ACTION_SAVE)
                )
            }
        })
        root.addView(Button(this).apply {
            text = "PARAR"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, RecorderService::class.java)
                        .setAction(RecorderService.ACTION_STOP)
                )
            }
        })

        root.addView(label("Os clipes ficam em Filmes/ReplayClip."))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun onStartClick() {
        if (RecorderService.running) {
            toast("Já está gravando")
            return
        }
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
            need += Manifest.permission.POST_NOTIFICATIONS
        if (cbMic.isChecked && !granted(Manifest.permission.RECORD_AUDIO))
            need += Manifest.permission.RECORD_AUDIO

        if (need.isNotEmpty()) permLauncher.launch(need.toTypedArray()) else checkOverlayThenAsk()
    }

    private fun checkOverlayThenAsk() {
        if (cbFloat.isChecked && !Settings.canDrawOverlays(this)) {
            toast("Permita \"Sobrepor a outros apps\" e toque em Começar de novo")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startRecorder(resultCode: Int, data: Intent) {
        val i = Intent(this, RecorderService::class.java)
            .setAction(RecorderService.ACTION_START)
            .putExtra(RecorderService.EXTRA_CODE, resultCode)
            .putExtra(RecorderService.EXTRA_DATA, data)
            .putExtra(RecorderService.EXTRA_SECONDS, seconds[spDuration.selectedItemPosition])
            .putExtra(RecorderService.EXTRA_VERTICAL, spFormat.selectedItemPosition == 1)
            .putExtra(RecorderService.EXTRA_MIC, cbMic.isChecked)
            .putExtra(RecorderService.EXTRA_FLOAT, cbFloat.isChecked)
        ContextCompat.startForegroundService(this, i)
        toast("Gravando em segundo plano")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
