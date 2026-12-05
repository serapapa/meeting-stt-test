package kr.moduit.meetingapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 앱이 마이크를 직접 잡고(AudioRecord), 같은 소리를 기기 음성인식기(안드로이드 시스템 인텔리전스)에
 * 파이프로 넘겨 실시간 글자를 받는다. 필요하면 회의 후 화자 분리용으로 임시 PCM 파일에도 쓴다.
 */
class LiveRecognizer(
    private val ctx: Context,
    private val pcmFile: File?,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String, Long) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val rate = 16000
    @Volatile var running = false; private set
    @Volatile var level = 0; private set
    private var recorder: AudioRecord? = null
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var pipeOut: OutputStream? = null
    private var pipeRead: ParcelFileDescriptor? = null
    private val queue = LinkedBlockingQueue<ByteArray>(300)
    private var startAt = 0L
    private var consecutiveErrors = 0
    var engineLabel = ""; private set

    fun elapsedMs() = if (startAt == 0L) 0L else System.currentTimeMillis() - startAt

    fun start(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate * 2))
        } catch (e: SecurityException) { onStatus("마이크 권한이 없습니다"); return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); onStatus("마이크를 열 수 없습니다"); return false }
        recorder = rec
        running = true
        startAt = System.currentTimeMillis()
        rec.startRecording()
        thread(name = "record") {
            val buf = ByteArray(3200)
            val out = pcmFile?.let { FileOutputStream(it) }
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    out?.write(buf, 0, n)
                    var sum = 0.0; var i = 0
                    while (i + 1 < n) { val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toDouble(); sum += s * s; i += 2 }
                    level = min(100, (sqrt(sum / maxOf(n / 2, 1)) / 32768.0 * 800).toInt())
                    if (!queue.offer(buf.copyOf(n))) { queue.poll(); queue.offer(buf.copyOf(n)) }
                }
            } finally { try { out?.close() } catch (_: Exception) {} }
        }
        thread(name = "feed") {
            while (running) {
                val chunk = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val o = pipeOut ?: continue
                try { o.write(chunk); o.flush() } catch (_: IOException) {}
            }
        }
        createRecognizer()
        startSession()
        return true
    }

    fun stop() {
        running = false
        ui.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        closePipe()
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        level = 0
    }

    private fun createRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        val services = ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        val asv = services.firstOrNull { it.serviceInfo.packageName == "com.google.android.as" }
        recognizer = when {
            asv != null -> { engineLabel = "시스템 인텔리전스"; SpeechRecognizer.createSpeechRecognizer(ctx, ComponentName(asv.serviceInfo.packageName, asv.serviceInfo.name)) }
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> { engineLabel = "온디바이스"; SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) }
            else -> { engineLabel = "기본"; SpeechRecognizer.createSpeechRecognizer(ctx) }
        }
        recognizer?.setRecognitionListener(listener)
    }

    private fun closePipe() {
        val o = pipeOut; pipeOut = null
        try { o?.close() } catch (_: Exception) {}
        try { pipeRead?.close() } catch (_: Exception) {}
        pipeRead = null
    }

    private fun startSession() {
        val sr = recognizer ?: return
        closePipe()
        val p = ParcelFileDescriptor.createPipe()
        pipeRead = p[0]
        pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(p[1])
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, p[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        try { sr.startListening(intent) } catch (e: Exception) { onStatus("인식 시작 실패: ${e.message}") }
    }

    private fun restart(delay: Long, recreate: Boolean = false) {
        if (!running) return
        ui.postDelayed({
            if (!running) return@postDelayed
            try { recognizer?.cancel() } catch (_: Exception) {}
            if (recreate || recognizer == null) createRecognizer()
            startSession()
        }, delay)
    }

    private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { onStatus("듣는 중 · $engineLabel") }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(b: Bundle?) { val t = first(b); if (t.isNotEmpty()) { consecutiveErrors = 0; onPartial(t) } }
        override fun onResults(b: Bundle?) { onFinal(first(b), elapsedMs()); restart(100) }
        override fun onSegmentResults(b: Bundle) { consecutiveErrors = 0; onFinal(first(b), elapsedMs()) }
        override fun onEndOfSegmentedSession() { restart(100) }
        override fun onError(error: Int) {
            consecutiveErrors++
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) onStatus("인식 오류 $error — 다시 연결 중")
            if (consecutiveErrors >= 30) { onStatus("인식이 계속 실패해 멈췄습니다"); return }
            val busy = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
            restart(if (consecutiveErrors > 3) 1500 else 300, busy)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
