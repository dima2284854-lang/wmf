package com.local.wifichat

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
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
        val text: String,
        val time: String,
        val isSystem: Boolean = false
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

    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2)
    private val ioExecutor = Executors.newCachedThreadPool()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        recycler = findViewById(R.id.messagesRecycler)
        statusText = findViewById(R.id.statusText)
        peersText = findViewById(R.id.peersText)
        messageInput = findViewById(R.id.messageInput)
        val sendButton: Button = findViewById(R.id.sendButton)
        val titleText: TextView = findViewById(R.id.titleText)

        adapter = ChatAdapter(messages, nodeId)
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
                sendChatMessage(text)
            }
        }
    }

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
        // 1. TCP-сервер для приёма сообщений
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

        // 2. UDP-приёмник для автопоиска устройств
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

        // 3. Периодическая рассылка маячка каждые 2 секунды
        scheduler.scheduleAtFixedRate({
            if (isRunning && username.isNotEmpty() && tcpPort > 0) {
                sendUdpHello()
            }
        }, 1, 2, TimeUnit.SECONDS)

        // 4. Очистка отключившихся устройств каждые 2 секунды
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

    private fun handleTcpClient(socket: Socket) {
        try {
            socket.use { s ->
                val raw = s.getInputStream().bufferedReader(Charsets.UTF_8).readText()
                val json = JSONObject(raw)
                if (json.optString("type") != "CHAT") return
                val msgId = json.optString("msg_id")
                if (msgId.isEmpty() || !seenMsgIds.add(msgId)) return

                val msg = ChatMessage(
                    msgId = msgId,
                    nodeId = json.optString("node_id"),
                    user = json.optString("user", "Гость"),
                    text = json.optString("text"),
                    time = json.optString("time", currentTime())
                )
                appendMessage(msg)
            }
        } catch (_: Exception) {
        }
    }

    private fun sendChatMessage(text: String) {
        val msgId = UUID.randomUUID().toString()
        val time = currentTime()
        seenMsgIds.add(msgId)

        val localMsg = ChatMessage(msgId, nodeId, username, text, time)
        appendMessage(localMsg)

        val payload = JSONObject().apply {
            put("type", "CHAT")
            put("msg_id", msgId)
            put("node_id", nodeId)
            put("user", username)
            put("text", text)
            put("time", time)
        }.toString().toByteArray(Charsets.UTF_8)

        val targets = peers.values.toList()
        ioExecutor.execute {
            for (peer in targets) {
                try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(peer.ip, peer.tcpPort), 1500)
                        sock.getOutputStream().write(payload)
                        sock.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                }
            }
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
                text = text,
                time = "",
                isSystem = true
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

    class ChatAdapter(
        private val items: List<ChatMessage>,
        private val myNodeId: String
    ) : RecyclerView.Adapter<ChatAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val root: LinearLayout = view.findViewById(R.id.messageRoot)
            val bubble: LinearLayout = view.findViewById(R.id.bubbleContainer)
            val meta: TextView = view.findViewById(R.id.metaText)
            val body: TextView = view.findViewById(R.id.bodyText)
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
                        item.isSystem -> Color.parseColor("#1E293B")
                        isMine -> Color.parseColor("#1D4ED8")
                        else -> Color.parseColor("#334155")
                    }
                )
            }
            holder.bubble.background = bg

            if (item.isSystem) {
                holder.root.gravity = Gravity.CENTER_HORIZONTAL
                holder.meta.visibility = View.GONE
                holder.body.textSize = 12f
                holder.body.setTextColor(Color.parseColor("#94A3B8"))
                holder.body.text = item.text
            } else {
                holder.root.gravity = if (isMine) Gravity.END else Gravity.START
                holder.meta.visibility = View.VISIBLE
                holder.meta.text = "${item.user} • ${item.time}"
                holder.body.textSize = 15f
                holder.body.setTextColor(Color.parseColor("#F8FAFC"))
                holder.body.text = item.text
            }
        }
    }
}
