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
 *  2) 추측 번역: 말이 잠깐 멈춘 순간(STABLE_MS 동안 안 바뀜)의 문장을 바로 구글 번역
 *     → 곧 이어질 확정 때 같은 문장이면 이미 진행 중/완료라서 기다림이 줄어듦 (진행 중인 호출은 확정과 공유)
 *  3) 확정 때: 기기 안(ML Kit) 번역을 먼저 띄우고(≈0.1~0.3초), 구글 번역이 오면 그걸로 교체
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
    private val specExec = Executors.newFixedThreadPool(2)            // 추측(온라인) 번역
    private val draftExec = Executors.newSingleThreadExecutor()      // 확정 때 먼저 보여줄 기기 안 번역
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

    /** 고유명사 사전 (번역 전에 이름을 한국어로 바꿈) */
    @Volatile var dict: NameDict? = null
    private fun pre(t: String) = dict?.apply(t) ?: t

    // 무료 구글 번역이 막히지 않게: 미리 번역은 '말이 멈춘 순간'에만, 전체는 분당 40번까지
    private val callTimes = java.util.ArrayDeque<Long>()
    private val STABLE_MS = 130L
    class RateCap : Exception("분당 호출 한도")
    @Volatile var onlineCalls = 0; private set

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
        cached(text)?.let { if (prefs.displayMode != "focus") cb(it, 0); return }

        val showPartial = prefs.displayMode != "focus"
        val useFast = showPartial && (mode == "mlkit" || (prefs.fastPartial && mlkitReady))
        if (useFast) {
            latestFast.set(id)
            fastExec.execute {
                if (latestFast.get() != id) return@execute
                val t0 = System.currentTimeMillis()
                val hit = synchronized(fastCache) { fastCache[text] }
                val out = hit ?: runCatching { Tasks.await(mlkit.translate(pre(text)), 3, TimeUnit.SECONDS) }.getOrNull()
                if (out.isNullOrBlank()) return@execute
                synchronized(fastCache) { fastCache[text] = out }
                if (mode == "mlkit") synchronized(goodCache) { goodCache[norm(text)] = out }
                if (latestFast.get() == id) cb(out, System.currentTimeMillis() - t0)
            }
        }
        // 추측 번역(온라인): 말이 STABLE_MS 동안 안 바뀐 순간의 문장을 번역해 둠.
        //  (예전엔 1초 1회 제한 때문에 '마지막 문장'이 자주 빠져서 적중이 2/10밖에 안 됐음)
        if (mode == "online" && prefs.speculative) {
            latestSpec.set(id)
            val run = Runnable {
                if (latestSpec.get() != id) return@Runnable          // 그 사이 말이 더 이어짐
                if (System.currentTimeMillis() < onlineFailUntil) return@Runnable
                if (cached(text) != null) return@Runnable
                if (recentCalls() >= 34) return@Runnable             // 확정 문장용으로 6번은 남겨둠
                specExec.execute {
                    val t0 = System.currentTimeMillis()
                    val out = try { onlineShared(text) } catch (e: Exception) { netFail(e); null } ?: return@execute
                    synchronized(goodCache) { goodCache[norm(text)] = out }
                    if (showPartial && !useFast && latestSpec.get() == id) cb(out, System.currentTimeMillis() - t0)
                }
            }
            timer.schedule(run, STABLE_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 확정 문장 번역. cb(ko, ms, fromCache) = 정식(구글/최종) 번역.
     * draft: 온라인 모드에서 구글 번역보다 먼저 도착하는 기기 안(ML Kit) 임시 번역 (구글이 먼저 오면 안 불림)
     */
    fun final(text: String, draft: ((String, Long) -> Unit)? = null, cb: (String, Long, Boolean) -> Unit) {
        if (mode == "off") return
        finals++
        cached(text)?.let { cacheHits++; cb(it, 0, true); return }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val t00 = System.currentTimeMillis()
        if (draft != null && mode == "online" && mlkitReady) {
            draftExec.execute {
                if (done.get()) return@execute
                val out = synchronized(fastCache) { fastCache[text] }
                    ?: runCatching { Tasks.await(mlkit.translate(pre(text)), 3, TimeUnit.SECONDS) }.getOrNull()
                if (out.isNullOrBlank() || done.get()) return@execute
                draft(out, System.currentTimeMillis() - t00)
            }
        }
        finalExec.execute {
            cached(text)?.let { done.set(true); cacheHits++; cb(it, 0, true); return@execute }
            val t0 = System.currentTimeMillis()
            var err = ""
            var out: String? = null
            if (mode == "online" && System.currentTimeMillis() > onlineFailUntil) {
                out = try { onlineShared(text) } catch (e: Exception) { netFail(e); null }
            }
            if (out.isNullOrBlank()) {
                out = try { Tasks.await(mlkit.translate(pre(text)), 4, TimeUnit.SECONDS) } catch (e: Exception) { err = e.message ?: e.toString(); null }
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
            done.set(true)
            cb(out, System.currentTimeMillis() - t0, false)
        }
    }

    private fun netFail(e: Exception) {
        if (e is RateCap) return // 이번 것만 기기 안 번역으로
        val now = System.currentTimeMillis()
        val blocked = e.message?.contains("429") == true
        // 막힘(429)이면 5분, 그 밖의 인터넷 문제면 20초 동안 기기 안 번역으로
        onlineFailUntil = now + if (blocked) 300_000 else 20_000
        if (now - lastErrAt > 10_000) {
            lastErrAt = now
            onError?.invoke(if (blocked) "⚠ 구글 번역이 잠시 막힘 → 5분간 기기 안 번역" else "⚠ 온라인 번역 실패(${e.message}) → 잠시 기기 안 번역")
        }
    }

    private fun recentCalls(): Int = synchronized(callTimes) {
        val now = System.currentTimeMillis()
        while (callTimes.isNotEmpty() && now - callTimes.first > 60_000) callTimes.removeFirst()
        callTimes.size
    }

    /** 같은 문장을 이미 번역 중이면(추측 번역) 그 결과를 같이 기다림 → 중복 호출 없이 더 일찍 끝남 */
    private val inflight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>()
    private fun onlineShared(text: String): String {
        val k = norm(text)
        val mine = java.util.concurrent.CompletableFuture<String>()
        val other = inflight.putIfAbsent(k, mine)
        if (other != null) {
            try { return other.get(4, TimeUnit.SECONDS) }
            catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? Exception) ?: e }
        }
        try {
            val r = online(text); mine.complete(r); return r
        } catch (e: Exception) {
            mine.completeExceptionally(e); throw e
        } finally { inflight.remove(k) }
    }

    private fun online(text: String): String {
        synchronized(callTimes) {
            val now = System.currentTimeMillis()
            while (callTimes.isNotEmpty() && now - callTimes.first > 60_000) callTimes.removeFirst()
            if (callTimes.size >= 40) throw RateCap()
            callTimes.addLast(now)
        }
        onlineCalls++
        val q = URLEncoder.encode(pre(text), "UTF-8")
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
        fastExec.shutdownNow(); specExec.shutdownNow(); draftExec.shutdownNow(); finalExec.shutdownNow(); timer.shutdownNow()
        mlkit.close()
    }
}
