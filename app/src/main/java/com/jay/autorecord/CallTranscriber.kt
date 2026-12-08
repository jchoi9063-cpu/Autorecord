package com.jay.autorecord

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.nio.ByteOrder

/**
 * 삼성 통화 녹음(Recordings/Call 폴더의 음성 파일)을 찾아 글자로 바꾼다.
 * 음성 파일 자체는 건드리지 않고 드라이브로도 올리지 않는다. 글자만 TextStore에 넣는다.
 * 앱을 처음 켠 뒤에 생긴 통화 녹음만 처리한다(예전 녹음을 한꺼번에 돌리지 않도록).
 */
object CallTranscriber {
    private const val TAG = "AutoRecord"
    private const val PREFS = "calls"
    private const val KEY_LAST = "lastAddedSec"
    private const val RATE = Asr.RATE
    private const val CHUNK = RATE * 20   // 20초씩 끊어서 인식한다

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    /** 백그라운드 스레드에서 부를 것. */
    fun run(ctx: Context, asr: Asr, stopped: () -> Boolean) {
        if (ctx.checkSelfPermission(permission()) != PackageManager.PERMISSION_GRANTED) return

        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val nowSec = System.currentTimeMillis() / 1000
        val last = prefs.getLong(KEY_LAST, -1L)
        if (last < 0) {
            prefs.edit().putLong(KEY_LAST, nowSec).apply()
            return
        }

        data class Item(val id: Long, val name: String, val added: Long)
        val items = mutableListOf<Item>()
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try {
            ctx.contentResolver.query(
                collection,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_ADDED
                ),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                    "${MediaStore.MediaColumns.DATE_ADDED} > ? AND " +
                    "${MediaStore.MediaColumns.DATE_MODIFIED} < ?",
                // 아직 통화 중이라 쓰고 있는 파일은 건너뛰도록 1분 지난 것만 본다
                arrayOf("%Call%", last.toString(), (nowSec - 60).toString()),
                "${MediaStore.MediaColumns.DATE_ADDED} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    items += Item(c.getLong(0), c.getString(1) ?: "통화", c.getLong(2))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "call query failed", e)
            return
        }

        for (item in items) {
            if (stopped()) return
            val uri = ContentUris.withAppendedId(collection, item.id)
            val text = try {
                transcribe(ctx, uri, asr, stopped) ?: return   // 중간에 멈춤: 다음에 다시
            } catch (e: Exception) {
                Log.e(TAG, "call transcribe failed: ${item.name}", e)
                ""   // 못 읽는 파일은 건너뛴다
            }
            if (text.isNotBlank()) TextStore.append(ctx, "(통화 녹음 ${item.name}) $text")
            prefs.edit().putLong(KEY_LAST, item.added).apply()
        }
    }

    /** 멈춤 요청으로 끝나면 null. */
    private fun transcribe(ctx: Context, uri: Uri, asr: Asr, stopped: () -> Boolean): String? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(ctx, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) return ""
            extractor.selectTrack(track)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val out = StringBuilder()
            val chunk = FloatArray(CHUNK)
            var chunkLen = 0
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var phase = 0.0

            while (!outputDone) {
                if (stopped()) return null

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(inBuf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shorts = outBuf.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val pcm = ShortArray(shorts.remaining())
                        shorts.get(pcm)

                        // 여러 채널이면 평균 내서 한 채널로
                        val ch = if (channels < 1) 1 else channels
                        val mono = if (ch == 1) pcm else ShortArray(pcm.size / ch) { i ->
                            var sum = 0
                            for (c in 0 until ch) sum += pcm[i * ch + c]
                            (sum / ch).toShort()
                        }

                        // 16kHz로 맞추기 (직선 보간)
                        val data: ShortArray
                        if (srcRate == RATE || mono.isEmpty()) {
                            data = mono
                        } else {
                            val step = srcRate.toDouble() / RATE
                            val res = ShortArray((mono.size / step).toInt() + 2)
                            var count = 0
                            while (phase < mono.size && count < res.size) {
                                val i = phase.toInt()
                                val frac = phase - i
                                val a = mono[i].toDouble()
                                val b = if (i + 1 < mono.size) mono[i + 1].toDouble() else a
                                res[count++] = (a + (b - a) * frac).toInt().toShort()
                                phase += step
                            }
                            phase -= mono.size
                            if (phase < 0) phase = 0.0
                            data = res.copyOf(count)
                        }

                        var pos = 0
                        while (pos < data.size) {
                            val take = minOf(data.size - pos, CHUNK - chunkLen)
                            for (k in 0 until take) chunk[chunkLen + k] = data[pos + k] / 32768.0f
                            chunkLen += take
                            pos += take
                            if (chunkLen == CHUNK) {
                                out.append(asr.transcribe(chunk)).append(' ')
                                chunkLen = 0
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            if (chunkLen > RATE / 2) out.append(asr.transcribe(chunk.copyOf(chunkLen)))
            return out.toString().trim()
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }
}
