package kr.moduit.srtest

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.sqrt

class MainActivity : Activity() {

    private data class Engine(val label: String, val component: ComponentName?, val onDevice: Boolean)

    private val ui = Handler(Looper.getMainLooper())
    private val rate = 16000

    private lateinit var engineSpinner: Spinner
    private lateinit var modeSpinner: Spinner
    private lateinit var startBtn: Button
    private lateinit var playBtn: Button
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var partialView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var meter: ProgressBar

    private var engines = listOf<Engine>()

    @Volatile private var running = false
    private var recognizer: SpeechRecognizer? = null
    private var recorder: AudioRecord? = null
    @Volatile private var pipeOut: OutputStream? = null
    private var pipeRead: ParcelFileDescriptor? = null
    private val queue = LinkedBlockingQueue<ByteArray>(300)
    private var pcmFile: File? = null
    @Volatile private var level = 0
    @Volatile private var pcmBytes = 0L
    @Volatile private var dropped = 0

    private var startAt = 0L
    private var finals = 0
    private var restarts = 0
    private var errors = 0
    private var consecutiveErrors = 0
    private var lastPartial = ""
    private var savedUri: Uri? = null
    private var player: MediaPlayer? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        loadEngines()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        val def = Settings.Secure.getString(contentResolver, "voice_recognition_service")
        log("기기 기본 음성인식 엔진: " + (def ?: "알 수 없음"))
        log("음성인식 사용 가능: " + SpeechRecognizer.isRecognitionAvailable(this) +
            ", 온디바이스 인식 가능: " + SpeechRecognizer.isOnDeviceRecognitionAvailable(this))
    }

    // ---------- 화면 ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.parseColor("#F7F8FA"))
        }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 14f; setTextColor(Color.parseColor("#6B7482")) }
        root.addView(TextView(this).apply {
            text = "음성인식 + 녹음 동시 시험"; textSize = 20f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D2430"))
        })
        root.addView(label("음성인식 엔진"))
        engineSpinner = Spinner(this); root.addView(engineSpinner)
        root.addView(label("방식"))
        modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("앱이 녹음하고 같은 소리를 인식기에 넘김 (핵심 시험)", "인식기 단독, 녹음 없음 (비교용)"))
        }
        root.addView(modeSpinner)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startBtn = Button(this).apply { text = "시작"; setOnClickListener { if (running) stopTest() else startTest() } }
        playBtn = Button(this).apply { text = "녹음 듣기"; isEnabled = false; setOnClickListener { togglePlay() } }
        row.addView(startBtn); row.addView(playBtn)
        root.addView(row)

        statusView = TextView(this).apply { text = "상태: 대기"; textSize = 16f; setTextColor(Color.parseColor("#1D2430")) }
        root.addView(statusView)
        statsView = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#1D2430")) }
        root.addView(statsView)
        root.addView(label("녹음 쪽 소리 크기"))
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(meter)
        partialView = TextView(this).apply { textSize = 16f; setTextColor(Color.parseColor("#8A93A0")) }
        root.addView(partialView)

        logView = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#1D2430")); setTextIsSelectable(true) }
        logScroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(logView)
        }
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        updateStats()
    }

    private fun loadEngines() {
        val list = mutableListOf(
            Engine("기기 기본 인식기", null, false),
            Engine("온디바이스 인식기", null, true)
        )
        val services = packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        for (s in services) {
            val si = s.serviceInfo
            list.add(Engine(s.loadLabel(packageManager).toString() + " (" + si.packageName + ")",
                ComponentName(si.packageName, si.name), false))
        }
        engines = list
        engineSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.label })
        log("설치된 음성인식 서비스 " + services.size + "개: " + services.joinToString(", ") { it.serviceInfo.packageName })
    }

    private fun log(msg: String) {
        ui.post {
            logView.append(timeFmt.format(Date()) + "  " + msg + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun updateStats() {
        val sec = if (startAt > 0) (System.currentTimeMillis() - startAt) / 1000 else 0
        statsView.text = "경과 %d:%02d   확정 문장 %d   재시작 %d   오류 %d\n녹음 %d KB   인식기에 못 넘긴 조각 %d".format(
            sec / 60, sec % 60, finals, restarts, errors, pcmBytes / 1024, dropped)
    }

    private val ticker = object : Runnable {
        override fun run() {
            meter.progress = level
            updateStats()
            if (running) ui.postDelayed(this, 200)
        }
    }

    // ---------- 시험 시작/종료 ----------
    private fun startTest() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        stopPlay()
        running = true
        finals = 0; restarts = 0; errors = 0; consecutiveErrors = 0; dropped = 0; pcmBytes = 0; level = 0
        savedUri = null; playBtn.isEnabled = false
        startAt = System.currentTimeMillis()
        startBtn.text = "중지"
        engineSpinner.isEnabled = false; modeSpinner.isEnabled = false
        val withRec = modeSpinner.selectedItemPosition == 0
        log("시험 시작 — " + engines[engineSpinner.selectedItemPosition].label + " / " + (if (withRec) "녹음+넘김" else "인식기 단독"))
        if (withRec) startRecording()
        createRecognizer()
        startSession()
        ui.post(ticker)
    }

    private fun stopTest() {
        running = false
        startBtn.text = "시작"
        engineSpinner.isEnabled = true; modeSpinner.isEnabled = true
        ui.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        closePipe()
        val hadRec = recorder != null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        level = 0; meter.progress = 0
        partialView.text = ""
        updateStats()
        if (hadRec) thread { Thread.sleep(400); saveWav() }
        log("시험 종료 — 확정 문장 $finals, 재시작 $restarts, 오류 $errors, 녹음 ${pcmBytes / 1024}KB, 못 넘긴 조각 $dropped")
        statusView.text = "상태: 중지됨"
    }

    // ---------- 녹음 ----------
    private fun startRecording() {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate * 2))
        } catch (e: SecurityException) { log("녹음 권한 없음"); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { log("녹음기 초기화 실패"); rec.release(); return }
        recorder = rec
        queue.clear()
        val file = File(cacheDir, "rec.pcm"); pcmFile = file
        rec.startRecording()
        log("녹음 시작")
        thread(name = "record") {
            val buf = ByteArray(3200) // 100ms
            FileOutputStream(file).use { out ->
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    out.write(buf, 0, n)
                    pcmBytes += n
                    val bb = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
                    var sum = 0.0; var cnt = 0
                    while (bb.remaining() >= 2) { val s = bb.short.toDouble(); sum += s * s; cnt++ }
                    level = min(100, (sqrt(sum / maxOf(cnt, 1)) / 32768.0 * 800).toInt())
                    if (!queue.offer(buf.copyOf(n))) { queue.poll(); queue.offer(buf.copyOf(n)); dropped++ }
                }
            }
        }
        thread(name = "feed") {
            while (running) {
                val chunk = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val out = pipeOut ?: continue
                try { out.write(chunk); out.flush() } catch (_: IOException) { /* 세션 교체 중 */ }
            }
        }
    }

    private fun closePipe() {
        val out = pipeOut; pipeOut = null
        try { out?.close() } catch (_: Exception) {}
        try { pipeRead?.close() } catch (_: Exception) {}
        pipeRead = null
    }

    private fun saveWav() {
        val file = pcmFile ?: return
        val name = "srtest_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).format(Date()) + ".wav"
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out ->
                val len = file.length()
                out.write(wavHeader(len))
                file.inputStream().use { it.copyTo(out) }
            }
            savedUri = uri
            log("녹음 파일 저장: 다운로드 폴더 / $name")
            ui.post { playBtn.isEnabled = true }
        } catch (e: Exception) { log("녹음 저장 실패: " + e.message) }
    }

    private fun wavHeader(dataLen: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + dataLen).toInt()); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(1)
        b.putInt(rate); b.putInt(rate * 2); b.putShort(2); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(dataLen.toInt())
        return b.array()
    }

    private fun togglePlay() {
        if (player != null) { stopPlay(); return }
        val uri = savedUri ?: return
        player = MediaPlayer().apply {
            setDataSource(this@MainActivity, uri)
            setOnCompletionListener { stopPlay() }
            prepare(); start()
        }
        playBtn.text = "멈춤"
    }

    private fun stopPlay() {
        try { player?.stop() } catch (_: Exception) {}
        player?.release(); player = null
        playBtn.text = "녹음 듣기"
    }

    // ---------- 음성인식 ----------
    private fun createRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        val e = engines[engineSpinner.selectedItemPosition]
        recognizer = try {
            when {
                e.onDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                e.component != null -> SpeechRecognizer.createSpeechRecognizer(this, e.component)
                else -> SpeechRecognizer.createSpeechRecognizer(this)
            }
        } catch (ex: Exception) { log("인식기 생성 실패: " + ex.message); null }
        recognizer?.setRecognitionListener(listener)
    }

    private fun startSession() {
        val sr = recognizer ?: return
        closePipe()
        val withRec = recorder != null
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (withRec) {
                val p = ParcelFileDescriptor.createPipe()
                pipeRead = p[0]
                pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(p[1])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, p[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
        }
        try { sr.startListening(intent) } catch (ex: Exception) { log("인식 시작 실패: " + ex.message) }
    }

    private fun restartSession(delay: Long, recreate: Boolean = false) {
        if (!running) return
        ui.postDelayed({
            if (!running) return@postDelayed
            restarts++
            try { recognizer?.cancel() } catch (_: Exception) {}
            if (recreate || recognizer == null) createRecognizer()
            startSession()
        }, delay)
    }

    private fun addFinal(b: Bundle?) {
        val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            finals++; consecutiveErrors = 0
            log("▶ $text")
        } else if (lastPartial.isNotEmpty()) {
            log("▷ $lastPartial (임시 글자로 끝남)")
        }
        lastPartial = ""; partialView.text = ""
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { statusView.text = "상태: 듣는 중" }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            if (recorder == null) level = min(100, maxOf(0, ((rmsdB + 2) * 8).toInt()))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(b: Bundle?) {
            val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (t.isNotEmpty()) { lastPartial = t; partialView.text = t; consecutiveErrors = 0 }
        }
        override fun onResults(b: Bundle?) {
            addFinal(b)
            restartSession(100)
        }
        override fun onSegmentResults(b: Bundle) { addFinal(b) }
        override fun onEndOfSegmentedSession() {
            log("인식 구간 종료 — 다시 시작")
            restartSession(100)
        }
        override fun onError(error: Int) {
            errors++; consecutiveErrors++
            val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!quiet || consecutiveErrors <= 2) log("오류 $error: " + errorName(error))
            if (consecutiveErrors >= 30) {
                log("오류가 연속 30번 나서 인식을 멈춥니다 (녹음은 계속)")
                statusView.text = "상태: 인식 멈춤 (녹음 중)"
                return
            }
            val busy = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
            restartSession(if (consecutiveErrors > 3) 1500 else 300, recreate = busy)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun errorName(e: Int) = when (e) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 시간 초과"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크 오류"
        SpeechRecognizer.ERROR_AUDIO -> "오디오 오류 (소리를 못 받음)"
        SpeechRecognizer.ERROR_SERVER -> "서버 오류"
        SpeechRecognizer.ERROR_CLIENT -> "앱 쪽 오류"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말소리 없음"
        SpeechRecognizer.ERROR_NO_MATCH -> "알아들은 말 없음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기가 사용 중"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "권한 부족"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "요청이 너무 많음"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "인식 서비스 연결 끊김"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "한국어 미지원"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "한국어 모델 없음 (내려받기 필요)"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "지원 여부 확인 불가"
        else -> "알 수 없는 오류"
    }

    override fun onDestroy() {
        if (running) stopTest()
        stopPlay()
        super.onDestroy()
    }
}
