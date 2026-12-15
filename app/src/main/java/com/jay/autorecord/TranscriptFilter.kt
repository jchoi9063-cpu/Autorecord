package com.jay.autorecord

/**
 * 인식기가 만들어 낸 "가짜 문장"을 걸러 낸다.
 *
 * Whisper 계열 모델은 조용하거나 잡음만 있는 구간에서 유튜브·뉴스 자막으로 배운
 * 끝인사("다음 영상에서 만나요", "이 시각 세계였습니다" 등)나 "아 아 아 …" 같은 반복을 지어낸다.
 * 가장 큰 거름망은 Asr 의 말소리 검출(VAD)이고, 여기서는 그래도 남은 것을 글자 단계에서 치운다.
 *
 * "감사합니다", "안녕하세요" 처럼 실제로도 자주 하는 말은 지우지 않는다.
 * 그런 말이 조용한 구간에서 지어내진 경우는 VAD 가 소리 단계에서 걸러 낸다.
 */
object TranscriptFilter {

    /** 실제 대화에서 나올 일이 거의 없는, 자막에서 배운 문장들. 문장 안에 들어 있으면 그 문장을 뺀다. */
    private val HALLUCINATIONS = listOf(
        Regex("영상에서\\s*만나요"),
        Regex("이\\s*영상은.*사용합니다"),
        Regex("시청\\s*해\\s*주셔서"),
        Regex("구독\\s*(과|이랑|하고)?\\s*좋아요"),
        Regex("좋아요\\s*(와|랑|하고)?\\s*구독"),
        Regex("이\\s*시각\\s*세계였습니다"),
        Regex("다진\\s*마늘을\\s*넣어"),
        Regex("^이제\\s*면을\\s*넣어"),
        Regex("(MBC|KBS|SBS|YTN|JTBC)\\s*뉴스"),
        Regex("자막\\s*(제공|by)", RegexOption.IGNORE_CASE),
        Regex("한글\\s*자막"),
    )

    /** 이 글자들로만 된 줄은 뜻 없는 소리("아", "음…", "으으으")로 보고 버린다. "네"는 대답이라 넣지 않는다. */
    private const val FILLER = "아어으음흠오에우허하"

    /** 같은 글자가 4번 넘게 이어지면 2번으로 줄인다. (시시시시시… → 시시) */
    private val CHAR_RUN = Regex("(\\S)\\1{3,}")

    /** 같은 말이 쉼표·마침표·띄어쓰기만 사이에 두고 3번 이상 이어지면 한 번으로 줄인다. */
    private val PHRASE_RUN = Regex("(\\S(?:.{0,40}?\\S)??)((?:[\\s,.!?~…]+)\\1){2,}([\\s,.!?~…]*)")

    /** 문장 나누기: 마침표·물음표·느낌표 뒤에서 자른다(부호는 앞 문장에 남긴다). */
    private val SENTENCE_END = Regex("(?<=[.!?…])\\s+")

    /** 걸러 낸 결과를 돌려준다. 남길 것이 없으면 빈 문자열. */
    fun clean(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""

        text = CHAR_RUN.replace(text) { m -> m.groupValues[1].repeat(2) }
        text = PHRASE_RUN.replace(text) { m -> m.groupValues[1] + m.groupValues[3] }

        val kept = text.split(SENTENCE_END)
            .map { it.trim() }
            .filter { s -> s.isNotEmpty() && HALLUCINATIONS.none { it.containsMatchIn(s) } }
        text = kept.joinToString(" ").trim()

        return if (isNoise(text)) "" else text
    }

    /** 글자가 하나도 없거나(부호만), 뜻 없는 소리로만 된 줄인지. */
    fun isNoise(text: String): Boolean {
        val letters = text.filter { it.isLetterOrDigit() }
        if (letters.isEmpty()) return true
        return letters.all { it in FILLER }
    }

    /** 같은 문장이 이어서 나왔는지 비교할 때 쓰는 꼴(띄어쓰기·부호를 무시). */
    fun key(text: String): String = text.filter { it.isLetterOrDigit() }
}
