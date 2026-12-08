package com.jay.autorecord

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var topButton: Button
    private lateinit var lightButton: Button
    private lateinit var recordButton: Button
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var downloading = false
    @Volatile private var downloadMessage = ""

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
        }
        status = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, pad)
        }
        topButton = Button(this).apply {
            setOnClickListener { choose(ModelStore.TOP) }
        }
        lightButton = Button(this).apply {
            setOnClickListener { choose(ModelStore.LIGHT) }
        }
        recordButton = Button(this).apply {
            setOnClickListener { toggleRecording() }
        }
        root.addView(status)
        root.addView(topButton)
        root.addView(lightButton)
        root.addView(recordButton)
        setContentView(root)

        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun requestNeededPermissions() {
        val wanted = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wanted += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
        }
        // 통화 녹음 파일을 읽어 글자로 바꾸는 데 필요 (거절해도 마이크 녹음은 된다)
        if (checkSelfPermission(CallTranscriber.permission()) != PackageManager.PERMISSION_GRANTED) {
            wanted += CallTranscriber.permission()
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    /** 모델을 고른다. 아직 안 받았으면 받는다(끊겼으면 이어서 받는다). */
    private fun choose(spec: ModelStore.Spec) {
        if (downloading || RecordService.running) return
        ModelStore.select(this, spec)
        if (ModelStore.ready(this, spec)) {
            downloadMessage = ""
            return
        }
        downloading = true
        downloadMessage = "${spec.label} 받는 중…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread {
            try {
                ModelStore.download(applicationContext, spec) { pct ->
                    downloadMessage = "${spec.label} 받는 중… $pct% (화면을 켜 두세요)"
                }
                downloadMessage = ""
            } catch (e: Exception) {
                downloadMessage = "받기 실패: ${e.message}\n버튼을 다시 누르면 이어서 받아요"
            } finally {
                downloading = false
                runOnUiThread {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }.start()
    }

    private fun toggleRecording() {
        if (RecordService.running) {
            stopService(Intent(this, RecordService::class.java))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestNeededPermissions()
            return
        }
        startForegroundService(Intent(this, RecordService::class.java))
    }

    private fun buttonText(spec: ModelStore.Spec, selected: ModelStore.Spec): String {
        val state = when {
            spec === selected && ModelStore.ready(this, spec) -> "사용 중"
            ModelStore.ready(this, spec) -> "받아 둠, 누르면 이걸로 바꿈"
            else -> "누르면 받기"
        }
        return "${spec.label} - $state"
    }

    private fun refresh() {
        val selected = ModelStore.selected(this)
        val ready = ModelStore.ready(this, selected)
        val running = RecordService.running

        val canSwitch = !downloading && !running
        topButton.isEnabled = canSwitch
        lightButton.isEnabled = canSwitch
        topButton.text = buttonText(ModelStore.TOP, selected)
        lightButton.text = buttonText(ModelStore.LIGHT, selected)
        recordButton.isEnabled = ready && !downloading
        recordButton.text = if (running) "녹음 중지" else "녹음 시작"

        val lines = mutableListOf<String>()
        lines += when {
            running -> "● 녹음 켜짐 (${selected.label})"
            ready -> "녹음 꺼짐"
            else -> "먼저 인식 모델을 받아 주세요"
        }
        if (downloadMessage.isNotEmpty()) lines += downloadMessage
        if (RecordService.lastError.isNotEmpty()) lines += RecordService.lastError
        if (RecordService.lastLine.isNotEmpty()) lines += "마지막 인식: ${RecordService.lastLine}"
        lines += "저장 위치: 문서/${TextStore.FOLDER} (10분마다 새 파일, 이틀 지나면 폰에서 삭제)"
        status.text = lines.joinToString("\n\n")
    }
}
