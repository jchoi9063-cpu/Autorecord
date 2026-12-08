package com.jay.autorecord

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** 한국어 음성 인식 모델(약 85MB)을 처음 한 번 내려받아 앱 안에 둔다. */
object ModelStore {
    private const val BASE =
        "https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24/resolve/main/"

    const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    const val DECODER = "decoder-epoch-99-avg-1.onnx"
    const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
    const val TOKENS = "tokens.txt"

    // 진행률 계산용 대략적인 크기(바이트)
    private val files = listOf(
        ENCODER to 70_800_000L,
        DECODER to 11_300_000L,
        JOINER to 2_580_000L,
        TOKENS to 60_000L,
    )

    fun dir(ctx: Context) = File(ctx.filesDir, "model-zipformer-ko")
    private fun marker(ctx: Context) = File(dir(ctx), ".ready")

    fun ready(ctx: Context) = marker(ctx).exists()

    /** 백그라운드 스레드에서 부를 것. 실패하면 예외를 던진다. */
    fun download(ctx: Context, onProgress: (Int) -> Unit) {
        // 예전 버전이 쓰던 모델 폴더는 지워서 공간을 돌려준다
        File(ctx.filesDir, "model").deleteRecursively()

        val dir = dir(ctx)
        dir.deleteRecursively()
        dir.mkdirs()

        val total = files.sumOf { it.second }
        var doneBefore = 0L
        var lastPct = -1
        for ((name, approx) in files) {
            val target = File(dir, name)
            val tmp = File(dir, "$name.part")
            val conn = URL(BASE + name).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            try {
                if (conn.responseCode != 200) error("다운로드 실패 ($name, HTTP ${conn.responseCode})")
                var done = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = ((doneBefore + minOf(done, approx)) * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                if (done == 0L) error("빈 파일을 받았어요 ($name)")
            } finally {
                conn.disconnect()
            }
            if (!tmp.renameTo(target)) error("파일을 저장하지 못했어요 ($name)")
            doneBefore += approx
        }
        marker(ctx).writeText("ok")
    }
}
