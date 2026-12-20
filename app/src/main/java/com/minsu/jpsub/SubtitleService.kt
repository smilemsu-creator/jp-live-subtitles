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
        translator = SubTranslator(prefs.translator).also { tr ->
            tr.onError = { msg -> status(msg, true) }
            if (prefs.translator != "off") {
                status("⏳ 번역 모델 확인/받는 중… (처음엔 1~2분)", true)
                tr.prepare { ok, msg -> status(if (ok) "✅ $msg" else "❌ $msg", true) }
            }
        }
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

    override fun recognized(id: Long, ja: String, isFinal: Boolean, ms: Long, audioSec: Float) {
        lastAsrMs = ms
        if (audioSec > 0) lastRtf = ms / 1000f / audioSec
        main.post {
            overlay?.setJa(id, ja, isFinal)
            updateDebug()
            if (prefs.translator == "off" && isFinal && overlay?.isShown != true) showToast(ja, true)
        }
        // 중간 결과 번역은 0.4초에 한 번만 (구글 인식은 중간 결과가 아주 자주 옴)
        val now = System.currentTimeMillis()
        if (!isFinal && now - lastPartialTrAt < 400) return
        if (!isFinal) lastPartialTrAt = now
        translator?.translate(ja, isFinal, id) { ko, trMs ->
            lastTrMs = trMs
            main.post {
                overlay?.setKo(id, ko, isFinal)
                updateDebug()
                if (isFinal && overlay?.isShown != true) showToast(ko, true)
            }
        }
    }

    @Volatile private var asrInfoStr = ""
    override fun asrInfo(s: String) { asrInfoStr = s; main.post { updateDebug() } }

    private fun updateDebug() {
        overlay?.setDebug(if (prefs.engine == "google") "구글 인식 · $asrInfoStr · 번역 ${if (lastTrMs < 0) "-" else "${lastTrMs}ms"}" else "${if (android.os.Process.is64Bit()) "64bit" else "32bit"} · 인식 ${lastAsrMs}ms (RTF ${"%.2f".format(lastRtf)}) · 번역 ${if (lastTrMs < 0) "-" else "${lastTrMs}ms"}")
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
