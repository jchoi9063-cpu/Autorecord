package com.jay.autorecord

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** 한국어 음성 인식 모델(약 82MB)을 처음 한 번 내려받아 앱 안에 풀어 둔다. */
object ModelStore {
    private const val MODEL_NAME = "vosk-model-small-ko-0.22"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"

    private fun root(ctx: Context) = File(ctx.filesDir, "model")
    private fun marker(ctx: Context) = File(root(ctx), ".ready")

    fun dir(ctx: Context) = File(root(ctx), MODEL_NAME)

    fun ready(ctx: Context) = marker(ctx).exists() && dir(ctx).isDirectory

    /** 백그라운드 스레드에서 부를 것. 실패하면 예외를 던진다. */
    fun download(ctx: Context, onProgress: (Int) -> Unit) {
        val root = root(ctx)
        root.deleteRecursively()
        root.mkdirs()
        val zip = File(ctx.cacheDir, "model.zip")

        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode != 200) error("다운로드 실패 (HTTP ${conn.responseCode})")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(zip).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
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

        val rootPath = root.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val target = File(root, entry.name)
                // 압축 파일이 폴더 밖으로 쓰지 못하게 막는다
                if (!target.canonicalPath.startsWith(rootPath)) error("잘못된 압축 파일")
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { zin.copyTo(it) }
                }
            }
        }
        zip.delete()
        if (!dir(ctx).isDirectory) error("모델 폴더를 찾지 못했어요")
        marker(ctx).writeText("ok")
    }
}
