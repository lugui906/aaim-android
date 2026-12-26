package com.chinai3.android.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

/**
 * 原生麦克风录音。
 *
 * Android WebView 不支持 Web Speech API，后端 arecord 也不存在。这里用
 * AudioRecord 录 16k/16bit/单声道 PCM，直接写标准 WAV，交给 /api/asr/native
 * 调 DeepSeek 识别。这样不依赖设备是否装了 Google/华为语音服务。
 */
class AndroidMic(private val ctx: Context) {
    @Volatile private var rec: AudioRecord? = null
    @Volatile private var running = false
    @Volatile var level: Double = 0.0
        private set

    private var thread: Thread? = null
    private var file: File? = null
    private var raf: RandomAccessFile? = null
    private var dataBytes: Long = 0L

    fun hasPermission(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun start(): String? {
        if (running) return "已经在录音"
        if (!hasPermission()) return "没有麦克风权限"

        val rate = 16000
        val min = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = if (min > 0) min else 3200
        val r = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
        }.getOrNull() ?: return "无法创建录音器"
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return "麦克风初始化失败"
        }

        val f = File(ctx.cacheDir, "aaim-mic-${System.currentTimeMillis()}.wav")
        val out = runCatching { RandomAccessFile(f, "rw") }.getOrNull() ?: run {
            r.release()
            return "无法创建录音文件"
        }
        runCatching {
            out.setLength(0)
            out.write(ByteArray(44))
        }.onFailure {
            out.close()
            f.delete()
            r.release()
            return "无法写入录音文件"
        }

        rec = r
        file = f
        raf = out
        dataBytes = 0L
        level = 0.0
        running = true

        try {
            r.startRecording()
        } catch (e: Exception) {
            running = false
            r.release()
            runCatching { out.close() }
            f.delete()
            rec = null
            file = null
            raf = null
            return "录音启动失败：${e.message}"
        }

        thread = Thread {
            val shorts = ShortArray(1600) // 100ms @ 16k
            val bytes = ByteArray(3200)
            while (running) {
                val n = runCatching { r.read(shorts, 0, shorts.size) }.getOrDefault(0)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val v = shorts[i]
                    sum += 1.0 * v * v
                }
                level = sqrt(sum / n) / 32768.0
                for (i in 0 until n) {
                    val v = shorts[i].toInt()
                    bytes[i * 2] = (v and 0xff).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
                }
                runCatching {
                    out.write(bytes, 0, n * 2)
                    dataBytes += n * 2L
                }
            }
        }.apply {
            isDaemon = true
            name = "aaim-mic"
            start()
        }
        return null
    }

    /** 停止并返回 WAV 绝对路径；没有录音时返回 null。 */
    @Synchronized
    fun stop(): String? {
        if (!running && file == null) return null
        running = false
        // 先 stop() 解除 read 阻塞，再等线程收尾。
        runCatching { rec?.stop() }
        runCatching { thread?.join(1500) }
        runCatching { rec?.release() }
        rec = null
        thread = null
        level = 0.0

        val f = file
        val out = raf
        file = null
        raf = null
        if (f != null && out != null) {
            runCatching {
                out.seek(0)
                out.write(wavHeader(dataBytes.toInt()))
                out.close()
            }
        }
        return f?.absolutePath
    }

    @Synchronized
    fun cancel() {
        val f = file
        stop()
        runCatching { f?.delete() }
    }

    private fun wavHeader(dataLen: Int): ByteArray {
        val out = ByteArray(44)
        fun str(off: Int, s: String) {
            for (i in s.indices) out[off + i] = s[i].code.toByte()
        }
        fun i32(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
            out[off + 2] = ((v ushr 16) and 0xff).toByte()
            out[off + 3] = ((v ushr 24) and 0xff).toByte()
        }
        fun i16(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
        }
        str(0, "RIFF"); i32(4, 36 + dataLen); str(8, "WAVE")
        str(12, "fmt "); i32(16, 16); i16(20, 1); i16(22, 1)
        i32(24, 16000); i32(28, 32000); i16(32, 2); i16(34, 16)
        str(36, "data"); i32(40, dataLen)
        return out
    }
}
