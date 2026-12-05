package kr.moduit.meetingapp

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 회의 후 화자 분리 (기기 안에서, sherpa-onnx).
 * 임시 PCM(16kHz·모노·16bit)을 20분 조각(2분 겹침)으로 나눠 분석하고,
 * 겹친 구간에서 같은 시간대를 말한 화자끼리 이어 붙여 회의 전체 화자 번호를 만든다.
 */
object Speakers {
    data class Seg(val startMs: Long, val endMs: Long, val spk: Int)
    data class Utt(val ms: Long, var spk: Int, val text: String)

    private const val RATE = 16000
    private const val CHUNK_SEC = 20 * 60
    private const val OVERLAP_SEC = 2 * 60

    fun diarize(ctx: Context, pcm: File, progress: (String) -> Unit): List<Seg> {
        val totalSamples = (pcm.length() / 2).toInt()
        if (totalSamples < RATE * 5) return emptyList()
        val cfg = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = "segmentation.onnx"), numThreads = 4),
            embedding = SpeakerEmbeddingExtractorConfig(model = "embedding.onnx", numThreads = 4),
            clustering = FastClusteringConfig(numClusters = -1, threshold = 0.5f),
            minDurationOn = 0.3f, minDurationOff = 0.5f,
        )
        val sd = OfflineSpeakerDiarization(ctx.assets, cfg)
        try {
            val step = (CHUNK_SEC - OVERLAP_SEC) * RATE
            val starts = ArrayList<Int>()
            var s = 0
            while (true) { starts.add(s); if (s + CHUNK_SEC * RATE >= totalSamples) break; s += step }
            val global = ArrayList<Seg>()
            var nextId = 0
            RandomAccessFile(pcm, "r").use { raf ->
                starts.forEachIndexed { ci, st ->
                    val len = minOf(CHUNK_SEC * RATE, totalSamples - st)
                    val bytes = ByteArray(len * 2)
                    raf.seek(st.toLong() * 2); raf.readFully(bytes)
                    val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val f = FloatArray(len) { sb.get(it) / 32768f }
                    val segs = sd.processWithCallback(f, { done, total, _ ->
                        progress("목소리로 화자 나누는 중 ${ci + 1}/${starts.size} · ${done * 100 / maxOf(total, 1)}%"); 0
                    }).map { Seg((st / 16L) + (it.start * 1000).toLong(), (st / 16L) + (it.end * 1000).toLong(), it.speaker) }
                    // 앞 조각과 겹친 구간에서 시간이 가장 많이 겹치는 전역 화자에 잇는다
                    val ovStart = st / 16L; val ovEnd = ovStart + OVERLAP_SEC * 1000L
                    val map = HashMap<Int, Int>()
                    if (ci > 0) {
                        val local = segs.map { it.spk }.distinct()
                        val used = HashSet<Int>()
                        val pairs = ArrayList<Triple<Int, Int, Long>>()
                        for (l in local) {
                            val score = HashMap<Int, Long>()
                            for (a in segs) if (a.spk == l) for (g in global) {
                                val o = minOf(a.endMs, g.endMs, ovEnd) - maxOf(a.startMs, g.startMs, ovStart)
                                if (o > 0) score[g.spk] = (score[g.spk] ?: 0) + o
                            }
                            score.forEach { (g, v) -> pairs.add(Triple(l, g, v)) }
                        }
                        for ((l, g, v) in pairs.sortedByDescending { it.third }) {
                            if (l in map || g in used || v < 1500) continue
                            map[l] = g; used.add(g)
                        }
                    }
                    for (a in segs) {
                        val g = map.getOrPut(a.spk) { nextId++ }
                        // 겹친 구간은 앞 조각 결과를 그대로 둔다
                        if (ci > 0 && a.endMs <= ovEnd) continue
                        global.add(Seg(maxOf(a.startMs, if (ci > 0) ovEnd else 0L), a.endMs, g))
                    }
                }
            }
            return global.sortedBy { it.startMs }
        } finally { sd.release() }
    }

    /**
     * 받아 적은 글자에 화자를 붙인다. 단어마다 화면에 나타난 시각(약 0.6초 늦음)을 화자 구간에 대 본다.
     */
    fun assign(lines: List<MainActivity.Line>, segs: List<Seg>): List<Utt> {
        val out = ArrayList<Utt>()
        var last = -1
        for (l in lines) {
            val words = l.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            words.forEachIndexed { i, w ->
                val t = maxOf(0L, (l.wt.getOrNull(i) ?: l.ms) - 600)
                val spk = speakerAt(segs, t) ?: last.takeIf { it >= 0 } ?: 0
                if (out.isNotEmpty() && out.last().spk == spk) {
                    val u = out.removeAt(out.size - 1); out.add(Utt(u.ms, u.spk, u.text + " " + w))
                } else out.add(Utt(t, spk, w))
                last = spk
            }
        }
        return out
    }

    private fun speakerAt(segs: List<Seg>, t: Long): Int? {
        var best: Seg? = null; var bestD = Long.MAX_VALUE
        for (s in segs) {
            if (t in s.startMs..s.endMs) return s.spk
            val d = if (t < s.startMs) s.startMs - t else t - s.endMs
            if (d < bestD) { bestD = d; best = s }
        }
        return if (bestD <= 2500) best?.spk else null
    }
}
