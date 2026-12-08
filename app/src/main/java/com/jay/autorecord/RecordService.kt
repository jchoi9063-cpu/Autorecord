package com.jay.autorecord

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 하루 종일 켜 두는 녹음 서비스.
 * 소리를 파일로 남기지 않는다. 말소리가 들리는 구간만 메모리에 모았다가,
 * 말이 끊기면 그 토막을 음성 인식기에 넘겨 글자로 바꾸고 소리는 버린다.
 * 조용할 때는 소리 크기만 재므로 그동안은 CPU를 거의 쓰지 않는다.
 */
class RecordService : Service() {

    companion object {
        @Volatile var running = false
        @Volatile var lastLine = ""
        @Volatile var lastError = ""

        private const val TAG = "AutoRecord"
        private const val CHANNEL = "record"
        private const val RATE = 16000
        private const val FRAME = 1600                 // 0.1초
        private const val PRE_ROLL_FRAMES = 5          // 말 시작 앞 0.5초를 같이 넘긴다
        private const val HANGOVER_FRAMES = 10         // 1초 조용하면 한 토막 끝
        private const val MIN_LOUD_FRAMES = 4          // 말소리가 0.4초도 안 되면 잡음으로 보고 버린다
        private const val MAX_SEGMENT = RATE * 20      // 한 토막은 최대 20초
        private const val MAX_QUEUE = 20               // 밀린 토막이 너무 많으면 새 토막은 버린다
        private const val FLUSH_MS = 10 * 60 * 1000L   // 10분마다 파일로 내보내기
    }

    @Volatile private var stop = false
    private var worker: Thread? = null
    private var callThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker != null) return START_NOT_STICKY

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            !ModelStore.ready(this)
        ) {
            lastError = "마이크 권한이나 인식 모델이 준비되지 않았어요"
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            lastError = "서비스를 시작하지 못했어요: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoRecord:rec")
            .apply { setReferenceCounted(false); acquire() }

        stop = false
        running = true
        lastError = ""
        worker = Thread({ loop() }, "AutoRecordWorker").apply { start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stop = true
        worker?.join(15000)
        worker = null
        running = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "자동 녹음", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("자동 녹음 켜짐")
            .setContentText("말소리를 글자로 바꾸는 중")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun loop() {
        var rec: AudioRecord? = null
        var asr: Asr? = null
        var decoder: Thread? = null
        val queue = LinkedBlockingQueue<FloatArray>()
        try {
            val engine = Asr(this)
            asr = engine

            // 인식은 따로 스레드에서 한다. 인식하는 동안에도 마이크는 계속 듣는다.
            decoder = Thread({
                while (true) {
                    val samples = queue.take()
                    if (samples.isEmpty()) break   // 끝내라는 신호
                    try {
                        val text = engine.transcribe(samples)
                        if (text.isNotEmpty()) {
                            TextStore.append(this, text)
                            lastLine = text
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "transcribe failed", e)
                    }
                }
            }, "AutoRecordDecoder").apply { start() }

            val minBuf = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, FRAME * 2 * 10)
            )
            rec = recorder
            if (recorder.state != AudioRecord.STATE_INITIALIZED) error("마이크를 열지 못했어요")
            recorder.startRecording()
            TextStore.cleanup(this)

            val buf = ShortArray(FRAME)
            val preRoll = ArrayDeque<ShortArray>()
            val segment = ShortArray(MAX_SEGMENT)
            var segLen = 0
            var loudFrames = 0
            var noise = 300.0          // 주변 소음 크기 추정값
            var speaking = false
            var quietFrames = 0
            var lastFlush = SystemClock.elapsedRealtime()

            while (!stop) {
                val n = recorder.read(buf, 0, FRAME)
                if (n <= 0) {
                    Thread.sleep(50)
                    continue
                }

                var sum = 0.0
                for (i in 0 until n) {
                    val s = buf[i].toDouble()
                    sum += s * s
                }
                val rms = sqrt(sum / n)
                val loud = rms > max(noise * 3.0, 400.0)
                // 조용할 때는 빨리, 시끄러울 때는 천천히 소음 기준을 따라가게 한다.
                // (차 안처럼 계속 시끄러운 곳에서 인식기가 계속 도는 것을 막는다)
                noise = if (loud) noise * 0.995 + rms * 0.005 else noise * 0.95 + rms * 0.05
                if (noise < 100.0) noise = 100.0

                var endSegment = false
                if (speaking) {
                    val room = minOf(n, MAX_SEGMENT - segLen)
                    System.arraycopy(buf, 0, segment, segLen, room)
                    segLen += room
                    if (loud) {
                        quietFrames = 0
                        loudFrames++
                    } else if (++quietFrames >= HANGOVER_FRAMES) {
                        endSegment = true
                    }
                    if (segLen >= MAX_SEGMENT) endSegment = true
                } else if (loud) {
                    speaking = true
                    quietFrames = 0
                    loudFrames = 1
                    segLen = 0
                    for (p in preRoll) {
                        System.arraycopy(p, 0, segment, segLen, p.size)
                        segLen += p.size
                    }
                    preRoll.clear()
                    System.arraycopy(buf, 0, segment, segLen, n)
                    segLen += n
                } else {
                    preRoll.addLast(buf.copyOf(n))
                    if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                }

                if (endSegment) {
                    speaking = false
                    if (loudFrames >= MIN_LOUD_FRAMES && queue.size < MAX_QUEUE) {
                        queue.put(FloatArray(segLen) { segment[it] / 32768.0f })
                    }
                    segLen = 0
                    loudFrames = 0
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastFlush >= FLUSH_MS) {
                    TextStore.flush(this)
                    TextStore.cleanup(this)
                    lastFlush = now
                    // 새 통화 녹음이 있으면 따로 스레드에서 글자로 바꾼다 (마이크 쪽은 계속 돈다)
                    if (callThread?.isAlive != true) {
                        callThread = Thread({
                            try {
                                CallTranscriber.run(this, engine) { stop }
                            } catch (e: Exception) {
                                Log.e(TAG, "call transcriber failed", e)
                            }
                        }, "AutoRecordCalls").apply { start() }
                    }
                }
            }

            // 멈출 때 말하던 중이었으면 그 토막까지 넘긴다
            if (speaking && loudFrames >= MIN_LOUD_FRAMES) {
                queue.put(FloatArray(segLen) { segment[it] / 32768.0f })
            }
        } catch (e: Exception) {
            Log.e(TAG, "record loop failed", e)
            lastError = "녹음이 멈췄어요: ${e.message}"
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            // 밀린 토막을 마저 인식하게 한 뒤 인식 스레드를 끝낸다
            queue.put(FloatArray(0))
            try { decoder?.join() } catch (_: Exception) {}
            // 통화 녹음 변환이 인식기를 쓰고 있으면 끝날 때까지 기다린 뒤 닫는다
            val wasStop = stop
            stop = true
            try { callThread?.join() } catch (_: Exception) {}
            callThread = null
            stop = wasStop
            try { asr?.release() } catch (_: Exception) {}
            TextStore.flush(this)
            running = false
            if (!stop) stopSelf()
        }
    }
}
