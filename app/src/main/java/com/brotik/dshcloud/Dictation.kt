package com.brotik.dshcloud

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Диктовка в DshApp: пишем m4a (AAC) → Groq Whisper → вставляем текст в поле ввода DSH.
 *
 * Почему так, а не через системный распознаватель: на CPH2745 системный сервис
 * распознавания привязан к движку только с английским, русский он игнорирует.
 * Groq обходит это полностью — язык задаётся в запросе.
 *
 * Ключ Groq живёт в настройках приложения (SharedPreferences), в APK его нет.
 */
class Dictation(
    private val context: Context,
    private val web: WebView,
    private val onState: (Boolean) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    companion object {
        private const val GROQ_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        private const val MODEL = "whisper-large-v3"
        private const val LANG = "ru"
        private const val MAX_SPEECH_MS = 10 * 60 * 1000
        const val PREFS = "dsh"
        const val KEY_GROQ = "groq_key"
    }

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L
    private val main = Handler(Looper.getMainLooper())

    val isRecording: Boolean get() = recorder != null

    /** Одна кнопка: запись/стоп. */
    fun toggle() {
        if (isRecording) stop() else start()
    }

    /** Старт записи. Разрешение на микрофон проверяет вызывающий. */
    fun start() {
        if (recorder != null) return
        val key = groqKey(context)
        if (key.isEmpty()) {
            onMessage("Нет ключа Groq — открой ⋯ → «Ключ Groq» и вставь его.")
            return
        }
        val out = File(context.cacheDir, "dictation-" + System.currentTimeMillis() + ".m4a")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(16000)
            rec.setAudioChannels(1)
            rec.setAudioEncodingBitRate(64000)
            rec.setOutputFile(out.absolutePath)
            rec.prepare()
            rec.start()
        } catch (e: Exception) {
            runCatching { rec.release() }
            runCatching { out.delete() }
            onMessage("Микрофон не открылся: " + (e.message ?: "ошибка"))
            return
        }
        recorder = rec
        file = out
        startedAt = System.currentTimeMillis()
        onState(true)
        // Страховка от «забыл нажать»: сами останавливаем на 10 минутах.
        main.postDelayed(stopRunnable, MAX_SPEECH_MS.toLong())
    }

    /** Стоп записи и распознавание. */
    fun stop() {
        val rec = recorder ?: return
        recorder = null
        main.removeCallbacks(stopRunnable)
        onState(false)
        val out = file
        file = null
        val elapsed = System.currentTimeMillis() - startedAt
        try {
            rec.stop()
        } catch (e: Exception) {
            runCatching { rec.release() }
            runCatching { out?.delete() }
            onMessage("Запись сорвалась, попробуй ещё раз.")
            return
        }
        runCatching { rec.release() }
        if (out == null || !out.exists() || out.length() < 1024 || elapsed < 700) {
            runCatching { out?.delete() }
            onMessage("Слишком коротко — скажи фразу и нажми ещё раз.")
            return
        }
        onMessage("🎤 Распознаю…")
        Thread { transcribe(out) }.start()
    }

    fun cancel() {
        val rec = recorder ?: return
        recorder = null
        main.removeCallbacks(stopRunnable)
        onState(false)
        runCatching { rec.stop() }
        runCatching { rec.release() }
        runCatching { file?.delete() }
        file = null
    }

    private val stopRunnable = Runnable { stop() }

    private fun transcribe(out: File) {
        val key = groqKey(context)
        val result = runCatching { postToGroq(out, key) }
        runCatching { out.delete() }
        main.post {
            result.onSuccess { text ->
                when {
                    text.isBlank() -> onMessage("Речи не разобрал — попробуй ближе к микрофону.")
                    else -> insert(text)
                }
            }.onFailure { e ->
                onMessage("Распознавание: " + (e.message ?: "ошибка сети"))
            }
        }
    }

    /** Вставка текста в поле ввода DSH (contenteditable). */
    private fun insert(text: String) {
        val js = """
            (function(t){
              var el = document.querySelector('[contenteditable="true"]');
              if (!el) return 'noel';
              el.focus();
              var sel = window.getSelection();
              var r = document.createRange();
              r.selectNodeContents(el);
              r.collapse(false);
              sel.removeAllRanges();
              sel.addRange(r);
              var ok = false;
              try { ok = document.execCommand('insertText', false, t); } catch (e) { ok = false; }
              var got = (el.innerText || el.textContent || '');
              if (!got.trim()) return 'fail';
              return ok ? 'ok' : 'text';
            })(${JSONObject.quote(text)});
        """.trimIndent()
        web.evaluateJavascript(js) { raw ->
            val status = (raw ?: "").trim().trim('"')
            if (status == "fail" || status == "noel") {
                copyToClipboard(text)
                onMessage("Поле ввода не найдено — текст в буфере, вставь вручную.")
            } else {
                onMessage("🎤 Готово, проверь текст в поле ввода.")
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Кентяра", text))
    }

    /** Multipart POST в Groq; возвращает распознанный текст. */
    private fun postToGroq(audio: File, key: String): String {
        val boundary = "----dsh" + System.nanoTime()
        val url = URL(GROQ_URL)
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 20000
            conn.readTimeout = 120000
            conn.setRequestProperty("Authorization", "Bearer " + key)
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary)
            // Без внятного User-Agent Cloudflare перед Groq отдаёт 403 (error code 1010).
            conn.setRequestProperty("User-Agent", "DshApp/1.0 (Android) Dictation")
            conn.outputStream.use { os ->
                fun part(name: String, value: String) {
                    os.write(("--" + boundary + "\r\n").toByteArray())
                    os.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").toByteArray())
                    os.write(value.toByteArray())
                    os.write("\r\n".toByteArray())
                }
                part("model", MODEL)
                part("language", LANG)
                part("response_format", "json")
                part("temperature", "0")
                os.write(("--" + boundary + "\r\n").toByteArray())
                os.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + audio.name + "\"\r\n").toByteArray())
                os.write("Content-Type: audio/mp4\r\n\r\n".toByteArray())
                audio.inputStream().use { it.copyTo(os) }
                os.write("\r\n".toByteArray())
                os.write(("--" + boundary + "--\r\n").toByteArray())
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw IllegalStateException("HTTP " + code + ": " + body.take(160))
            }
            return JSONObject(body).optString("text", "").trim()
        } finally {
            conn.disconnect()
        }
    }
}

/** Ключ Groq из настроек приложения. */
internal fun groqKey(context: Context): String =
    context.getSharedPreferences(Dictation.PREFS, Context.MODE_PRIVATE)
        .getString(Dictation.KEY_GROQ, "")?.trim() ?: ""
