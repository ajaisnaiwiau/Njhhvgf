package com.coldclipador

import android.media.MediaCodec
import android.media.MediaFormat

/** Um pedaço já codificado (H.264 ou AAC) com seu timestamp. */
class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
    val isKey: Boolean get() = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
}

/**
 * Buffer circular na memória: guarda só os últimos [durationUs] microssegundos.
 * Na hora de salvar, começa no último keyframe anterior ao corte.
 */
class ReplayBuffer(private val durationUs: Long) {
    private val lock = Any()
    private val video = ArrayDeque<Sample>()
    private val audio = ArrayDeque<Sample>()

    @Volatile var videoFormat: MediaFormat? = null
    @Volatile var audioFormat: MediaFormat? = null

    fun addVideo(s: Sample) = synchronized(lock) { video.addLast(s); trim(video) }
    fun addAudio(s: Sample) = synchronized(lock) { audio.addLast(s); trim(audio) }

    // Guarda uma folga de 3s além da duração para sempre sobrar um keyframe (1 por segundo).
    private fun trim(q: ArrayDeque<Sample>) {
        val newest = q.last().ptsUs
        while (q.size > 1 && newest - q.first().ptsUs > durationUs + SLACK_US) q.removeFirst()
    }

    class Snapshot(val video: List<Sample>, val audio: List<Sample>)

    fun snapshot(): Snapshot? = synchronized(lock) {
        if (video.isEmpty()) return null
        val v = video.toList()
        var start = v.indexOfFirst { it.isKey }
        if (start < 0) return null
        val cutoff = v.last().ptsUs - durationUs
        for (i in v.indices) {
            if (v[i].isKey && v[i].ptsUs <= cutoff) start = i
        }
        val clipV = v.subList(start, v.size)
        val startPts = clipV.first().ptsUs
        Snapshot(clipV, audio.filter { it.ptsUs >= startPts })
    }

    companion object {
        private const val SLACK_US = 3_000_000L
    }
}
