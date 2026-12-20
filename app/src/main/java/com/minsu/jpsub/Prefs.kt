package com.minsu.jpsub

import android.content.Context
import android.content.SharedPreferences

/** 설정값. 버튼을 누를 때마다 다음 값으로 순환한다. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("jpsub", Context.MODE_PRIVATE)

    private fun str(key: String, def: String) = sp.getString(key, def) ?: def
    private fun put(key: String, v: String) = sp.edit().putString(key, v).apply()

    var modelId: String
        get() = str("model", Models.DEFAULT_ID)
        set(v) = put("model", v)

    /** google(온라인 구글 음성인식) | local(기기 안 sherpa-onnx) */
    var engine: String
        get() = str("engine", "google")
        set(v) = put("engine", v)

    /** mlkit | online | off */
    var translator: String
        get() = str("translator", "mlkit")
        set(v) = put("translator", v)

    /** playback | mic */
    var source: String
        get() = str("source", "playback")
        set(v) = put("source", v)

    var showJa: Boolean
        get() = sp.getBoolean("showJa", true)
        set(v) = sp.edit().putBoolean("showJa", v).apply()

    var debug: Boolean
        get() = sp.getBoolean("debug", true)
        set(v) = sp.edit().putBoolean("debug", v).apply()

    /** 0 작게, 1 보통, 2 크게, 3 아주 크게 */
    var fontSize: Int
        get() = sp.getInt("font", 1)
        set(v) = sp.edit().putInt("font", v).apply()

    /** 0 아래, 1 위 */
    var position: Int
        get() = sp.getInt("pos", 0)
        set(v) = sp.edit().putInt("pos", v).apply()

    /** 문장 끝으로 보는 침묵 길이(ms) */
    var silenceMs: Int
        get() = sp.getInt("silence", 300)
        set(v) = sp.edit().putInt("silence", v).apply()

    /** 중간 결과 간격(ms), 0이면 끔 */
    var partialMs: Int
        get() = sp.getInt("partial", 400)
        set(v) = sp.edit().putInt("partial", v).apply()

    var threads: Int
        get() = sp.getInt("threads", 4)
        set(v) = sp.edit().putInt("threads", v).apply()

    /** 한 문장 최대 길이(초). 길면 강제로 끊는다 */
    var maxSpeechSec: Int
        get() = sp.getInt("maxSpeech", 5)
        set(v) = sp.edit().putInt("maxSpeech", v).apply()

    /** 중간 자막을 기기 안 번역으로 먼저 보여주기 */
    var fastPartial: Boolean
        get() = sp.getBoolean("fastPartial", true)
        set(v) = sp.edit().putBoolean("fastPartial", v).apply()

    /** 말하는 도중 미리 구글 번역해두기 (확정 시 즉시 표시) */
    var speculative: Boolean
        get() = sp.getBoolean("spec", true)
        set(v) = sp.edit().putBoolean("spec", v).apply()

    /** 구글 인식: 중간 결과가 이 시간(ms) 동안 안 바뀌면 문장 끝으로 보고 바로 확정. 0이면 끔 */
    var stableMs: Int   // -1 = 자동(문말 표현에 따라), 0 = 끔
        get() = sp.getInt("stable2", -1)
        set(v) = sp.edit().putInt("stable2", v).apply()

    /** focus: 말하는 중엔 일본어만, 한국어는 확정 때 / speed: 중간 한국어도 표시 */
    var displayMode: String
        get() = str("display", "focus")
        set(v) = put("display", v)

    var useDict: Boolean
        get() = sp.getBoolean("dict", true)
        set(v) = sp.edit().putBoolean("dict", v).apply()

    /** [구글] 긴 말은 절(けど·から·です 등) 단위로 앞부분을 먼저 확정 */
    var clauseLock: Boolean
        get() = sp.getBoolean("clause", true)
        set(v) = sp.edit().putBoolean("clause", v).apply()

    fun fontSp(): Float = when (fontSize) { 0 -> 20f; 1 -> 28f; 2 -> 36f; else -> 46f }
    fun fontName(): String = when (fontSize) { 0 -> "작게"; 1 -> "보통"; 2 -> "크게"; else -> "아주 크게" }
    fun translatorName(): String = when (translator) {
        "online" -> "구글 온라인 (무료, 품질↑)"
        "off" -> "끔 (일본어만)"
        else -> "ML Kit 오프라인"
    }
    fun sourceName(): String = if (source == "mic") "마이크" else "기기 재생음 (내부 소리)"
}
