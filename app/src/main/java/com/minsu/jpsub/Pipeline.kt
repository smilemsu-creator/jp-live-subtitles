package com.minsu.jpsub

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** 파이프라인이 화면 쪽으로 보내는 신호 */
interface Sink {
    fun status(msg: String, toast: Boolean = false)
    fun level(rms: Float)
    /** id: 문장 번호, ja: 인식된 일본어, isFinal: 문장 끝 확정 여부, ms: 인식에 걸린 시간 */
    fun recognized(id: Long, ja: String, isFinal: Boolean, ms: Long, audioSec: Float)
    /** 구글 인식 진단 정보 */
    fun asrInfo(s: String) {}
}

/**
 * 소리 받기 → 음성 구간 찾기(VAD) → 일본어 인식.
 * 지연을 줄이려고, 말하는 도중에도 지금까지 들은 부분을 계속 다시 인식해서(중간 결과) 먼저 보여준다.
 */
class Pipeline(
    private val ctx: Context,
    private val prefs: Prefs,
    private val projection: MediaProjection?,
    private val sink: Sink,
) {
    companion object {
        const val SR = 16000
        /** 구글 음성인식 힌트 (이름 사전에서 채움) */
        @Volatile var hints: List<String> = emptyList()
    }

    @Volatile private var running = false
    private val queue = ArrayBlockingQueue<FloatArray>(1500) // 20ms × 1500 = 30초
    private var capThread: Thread? = null
    private var asrThread: Thread? = null

    fun start() {
        running = true
        asrThread = Thread({ asrLoop() }, "asr").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        capThread?.interrupt()
        asrThread?.interrupt()
    }

    // ---------------- 소리 받기 ----------------

    private class Rec(val rec: AudioRecord, val rate: Int, val ch: Int)

    @SuppressLint("MissingPermission")
    private fun openRecord(): Rec? {
        if (prefs.source == "mic" || projection == null) {
            val min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
                try {
                    val r = AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, SR))
                    if (r.state == AudioRecord.STATE_INITIALIZED) return Rec(r, SR, 1)
                    r.release()
                } catch (_: Exception) {}
            }
            return null
        }
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val tries = listOf(
            SR to AudioFormat.CHANNEL_IN_MONO,
            48000 to AudioFormat.CHANNEL_IN_STEREO,
            44100 to AudioFormat.CHANNEL_IN_STEREO,
            48000 to AudioFormat.CHANNEL_IN_MONO,
        )
        var lastErr = ""
        for ((rate, mask) in tries) {
            try {
                val ch = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
                val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(mask)
                            .build()
                    )
                    .setBufferSizeInBytes(max(min, rate * ch)) // 약 0.5초
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                if (r.state == AudioRecord.STATE_INITIALIZED) return Rec(r, rate, ch)
                r.release()
            } catch (e: Exception) {
                lastErr = e.message ?: e.toString()
            }
        }
        sink.status("❌ 재생음 캡처 열기 실패: $lastErr", true)
        return null
    }

    private fun captureLoop(r: Rec) {
        val frame = r.rate / 50 * r.ch // 20ms
        val buf = ShortArray(frame)
        val resampler = Resampler(r.rate)
        try {
            r.rec.startRecording()
        } catch (e: Exception) {
            sink.status("❌ 녹음 시작 실패: ${e.message}", true); return
        }
        if (r.rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            sink.status("❌ 녹음이 시작되지 않음 (다른 앱이 마이크/캡처를 쓰는 중?)", true)
        }
        sink.status("🎧 소리 받는 중 (${r.rate}Hz ${r.ch}ch, ${if (projection != null && prefs.source != "mic") "재생음" else "마이크"})", true)

        val t0 = System.currentTimeMillis()
        // 자가진단: 우리 앱이 짧은 '삑' 소리를 내고, 그게 캡처되는지 확인
        val selfTest = projection != null && prefs.source != "mic"
        val testStart = t0 + 800
        val testEnd = t0 + 2300
        var testPeak = 0f
        var basePeak = 0f
        var testReported = !selfTest
        if (selfTest) Thread({ Thread.sleep(800); beep() }, "beep").start()
        var lastLoud = 0L
        var warnedSilent = false
        var everLoud = false
        var accSq = 0.0
        var accN = 0
        var lastLevel = 0L
        var lastDrop = 0L

        while (running) {
            val n = r.rec.read(buf, 0, buf.size)
            if (n <= 0) {
                if (n < 0) { sink.status("❌ 소리 읽기 오류 $n", true); Thread.sleep(200) }
                continue
            }
            // 모노 float로
            val mono = FloatArray(n / r.ch)
            var peak = 0f
            for (i in mono.indices) {
                var s = 0f
                for (c in 0 until r.ch) s += buf[i * r.ch + c]
                val v = s / r.ch / 32768f
                mono[i] = v
                val a = abs(v)
                if (a > peak) peak = a
                accSq += (v * v).toDouble()
            }
            accN += mono.size
            val now = System.currentTimeMillis()
            if (!testReported) {
                if (now < testStart) basePeak = max(basePeak, peak)
                else if (now < testEnd) testPeak = max(testPeak, peak)
                else {
                    testReported = true
                    sink.status(
                        if (testPeak > 0.01f && testPeak > basePeak * 2)
                            "✅ 자가진단 OK: 캡처 자체는 됨 (삑 ${"%.3f".format(testPeak)}). 무음이면 그 앱이 캡처를 막은 것"
                        else "❌ 자가진단 실패: 우리 앱 삑 소리도 안 잡힘 (최대 ${"%.4f".format(testPeak)}) → 이 기기에서 재생음 캡처가 막혀 있음",
                        true
                    )
                }
            }
            if (peak > 0.002f) {
                lastLoud = now
                if (!everLoud || warnedSilent) {
                    sink.status("✅ 소리 잡힘", true)
                    everLoud = true; warnedSilent = false
                }
            } else if (!warnedSilent && now - max(lastLoud, t0) > 6000) {
                warnedSilent = true
                sink.status(
                    if (prefs.source == "mic") "🔇 6초째 무음 — 마이크 권한/위치 확인"
                    else "🔇 6초째 무음 — 재생 중이 아니거나, 그 앱이 소리 캡처를 막았거나, 소리가 HDMI로 바로 나가는 중(돌비 패스스루)",
                    true
                )
            }
            if (now - lastLevel > 200 && accN > 0) {
                sink.level(sqrt(accSq / accN).toFloat())
                accSq = 0.0; accN = 0; lastLevel = now
            }
            val out = resampler.process(mono)
            if (out.isNotEmpty() && !queue.offer(out)) {
                queue.poll(); queue.offer(out)
                if (now - lastDrop > 5000) { lastDrop = now; sink.status("⚠ 인식이 소리를 못 따라감 — 오래된 소리 버림", true) }
            }
        }
        runCatching { r.rec.stop() }
        r.rec.release()
    }

    /** 1초짜리 880Hz 신호음 (캡처 자가진단용) */
    private fun beep() {
        try {
            val rate = 48000
            val n = rate
            val pcm = ShortArray(n)
            for (i in 0 until n) {
                val env = minOf(1f, i / 2000f, (n - i) / 2000f)
                pcm[i] = (Math.sin(2 * Math.PI * 880 * i / rate) * 9000 * env).toInt().toShort()
            }
            val t = android.media.AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(n * 2)
                .build()
            t.write(pcm, 0, n)
            t.play()
            Thread.sleep(1200)
            t.release()
        } catch (e: Exception) {
            sink.status("삑 소리 재생 실패: ${e.message}", true)
        }
    }

    /** 임의 샘플레이트 → 16kHz. 간단한 저역통과(이동평균) + 선형보간. */
    private class Resampler(private val inRate: Int) {
        private val ratio = inRate.toDouble() / SR
        private var pos = 0.0
        private var prev = 0f
        private val taps = max(1, (inRate / SR))
        private val hist = FloatArray(taps)
        private var hi = 0

        fun process(x: FloatArray): FloatArray {
            if (inRate == SR) return x
            // 이동평균 필터
            val f = FloatArray(x.size)
            for (i in x.indices) {
                hist[hi] = x[i]; hi = (hi + 1) % taps
                var s = 0f
                for (v in hist) s += v
                f[i] = s / taps
            }
            val out = ArrayList<Float>(x.size / ratio.toInt() + 2)
            while (pos < f.size) {
                val i = pos.toInt()
                val frac = (pos - i).toFloat()
                val a = if (i - 1 < 0) prev else f[i - 1]
                val b = f[i]
                out.add(a + (b - a) * frac)
                pos += ratio
            }
            pos -= f.size
            prev = f[f.size - 1]
            return out.toFloatArray()
        }
    }

    // ---------------- 인식 ----------------

    private fun googleLoop() {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            sink.status("❌ 구글 인식 모드는 안드로이드 13 이상 필요 → 인식 엔진을 '기기 안'으로", true); return
        }
        val r = openRecord() ?: run {
            if (prefs.source == "mic" || projection == null) sink.status("❌ 마이크를 열 수 없음", true)
            return
        }
        val g = GoogleAsr(ctx, sink)
        g.start()
        capThread = Thread({ captureLoop(r) }, "capture").apply { priority = Thread.MAX_PRIORITY; start() }
        try {
            while (running) {
                val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                g.write(chunk)
            }
        } catch (_: InterruptedException) {
        } finally {
            running = false
            capThread?.interrupt()
            g.stop()
        }
    }

    private fun asrLoop() {
        if (prefs.engine == "google") { googleLoop(); return }
        val model = Models.byId(prefs.modelId)
        val dir = Models.dir(ctx, model).absolutePath
        val vad: Vad
        val rec: OfflineRecognizer
        val tLoad = System.currentTimeMillis()
        try {
            sink.status("⏳ 인식 모델 불러오는 중… (${model.name})", true)
            vad = Vad(
                null,
                VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = Models.vadFile(ctx).absolutePath,
                        threshold = 0.5f,
                        minSilenceDuration = prefs.silenceMs / 1000f,
                        minSpeechDuration = 0.2f,
                        windowSize = 512,
                        maxSpeechDuration = prefs.maxSpeechSec.toFloat(),
                    ),
                    sampleRate = SR,
                    numThreads = 1,
                )
            )
            val mc = model.build(dir).apply { numThreads = prefs.threads }
            rec = OfflineRecognizer(null, OfflineRecognizerConfig(featConfig = FeatureConfig(SR, 80), modelConfig = mc))
        } catch (e: Throwable) {
            sink.status("❌ 모델 불러오기 실패: ${e.message ?: e}", true)
            return
        }
        // 워밍업 (첫 인식이 느린 것 방지)
        runCatching { decode(rec, FloatArray(SR / 2)) }
        sink.status("✅ 준비 완료 (${"%.1f".format((System.currentTimeMillis() - tLoad) / 1000f)}초) — 이제 방송을 틀면 자막이 나와요", true)

        // 소리 받기 시작
        val r = openRecord()
        if (r == null) {
            if (prefs.source == "mic" || projection == null) sink.status("❌ 마이크를 열 수 없음", true)
            return
        }
        capThread = Thread({ captureLoop(r) }, "capture").apply { priority = Thread.MAX_PRIORITY; start() }

        val win = 512
        val pending = FloatBuf(SR)
        val speech = FloatBuf(SR * 12)
        val preroll = FloatBuf(SR)          // 말 시작 직전 0.3초
        val prerollMax = (SR * 0.3).toInt()
        var inSpeech = false
        var segId = 0L
        var lastPartialAt = 0L
        var lastPartialLen = 0
        var lastPartialText = ""
        val window = FloatArray(win)
        var partialOn = prefs.partialMs > 0
        var slowWarned = false

        try {
            while (running) {
                val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                pending.add(chunk)
                while (pending.size >= win) {
                    pending.takeInto(window)
                    vad.acceptWaveform(window)
                    val det = vad.isSpeechDetected()
                    if (!inSpeech) {
                        preroll.add(window); preroll.keepLast(prerollMax)
                        if (det) {
                            inSpeech = true
                            segId++
                            speech.clear(); speech.add(preroll.toArray())
                            lastPartialAt = System.currentTimeMillis()
                            lastPartialLen = 0; lastPartialText = ""
                        }
                    } else {
                        speech.add(window)
                    }
                    while (!vad.empty()) {
                        val seg = vad.front()
                        vad.pop()
                        val t = System.currentTimeMillis()
                        val text = clean(decode(rec, seg.samples))
                        val ms = System.currentTimeMillis() - t
                        val segSec = seg.samples.size / SR.toFloat()
                        val rtf = if (segSec > 0) ms / 1000f / segSec else 0f
                        if (text.isNotEmpty()) {
                            val id = if (segId == 0L) ++segId else segId
                            sink.recognized(id, text, true, ms, segSec)
                        } else {
                            sink.status("(인식 결과 없음 ${ms}ms — 음악/잡음 구간)")
                        }
                        if (partialOn && rtf > 0.5f) {
                            partialOn = false
                            sink.status("⚠ 인식이 느려서(RTF ${"%.2f".format(rtf)}) 중간 자막을 자동으로 끔", true)
                        }
                        if (!slowWarned && rtf > 0.9f) {
                            slowWarned = true
                            sink.status("⚠ 실시간보다 느림(RTF ${"%.2f".format(rtf)}) → 모델을 Tiny/SenseVoice로, CPU 코어 4로 바꿔보세요", true)
                        }
                        inSpeech = false
                        speech.clear(); preroll.clear()
                    }
                }

                // 중간 결과: 말하는 도중 지금까지 들은 부분을 인식
                val interval = prefs.partialMs
                val now = System.currentTimeMillis()
                if (inSpeech && partialOn && interval > 0 && now - lastPartialAt >= interval &&
                    speech.size >= SR / 2 && speech.size - lastPartialLen >= SR / 5 &&
                    queue.size < 10 // 밀려 있으면 중간 결과는 건너뜀
                ) {
                    val t = System.currentTimeMillis()
                    val text = clean(decode(rec, speech.toArray()))
                    val ms = System.currentTimeMillis() - t
                    lastPartialAt = System.currentTimeMillis()
                    lastPartialLen = speech.size
                    if (text.isNotEmpty() && text != lastPartialText) {
                        lastPartialText = text
                        sink.recognized(segId, text, false, ms, speech.size / SR.toFloat())
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            sink.status("❌ 인식 중 오류: ${e.message ?: e}", true)
        } finally {
            running = false
            capThread?.interrupt()
            runCatching { vad.release() }
            runCatching { rec.release() }
        }
    }

    private fun decode(rec: OfflineRecognizer, samples: FloatArray): String {
        val s = rec.createStream()
        try {
            s.acceptWaveform(samples, SR)
            rec.decode(s)
            return rec.getResult(s).text
        } finally {
            s.release()
        }
    }

    private val tagRe = Regex("<\\|[^|]*\\|>")
    private fun clean(raw: String): String {
        var t = raw.replace(tagRe, "").trim()
        // 일본어 사이 공백 제거
        t = t.replace(Regex("(?<=[\\u3040-\\u30ff\\u4e00-\\u9fff])\\s+(?=[\\u3040-\\u30ff\\u4e00-\\u9fff])"), "")
        if (t.isEmpty()) return ""
        // 음악·잡음에서 나오는 헛소리 거르기
        if (t.all { !it.isLetterOrDigit() }) return ""
        if (Regex("(.)\\1{7,}").containsMatchIn(t)) return ""
        if (Regex("(.{2,6})\\1{4,}").containsMatchIn(t)) return ""
        return t
    }

    /** 늘어나는 float 버퍼 */
    private class FloatBuf(cap: Int) {
        private var a = FloatArray(cap)
        var size = 0; private set
        fun add(x: FloatArray) {
            if (size + x.size > a.size) a = a.copyOf(max(a.size * 2, size + x.size))
            System.arraycopy(x, 0, a, size, x.size); size += x.size
        }
        fun takeInto(dst: FloatArray) {
            System.arraycopy(a, 0, dst, 0, dst.size)
            System.arraycopy(a, dst.size, a, 0, size - dst.size)
            size -= dst.size
        }
        fun keepLast(n: Int) {
            if (size <= n) return
            System.arraycopy(a, size - n, a, 0, n); size = n
        }
        fun clear() { size = 0 }
        fun toArray(): FloatArray = a.copyOf(size)
    }
}
