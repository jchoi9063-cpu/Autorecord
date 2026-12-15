package com.jay.autorecord

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * 폰 안에서 도는 한국어 음성 인식기 (sherpa-onnx).
 * 한 번에 한 토막(최대 20초 안팎)의 소리를 받아 글자로 돌려준다.
 * 어떤 모델을 쓸지는 ModelStore에서 고른 것을 따른다.
 *
 * 인식 전에 말소리 검출기(Silero VAD)로 사람 목소리가 있는 부분만 골라 넘긴다.
 * Whisper는 조용하거나 잡음만 있는 소리를 받으면 "다음 영상에서 만나요" 같은 문장을 지어내기 때문이다.
 */
class Asr(ctx: Context) {
    companion object {
        const val RATE = 16000
        private const val TAG = "AutoRecord"
        const val VAD_ASSET = "silero_vad.onnx"
        /** 목소리가 이보다 짧으면(0.3초) 인식기에 넘기지 않는다. */
        private const val MIN_SPEECH = RATE * 3 / 10
        /** 목소리 조각을 이어 붙일 때 사이에 넣는 짧은 쉼(0.1초) */
        private val GAP = FloatArray(RATE / 10)
    }

    private val recognizer: OfflineRecognizer
    private val vad: Vad?

    init {
        val spec = ModelStore.selected(ctx)
        val dir = ModelStore.dir(ctx, spec).absolutePath
        val cores = Runtime.getRuntime().availableProcessors()
        val modelConfig = if (spec === ModelStore.TOP) {
            OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = "$dir/turbo-encoder.int8.onnx",
                    decoder = "$dir/turbo-decoder.int8.onnx",
                    language = "ko",
                    task = "transcribe",
                ),
                tokens = "$dir/turbo-tokens.txt",
                modelType = "whisper",
                numThreads = if (cores >= 8) 4 else 2,
            )
        } else {
            OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "$dir/encoder-epoch-99-avg-1.int8.onnx",
                    decoder = "$dir/decoder-epoch-99-avg-1.onnx",
                    joiner = "$dir/joiner-epoch-99-avg-1.int8.onnx",
                ),
                tokens = "$dir/tokens.txt",
                modelType = "transducer",
                numThreads = 2,
            )
        }
        recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = modelConfig,
            )
        )
        vad = createVad(ctx)
    }

    /** 앱 안에 VAD 모델이 없으면(직접 빌드하며 받지 않은 경우) VAD 없이 예전처럼 동작한다. */
    private fun createVad(ctx: Context): Vad? {
        val hasModel = try {
            ctx.assets.open(VAD_ASSET).close()
            true
        } catch (_: Exception) {
            false
        }
        if (!hasModel) {
            Log.w(TAG, "$VAD_ASSET not bundled; speech detection is off")
            return null
        }
        return try {
            Vad(
                assetManager = ctx.assets,
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = VAD_ASSET,
                        threshold = 0.5f,
                        minSilenceDuration = 0.3f,
                        minSpeechDuration = 0.25f,
                        windowSize = 512,
                        maxSpeechDuration = 30f,
                    ),
                    sampleRate = RATE,
                    numThreads = 1,
                ),
            )
        } catch (e: Throwable) {
            Log.e(TAG, "VAD init failed; speech detection is off", e)
            null
        }
    }

    /** 사람 목소리가 있는 부분만 이어 붙여 돌려준다. 목소리가 거의 없으면 빈 배열. */
    private fun speechOnly(samples: FloatArray): FloatArray {
        val v = vad ?: return samples
        v.clear()
        v.reset()
        v.acceptWaveform(samples)
        v.flush()
        val parts = ArrayList<FloatArray>()
        while (!v.empty()) {
            parts += v.front().samples
            v.pop()
        }
        v.reset()
        val speech = parts.sumOf { it.size }
        if (speech < MIN_SPEECH) return FloatArray(0)
        if (parts.size == 1) return parts[0]
        val out = FloatArray(speech + GAP.size * (parts.size - 1))
        var pos = 0
        for ((i, p) in parts.withIndex()) {
            if (i > 0) pos += GAP.size
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    /**
     * samples: 16kHz 한 채널, -1.0~1.0 범위. 여러 스레드에서 불러도 한 번에 하나씩만 처리한다.
     * 목소리가 없거나 인식 결과가 가짜 문장뿐이면 빈 문자열을 돌려준다.
     */
    @Synchronized
    fun transcribe(samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        val speech = try {
            speechOnly(samples)
        } catch (e: Exception) {
            Log.e(TAG, "VAD failed; using the whole segment", e)
            samples
        }
        if (speech.isEmpty()) return ""
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(speech, RATE)
            recognizer.decode(stream)
            return TranscriptFilter.clean(recognizer.getResult(stream).text)
        } finally {
            stream.release()
        }
    }

    @Synchronized
    fun release() {
        recognizer.release()
        vad?.release()
    }
}
