package com.jay.autorecord

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 인식된 문장을 앱 안의 임시 파일에 쌓아 두었다가,
 * 주기적으로 "문서/AutoRecord" 폴더에 새 텍스트 파일로 내보낸다.
 * 동기화 앱이 이 폴더를 구글 드라이브로 올린다.
 * 소리 파일은 만들지 않으며, 이틀 지난 텍스트 파일은 폰에서 지운다.
 */
object TextStore {
    const val FOLDER = "AutoRecord"
    private const val KEEP_MS = 2 * 24 * 60 * 60 * 1000L   // 폰에는 이틀치만 보관
    private const val REPEAT_MS = 3 * 60 * 1000L   // 같은 문장이 3분 안에 또 나오면 한 번만 적는다
    private val lock = Any()
    private var lastKey = ""
    private var lastAt = 0L

    private fun pending(ctx: Context) = File(ctx.filesDir, "pending.txt")

    fun append(ctx: Context, text: String) {
        val now = System.currentTimeMillis()
        val time = SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(now))
        val key = TranscriptFilter.key(text)
        synchronized(lock) {
            // 인식기가 같은 문장을 연달아 지어내는 경우가 많아, 바로 앞 줄과 같으면 건너뛴다
            if (key.isEmpty() || (key == lastKey && now - lastAt < REPEAT_MS)) return
            lastKey = key
            lastAt = now
            pending(ctx).appendText("[$time] $text\n")
        }
    }

    /** 쌓인 내용이 있으면 새 파일로 내보낸다. 내보냈으면 true. */
    fun flush(ctx: Context): Boolean {
        synchronized(lock) {
            val f = pending(ctx)
            if (!f.exists() || f.length() == 0L) return false
            try {
                val name = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.KOREA).format(Date()) + ".txt"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER
                    )
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
                ) ?: return false
                val out = resolver.openOutputStream(uri) ?: return false
                out.use { it.write(f.readBytes()) }
                f.delete()
                return true
            } catch (e: Exception) {
                // 실패하면 임시 파일을 그대로 두고 다음 차례에 다시 시도한다
                Log.e("AutoRecord", "flush failed", e)
                return false
            }
        }
    }

    /** 폰에 이틀 넘게 남아 있는 기록 파일을 지운다. 지운 개수를 돌려준다. */
    fun cleanup(ctx: Context): Int {
        return try {
            val cutoffSec = (System.currentTimeMillis() - KEEP_MS) / 1000
            ctx.contentResolver.delete(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?",
                arrayOf(Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER + "/", cutoffSec.toString())
            )
        } catch (e: Exception) {
            Log.e("AutoRecord", "cleanup failed", e)
            0
        }
    }
}
