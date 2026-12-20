package com.minsu.jpsub

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.IOException
import java.io.OutputStream

/**
 * 구글 음성인식(온라인)에 우리가 캡처한 소리를 직접 넣는다 (안드로이드 13+ EXTRA_AUDIO_SOURCE).
 * 계산은 구글 서버가 하므로 크롬캐스트 CPU를 거의 안 쓰고, 말하는 도중 글자가 실시간으로 나온다.
 */
class GoogleAsr(private val ctx: Context, private val sink: Sink) {

    private val main = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    @Volatile private var out: OutputStream? = null
    private var readFd: ParcelFileDescriptor? = null
    @Volatile var running = false
        private set

    private var segId = 0L          // 마지막으로 확정된 문장 번호
    private var lastPartialAt = 0L
    private var firstPartialAt = 0L
    private var errStreak = 0
    private var lastErrToast = 0L
    private var sessionStart = 0L
    private var restarts = 0
    private var partials = 0
    private var lastFinalInfo = ""
    private var firstAudioAt = 0L

    private var gapSum = 0L
    private var gapN = 0
    private var gapMax = 0L

    private fun info() {
        val avg = if (gapN > 0) gapSum / gapN else 0
        sink.asrInfo("중간결과 ${partials}회 (간격 평균 ${avg}ms·최대 ${gapMax}ms) · $lastFinalInfo · 재연결 ${restarts}회")
    }

    fun start() {
        running = true
        main.post { begin() }
    }

    fun stop() {
        running = false
        main.post {
            runCatching { sr?.cancel() }
            runCatching { sr?.destroy() }
            sr = null
            closePipe()
        }
    }

    // 재연결하는 사이 소리가 빠지지 않게 최근 0.6초를 보관했다가 새 세션 앞에 넣어줌
    private val ringLock = Any()
    private val ring = java.util.ArrayDeque<ByteArray>()
    private var ringBytes = 0
    private val ringMax = Pipeline.SR * 2 * 6 / 10
    @Volatile private var needReplay = false

    /** 캡처 스레드가 아닌 쪽(인식 스레드)에서 부를 것: 파이프가 차면 잠깐 막힐 수 있음 */
    fun write(samples: FloatArray) {
        val b = toPcm(samples)
        synchronized(ringLock) {
            ring.addLast(b); ringBytes += b.size
            while (ringBytes > ringMax && ring.size > 1) ringBytes -= ring.removeFirst().size
        }
        val o = out ?: return
        if (needReplay) {
            needReplay = false
            val old = synchronized(ringLock) { ring.toList().dropLast(1) }
            try { for (x in old) o.write(x) } catch (_: IOException) {}
        }
        try { o.write(b) } catch (_: IOException) { /* 세션이 바뀌는 중 */ }
    }

    private fun toPcm(samples: FloatArray): ByteArray {
        val b = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            b[2 * i] = (v and 0xff).toByte()
            b[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return b
    }

    private fun closePipe() {
        runCatching { out?.close() }
        out = null
        runCatching { readFd?.close() }
        readFd = null
    }

    private fun begin() {
        if (!running) return
        closePipe()
        if (sr == null) {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                sink.status("❌ 이 기기에 구글 음성인식 서비스가 없어요 → 인식 엔진을 '기기 안'으로 바꾸세요", true)
                running = false
                return
            }
            sr = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
        }
        val pipe = ParcelFileDescriptor.createPipe()
        readFd = pipe[0]
        out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        needReplay = restarts > 0
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Pipeline.SR)
            // 소리를 계속 넣는 동안 세션 유지, 문장마다 onSegmentResults
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 400L)
            // 출연자 이름 등 힌트 (지원 안 하는 기기는 무시함)
            if (Pipeline.hints.isNotEmpty())
                putStringArrayListExtra("android.speech.extra.BIASING_STRINGS", ArrayList(Pipeline.hints))
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 300L)
        }
        sessionStart = System.currentTimeMillis()
        restarts++
        try {
            sr?.startListening(i)
        } catch (e: Exception) {
            sink.status("❌ 구글 인식 시작 실패: ${e.message}", true)
            restart(1000)
        }
    }

    private fun restart(delay: Long) {
        if (!running) return
        main.removeCallbacksAndMessages(RESTART)
        main.postAtTime({ begin() }, RESTART, android.os.SystemClock.uptimeMillis() + delay)
    }

    private fun textOf(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""

    private fun emitFinal(text: String) {
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        segId++
        val ms = if (lastPartialAt > 0) now - lastPartialAt else 0
        val dur = if (firstPartialAt > 0) (now - firstPartialAt) / 1000f else 0f
        lastFinalInfo = "마지막 글자→확정 ${ms}ms"
        sink.recognized(segId, text, true, ms, dur)
        info()
        firstPartialAt = 0; lastPartialAt = 0
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (errStreak > 0 || segId == 0L) sink.status("🎙 구글 인식 연결됨")
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = textOf(partialResults)
            if (t.isEmpty()) return
            errStreak = 0
            val now = System.currentTimeMillis()
            if (firstPartialAt == 0L) firstPartialAt = now
            else {
                val gap = now - lastPartialAt
                if (gap in 1..5000) { gapSum += gap; gapN++; if (gap > gapMax) gapMax = gap }
            }
            lastPartialAt = now
            partials++
            if (partials % 5 == 1) info()
            sink.recognized(segId + 1, t, false, 0, 0f)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            errStreak = 0
            emitFinal(textOf(segmentResults))
        }

        override fun onEndOfSegmentedSession() {
            restart(50)
        }

        override fun onResults(results: Bundle?) {
            errStreak = 0
            emitFinal(textOf(results))
            restart(50)
        }

        override fun onError(error: Int) {
            errStreak++
            val name = errName(error)
            val now = System.currentTimeMillis()
            val benign = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!benign && now - lastErrToast > 8000) {
                lastErrToast = now
                sink.status("⚠ 구글 인식 오류: $name ($error) — 다시 연결 중", true)
            }
            if (errStreak >= 8 && !benign) {
                sink.status("❌ 구글 인식이 계속 실패: $name → 인식 엔진을 '기기 안'으로 바꾸세요", true)
                running = false
                return
            }
            // 오류 후 세션 다시 시작 (계속 실패하면 점점 천천히)
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                runCatching { sr?.destroy() }; sr = null
            }
            restart(if (benign) 50 else minOf(3000L, 300L * errStreak))
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun errName(e: Int) = when (e) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 시간 초과"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크"
        SpeechRecognizer.ERROR_AUDIO -> "오디오 입력"
        SpeechRecognizer.ERROR_SERVER -> "서버"
        SpeechRecognizer.ERROR_CLIENT -> "클라이언트"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말 없음"
        SpeechRecognizer.ERROR_NO_MATCH -> "인식 결과 없음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기 사용 중"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "권한 없음"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "요청 너무 많음"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "서버 연결 끊김"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "일본어 미지원"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "일본어 모델 없음"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "지원 확인 불가"
        else -> "알 수 없음"
    }

    companion object { private val RESTART = Any() }
}
