package com.minsu.jpsub

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 일본어 → 한국어 번역. 지연을 줄이는 장치:
 *  1) 연결 재사용 + 미리 연결(워밍업): 매번 TLS 연결을 새로 맺지 않음
 *  2) 추측 번역: 말하는 도중(중간 결과)에 미리 구글 번역을 돌려 캐시에 넣어둠
 *     → 문장이 확정됐을 때 같은 문장이면 즉시(0ms) 표시
 *  3) 중간 결과는 기기 안(ML Kit)으로 빠르게 먼저 보여줌 (온라인 모드일 때)
 */
class SubTranslator(private val mode: String, private val prefs: Prefs) {

    private val mlkit = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )
    @Volatile var mlkitReady = false
        private set

    private val fastExec = Executors.newSingleThreadExecutor()       // ML Kit 중간 번역
    private val specExec = Executors.newSingleThreadExecutor()       // 추측(온라인) 번역
    private val finalExec = Executors.newSingleThreadExecutor()      // 확정 문장 번역
    private val timer = Executors.newSingleThreadScheduledExecutor() // 연결 유지
    private val latestFast = AtomicLong(0)
    private val latestSpec = AtomicLong(0)
    private val seq = AtomicLong(0)

    /** 고품질(확정용) 번역 캐시: 정규화된 일본어 → 한국어 */
    private val goodCache = lru()
    private val fastCache = lru()
    @Volatile private var onlineFailUntil = 0L
    @Volatile var onError: ((String) -> Unit)? = null
    @Volatile private var lastErrAt = 0L
    @Volatile private var lastNetAt = 0L

    @Volatile var cacheHits = 0; private set
    @Volatile var finals = 0; private set

    private fun lru() = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 400
    }

    fun prepare(cb: (Boolean, String) -> Unit) {
        mlkit.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                mlkitReady = true
                // ML Kit 첫 번역은 느리므로 미리 한 번 돌려둠
                fastExec.execute { runCatching { Tasks.await(mlkit.translate("こんにちは"), 5, TimeUnit.SECONDS) } }
                cb(true, "번역 모델 준비 완료")
            }
            .addOnFailureListener { cb(false, "번역 모델 받기 실패: ${it.message}") }
        if (mode == "online") {
            // 연결 미리 맺어두기 + 놀고 있으면 50초마다 유지
            specExec.execute { runCatching { online("はい") } }
            timer.scheduleWithFixedDelay({
                if (System.currentTimeMillis() - lastNetAt > 45_000) specExec.execute { runCatching { online("はい") } }
            }, 50, 50, TimeUnit.SECONDS)
        }
    }

    /** 캐시 비교용: 문장부호·공백 무시 */
    private val normRe = Regex("[\\s、。！？!?,.・「」『』…〜~]")
    private fun norm(s: String) = s.replace(normRe, "")

    private fun cached(text: String): String? = synchronized(goodCache) { goodCache[norm(text)] }

    /** 중간 결과 번역. cb(ko, ms)는 여러 번 불릴 수 있음(빠른 번역 → 더 좋은 번역). */
    fun partial(text: String, cb: (String, Long) -> Unit) {
        if (mode == "off") return
        val id = seq.incrementAndGet()
        cached(text)?.let { cb(it, 0); return }

        val useFast = mode == "mlkit" || (prefs.fastPartial && mlkitReady)
        if (useFast) {
            latestFast.set(id)
            fastExec.execute {
                if (latestFast.get() != id) return@execute
                val t0 = System.currentTimeMillis()
                val hit = synchronized(fastCache) { fastCache[text] }
                val out = hit ?: runCatching { Tasks.await(mlkit.translate(text), 3, TimeUnit.SECONDS) }.getOrNull()
                if (out.isNullOrBlank()) return@execute
                synchronized(fastCache) { fastCache[text] = out }
                if (mode == "mlkit") synchronized(goodCache) { goodCache[norm(text)] = out }
                if (latestFast.get() == id) cb(out, System.currentTimeMillis() - t0)
            }
        }
        // 추측 번역(온라인): 확정 문장이 같으면 바로 쓰려고 미리 받아둠
        if (mode == "online" && prefs.speculative && System.currentTimeMillis() > onlineFailUntil) {
            latestSpec.set(id)
            specExec.execute {
                if (latestSpec.get() != id) return@execute // 더 새 중간 결과가 있으면 건너뜀
                if (cached(text) != null) return@execute
                val t0 = System.currentTimeMillis()
                val out = try { online(text) } catch (e: Exception) { netFail(e); null } ?: return@execute
                synchronized(goodCache) { goodCache[norm(text)] = out }
                if (!useFast && latestSpec.get() == id) cb(out, System.currentTimeMillis() - t0)
            }
        }
    }

    /** 확정 문장 번역. cb(ko, ms, fromCache) */
    fun final(text: String, cb: (String, Long, Boolean) -> Unit) {
        if (mode == "off") return
        finals++
        cached(text)?.let { cacheHits++; cb(it, 0, true); return }
        finalExec.execute {
            cached(text)?.let { cacheHits++; cb(it, 0, true); return@execute }
            val t0 = System.currentTimeMillis()
            var err = ""
            var out: String? = null
            if (mode == "online" && System.currentTimeMillis() > onlineFailUntil) {
                out = try { online(text) } catch (e: Exception) { netFail(e); null }
            }
            if (out.isNullOrBlank()) {
                out = try { Tasks.await(mlkit.translate(text), 4, TimeUnit.SECONDS) } catch (e: Exception) { err = e.message ?: e.toString(); null }
            }
            if (out.isNullOrBlank()) {
                val now = System.currentTimeMillis()
                if (now - lastErrAt > 10_000) {
                    lastErrAt = now
                    onError?.invoke(if (!mlkitReady) "❌ 번역 안 됨: ML Kit 번역 모델이 아직 준비 안 됨 ($err)" else "❌ 번역 실패: $err")
                }
                return@execute
            }
            synchronized(goodCache) { goodCache[norm(text)] = out }
            cb(out, System.currentTimeMillis() - t0, false)
        }
    }

    private fun netFail(e: Exception) {
        // 인터넷 문제면 20초 동안은 기기 안 번역으로
        onlineFailUntil = System.currentTimeMillis() + 20_000
        val now = System.currentTimeMillis()
        if (now - lastErrAt > 10_000) { lastErrAt = now; onError?.invoke("⚠ 온라인 번역 실패(${e.message}) → 잠시 기기 안 번역") }
    }

    private fun online(text: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=ja&tl=ko&dt=t&q=$q")
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 2500
        c.readTimeout = 3000
        c.useCaches = false
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        // disconnect()를 부르지 않아야 연결이 재사용됨 (매번 TLS 연결하는 비용 절약)
        val code = c.responseCode
        if (code != 200) {
            runCatching { c.errorStream?.use { it.readBytes() } }
            throw Exception("HTTP $code")
        }
        val body = c.inputStream.use { it.bufferedReader().readText() }
        lastNetAt = System.currentTimeMillis()
        val arr = JSONArray(body).getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val part = arr.optJSONArray(i) ?: continue
            sb.append(part.optString(0, ""))
        }
        return sb.toString().trim()
    }

    fun close() {
        fastExec.shutdownNow(); specExec.shutdownNow(); finalExec.shutdownNow(); timer.shutdownNow()
        mlkit.close()
    }
}
