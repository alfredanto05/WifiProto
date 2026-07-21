package com.example.wifiproto

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

class MainActivity : ComponentActivity() {

    private val manager: WifiP2pManager? by lazy { getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager }
    private val channel: WifiP2pManager.Channel? by lazy { manager?.initialize(this, mainLooper, null) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (manager != null && channel != null) {
                        WifiDirectCryptoScreen(manager = manager!!, channel = channel!!)
                    } else {
                        Text("Wi-Fi Direct is not supported.")
                    }
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun WifiDirectCryptoScreen(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    // System States
    var hasPermissions by remember { mutableStateOf(false) }
    var connectionStatus by remember { mutableStateOf("Disconnected") }

    // Identity States
    var myDeviceName by remember { mutableStateOf("Fetching...") }
    var targetPeerName by remember { mutableStateOf("") }

    // Socket States
    var activeSocket by remember { mutableStateOf<Socket?>(null) }
    var activeSessionKey by remember { mutableStateOf<ByteArray?>(null) }

    // Chat UI States
    val messages = remember { mutableStateListOf<String>() }
    var currentMessage by remember { mutableStateOf("") }
    var isHost by remember { mutableStateOf(false) }

    // File Picker Launcher
    val filePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null && activeSocket != null && activeSessionKey != null) {
            sendFile(context, uri, activeSocket!!, activeSessionKey!!, coroutineScope) { status ->
                messages.add(status)
            }
        }
    }

    val permissionsToRequest = mutableListOf(Manifest.permission.CAMERA).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else add(Manifest.permission.ACCESS_FINE_LOCATION)
    }.toTypedArray()

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { map ->
        hasPermissions = map.values.all { it }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(permissionsToRequest) }

    LaunchedEffect(hasPermissions) {
        if (hasPermissions) {
            manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {}
            })

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                manager.requestDeviceInfo(channel) { device -> device?.let { myDeviceName = it.deviceName } }
            }
        }
    }

    // ==========================================
    // CAMERA SCANNER LAUNCHER
    // ==========================================
    val barcodeLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        if (result.contents != null) {
            val scannedName = result.contents.trim()
            Toast.makeText(context, "Scanning for $scannedName...", Toast.LENGTH_SHORT).show()

            manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { targetPeerName = scannedName }
                override fun onFailure(r: Int) { Toast.makeText(context, "Discovery Failed", Toast.LENGTH_SHORT).show() }
            })
        }
    }

    // ==========================================
    // RAW BYTE SOCKET FUNCTIONS
    // ==========================================

    suspend fun listenForMessages(socket: Socket, sessionKey: ByteArray) {
        withContext(Dispatchers.IO) {
            try {
                val dis = DataInputStream(socket.getInputStream())

                while (true) {
                    val messageType = dis.readInt()

                    if (messageType == 0) {
                        // --- READ TEXT ---
                        val payloadLen = dis.readInt()
                        val encryptedBytes = ByteArray(payloadLen)
                        dis.readFully(encryptedBytes)

                        val decryptedBytes = CryptoUtils.xorEncryptDecrypt(encryptedBytes, sessionKey)
                        val plainText = String(decryptedBytes, Charsets.UTF_8)
                        withContext(Dispatchers.Main) { messages.add("Peer: $plainText") }

                    } else if (messageType == 1) {
                        // --- READ FILE ---
                        withContext(Dispatchers.Main) { messages.add("Peer is sending a file...") }

                        val nameLen = dis.readInt()
                        val encryptedNameBytes = ByteArray(nameLen)
                        dis.readFully(encryptedNameBytes)
                        val fileName = String(CryptoUtils.xorEncryptDecrypt(encryptedNameBytes, sessionKey), Charsets.UTF_8)

                        val fileLen = dis.readInt()
                        val encryptedFileBytes = ByteArray(fileLen)
                        dis.readFully(encryptedFileBytes)
                        val decryptedFileBytes = CryptoUtils.xorEncryptDecrypt(encryptedFileBytes, sessionKey)

                        val downloadsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        val savedFile = File(downloadsDir, fileName)
                        savedFile.writeBytes(decryptedFileBytes)

                        withContext(Dispatchers.Main) { messages.add("✅ File Saved: $fileName") }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { connectionStatus = "Socket Disconnected" }
            } finally {
                withContext(Dispatchers.Main) {
                    activeSocket = null
                    activeSessionKey = null
                }
            }
        }
    }

    suspend fun startHostServer() {
        withContext(Dispatchers.IO) {
            try {
                val serverSocket = ServerSocket(8888)
                val socket = serverSocket.accept()

                val dos = DataOutputStream(socket.getOutputStream())
                val dis = DataInputStream(socket.getInputStream())

                // 1. Generate Fresh RSA Key Pair
                val rsaPair = CryptoUtils.generateRSAKeyPair()
                val pubKeyBytes = rsaPair.public.encoded

                // 2. Send Public Key to Client
                dos.writeInt(pubKeyBytes.size)
                dos.write(pubKeyBytes)
                dos.flush()

                // 3. Receive Encrypted AES Key from Client
                val encryptedAesKeyLen = dis.readInt()
                val encryptedAesKey = ByteArray(encryptedAesKeyLen)
                dis.readFully(encryptedAesKey)

                // 4. Decrypt AES Key using Host Private Key
                val sessionKey = CryptoUtils.rsaDecrypt(encryptedAesKey, rsaPair.private)

                // 5. Send Success ACK
                dos.writeUTF("RSA_VERIFIED")
                dos.flush()

                withContext(Dispatchers.Main) {
                    activeSocket = socket
                    activeSessionKey = sessionKey
                }
                listenForMessages(socket, sessionKey)

                serverSocket.close()
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { connectionStatus = "Host Error: ${e.javaClass.simpleName}" }
            }
        }
    }

    suspend fun startClientConnection(hostAddress: InetAddress) {
        withContext(Dispatchers.IO) {
            try {
                val socket = Socket()
                var connected = false

                // Retry loop to ensure Host has time to open the port
                for (i in 1..5) {
                    try {
                        socket.connect(InetSocketAddress(hostAddress, 8888), 5000)
                        connected = true
                        break
                    } catch (e: Exception) {
                        kotlinx.coroutines.delay(1000)
                    }
                }

                if (!connected) throw java.net.ConnectException("Could not reach Host")

                val dos = DataOutputStream(socket.getOutputStream())
                val dis = DataInputStream(socket.getInputStream())

                // 1. Receive Host Public Key
                val pubKeyLen = dis.readInt()
                val pubKeyBytes = ByteArray(pubKeyLen)
                dis.readFully(pubKeyBytes)
                val hostPublicKey = CryptoUtils.getPublicKeyFromBytes(pubKeyBytes)

                // 2. Generate AES Session Key
                val sessionKey = CryptoUtils.generateSessionKey()

                // 3. Encrypt AES Key with Host Public Key & Send
                val encryptedAesKey = CryptoUtils.rsaEncrypt(sessionKey, hostPublicKey)
                dos.writeInt(encryptedAesKey.size)
                dos.write(encryptedAesKey)
                dos.flush()

                // 4. Wait for Success ACK
                val ack = dis.readUTF()

                if (ack == "RSA_VERIFIED") {
                    withContext(Dispatchers.Main) {
                        activeSocket = socket
                        activeSessionKey = sessionKey
                    }
                    listenForMessages(socket, sessionKey)
                } else {
                    socket.close()
                    withContext(Dispatchers.Main) { connectionStatus = "Handshake Rejected" }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) { connectionStatus = "Client Error: ${e.javaClass.simpleName}" }
            }
        }
    }

    fun sendTextMessage(text: String) {
        if (text.isBlank()) return
        val socket = activeSocket ?: return
        val sessionKey = activeSessionKey ?: return

        coroutineScope.launch(Dispatchers.IO) {
            try {
                val dos = DataOutputStream(socket.getOutputStream())
                val encryptedBytes = CryptoUtils.xorEncryptDecrypt(text.toByteArray(Charsets.UTF_8), sessionKey)

                dos.writeInt(0)
                dos.writeInt(encryptedBytes.size)
                dos.write(encryptedBytes)
                dos.flush()

                withContext(Dispatchers.Main) {
                    messages.add("Me: $text")
                    currentMessage = ""
                }
            } catch (e: Exception) { e.printStackTrace() }
        }
    }

    // ==========================================
    // BROADCAST RECEIVER
    // ==========================================

    if (hasPermissions) {
        val intentFilter = remember {
            IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            }
        }

        DisposableEffect(context) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                            if (targetPeerName.isNotEmpty()) {
                                manager.requestPeers(channel) { peerList ->
                                    val targetDevice = peerList.deviceList.find {
                                        it.deviceName.trim().equals(targetPeerName.trim(), ignoreCase = true)
                                    }

                                    if (targetDevice != null) {
                                        Toast.makeText(context, "Found $targetPeerName! Connecting...", Toast.LENGTH_SHORT).show()

                                        val config = WifiP2pConfig().apply {
                                            deviceAddress = targetDevice.deviceAddress
                                            wps.setup = WpsInfo.PBC
                                        }

                                        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
                                            override fun onSuccess() { targetPeerName = "" }
                                            override fun onFailure(reason: Int) { targetPeerName = "" }
                                        })
                                    }
                                }
                            }
                        }
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                            manager.requestConnectionInfo(channel) { info ->
                                if (info.groupFormed) {
                                    connectionStatus = "Running Dynamic RSA Handshake..."
                                    isHost = info.isGroupOwner

                                    if (isHost) coroutineScope.launch { startHostServer() }
                                    else coroutineScope.launch { startClientConnection(info.groupOwnerAddress) }
                                } else {
                                    activeSocket = null
                                    activeSessionKey = null
                                    connectionStatus = "Disconnected"
                                }
                            }
                        }
                        WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
                            } else {
                                @Suppress("DEPRECATION")
                                intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE) as? WifiP2pDevice
                            }
                            device?.let { myDeviceName = it.deviceName }
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(context, receiver, intentFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
            onDispose { context.unregisterReceiver(receiver) }
        }
    }

    // ==========================================
    // UI RENDERING
    // ==========================================

    Column(modifier = Modifier.padding(16.dp)) {
        Text(text = "Status: $connectionStatus", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(16.dp))

        if (activeSocket != null) {
            Text("SECURE SOCKET ACTIVE", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp)) {
                items(messages) { msg ->
                    val isMe = msg.startsWith("Me:") || msg.startsWith("⬆")
                    Text(
                        text = msg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .background(if (isMe) Color.LightGray.copy(alpha = 0.3f) else Color.Transparent)
                            .padding(8.dp),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { filePickerLauncher.launch("*/*") }) {
                    Text("📁", style = MaterialTheme.typography.headlineSmall)
                }

                OutlinedTextField(
                    value = currentMessage,
                    onValueChange = { currentMessage = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Message...") }
                )
                IconButton(onClick = { sendTextMessage(currentMessage) }) {
                    Icon(Icons.Default.Send, contentDescription = "Send")
                }
            }
        } else {
            Text("Host Mode", style = MaterialTheme.typography.titleMedium)
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {

                    // The QR code is now JUST the device name!
                    val qrPayload = myDeviceName
                    val qrBitmap = remember(qrPayload) { generateQrCode(qrPayload) }

                    if (qrBitmap != null) {
                        Image(bitmap = qrBitmap, contentDescription = "QR Code", modifier = Modifier.size(200.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(text = "Scan this QR with the Client phone", style = MaterialTheme.typography.bodyMedium)
                        Text(text = "Broadcasting as: $myDeviceName", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    } else {
                        CircularProgressIndicator(modifier = Modifier.padding(16.dp))
                    }
                }
            }
            Spacer(modifier = Modifier.height(32.dp))
            Text("Client Mode", style = MaterialTheme.typography.titleMedium)
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Button(
                        enabled = hasPermissions,
                        modifier = Modifier.fillMaxWidth().height(60.dp),
                        onClick = {
                            val options = ScanOptions().apply {
                                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                setPrompt("Scan the Host's QR Code")
                                setCameraId(0)
                                setBeepEnabled(true)
                                setOrientationLocked(false)
                            }
                            barcodeLauncher.launch(options)
                        }
                    ) { Text("Open Camera to Scan QR") }
                }
            }
        }
    }
}

// ==========================================
// OUT-OF-COMPOSE HELPER FUNCTIONS
// ==========================================

fun sendFile(
    context: Context,
    uri: Uri,
    socket: Socket,
    sessionKey: ByteArray,
    scope: kotlinx.coroutines.CoroutineScope,
    onStatusUpdate: (String) -> Unit
) {
    scope.launch(Dispatchers.IO) {
        try {
            val fileName = getFileName(context, uri)
            withContext(Dispatchers.Main) { onStatusUpdate("⬆ Sending $fileName...") }

            val fileBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch

            val encryptedName = CryptoUtils.xorEncryptDecrypt(fileName.toByteArray(Charsets.UTF_8), sessionKey)
            val encryptedFile = CryptoUtils.xorEncryptDecrypt(fileBytes, sessionKey)

            val dos = DataOutputStream(socket.getOutputStream())

            dos.writeInt(1) // Type: File
            dos.writeInt(encryptedName.size)
            dos.write(encryptedName)
            dos.writeInt(encryptedFile.size)
            dos.write(encryptedFile)
            dos.flush()

            withContext(Dispatchers.Main) { onStatusUpdate("✅ Sent $fileName") }
        } catch (e: OutOfMemoryError) {
            withContext(Dispatchers.Main) { Toast.makeText(context, "File is too large for RAM processing!", Toast.LENGTH_LONG).show() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

@SuppressLint("Range")
fun getFileName(context: Context, uri: Uri): String {
    var result: String? = null
    if (uri.scheme == "content") {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) result = cursor.getString(cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME))
        }
    }
    if (result == null) {
        result = uri.path
        val cut = result?.lastIndexOf('/') ?: -1
        if (cut != -1) result = result?.substring(cut + 1)
    }
    return result ?: "shared_file_${System.currentTimeMillis()}"
}

fun generateQrCode(text: String, size: Int = 512): ImageBitmap? {
    if (text.isBlank() || text.contains("Fetching...")) return null
    return try {
        val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(bitMatrix.width, bitMatrix.height, Bitmap.Config.RGB_565)
        for (x in 0 until bitMatrix.width) {
            for (y in 0 until bitMatrix.height) {
                bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
        bitmap.asImageBitmap()
    } catch (e: Exception) { null }
}

// ==========================================
// DYNAMIC CRYPTO UTILS OBJECT
// ==========================================

object CryptoUtils {

    // 1. Generate a fresh pair of RSA Keys
    fun generateRSAKeyPair(): java.security.KeyPair {
        val keyGen = java.security.KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048)
        return keyGen.generateKeyPair()
    }

    // 2. Parse incoming byte arrays back into an RSA Public Key
    fun getPublicKeyFromBytes(keyBytes: ByteArray): PublicKey {
        val spec = X509EncodedKeySpec(keyBytes)
        return KeyFactory.getInstance("RSA").generatePublic(spec)
    }

    // 3. Generate AES Session Key
    fun generateSessionKey(): ByteArray {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(128)
        return keyGen.generateKey().encoded
    }

    // 4. RSA Encrypt/Decrypt
    fun rsaEncrypt(data: ByteArray, publicKey: PublicKey): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(data)
    }

    fun rsaDecrypt(data: ByteArray, privateKey: java.security.PrivateKey): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, privateKey)
        return cipher.doFinal(data)
    }

    // 5. Symmetric Encrypt/Decrypt (XOR stream)
    fun xorEncryptDecrypt(data: ByteArray, sessionKey: ByteArray): ByteArray {
        val output = ByteArray(data.size)
        for (i in data.indices) {
            output[i] = (data[i].toInt() xor sessionKey[i % sessionKey.size].toInt()).toByte()
        }
        return output
    }
}