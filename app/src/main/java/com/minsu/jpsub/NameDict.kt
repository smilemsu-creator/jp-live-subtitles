package com.minsu.jpsub

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 고유명사 사전: 번역 전에 이름을 한국어로 바꾸고(千鳥→치도리), 음성인식 힌트로도 씀.
 * 저장소의 dict/names.txt를 받아오고, 실패하면 마지막으로 받은 것 → 앱에 들어 있는 것 순으로 씀.
 */
class NameDict(private val pairs: List<Pair<String, String>>, val hints: List<String>) {

    val size get() = pairs.size

    fun apply(ja: String): String {
        var t = ja
        for ((k, v) in pairs) if (t.contains(k)) t = t.replace(k, " $v ")
        return t.replace(Regex(" {2,}"), " ").trim()
    }

    companion object {
        const val URL_RAW = "https://raw.githubusercontent.com/${Models.REPO}/main/dict/names.txt"

        fun parse(text: String): NameDict {
            val pairs = ArrayList<Pair<String, String>>()
            val hints = LinkedHashSet<String>()
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val i = line.indexOf('=')
                if (i > 0) {
                    val k = line.substring(0, i).trim(); val v = line.substring(i + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) { pairs += k to v; hints += k }
                } else hints += line
            }
            // 긴 것부터 바꿔야 濱家隆一가 濱家보다 먼저 처리됨
            pairs.sortByDescending { it.first.length }
            return NameDict(pairs, hints.take(100))
        }

        /** 막히는 작업: 백그라운드 스레드에서 */
        fun load(ctx: Context): Pair<NameDict, String> {
            val cache = File(ctx.filesDir, "names.txt")
            try {
                val c = URL(URL_RAW).openConnection() as HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 4000
                if (c.responseCode == 200) {
                    val t = c.inputStream.use { it.bufferedReader().readText() }
                    if (t.isNotBlank()) { cache.writeText(t); return parse(t) to "최신" }
                }
            } catch (_: Exception) {}
            if (cache.exists()) return parse(cache.readText()) to "저장된 것"
            val t = runCatching { ctx.assets.open("names.txt").use { it.bufferedReader().readText() } }.getOrDefault("")
            return parse(t) to "기본"
        }
    }
}
