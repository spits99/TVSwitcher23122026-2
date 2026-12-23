package ru.kfek.tvswitcher

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Gravity
import android.view.ViewGroup

class MainActivity : Activity() {
    private lateinit var ipInput: EditText
    private lateinit var status: TextView
    private val requestCapture = 7001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 40, 32, 24)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        layout.addView(TextView(this).apply {
            text = "TVSwitcher Sender\nПередача экрана Geckotouch на компьютер"
            textSize = 21f
        })
        ipInput = EditText(this).apply {
            hint = "IP компьютера с TVSwitcher"
            setSingleLine(true)
            setText("10.169.2.3")
        }
        layout.addView(ipInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val start = Button(this).apply {
            text = "Начать трансляцию"
            setOnClickListener {
                val ip = ipInput.text.toString().trim()
                if (ip.isBlank()) { status.text = "Укажите IP компьютера"; return@setOnClickListener }
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(manager.createScreenCaptureIntent(), requestCapture)
            }
        }
        layout.addView(start)
        layout.addView(Button(this).apply {
            text = "Остановить трансляцию"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)); status.text = "Трансляция остановлена" }
        })
        status = TextView(this).apply { text = "Ожидание запуска"; textSize = 16f }
        layout.addView(status)
        setContentView(layout)
    }

    @Deprecated("Prototype uses the classic MediaProjection result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestCapture && resultCode == RESULT_OK && data != null) {
            val ip = ipInput.text.toString().trim()
            val service = Intent(this, CaptureService::class.java).apply {
                putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(CaptureService.EXTRA_RESULT_DATA, data)
                putExtra(CaptureService.EXTRA_HOST, ip)
            }
            startForegroundService(service)
            status.text = "Запрошен запуск трансляции на $ip:47657"
        } else if (requestCode == requestCapture) status.text = "Разрешение на захват не предоставлено"
    }
}
