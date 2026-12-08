package com.jay.autorecord

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig

/**
 * 폰 안에서 도는 한국어 음성 인식기 (sherpa-onnx).
 * 한 번에 한 토막(최대 20초 안팎)의 소리를 받아 글자로 돌려준다.
 * 어떤 모델을 쓸지는 ModelStore에서 고른 것을 따른다.
 */
class Asr(ctx: Context) {
    companion object {
        const val RATE = 16000
    }

    private val recognizer: OfflineRecognizer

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
    }

    /** samples: 16kHz 한 채널, -1.0~1.0 범위. 여러 스레드에서 불러도 한 번에 하나씩만 처리한다. */
    @Synchronized
    fun transcribe(samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    @Synchronized
    fun release() {
        recognizer.release()
    }
}
