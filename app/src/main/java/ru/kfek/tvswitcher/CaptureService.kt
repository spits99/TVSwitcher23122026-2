package ru.kfek.tvswitcher

import android.app.*
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import android.media.MediaCodecInfo
import android.media.MediaFormat

/** Prototype sender: H.264 over RTP/UDP to PC port 47657. */
class CaptureService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HOST = "host"
        private const val PORT = 47657
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val FPS = 30
        private const val BITRATE = 4_000_000
        private const val CHANNEL = "tvswitcher_capture"
    }

    private val running = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var worker: Thread? = null
    private var udp: DatagramSocket? = null
    private var seq = 0
    private val ssrc = 0x54565357

    override fun onCreate() { super.onCreate(); createChannel() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        startForeground(9, notification("Подготовка захвата экрана"))
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                   else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        if (code != Activity.RESULT_OK || data == null || host.isBlank()) { stopSelf(); return START_NOT_STICKY }
        try { begin(code, data, host) } catch (e: Exception) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent, host: String) {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = pm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, null)
        udp = DatagramSocket()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        codec = MediaCodec.createEncoderByType(MediaFormat.MIME_TYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = createInputSurface()
            start()
            virtualDisplay = projection?.createVirtualDisplay("TVSwitcher", WIDTH, HEIGHT, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
        }
        running.set(true)
        worker = Thread { drain(host) }.also { it.name = "TVSwitcher-H264"; it.start() }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(9, notification("Передача экрана на $host:$PORT"))
    }

    private fun drain(host: String) {
        val info = MediaCodec.BufferInfo()
        var timestamp90k = 0L
        while (running.get()) {
            val index = codec?.dequeueOutputBuffer(info, 10_000) ?: -1
            if (index >= 0) {
                val buffer = codec?.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset); buffer.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size); buffer.get(bytes)
                    val nals = splitAnnexB(bytes)
                    for (nal in nals) sendNal(host, nal, timestamp90k)
                    timestamp90k += 90_000L / FPS
                }
                codec?.releaseOutputBuffer(index, false)
            }
        }
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>(); var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 1.toByte()) { starts.add(i); i += 3 }
            else if (i + 4 < data.size && data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 0.toByte() && data[i+3] == 1.toByte()) { starts.add(i); i += 4 }
            else i++
        }
        return starts.mapIndexedNotNull { idx, start ->
            val prefix = if (data[start+2] == 1.toByte()) 3 else 4
            val end = if (idx + 1 < starts.size) starts[idx+1] else data.size
            if (end > start + prefix) data.copyOfRange(start + prefix, end) else null
        }
    }

    private fun sendNal(host: String, nal: ByteArray, ts: Long) {
        if (nal.isEmpty()) return
        val maxPayload = 1180
        if (nal.size <= maxPayload) sendRtp(host, nal, ts, true)
        else {
            val indicator = ((nal[0].toInt() and 0xE0) or 28).toByte()
            val type = nal[0].toInt() and 0x1F
            var offset = 1
            while (offset < nal.size) {
                val count = minOf(maxPayload - 2, nal.size - offset)
                val start = offset == 1; val end = offset + count == nal.size
                val payload = ByteArray(count + 2)
                payload[0] = indicator
                payload[1] = ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                System.arraycopy(nal, offset, payload, 2, count)
                sendRtp(host, payload, ts, end)
                offset += count
            }
        }
    }

    private fun sendRtp(host: String, payload: ByteArray, ts: Long, marker: Boolean) {
        val packet = ByteArray(12 + payload.size)
        packet[0] = 0x80.toByte(); packet[1] = ((if (marker) 0x80 else 0) or 96).toByte()
        packet[2] = (seq shr 8).toByte(); packet[3] = seq.toByte(); seq = (seq + 1) and 0xffff
        packet[4] = (ts shr 24).toByte(); packet[5] = (ts shr 16).toByte(); packet[6] = (ts shr 8).toByte(); packet[7] = ts.toByte()
        packet[8] = (ssrc shr 24).toByte(); packet[9] = (ssrc shr 16).toByte(); packet[10] = (ssrc shr 8).toByte(); packet[11] = ssrc.toByte()
        System.arraycopy(payload, 0, packet, 12, payload.size)
        val address = InetAddress.getByName(host)
        udp?.send(DatagramPacket(packet, packet.size, address, PORT))
    }

    private fun notification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return builder.setContentTitle("TVSwitcher Sender").setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online).setOngoing(true).build()
    }
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel(CHANNEL, "TVSwitcher захват экрана", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onDestroy() {
        running.set(false); worker?.join(500); virtualDisplay?.release(); projection?.stop()
        try { codec?.stop() } catch (_: Exception) {}; codec?.release(); udp?.close()
        stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
