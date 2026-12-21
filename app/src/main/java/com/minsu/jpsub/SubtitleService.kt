package com.minsu.jpsub

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast

/**
 * 백그라운드에서 계속 돌면서 자막을 만드는 서비스 (VPN 앱처럼 다른 앱을 켜도 계속 동작).
 */
class SubtitleService : Service(), Sink {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        @Volatile var running = false
            private set
        @Volatile var lastStatus = ""
            private set
        /** 메인 화면이 열려 있으면 상태를 받아서 보여준다 */
        @Volatile var listener: ((String) -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var projection: MediaProjection? = null
    private var pipeline: Pipeline? = null
    private var translator: SubTranslator? = null
    private var overlay: SubtitleOverlay? = null
    private var lastToast: Toast? = null
    private var lastToastAt = 0L
    private var lastAsrMs = 0L
    private var lastRtf = 0f
    private var lastTrMs = -1L
    private var lastPartialTrAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll(); stopSelf(); return START_NOT_STICKY
        }
        if (running) { status("이미 자막이 켜져 있어요", true); return START_NOT_STICKY }
        prefs = Prefs(this)

        val usePlayback = prefs.source != "mic"
        val type = if (usePlayback) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                   else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification(), type)
            else startForeground(1, notification())
        } catch (e: Exception) {
            status("❌ 백그라운드 실행 시작 실패: ${e.message}", true)
            stopSelf(); return START_NOT_STICKY
        }

        if (usePlayback) {
            val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
            @Suppress("DEPRECATION")
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else intent?.getParcelableExtra(EXTRA_DATA)
            if (code != Activity.RESULT_OK || data == null) {
                status("❌ 캡처 동의 정보가 없음", true); stopSelf(); return START_NOT_STICKY
            }
            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projection = mpm.getMediaProjection(code, data)
                projection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        status("캡처가 시스템에 의해 종료됨", true)
                        main.post { stopAll(); stopSelf() }
                    }
                }, main)
            } catch (e: Exception) {
                status("❌ 캡처 권한 받기 실패: ${e.message}", true)
                stopSelf(); return START_NOT_STICKY
            }
        }

        running = true
        overlay = SubtitleOverlay(this, prefs).also {
            if (!it.show()) status("⚠ 오버레이 권한이 없어서 자막을 토스트로 대신 보여줄게요", true)
        }
        translator = SubTranslator(prefs.translator, prefs).also { tr ->
            tr.onError = { msg -> status(msg, true) }
            if (prefs.translator != "off") {
                status("⏳ 번역 모델 확인/받는 중… (처음엔 1~2분)", true)
                tr.prepare { ok, msg -> status(if (ok) "✅ $msg" else "❌ $msg", true) }
            }
        }
        if (prefs.useDict) {
            Thread {
                val (d, from) = NameDict.load(this)
                translator?.dict = d
                Pipeline.hints = d.hints
                status("📖 이름 사전 ${d.size}개 ($from)")
            }.start()
        } else Pipeline.hints = emptyList()
        pipeline = Pipeline(this, prefs, projection, this).also { it.start() }
        return START_NOT_STICKY
    }

    private fun stopAll() {
        running = false
        pipeline?.stop(); pipeline = null
        translator?.close(); translator = null
        overlay?.hide(); overlay = null
        runCatching { projection?.stop() }; projection = null
        status("자막 꺼짐")
    }

    override fun onDestroy() {
        if (running) stopAll()
        super.onDestroy()
    }

    // ---------------- Sink ----------------

    override fun status(msg: String, toast: Boolean) {
        lastStatus = msg
        main.post {
            listener?.invoke(msg)
            if (toast) showToast(msg, long = msg.length > 30)
        }
    }

    override fun level(rms: Float) {
        main.post { overlay?.setLevel(rms) }
    }

    // ---- 지연 측정 / 확정 처리 (메인 스레드에서만 사용) ----
    private val finalized = HashMap<Long, String>()   // 문장 번호 → 이미 확정 번역한 일본어
    private var lastPartialAtMs = 0L                  // 마지막 중간 결과 시각 ≈ 말이 끝난 시각
    private var latencySum = 0L
    private var latencyN = 0
    private var lastLatency = -1L
    private var stableRunnable: Runnable? = null

    override fun recognized(id: Long, ja: String, isFinal: Boolean, ms: Long, audioSec: Float) {
        lastAsrMs = ms
        if (audioSec > 0) lastRtf = ms / 1000f / audioSec
        main.post { onRecognized(id, ja, isFinal) }
    }

    // ---- 절 단위 먼저 확정 (구글 인식) ----
    private var clSeg = -1L
    private var clLocked = ""
    private var clPart = 0
    private val clauseRe = Regex("(けれども|けれど|けども|けど|ですけど|ですが|ますが|でしたが|ましたが|ながら|ので|のに|から|たら|ですね|ますね|ですよ|ますよ|でした|ました|ません|です|ます|よね|[、。！？!?])")

    private fun onRecognized(segId: Long, jaRaw: String, isFinal: Boolean) {
        if (prefs.engine != "google") { onUnit(segId * 100, jaRaw, isFinal, true); return }
        if (segId != clSeg) { clSeg = segId; clLocked = ""; clPart = 0 }
        var rest = if (clLocked.isNotEmpty() && jaRaw.startsWith(clLocked)) jaRaw.substring(clLocked.length) else jaRaw
        if (!isFinal && prefs.clauseLock && prefs.translator != "off") {
            // 경계 뒤에 4글자 이상 더 들어왔으면(=앞부분이 더 안 바뀜) 경계까지 확정
            var cut = -1
            for (m in clauseRe.findAll(rest)) {
                val end = m.range.last + 1
                if (end >= 6 && rest.length - end >= 4) cut = end
            }
            if (cut > 0) {
                val chunk = rest.substring(0, cut)
                val uid = segId * 100 + clPart
                clLocked += chunk
                clPart++
                overlay?.setJa(uid, chunk, true)
                confirm(uid, chunk, measure = false)
                rest = rest.substring(cut)
            }
        }
        if (rest.isBlank()) return
        onUnit(segId * 100 + clPart, rest.trim(), isFinal, true)
        if (isFinal) { clLocked = ""; clPart = 0; clSeg = -1 }
    }

    private fun onUnit(id: Long, ja: String, isFinal: Boolean, @Suppress("UNUSED_PARAMETER") x: Boolean) {
        val ov = overlay
        val tr = translator ?: return
        if (isFinal) {
            stableRunnable?.let { main.removeCallbacks(it) }
            ov?.setJa(id, ja, true)
            if (prefs.translator == "off") {
                if (ov?.isShown != true) showToast(ja, true)
                markLatency(); updateDebug(); return
            }
            if (finalized[id] == normJa(ja)) { updateDebug(); return } // 안정 확정 때 이미 번역함
            confirm(id, ja)
            return
        }
        // 중간 결과
        lastPartialAtMs = System.currentTimeMillis()
        if (finalized[id] != null && finalized[id] != normJa(ja)) finalized.remove(id) // 말이 이어짐
        ov?.setJa(id, ja, false)
        tr.partial(ja) { ko, trMs ->
            main.post {
                if (finalized[id] == null && prefs.displayMode != "focus") overlay?.setKo(id, ko, false)
                updateDebug()
            }
        }
        // 구글 인식: 중간 결과가 잠깐 안 바뀌면 문장 끝으로 보고 바로 확정
        val wait = stableWait(ja)
        if (prefs.engine == "google" && wait > 0) {
            stableRunnable?.let { main.removeCallbacks(it) }
            val r = Runnable { if (finalized[id] == null) { overlay?.setJa(id, ja, true); confirm(id, ja) } }
            stableRunnable = r
            main.postDelayed(r, wait)
        }
        updateDebug()
    }

    // 문말 표현으로 끝나면 짧게, 조사·접속 표현으로 끝나면 길게 기다린 뒤 확정
    private val endRe = Regex("(です|ます|でした|ました|ません|ですね|ますね|ですよ|ますよ|でしょう|だよ|だね|じゃん|っけ|よね|よ|ね|か|だ|た|ない|[。！？!?])$")
    private val contRe = Regex("(けれど|けど|から|ので|のに|ながら|たら|って|は|が|を|に|で|て|と|も|の|や|へ)$")
    private fun stableWait(ja: String): Long {
        val m = prefs.stableMs
        if (m == 0) return 0
        if (m > 0) return m.toLong()
        val t = ja.trim()
        return when {
            endRe.containsMatchIn(t) -> 250L
            contRe.containsMatchIn(t) -> 600L
            else -> 400L
        }
    }

    private var lastGoodLat = -1L
    private fun confirm(id: Long, ja: String, measure: Boolean = true) {
        finalized[id] = normJa(ja)
        if (finalized.size > 50) finalized.keys.sorted().take(25).forEach { finalized.remove(it) }
        val tConfirm = System.currentTimeMillis()
        var drafted = false
        translator?.final(ja, draft = { ko, _ ->
            // 구글 번역보다 먼저 온 기기 안 번역: 일단 보여주고, 구글 번역이 오면 교체
            main.post {
                if (finalized[id] != normJa(ja)) return@post
                overlay?.setKo(id, ko, false)
                if (measure && !drafted) { drafted = true; markLatency() }
                updateDebug()
            }
        }) { ko, trMs, _ ->
            main.post {
                if (finalized[id] != normJa(ja)) return@post // 그 사이 말이 이어져 문장이 바뀜
                lastTrMs = trMs
                overlay?.setKo(id, ko, true)
                if (measure) {
                    if (!drafted) markLatency()
                    if (lastPartialAtMs > 0) lastGoodLat = System.currentTimeMillis() - lastPartialAtMs
                }
                updateDebug()
                if (overlay?.isShown != true) showToast(ko, true)
            }
        }
    }

    private fun markLatency() {
        if (lastPartialAtMs == 0L) return
        val l = System.currentTimeMillis() - lastPartialAtMs
        if (l in 0..15000) { lastLatency = l; latencySum += l; latencyN++ }
    }

    private val normRe = Regex("[\\s、。！？!?,.・「」『』…〜~]")
    private fun normJa(s: String) = s.replace(normRe, "")

    @Volatile private var asrInfoStr = ""
    override fun asrInfo(s: String) { asrInfoStr = s; main.post { updateDebug() } }

    private fun updateDebug() {
        val tr = translator
        val lat = if (lastLatency < 0) "-" else "${lastLatency}ms (평균 ${if (latencyN > 0) latencySum / latencyN else 0})" +
            (if (lastGoodLat >= 0) " · 정식 ${lastGoodLat}ms" else "")
        val hit = (if (tr != null && tr.finals > 0) " · 미리번역 적중 ${tr.cacheHits}/${tr.finals}" else "") +
            (if (tr != null) " · 구글번역 ${tr.onlineCalls}회" else "")
        overlay?.setDebug(if (prefs.engine == "google") "말끝→한국어 $lat$hit · 번역 ${if (lastTrMs < 0) "-" else "${lastTrMs}ms"}\n구글 $asrInfoStr" else "${if (android.os.Process.is64Bit()) "64bit" else "32bit"} · 인식 ${lastAsrMs}ms (RTF ${"%.2f".format(lastRtf)}) · 번역 ${if (lastTrMs < 0) "-" else "${lastTrMs}ms"}")
    }

    private fun showToast(msg: String, long: Boolean) {
        val now = System.currentTimeMillis()
        lastToast?.cancel()
        lastToast = Toast.makeText(applicationContext, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT)
        lastToast?.show()
        lastToastAt = now
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("sub", "자막", NotificationManager.IMPORTANCE_LOW))
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, "sub")
            .setContentTitle("일본어 실시간 자막 켜짐")
            .setContentText("앱을 열어서 끌 수 있어요")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
