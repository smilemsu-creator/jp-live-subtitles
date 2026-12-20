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
 * 일본어 → 한국어 번역.
 * - mlkit: 기기 안에서 (오프라인)
 * - online: 구글 번역 무료 주소 (토큰 없음). 실패하면 ML Kit로 대체
 * 중간 결과는 "가장 최신 것만" 번역해서 밀리지 않게 한다.
 */
class SubTranslator(private val mode: String) {

    private val mlkit = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )
    @Volatile var mlkitReady = false
        private set

    private val exec = Executors.newSingleThreadExecutor()
    private val latestPartial = AtomicLong(0)
    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 300
    }
    @Volatile private var onlineFailUntil = 0L
    /** 번역 실패 알림 (10초에 한 번) */
    @Volatile var onError: ((String) -> Unit)? = null
    @Volatile private var lastErrAt = 0L

    /** ML Kit 일본어·한국어 모델 받기 (약 60MB, 처음 한 번). */
    fun prepare(cb: (Boolean, String) -> Unit) {
        mlkit.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { mlkitReady = true; cb(true, "번역 모델 준비 완료") }
            .addOnFailureListener { cb(false, "번역 모델 받기 실패: ${it.message}") }
    }

    /**
     * @param reqId 중간 결과용 번호. 더 새로운 중간 결과가 오면 이전 것은 건너뜀.
     * @param cb (번역문, 걸린 ms) — 번역 스레드에서 불림
     */
    fun translate(text: String, isFinal: Boolean, reqId: Long, cb: (String, Long) -> Unit) {
        if (mode == "off") return
        if (!isFinal) latestPartial.set(reqId)
        exec.execute {
            if (!isFinal && latestPartial.get() != reqId) return@execute
            val t0 = System.currentTimeMillis()
            val hit = synchronized(cache) { cache[text] }
            var err = ""
            val out = hit ?: try { doTranslate(text, isFinal) } catch (e: Exception) { err = e.message ?: e.toString(); null }
            if (out.isNullOrBlank()) {
                val now = System.currentTimeMillis()
                if (now - lastErrAt > 10_000) {
                    lastErrAt = now
                    onError?.invoke(if (!mlkitReady && mode != "online") "❌ 번역 안 됨: ML Kit 번역 모델이 아직 준비 안 됨 ($err)" else "❌ 번역 실패: $err")
                }
                return@execute
            }
            if (hit == null) synchronized(cache) { cache[text] = out }
            if (!isFinal && latestPartial.get() != reqId) return@execute
            cb(out, System.currentTimeMillis() - t0)
        }
    }

    private fun doTranslate(text: String, isFinal: Boolean): String {
        // 온라인 모드: 중간 결과는 기기 안(ML Kit, 빠름), 확정 문장만 구글(품질)
        val useOnline = mode == "online" && (isFinal || !mlkitReady)
        if (useOnline && System.currentTimeMillis() > onlineFailUntil) {
            try {
                return online(text)
            } catch (e: Exception) {
                // 인터넷 문제면 30초 동안은 오프라인으로
                onlineFailUntil = System.currentTimeMillis() + 30_000
            }
        }
        return Tasks.await(mlkit.translate(text), 4, TimeUnit.SECONDS)
    }

    private fun online(text: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=ja&tl=ko&dt=t&q=$q")
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 2500
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        try {
            if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
            val body = c.inputStream.bufferedReader().readText()
            val arr = JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val part = arr.optJSONArray(i) ?: continue
                sb.append(part.optString(0, ""))
            }
            return sb.toString().trim()
        } finally {
            c.disconnect()
        }
    }

    fun close() {
        exec.shutdownNow()
        mlkit.close()
    }
}
