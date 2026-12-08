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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var modelButton: Button
    private lateinit var recordButton: Button
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var downloading = false
    private var downloadMessage = ""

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
        modelButton = Button(this).apply {
            text = "인식 모델 받기 (약 82MB, 와이파이 권장)"
            setOnClickListener { startDownload() }
        }
        recordButton = Button(this).apply {
            setOnClickListener { toggleRecording() }
        }
        root.addView(status)
        root.addView(modelButton)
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

    private fun startDownload() {
        if (downloading) return
        downloading = true
        downloadMessage = "모델 받는 중…"
        Thread {
            try {
                ModelStore.download(applicationContext) { pct ->
                    downloadMessage = "모델 받는 중… $pct%"
                }
                downloadMessage = ""
            } catch (e: Exception) {
                downloadMessage = "모델 받기 실패: ${e.message}"
            } finally {
                downloading = false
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

    private fun refresh() {
        val ready = ModelStore.ready(this)
        val running = RecordService.running

        modelButton.isEnabled = !downloading && !running
        modelButton.visibility = if (ready) android.view.View.GONE else android.view.View.VISIBLE
        recordButton.isEnabled = ready
        recordButton.text = if (running) "녹음 중지" else "녹음 시작"

        val lines = mutableListOf<String>()
        lines += when {
            running -> "● 녹음 켜짐"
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
