package com.local.wifichat

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        private const val DISCOVERY_PORT = 54545
        private const val PREFS_NAME = "wifi_chat_prefs"
        private const val KEY_USERNAME = "username"
        private const val MAX_MEDIA_BYTES = 150L * 1024L * 1024L // 150 МБ
    }

    data class PeerInfo(
        val nodeId: String,
        val name: String,
        val ip: String,
        val tcpPort: Int,
        val lastSeen: Long
    )

    data class ChatMessage(
        val msgId: String,
        val nodeId: String,
        val user: String,
        val mediaType: String, // "text", "audio", "video", "system"
        val text: String = "",
        val filePath: String? = null,
        val durationSec: Int = 0,
        val fileSize: Long = 0L,
        val thumbnail: Bitmap? = null,
        val time: String = ""
    )

    private val nodeId = UUID.randomUUID().toString().substring(0, 8)
    @Volatile private var username: String = ""
    @Volatile private var tcpPort: Int = 0
    @Volatile private var isRunning = true

    private val peers = ConcurrentHashMap<String, PeerInfo>()
    private val seenMsgIds = Collections.synchronizedSet(HashSet<String>())
    private val messages = mutableListOf<ChatMessage>()

    private lateinit var adapter: ChatAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var peersText: TextView
    private lateinit var messageInput: EditText
    private lateinit var inputRow: LinearLayout
    private lateinit var recordingRow: LinearLayout
    private lateinit var recordTimerText: TextView

    private lateinit var mediaDir: File
    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2)
    private val ioExecutor = Executors.newCachedThreadPool()
    private val uiHandler = Handler(Looper.getMainLooper())

    // Запись аудио
    private var mediaRecorder: MediaRecorder? = null
    private var currentAudioFile: File? = null
    private var recordStartMs: Long = 0L
    private var isRecordingAudio = false

    // Воспроизведение аудио
    private var mediaPlayer: MediaPlayer? = null
    private var playingMsgId: String? = null

    // Временный файл для съёмки видео с камеры
    private var pendingCameraVideoFile: File? = null

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceRecording()
        } else {
            Toast.makeText(this, "Нужен доступ к микрофону для записи голосовых", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraVideoCapture()
        } else {
            Toast.makeText(this, "Нужен доступ к камере для съёмки видео", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            handlePickedVideoUri(uri)
        }
    }

    private val captureVideoLauncher = registerForActivityResult(
        ActivityResultContracts.CaptureVideo()
    ) { success: Boolean ->
        val file = pendingCameraVideoFile
        if (success && file != null && file.exists() && file.length() > 0L) {
            sendMediaFile(file, "video")
        } else {
            file?.delete()
        }
    }

    private val recordTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecordingAudio) return
            val sec = ((System.currentTimeMillis() - recordStartMs) / 1000L).toInt()
            recordTimerText.text = "● Запись: ${formatDuration(sec)}"
            uiHandler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaDir = File(filesDir, "chat_media").apply { mkdirs() }

        recycler = findViewById(R.id.messagesRecycler)
        statusText = findViewById(R.id.statusText)
        peersText = findViewById(R.id.peersText)
        messageInput = findViewById(R.id.messageInput)
        inputRow = findViewById(R.id.inputRow)
        recordingRow = findViewById(R.id.recordingRow)
        recordTimerText = findViewById(R.id.recordTimerText)

        val videoButton: ImageButton = findViewById(R.id.videoButton)
        val micButton: ImageButton = findViewById(R.id.micButton)
        val sendButton: ImageButton = findViewById(R.id.sendButton)
        val cancelRecordButton: Button = findViewById(R.id.cancelRecordButton)
        val sendRecordButton: Button = findViewById(R.id.sendRecordButton)
        val titleText: TextView = findViewById(R.id.titleText)

        adapter = ChatAdapter(
            items = messages,
            myNodeId = nodeId,
            getPlayingId = { playingMsgId },
            onAudioClick = { msg -> toggleAudioPlayback(msg) },
            onVideoClick = { msg -> openVideoPlayerDialog(msg) }
        )
        recycler.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        recycler.adapter = adapter

        acquireMulticastLock()
        startNetworkServices()

        val savedName = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_USERNAME, "") ?: ""

        if (savedName.isBlank()) {
            showNameDialog(cancelable = false, initialName = "")
        } else {
            username = savedName
            ioExecutor.execute { sendUdpHello() }
        }

        titleText.setOnClickListener {
            showNameDialog(cancelable = true, initialName = username)
        }

        sendButton.setOnClickListener {
            val text = messageInput.text.toString().trim()
            if (text.isNotEmpty() && username.isNotEmpty()) {
                messageInput.setText("")
                sendTextMessage(text)
            }
        }

        micButton.setOnClickListener {
            if (username.isEmpty()) return@setOnClickListener
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                startVoiceRecording()
            } else {
                requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        cancelRecordButton.setOnClickListener {
            stopVoiceRecording(send = false)
        }

        sendRecordButton.setOnClickListener {
            stopVoiceRecording(send = true)
        }

        videoButton.setOnClickListener {
            if (username.isEmpty()) return@setOnClickListener
            showVideoSourceDialog()
        }
    }

    // --- Выбор или съёмка видео ---

    private fun showVideoSourceDialog() {
        val options = arrayOf("Выбрать видео из галереи", "Снять видео на камеру")
        AlertDialog.Builder(this)
            .setTitle("Отправить видео")
            .setItems(options) { _, which ->
                if (which == 0) {
                    pickVideoLauncher.launch("video/*")
                } else {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        launchCameraVideoCapture()
                    } else {
                        requestCameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
            }
            .show()
    }

    private fun launchCameraVideoCapture() {
        try {
            val outFile = File(mediaDir, "cam_${System.currentTimeMillis()}.mp4")
            pendingCameraVideoFile = outFile
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile)
            captureVideoLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось открыть камеру: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePickedVideoUri(uri: Uri) {
        Toast.makeText(this, "Подготовка видео...", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            try {
                val destFile = File(mediaDir, "vid_${System.currentTimeMillis()}.mp4")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output, bufferSize = 16384)
                    }
                }
                if (!destFile.exists() || destFile.length() == 0L) {
                    runOnUiThread {
                        Toast.makeText(this, "Не удалось прочитать файл видео", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                if (destFile.length() > MAX_MEDIA_BYTES) {
                    destFile.delete()
                    runOnUiThread {
                        Toast.makeText(this, "Видео больше 150 МБ", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                sendMediaFile(destFile, "video")
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Ошибка обработки видео", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // --- Запись голосового сообщения ---

    private fun startVoiceRecording() {
        if (isRecordingAudio) return
        stopAudioPlayback()

        try {
            val outFile = File(mediaDir, "voice_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(96000)
                setOutputFile(outFile.absolutePath)
                prepare()
                start()
            }

            mediaRecorder = recorder
            currentAudioFile = outFile
            recordStartMs = System.currentTimeMillis()
            isRecordingAudio = true

            inputRow.visibility = View.GONE
            recordingRow.visibility = View.VISIBLE
            recordTimerText.text = "● Запись: 0:00"
            uiHandler.postDelayed(recordTimerRunnable, 500)
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка записи: ${e.message}", Toast.LENGTH_SHORT).show()
            isRecordingAudio = false
        }
    }

    private fun stopVoiceRecording(send: Boolean) {
        if (!isRecordingAudio) return
        isRecordingAudio = false
        uiHandler.removeCallbacks(recordTimerRunnable)

        recordingRow.visibility = View.GONE
        inputRow.visibility = View.VISIBLE

        val durationSec = (((System.currentTimeMillis() - recordStartMs) / 1000L).toInt()).coerceAtLeast(1)
        val file = currentAudioFile

        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
        } catch (_: Exception) {
        } finally {
            mediaRecorder = null
            currentAudioFile = null
        }

        if (send && file != null && file.exists() && file.length() > 0L) {
            sendMediaFile(file, "audio", explicitDurationSec = durationSec)
        } else {
            file?.delete()
        }
    }

    // --- Воспроизведение аудио и видео ---

    private fun toggleAudioPlayback(msg: ChatMessage) {
        val path = msg.filePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(this, "Аудиофайл не найден", Toast.LENGTH_SHORT).show()
            return
        }

        if (playingMsgId == msg.msgId) {
            stopAudioPlayback()
            return
        }

        stopAudioPlayback()
        try {
            val player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener {
                    stopAudioPlayback()
                }
                start()
            }
            mediaPlayer = player
            playingMsgId = msg.msgId
            adapter.notifyDataSetChanged()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка воспроизведения", Toast.LENGTH_SHORT).show()
            stopAudioPlayback()
        }
    }

    private fun stopAudioPlayback() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        if (playingMsgId != null) {
            playingMsgId = null
            adapter.notifyDataSetChanged()
        }
    }

    private fun openVideoPlayerDialog(msg: ChatMessage) {
        val path = msg.filePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(this, "Видеофайл не найден", Toast.LENGTH_SHORT).show()
            return
        }
        stopAudioPlayback()

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                750
            )
        }

        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                750,
                Gravity.CENTER
            )
            setVideoPath(file.absolutePath)
        }

        val controller = MediaController(this)
        controller.setAnchorView(videoView)
        videoView.setMediaController(controller)
        container.addView(videoView)

        val dialog = AlertDialog.Builder(this)
            .setTitle("${msg.user} • ${msg.time}")
            .setView(container)
            .setPositiveButton("Закрыть") { d, _ ->
                videoView.stopPlayback()
                d.dismiss()
            }
            .setNeutralButton("Сохранить в Загрузки") { _, _ ->
                saveVideoToDownloads(file)
            }
            .create()

        dialog.setOnShowListener {
            videoView.start()
        }
        dialog.setOnDismissListener {
            videoView.stopPlayback()
        }
        dialog.show()
    }

    private fun saveVideoToDownloads(sourceFile: File) {
        ioExecutor.execute {
            try {
                val outName = "WifiChat_${System.currentTimeMillis()}.mp4"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, outName)
                        put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    downloadsDir.mkdirs()
                    val target = File(downloadsDir, outName)
                    FileInputStream(sourceFile).use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out) }
                    }
                }
                runOnUiThread {
                    Toast.makeText(this, "Сохранено в Загрузки: $outName", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Ошибка сохранения: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // --- Извлечение метаданных медиа ---

    private fun extractMediaMetadata(file: File, isVideo: Boolean): Pair<Int, Bitmap?> {
        var durationSec = 0
        var thumb: Bitmap? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            durationSec = (durMs / 1000L).toInt().coerceAtLeast(1)
            if (isVideo) {
                val rawBmp = retriever.getFrameAtTime(0)
                if (rawBmp != null) {
                    thumb = Bitmap.createScaledBitmap(rawBmp, 440, 300, true)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
        return Pair(durationSec, thumb)
    }

    // --- Отправка текста и медиа по TCP ---

    private fun sendTextMessage(text: String) {
        val msgId = UUID.randomUUID().toString()
        val time = currentTime()
        seenMsgIds.add(msgId)

        val localMsg = ChatMessage(
            msgId = msgId,
            nodeId = nodeId,
            user = username,
            mediaType = "text",
            text = text,
            time = time
        )
        appendMessage(localMsg)

        val header = JSONObject().apply {
            put("type", "CHAT")
            put("msg_id", msgId)
            put("node_id", nodeId)
            put("user", username)
            put("media_type", "text")
            put("text", text)
            put("file_size", 0L)
            put("time", time)
        }
        broadcastTcpPacket(header, null)
    }

    private fun sendMediaFile(file: File, mediaType: String, explicitDurationSec: Int = 0) {
        ioExecutor.execute {
            val (detectedDur, thumb) = extractMediaMetadata(file, isVideo = (mediaType == "video"))
            val durationSec = if (explicitDurationSec > 0) explicitDurationSec else detectedDur
            val fileSize = file.length()
            val msgId = UUID.randomUUID().toString()
            val time = currentTime()
            seenMsgIds.add(msgId)

            val localMsg = ChatMessage(
                msgId = msgId,
                nodeId = nodeId,
                user = username,
                mediaType = mediaType,
                filePath = file.absolutePath,
                durationSec = durationSec,
                fileSize = fileSize,
                thumbnail = thumb,
                time = time
            )
            appendMessage(localMsg)

            val header = JSONObject().apply {
                put("type", "CHAT")
                put("msg_id", msgId)
                put("node_id", nodeId)
                put("user", username)
                put("media_type", mediaType)
                put("file_name", file.name)
                put("duration_sec", durationSec)
                put("file_size", fileSize)
                put("time", time)
            }
            broadcastTcpPacket(header, file)
        }
    }

    private fun broadcastTcpPacket(header: JSONObject, file: File?) {
        val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
        val targets = peers.values.toList()
        ioExecutor.execute {
            for (peer in targets) {
                try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(peer.ip, peer.tcpPort), 3000)
                        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                        out.writeInt(headerBytes.size)
                        out.write(headerBytes)
                        if (file != null && file.exists()) {
                            FileInputStream(file).use { fis ->
                                fis.copyTo(out, bufferSize = 16384)
                            }
                        }
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleTcpClient(socket: Socket) {
        try {
            socket.use { s ->
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val headerLen = input.readInt()
                if (headerLen <= 0 || headerLen > 65536) return

                val headerBuf = ByteArray(headerLen)
                input.readFully(headerBuf)
                val json = JSONObject(String(headerBuf, Charsets.UTF_8))

                if (json.optString("type") != "CHAT") return
                val msgId = json.optString("msg_id")
                if (msgId.isEmpty() || !seenMsgIds.add(msgId)) return

                val mediaType = json.optString("media_type", "text")
                val fileSize = json.optLong("file_size", 0L)
                if (fileSize < 0L || fileSize > MAX_MEDIA_BYTES) return

                var savedFile: File? = null
                if (fileSize > 0L && (mediaType == "audio" || mediaType == "video")) {
                    val ext = if (mediaType == "audio") "m4a" else "mp4"
                    val outFile = File(mediaDir, "recv_${System.currentTimeMillis()}_$msgId.$ext")
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(16384)
                        var remaining = fileSize
                        while (remaining > 0L) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val read = input.read(buf, 0, toRead)
                            if (read == -1) break
                            fos.write(buf, 0, read)
                            remaining -= read
                        }
                    }
                    savedFile = outFile
                }

                var thumb: Bitmap? = null
                var durationSec = json.optInt("duration_sec", 0)
                if (savedFile != null && savedFile.exists()) {
                    val (detDur, detThumb) = extractMediaMetadata(
                        savedFile,
                        isVideo = (mediaType == "video")
                    )
                    if (durationSec <= 0) durationSec = detDur
                    thumb = detThumb
                }

                val msg = ChatMessage(
                    msgId = msgId,
                    nodeId = json.optString("node_id"),
                    user = json.optString("user", "Гость"),
                    mediaType = mediaType,
                    text = json.optString("text"),
                    filePath = savedFile?.absolutePath,
                    durationSec = durationSec,
                    fileSize = fileSize,
                    thumbnail = thumb,
                    time = json.optString("time", currentTime())
                )
                appendMessage(msg)
            }
        } catch (_: Exception) {
        }
    }

    // --- Автопоиск устройств по UDP Broadcast ---

    private fun showNameDialog(cancelable: Boolean, initialName: String) {
        val input = EditText(this).apply {
            hint = "Ваше имя в сети"
            setText(initialName)
            setSingleLine()
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("Имя в Wi-Fi чате")
            .setMessage("Остальные устройства в этой сети увидят ваше имя:")
            .setView(input)
            .setCancelable(cancelable)
            .setPositiveButton("Сохранить") { _, _ ->
                val entered = input.text.toString().trim().take(24)
                if (entered.isNotEmpty()) {
                    username = entered
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_USERNAME, username)
                        .apply()
                    ioExecutor.execute { sendUdpHello() }
                } else if (!cancelable) {
                    showNameDialog(cancelable = false, initialName = "")
                }
            }
            .show()
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("WifiChatMulticastLock").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun startNetworkServices() {
        ioExecutor.execute {
            try {
                val server = ServerSocket(0)
                tcpServerSocket = server
                tcpPort = server.localPort
                while (isRunning && !server.isClosed) {
                    val client = server.accept()
                    ioExecutor.execute { handleTcpClient(client) }
                }
            } catch (_: Exception) {
            }
        }

        ioExecutor.execute {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                udpSocket = socket
                val buf = ByteArray(4096)
                while (isRunning && !socket.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val senderIp = packet.address.hostAddress ?: continue
                    handleUdpPacket(raw, senderIp)
                }
            } catch (_: Exception) {
            }
        }

        scheduler.scheduleAtFixedRate({
            if (isRunning && username.isNotEmpty() && tcpPort > 0) {
                sendUdpHello()
            }
        }, 1, 2, TimeUnit.SECONDS)

        scheduler.scheduleAtFixedRate({
            if (!isRunning) return@scheduleAtFixedRate
            val now = System.currentTimeMillis()
            val expired = peers.filterValues { now - it.lastSeen > 7000 }.keys
            if (expired.isNotEmpty()) {
                for (id in expired) {
                    val removed = peers.remove(id)
                    if (removed != null) {
                        addSystemMessage("${removed.name} отключился")
                    }
                }
                updatePeersUi()
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val list = mutableSetOf<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return list.toList()
            for (intf in Collections.list(interfaces)) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.interfaceAddresses) {
                    if (addr.address is Inet4Address) {
                        addr.broadcast?.let { list.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list.toList()
    }

    private fun sendUdpPacket(json: JSONObject) {
        if (username.isEmpty() || tcpPort == 0) return
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                for (target in getBroadcastAddresses()) {
                    try {
                        sock.send(DatagramPacket(bytes, bytes.size, target, DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun sendUdpHello() {
        val json = JSONObject().apply {
            put("type", "HELLO")
            put("node_id", nodeId)
            put("name", username)
            put("tcp_port", tcpPort)
        }
        sendUdpPacket(json)
    }

    private fun handleUdpPacket(raw: String, senderIp: String) {
        try {
            val pkt = JSONObject(raw)
            val type = pkt.optString("type")
            val peerId = pkt.optString("node_id")
            if (peerId.isEmpty() || peerId == nodeId) return

            if (type == "HELLO") {
                val peerName = pkt.optString("name", "Устройство").trim().take(24)
                val peerPort = pkt.optInt("tcp_port", 0)
                if (peerPort <= 0) return

                val prev = peers.put(
                    peerId,
                    PeerInfo(peerId, peerName, senderIp, peerPort, System.currentTimeMillis())
                )
                if (prev == null) {
                    addSystemMessage("$peerName ($senderIp) в сети")
                    updatePeersUi()
                    sendUdpHello()
                } else if (prev.name != peerName) {
                    updatePeersUi()
                }
            } else if (type == "BYE") {
                val left = peers.remove(peerId)
                if (left != null) {
                    addSystemMessage("${left.name} вышел из чата")
                    updatePeersUi()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun currentTime(): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    private fun appendMessage(msg: ChatMessage) {
        runOnUiThread {
            messages.add(msg)
            adapter.notifyItemInserted(messages.size - 1)
            recycler.scrollToPosition(messages.size - 1)
        }
    }

    private fun addSystemMessage(text: String) {
        appendMessage(
            ChatMessage(
                msgId = UUID.randomUUID().toString(),
                nodeId = "",
                user = "",
                mediaType = "system",
                text = text
            )
        )
    }

    private fun updatePeersUi() {
        val list = peers.values.toList()
        runOnUiThread {
            if (list.isEmpty()) {
                statusText.text = "Поиск устройств..."
                statusText.setTextColor(Color.parseColor("#94A3B8"))
                peersText.text = "Рядом: никого не найдено"
            } else {
                statusText.text = "Найдено: ${list.size}"
                statusText.setTextColor(Color.parseColor("#22C55E"))
                peersText.text = "Рядом: " + list.joinToString(", ") { "${it.name} (${it.ip})" }
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        stopVoiceRecording(send = false)
        stopAudioPlayback()
        ioExecutor.execute {
            sendUdpPacket(JSONObject().apply {
                put("type", "BYE")
                put("node_id", nodeId)
            })
        }
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpServerSocket?.close() } catch (_: Exception) {}
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        scheduler.shutdownNow()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // --- Адаптер списка сообщений ---

    class ChatAdapter(
        private val items: List<ChatMessage>,
        private val myNodeId: String,
        private val getPlayingId: () -> String?,
        private val onAudioClick: (ChatMessage) -> Unit,
        private val onVideoClick: (ChatMessage) -> Unit
    ) : RecyclerView.Adapter<ChatAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val root: LinearLayout = view.findViewById(R.id.messageRoot)
            val bubble: LinearLayout = view.findViewById(R.id.bubbleContainer)
            val meta: TextView = view.findViewById(R.id.metaText)
            val body: TextView = view.findViewById(R.id.bodyText)
            val audioContainer: LinearLayout = view.findViewById(R.id.audioContainer)
            val audioPlayButton: ImageButton = view.findViewById(R.id.audioPlayButton)
            val audioTitleText: TextView = view.findViewById(R.id.audioTitleText)
            val audioDurationText: TextView = view.findViewById(R.id.audioDurationText)
            val videoContainer: FrameLayout = view.findViewById(R.id.videoContainer)
            val videoThumbnail: ImageView = view.findViewById(R.id.videoThumbnail)
            val videoInfoText: TextView = view.findViewById(R.id.videoInfoText)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_message, parent, false)
            return ViewHolder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val isMine = item.nodeId == myNodeId

            val bg = GradientDrawable().apply {
                cornerRadius = 32f
                setColor(
                    when {
                        item.mediaType == "system" -> Color.parseColor("#1E293B")
                        isMine -> Color.parseColor("#1D4ED8")
                        else -> Color.parseColor("#334155")
                    }
                )
            }
            holder.bubble.background = bg

            holder.body.visibility = View.GONE
            holder.audioContainer.visibility = View.GONE
            holder.videoContainer.visibility = View.GONE

            if (item.mediaType == "system") {
                holder.root.gravity = Gravity.CENTER_HORIZONTAL
                holder.meta.visibility = View.GONE
                holder.body.visibility = View.VISIBLE
                holder.body.textSize = 12f
                holder.body.setTextColor(Color.parseColor("#94A3B8"))
                holder.body.text = item.text
                return
            }

            holder.root.gravity = if (isMine) Gravity.END else Gravity.START
            holder.meta.visibility = View.VISIBLE
            holder.meta.text = "${item.user} • ${item.time}"

            when (item.mediaType) {
                "audio" -> {
                    holder.audioContainer.visibility = View.VISIBLE
                    val isPlaying = getPlayingId() == item.msgId
                    holder.audioPlayButton.setImageResource(
                        if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                    )
                    holder.audioTitleText.text = if (isPlaying) "Воспроизведение..." else "Голосовое сообщение"
                    holder.audioDurationText.text = formatDurationStatic(item.durationSec)
                    holder.audioPlayButton.setOnClickListener { onAudioClick(item) }
                    holder.audioContainer.setOnClickListener { onAudioClick(item) }
                }

                "video" -> {
                    holder.videoContainer.visibility = View.VISIBLE
                    if (item.thumbnail != null) {
                        holder.videoThumbnail.setImageBitmap(item.thumbnail)
                    } else {
                        holder.videoThumbnail.setImageDrawable(null)
                    }
                    val sizeMb = String.format(Locale.US, "%.1f МБ", item.fileSize / (1024.0 * 1024.0))
                    holder.videoInfoText.text = "Видео • ${formatDurationStatic(item.durationSec)} • $sizeMb"
                    holder.videoContainer.setOnClickListener { onVideoClick(item) }
                }

                else -> {
                    holder.body.visibility = View.VISIBLE
                    holder.body.textSize = 15f
                    holder.body.setTextColor(Color.parseColor("#F8FAFC"))
                    holder.body.text = item.text
                }
            }
        }
    }

    private fun formatDuration(sec: Int): String = formatDurationStatic(sec)
}

private fun formatDurationStatic(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val m = safe / 60
    val s = safe % 60
    return String.format(Locale.US, "%d:%02d", m, s)
}
