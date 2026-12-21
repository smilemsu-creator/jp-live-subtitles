package com.minsu.jpsub

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {

    companion object {
        const val REQ_CAPTURE = 2
        const val REQ_AUDIO = 3

        /** 첫 화면 업데이트 알림 */
        const val CHANGES = "b11: 지연 줄이기 — ①확정 때 기기 안 번역을 먼저 띄우고 구글 번역이 오면 교체(노란 글씨→흰 글씨) ②말이 잠깐 멈춘 순간 바로 미리 번역(적중률↑, 확정과 호출 공유) ③번역 호출 병렬화. 디버그줄에 '정식 ○ms' 추가"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var statusTv: TextView
    private lateinit var checkTv: TextView
    private lateinit var col: LinearLayout
    private var testOverlay: SubtitleOverlay? = null
    @Volatile private var busy = false
    private var newApkUrl: String? = null
    private var newVersion = ""
    private var newApkSize = 0L

    private val buttons = mutableMapOf<String, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        buildUi()
        refresh()
        checkUpdate(silent = true)
    }

    override fun onResume() {
        super.onResume()
        SubtitleService.listener = { msg -> setStatus(msg) }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        SubtitleService.listener = null
    }

    // ---------------- 화면 ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(20), dp(32), dp(20))
        }
        val title = TextView(this).apply {
            text = "일본어 → 한국어 실시간 자막   v${versionName()}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        val changes = TextView(this).apply {
            text = "🆕 $CHANGES"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#FFD27F"))
            setPadding(0, dp(4), 0, dp(8))
        }
        statusTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#9FE5FF"))
            setPadding(0, dp(4), 0, dp(4))
        }
        checkTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#DDDDDD"))
            setPadding(0, dp(4), 0, dp(10))
        }
        col.addView(title); col.addView(changes); col.addView(statusTv); col.addView(checkTv)

        btn("start", "▶ 자막 시작 (시작 후 홈으로 가서 TVer 등을 트세요)") { startFlow() }
        btn("stop", "■ 자막 끄기") { stopSub() }
        btn("test", "자막 테스트 (오버레이가 뜨는지 확인)") { testOverlayShow() }
        btn("engine", "") {
            prefs.engine = if (prefs.engine == "google") "local" else "google"; refresh(); restartHint()
        }
        btn("model", "") {
            prefs.modelId = Models.next(prefs.modelId).id; refresh(); restartHint()
        }
        btn("download", "음성 모델 미리 받기") { downloadModel(then = null) }
        btn("translator", "") {
            prefs.translator = when (prefs.translator) { "mlkit" -> "online"; "online" -> "off"; else -> "mlkit" }
            refresh(); restartHint()
        }
        btn("source", "") {
            prefs.source = if (prefs.source == "mic") "playback" else "mic"; refresh(); restartHint()
        }
        btn("showJa", "") { prefs.showJa = !prefs.showJa; refresh(); restartHint() }
        btn("font", "") { prefs.fontSize = (prefs.fontSize + 1) % 4; refresh(); restartHint() }
        btn("pos", "") { prefs.position = 1 - prefs.position; refresh(); restartHint() }
        btn("display", "") { prefs.displayMode = if (prefs.displayMode == "focus") "speed" else "focus"; refresh(); restartHint() }
        btn("dict", "") { prefs.useDict = !prefs.useDict; refresh(); restartHint() }
        btn("stable", "") {
            prefs.stableMs = when (prefs.stableMs) { -1 -> 300; 300 -> 450; 450 -> 700; 700 -> 0; else -> -1 }
            refresh(); restartHint()
        }
        btn("clause", "") { prefs.clauseLock = !prefs.clauseLock; refresh(); restartHint() }
        btn("fastPartial", "") { prefs.fastPartial = !prefs.fastPartial; refresh(); restartHint() }
        btn("spec", "") { prefs.speculative = !prefs.speculative; refresh(); restartHint() }
        btn("silence", "") {
            prefs.silenceMs = when (prefs.silenceMs) { 200 -> 300; 300 -> 500; 500 -> 800; else -> 200 }
            refresh(); restartHint()
        }
        btn("partial", "") {
            prefs.partialMs = when (prefs.partialMs) { 300 -> 400; 400 -> 700; 700 -> 1000; 1000 -> 0; else -> 300 }
            refresh(); restartHint()
        }
        btn("maxSpeech", "") {
            prefs.maxSpeechSec = when (prefs.maxSpeechSec) { 4 -> 6; 6 -> 8; 8 -> 12; else -> 4 }
            refresh(); restartHint()
        }
        btn("threads", "") { prefs.threads = prefs.threads % 4 + 1; refresh(); restartHint() }
        btn("debug", "") { prefs.debug = !prefs.debug; refresh(); restartHint() }
        btn("overlayPerm", "오버레이 권한 설정 열기") { openOverlaySettings() }
        btn("update", "업데이트 확인") { if (newApkUrl != null) installUpdate() else checkUpdate(silent = false) }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#12151F"))
            addView(col)
        })
        buttons["start"]?.requestFocus()
    }

    private fun btn(key: String, label: String, onClick: () -> Unit) {
        val b = Button(this).apply {
            text = label
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setOnClickListener { onClick() }
        }
        col.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        buttons[key] = b
    }

    private fun refresh() {
        buttons["engine"]?.text = "인식 엔진: " + if (prefs.engine == "google")
            "구글 온라인 (빠름·정확, 크롬캐스트 CPU 거의 안 씀)" else "기기 안 (오프라인, 크롬캐스트에선 느림)"
        val m = Models.byId(prefs.modelId)
        buttons["model"]?.text = "음성 모델: ${m.name}  ${if (Models.isReady(this, m)) "✓받음" else "✗안받음"}"
        buttons["translator"]?.text = "번역: ${prefs.translatorName()}"
        buttons["source"]?.text = "소리 입력: ${prefs.sourceName()}"
        buttons["showJa"]?.text = "일본어 원문 같이 보기: ${if (prefs.showJa) "켬" else "끔"}"
        buttons["font"]?.text = "글자 크기: ${prefs.fontName()}"
        buttons["pos"]?.text = "자막 위치: ${if (prefs.position == 0) "아래" else "위"}"
        buttons["display"]?.text = "자막 방식: " + if (prefs.displayMode == "focus")
            "집중 (말하는 중엔 일본어만, 한국어는 확정 때 한 번에)" else "속도 (중간 한국어도 계속 표시)"
        buttons["dict"]?.text = "이름 사전 (千鳥→치도리 등, 저장소 dict/names.txt): ${if (prefs.useDict) "켬" else "끔"}"
        buttons["stable"]?.text = "[구글] 문장 확정 기다림: " + when (prefs.stableMs) {
            -1 -> "자동 (です·ます 끝 0.25초 / けど·て 끝 0.6초 / 그 외 0.4초)"
            0 -> "끔 (구글 판단만)"
            else -> "${prefs.stableMs}ms 고정"
        }
        buttons["clause"]?.text = "[구글] 긴 말은 절(けど·から·です 등) 단위로 먼저 확정: ${if (prefs.clauseLock) "켬" else "끔"}"
        buttons["fastPartial"]?.text = "중간 자막을 기기 안 번역으로 먼저 보이기: ${if (prefs.fastPartial) "켬" else "끔"}"
        buttons["spec"]?.text = "말하는 도중 미리 번역해두기(확정 즉시 표시): ${if (prefs.speculative) "켬" else "끔"}"
        buttons["silence"]?.text = "[기기 안] 문장 끊는 침묵: ${prefs.silenceMs}ms (짧을수록 빨리 확정)"
        buttons["partial"]?.text = "중간 자막 간격: ${if (prefs.partialMs == 0) "끔" else "${prefs.partialMs}ms (짧을수록 빠름·CPU↑)"}"
        buttons["maxSpeech"]?.text = "한 문장 최대 길이: ${prefs.maxSpeechSec}초"
        buttons["threads"]?.text = "인식 CPU 코어 수: ${prefs.threads}"
        buttons["debug"]?.text = "디버그 정보(지연 시간·소리 크기) 표시: ${if (prefs.debug) "켬" else "끔"}"
        buttons["update"]?.text = if (newApkUrl != null) "⬆ 새 버전 $newVersion 설치하기" else "업데이트 확인"

        val overlayOk = Settings.canDrawOverlays(this)
        val audioOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val sb = StringBuilder()
        sb.append("자막 상태: ${if (SubtitleService.running) "켜짐 🟢" else "꺼짐"}\n")
        sb.append("오버레이(다른 앱 위 표시) 권한: ${if (overlayOk) "✓" else "✗ 없음"}\n")
        if (!overlayOk) {
            sb.append("   → 위 '오버레이 권한 설정 열기'가 안 되면 개발자 옵션 무선 디버깅 연결 후:\n")
            sb.append("     adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow\n")
        }
        sb.append("녹음 권한: ${if (audioOk) "✓" else "✗ (시작할 때 물어봐요)"}\n")
        sb.append("음성 구간 모델: ${if (Models.vadReady(this)) "✓" else "✗ (시작할 때 자동으로 받음)"}\n")
        sb.append("기기: ${Build.MANUFACTURER} ${Build.MODEL} / 안드로이드 ${Build.VERSION.RELEASE} / ${Build.SUPPORTED_ABIS.joinToString()}")
        checkTv.text = sb.toString()
        if (SubtitleService.lastStatus.isNotEmpty() && statusTv.text.isNullOrEmpty()) statusTv.text = SubtitleService.lastStatus
    }

    private fun setStatus(msg: String) = main.post { statusTv.text = msg; refresh() }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun restartHint() {
        if (SubtitleService.running) toast("바꾼 설정은 자막을 껐다 켜면 적용돼요")
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    private fun versionCode(): Long = runCatching {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    }.getOrDefault(0L)

    // ---------------- 시작 / 정지 ----------------

    private fun startFlow() {
        if (busy) { toast("준비 중이에요, 잠시만요"); return }
        if (SubtitleService.running) { toast("이미 켜져 있어요. 끄고 다시 켜려면 '자막 끄기' 먼저"); return }
        if (!Settings.canDrawOverlays(this)) {
            toast("⚠ 오버레이 권한이 없어요. 일단 토스트로 자막을 보여줄게요 (권한 안내는 화면 참고)")
        }
        val m = Models.byId(prefs.modelId)
        if (prefs.engine == "local" && (!Models.isReady(this, m) || !Models.vadReady(this))) {
            downloadModel(then = { startFlow() }); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO); return
        }
        if (prefs.source == "mic") {
            launchService(null, 0)
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            setStatus("캡처 동의 창을 띄우는 중… (뜨면 '시작/허용'을 누르세요)")
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (e: ActivityNotFoundException) {
            setStatus("❌ 이 기기에는 소리 캡처 동의 화면이 없어요.\n" +
                "   개발자 옵션 무선 디버깅으로: adb shell appops set $packageName PROJECT_MEDIA allow\n" +
                "   그래도 안 되면 '소리 입력: 마이크'로 바꿔서 폰에서 쓰는 방식으로.")
        } catch (e: Exception) {
            setStatus("❌ 캡처 요청 실패: ${e.message}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startFlow()
            else setStatus("❌ 녹음 권한이 없으면 소리를 받을 수 없어요 (재생음 캡처도 이 권한이 필요)")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            launchService(data, resultCode)
        } else {
            setStatus("❌ 캡처를 허용하지 않았어요 (결과 코드 $resultCode)")
        }
    }

    private fun launchService(data: Intent?, code: Int) {
        val i = Intent(this, SubtitleService::class.java).setAction(SubtitleService.ACTION_START)
        if (data != null) i.putExtra(SubtitleService.EXTRA_CODE, code).putExtra(SubtitleService.EXTRA_DATA, data)
        try {
            startForegroundService(i)
        } catch (e: Exception) {
            setStatus("❌ 서비스 시작 실패: ${e.message}"); return
        }
        setStatus("자막 켜는 중… 홈 화면으로 갈게요. TVer 등을 틀어보세요")
        main.postDelayed({
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }, 1500)
    }

    private fun stopSub() {
        startService(Intent(this, SubtitleService::class.java).setAction(SubtitleService.ACTION_STOP))
        main.postDelayed({ refresh() }, 500)
    }

    // ---------------- 모델 받기 ----------------

    private fun downloadModel(then: (() -> Unit)?) {
        if (busy) return
        busy = true
        val m = Models.byId(prefs.modelId)
        Thread {
            try {
                Models.ensure(this, m) { msg -> setStatus(msg) }
                setStatus("✓ ${m.name} 준비됨")
                busy = false
                if (then != null) main.post { then() }
            } catch (e: Exception) {
                setStatus("❌ 모델 받기 실패: ${e.message}\n   인터넷 연결 확인 후 다시 시도")
                busy = false
            }
            main.post { refresh() }
        }.start()
    }

    // ---------------- 테스트 / 권한 ----------------

    private fun testOverlayShow() {
        val ov = SubtitleOverlay(this, prefs)
        if (!ov.show()) {
            setStatus("✗ 오버레이를 띄울 수 없음 — 권한이 없어요. 아래 안내대로 권한을 주세요.")
            return
        }
        testOverlay?.hide()
        testOverlay = ov
        ov.demo()
        setStatus("✓ 오버레이 OK — 화면 아래(위)에 테스트 자막이 8초간 보여요")
        main.postDelayed({ ov.hide(); if (testOverlay === ov) testOverlay = null }, 8000)
    }

    private fun openOverlaySettings() {
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent("android.settings.MANAGE_SPECIAL_APP_ACCESS"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in tries) {
            try { startActivity(i); return } catch (_: Exception) {}
        }
        setStatus("✗ 설정 화면을 열 수 없어요 — 화면의 adb 명령으로 권한을 주세요")
    }

    // ---------------- 업데이트 ----------------

    private fun checkUpdate(silent: Boolean) {
        Thread {
            try {
                val c = URL("https://api.github.com/repos/${Models.REPO}/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                val body = c.inputStream.bufferedReader().readText()
                c.disconnect()
                val j = JSONObject(body)
                val tag = j.optString("tag_name") // 예: b12
                val num = tag.filter { it.isDigit() }.toLongOrNull() ?: 0L
                val assets = j.optJSONArray("assets")
                var url: String? = null
                if (assets != null) for (k in 0 until assets.length()) {
                    val a = assets.getJSONObject(k)
                    if (a.optString("name").endsWith(".apk")) {
                        url = a.optString("browser_download_url"); newApkSize = a.optLong("size")
                    }
                }
                if (num > versionCode() && url != null) {
                    newApkUrl = url; newVersion = tag
                    setStatus("⬆ 새 버전 $tag 있어요 → '새 버전 설치하기'")
                } else if (!silent) {
                    setStatus("최신 버전이에요 (${versionName()})")
                }
            } catch (e: Exception) {
                if (!silent) setStatus("업데이트 확인 실패: ${e.message}")
            }
            main.post { refresh() }
        }.start()
    }

    private fun installUpdate() {
        if (!packageManager.canRequestPackageInstalls()) {
            setStatus("이 앱이 앱을 설치할 수 있게 허용해 주세요 (설정 화면이 열리면 켜고 돌아오기)")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                setStatus("설정 > 앱 > 보안 및 제한 > 출처를 알 수 없는 앱 에서 '일본어 자막'을 허용해 주세요")
            }
            return
        }
        val url = newApkUrl ?: return
        if (busy) return
        busy = true
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val f = File(dir, "jpsub.apk")
                Models.download(url, f) { d, t -> setStatus("새 버전 받는 중 ${if (t > 0) d * 100 / t else 0}%") }
                if (newApkSize > 0 && f.length() != newApkSize) throw Exception("받은 파일 크기가 다름 (${f.length()}/$newApkSize)")
                setStatus("설치 준비 중…")
                val pi = packageManager.packageInstaller
                val params = android.content.pm.PackageInstaller.SessionParams(
                    android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sid = pi.createSession(params)
                pi.openSession(sid).use { s ->
                    f.inputStream().use { inp ->
                        s.openWrite("jpsub.apk", 0, f.length()).use { out ->
                            inp.copyTo(out, 256 * 1024)
                            s.fsync(out)
                        }
                    }
                    val pend = android.app.PendingIntent.getBroadcast(
                        this, sid, Intent(this, InstallReceiver::class.java),
                        android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                    s.commit(pend.intentSender)
                }
                setStatus("설치 확인 창이 뜨면 '업데이트/설치'를 누르세요")
            } catch (e: Exception) {
                setStatus("❌ 업데이트 실패: ${e.message}")
            }
            busy = false
        }.start()
    }
}
