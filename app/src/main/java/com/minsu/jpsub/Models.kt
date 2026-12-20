package com.minsu.jpsub

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class AsrModel(
    val id: String,
    val name: String,
    val dir: String,
    val build: (String) -> OfflineModelConfig,
)

/** 일본어 음성인식 모델 목록. 파일은 이 저장소의 models 릴리스에서 받는다. */
object Models {
    const val REPO = "smilemsu-creator/jp-live-subtitles"
    const val BASE = "https://github.com/$REPO/releases/download/models"
    const val DEFAULT_ID = "moonshine-base"

    val list = listOf(
        AsrModel("moonshine-base", "Moonshine Base 일본어 (빠름·추천)",
            "sherpa-onnx-moonshine-base-ja-quantized-2026-02-27") { d ->
            OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    encoder = "$d/encoder_model.ort",
                    mergedDecoder = "$d/decoder_model_merged.ort",
                ),
                tokens = "$d/tokens.txt",
            )
        },
        AsrModel("moonshine-tiny", "Moonshine Tiny 일본어 (가장 빠름·정확도↓)",
            "sherpa-onnx-moonshine-tiny-ja-quantized-2026-02-27") { d ->
            OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    encoder = "$d/encoder_model.ort",
                    mergedDecoder = "$d/decoder_model_merged.ort",
                ),
                tokens = "$d/tokens.txt",
            )
        },
        AsrModel("sensevoice", "SenseVoice (다국어·무거움)",
            "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09") { d ->
            OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = "$d/model.int8.onnx",
                    language = "ja",
                    useInverseTextNormalization = true,
                ),
                tokens = "$d/tokens.txt",
            )
        },
        AsrModel("reazon", "ReazonSpeech 일본어 전용 (정확·느림)",
            "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01") { d ->
            OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "$d/encoder-epoch-99-avg-1.int8.onnx",
                    decoder = "$d/decoder-epoch-99-avg-1.onnx",
                    joiner = "$d/joiner-epoch-99-avg-1.int8.onnx",
                ),
                tokens = "$d/tokens.txt",
                modelType = "transducer",
            )
        },
    )

    fun byId(id: String): AsrModel = list.firstOrNull { it.id == id } ?: list.first()
    fun next(id: String): AsrModel {
        val i = list.indexOfFirst { it.id == id }
        return list[(i + 1) % list.size]
    }

    fun root(c: Context) = File(c.filesDir, "models").apply { mkdirs() }
    fun dir(c: Context, m: AsrModel) = File(root(c), m.dir)
    fun vadFile(c: Context) = File(root(c), "silero_vad.onnx")
    fun isReady(c: Context, m: AsrModel) = File(dir(c, m), ".ok").exists()
    fun vadReady(c: Context) = vadFile(c).length() > 100_000

    /** 막히는 작업. 백그라운드 스레드에서 부를 것. */
    fun ensure(c: Context, m: AsrModel, progress: (String) -> Unit) {
        if (!vadReady(c)) {
            val tmp = File(root(c), "silero_vad.onnx.part")
            download("$BASE/silero_vad.onnx", tmp) { done, total ->
                progress("음성 구간 모델 받는 중 ${pct(done, total)}")
            }
            tmp.renameTo(vadFile(c))
        }
        if (!isReady(c, m)) {
            val zip = File(root(c), "${m.dir}.zip.part")
            download("$BASE/${m.dir}.zip", zip) { done, total ->
                progress("${m.name} 받는 중 ${pct(done, total)}")
            }
            progress("압축 푸는 중…")
            val out = dir(c, m)
            out.deleteRecursively()
            out.mkdirs()
            unzip(zip, out)
            zip.delete()
            File(out, ".ok").writeText("ok")
        }
        progress("모델 준비 완료")
    }

    private fun pct(done: Long, total: Long): String =
        if (total > 0) "${done * 100 / total}% (${done / 1_048_576}/${total / 1_048_576}MB)"
        else "${done / 1_048_576}MB"

    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        var u = URL(url)
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = u.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "jpsub")
            val code = conn.responseCode
            if (code in 300..399 && hops < 8) {
                val loc = conn.getHeaderField("Location") ?: throw Exception("redirect without location")
                u = URL(u, loc)
                conn.disconnect()
                hops++
                continue
            }
            if (code != 200) throw Exception("HTTP $code : $url")
            break
        }
        val total = conn.contentLengthLong
        var done = 0L
        var last = 0L
        conn.inputStream.use { inp ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - last > 500) { last = now; onProgress(done, total) }
                }
            }
        }
        conn.disconnect()
        if (total > 0 && done != total) throw Exception("다운로드가 중간에 끊김 ($done/$total)")
    }

    private fun unzip(zip: File, outDir: File) {
        val base = outDir.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                val f = File(outDir, e.name)
                if (!f.canonicalPath.startsWith(base)) continue
                if (e.isDirectory) { f.mkdirs(); continue }
                f.parentFile?.mkdirs()
                FileOutputStream(f).use { zis.copyTo(it, 256 * 1024) }
            }
        }
    }
}
