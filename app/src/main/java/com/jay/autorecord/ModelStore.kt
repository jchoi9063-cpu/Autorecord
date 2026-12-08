package com.jay.autorecord

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * 음성 인식 모델을 내려받아 앱 안에 둔다. 두 가지 중에서 고를 수 있다.
 *  - LIGHT: 한국어 전용 Zipformer (약 85MB) - 가볍고 빠르다
 *  - TOP:   Whisper large-v3-turbo (약 1GB) - 더 정확하지만 느리고 배터리를 더 쓴다
 */
object ModelStore {

    class Spec(
        val id: String,
        val label: String,
        val base: String,
        /** 파일 이름과 대략적인 크기(바이트, 진행률 계산용) */
        val files: List<Pair<String, Long>>,
    ) {
        val totalBytes: Long get() = files.sumOf { it.second }
    }

    val LIGHT = Spec(
        id = "zipformer-ko",
        label = "가벼운 모델 (약 85MB)",
        base = "https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24/resolve/main/",
        files = listOf(
            "encoder-epoch-99-avg-1.int8.onnx" to 70_800_000L,
            "decoder-epoch-99-avg-1.onnx" to 11_300_000L,
            "joiner-epoch-99-avg-1.int8.onnx" to 2_580_000L,
            "tokens.txt" to 60_000L,
        ),
    )

    val TOP = Spec(
        id = "whisper-turbo",
        label = "최상위 모델 (약 1GB)",
        base = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/main/",
        files = listOf(
            "turbo-encoder.int8.onnx" to 675_000_000L,
            "turbo-decoder.int8.onnx" to 361_000_000L,
            "turbo-tokens.txt" to 817_000L,
        ),
    )

    private const val PREFS = "model"
    private const val KEY = "selected"

    fun selected(ctx: Context): Spec {
        val id = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, TOP.id)
        return if (id == LIGHT.id) LIGHT else TOP
    }

    fun select(ctx: Context, spec: Spec) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, spec.id).apply()
    }

    fun dir(ctx: Context, spec: Spec) = File(ctx.filesDir, "model-${spec.id}")
    private fun marker(ctx: Context, spec: Spec) = File(dir(ctx, spec), ".ready")

    fun ready(ctx: Context, spec: Spec) = marker(ctx, spec).exists()

    /** 지금 고른 모델이 다 받아져 있는지 */
    fun ready(ctx: Context) = ready(ctx, selected(ctx))

    /** 받아 둔 모델을 지워 공간을 돌려준다 */
    fun delete(ctx: Context, spec: Spec) {
        dir(ctx, spec).deleteRecursively()
    }

    /**
     * 백그라운드 스레드에서 부를 것. 실패하면 예외를 던진다.
     * 중간에 끊겨도 다시 부르면 받던 곳부터 이어서 받는다.
     */
    fun download(ctx: Context, spec: Spec, onProgress: (Int) -> Unit) {
        // 맨 처음 버전이 쓰던 모델 폴더는 지워서 공간을 돌려준다
        File(ctx.filesDir, "model").deleteRecursively()

        val dir = dir(ctx, spec)
        dir.mkdirs()

        // 이미 받은 만큼을 빼고 남은 용량이 충분한지 본다
        val have = spec.files.sumOf { (name, _) ->
            val f = File(dir, name)
            if (f.exists()) f.length() else File(dir, "$name.part").length()
        }
        val need = spec.totalBytes - have + 200_000_000L
        if (ctx.filesDir.usableSpace < need) {
            error("폰 저장 공간이 부족해요 (약 ${need / 1_000_000}MB 필요)")
        }

        val total = spec.totalBytes
        var doneBefore = 0L
        var lastPct = -1
        for ((name, approx) in spec.files) {
            val target = File(dir, name)
            if (!target.exists()) {
                val tmp = File(dir, "$name.part")
                var done = if (tmp.exists()) tmp.length() else 0L
                val conn = URL(spec.base + name).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                if (done > 0) conn.setRequestProperty("Range", "bytes=$done-")
                try {
                    val code = conn.responseCode
                    if (code == 200) {
                        done = 0L          // 서버가 이어받기를 안 해 주면 처음부터
                    } else if (code == 416) {
                        // 이미 끝까지 받은 경우
                    } else if (code != 206) {
                        error("다운로드 실패 ($name, HTTP $code)")
                    }
                    if (code == 200 || code == 206) {
                        RandomAccessFile(tmp, "rw").use { out ->
                            out.setLength(done)
                            out.seek(done)
                            conn.inputStream.use { input ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    val pct =
                                        ((doneBefore + minOf(done, approx)) * 100 / total).toInt()
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (done == 0L) error("빈 파일을 받았어요 ($name)")
                if (!tmp.renameTo(target)) error("파일을 저장하지 못했어요 ($name)")
            }
            doneBefore += approx
        }
        marker(ctx, spec).writeText("ok")
    }
}
