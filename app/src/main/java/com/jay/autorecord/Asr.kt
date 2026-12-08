package com.jay.autorecord

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig

/**
 * 폰 안에서 도는 한국어 음성 인식기 (sherpa-onnx, 한국어 전용 Zipformer 모델).
 * 한 번에 한 토막(최대 20초 안팎)의 소리를 받아 글자로 돌려준다.
 */
class Asr(ctx: Context) {
    companion object {
        const val RATE = 16000
    }

    private val recognizer: OfflineRecognizer

    init {
        val dir = ModelStore.dir(ctx).absolutePath
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "$dir/${ModelStore.ENCODER}",
                    decoder = "$dir/${ModelStore.DECODER}",
                    joiner = "$dir/${ModelStore.JOINER}",
                ),
                tokens = "$dir/${ModelStore.TOKENS}",
                modelType = "transducer",
                numThreads = 2,
            ),
        )
        recognizer = OfflineRecognizer(config = config)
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
