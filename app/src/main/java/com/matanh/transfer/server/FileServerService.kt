package com.matanh.transfer.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.matanh.transfer.util.Constants
import com.matanh.transfer.MainActivity
import com.matanh.transfer.R
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

data class IpPermissionRequest(val ipAddress: String, val userAgent: String?, val deferred: CompletableDeferred<Boolean>)


class FileServerService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private val binder = LocalBinder()
    private var ktorServer: EmbeddedServer<*, *>? = null
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private val _serverState = MutableStateFlow<ServerState>(ServerState.UserStopped)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _ipPermissionRequests =
        MutableSharedFlow<IpPermissionRequest>(replay = 0, extraBufferCapacity = 1)
    val ipPermissionRequests = _ipPermissionRequests.asSharedFlow()

    private val _pullRefresh = MutableSharedFlow<Unit>(replay = 0)
    val pullRefresh: SharedFlow<Unit> = _pullRefresh.asSharedFlow()

    private lateinit var sharedPreferences: SharedPreferences
    // Maps IP -> Pair(expiryTime, deviceLabel)
    private val approvedIps = mutableMapOf<String, Pair<Long, String?>>()
    private lateinit var networkHelper: NetworkHelper

    var currentSharedFolderUri: Uri? = null
        private set

    @Volatile
    private var isActivityInForeground = false
    private val pendingNotificationRequests = mutableMapOf<String, Pair<String?, CompletableDeferred<Boolean>>>()

    private val pendingIntentFlags by lazy {
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }

    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null

    inner class LocalBinder : Binder() {
        fun getService(): FileServerService = this@FileServerService
    }

    companion object {
        private val logger = Timber.tag("FileServerServiceKtor")

        var isServerRunning = false
            private set

        // Constants for IP Permission Notification
        const val PERMISSION_NOTIFICATION_CHANNEL_ID = "ip_permission_channel"
        const val UPLOAD_NOTIFICATION_CHANNEL_ID = "upload_notification_channel"
        const val ACTION_IP_PERMISSION_RESPONSE = "com.matanh.transfer.ACTION_IP_PERMISSION_RESPONSE"
        const val EXTRA_IP_ADDRESS = "extra_ip_address"
        const val EXTRA_IP_PERMISSION_APPROVED = "extra_ip_permission_approved"
        private var uploadNotificationId = 5000
    }

    override fun onCreate() {
        super.onCreate()
        sharedPreferences = getSharedPreferences(Constants.SHARED_PREFS_NAME, MODE_PRIVATE)

        sharedPreferences.registerOnSharedPreferenceChangeListener(this) // track changes
        createNotificationChannel()

        networkHelper = NetworkHelper(this)
        networkHelper.register()
        observeIpChanges()

        logger.d("FileServerService onCreate")
    }

    private fun observeIpChanges() {
        serviceScope.launch {
            networkHelper.networkInfo.collectLatest { info ->
                val ipAddress = info.mainIp

                val currentState = _serverState.value
                if (currentState is ServerState.Error || currentState is ServerState.UserStopped) { // ignore user stopped/error IP changes
                    return@collectLatest
                }

                if (currentState is ServerState.AwaitNetwork || currentState is ServerState.Running) {
                    if (ipAddress != null) {
                        if (currentState is ServerState.Running && currentState.hosts.mainIp != ipAddress) {
                            logger.i("IP address changed from ${currentState.hosts.mainIp} to $ipAddress. restarting server.")
                            startKtorServer()
                        }
                        else{ // ServerState.AwaitNetwork
                            logger.i("IP address changed to $ipAddress.  restarting server.")
                            startKtorServer()
                        }
                        updateNotification()
                    } else {
                        logger.w("WiFi disconnected. Stopping server.")
                        stopKtorServer(ServerState.AwaitNetwork) // This will also update notification
                    }

                }
            }
        }
    }

    fun activityResumed() {
        isActivityInForeground = true
        if (pendingNotificationRequests.isNotEmpty()) {
            serviceScope.launch {
                val requestsToForward = pendingNotificationRequests.toMap()
                pendingNotificationRequests.clear()
                requestsToForward.forEach { (ip, pair) ->
                    val notificationManager =
                        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.cancel(ip.hashCode())
                    logger.d("Forwarding background IP request for $ip to foreground activity.")
                    _ipPermissionRequests.emit(IpPermissionRequest(ip, pair.first, pair.second))
                }
            }
        }
    }

    fun activityPaused() {
        isActivityInForeground = false
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        val passwordKey = getString(R.string.pref_key_server_password)
        val ipPermissionKey = getString(R.string.pref_key_ip_permission_enabled)
        val serverPortKey = getString(R.string.pref_key_server_port)

        // Check if a setting that requires a server restart was changed
        if (key == passwordKey || key == ipPermissionKey || key == serverPortKey) {
            // Only restart if the server is currently running
            if (ktorServer != null) {
                logger.i("A server setting changed. Restarting Ktor server.")
                startKtorServer() // The restart is now handled by startKtorServer
            }
        }
    }

    // Called from the server to create a "refresh" event
    fun notifyFilePushed(fileName: String = "") {
        CoroutineScope(Dispatchers.Default).launch {
            _pullRefresh.emit(Unit)
        }
        if (fileName.isNotEmpty()) {
            showUploadNotification(fileName)
        }
    }

    private fun showUploadNotification(fileName: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = uploadNotificationId++
        val notification = NotificationCompat.Builder(this, UPLOAD_NOTIFICATION_CHANNEL_ID)
            .setContentTitle("File received")
            .setContentText(fileName)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setAutoCancel(true)
            .setTimeoutAfter(5000)
            .build()
        notificationManager.notify(id, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Constants.NOTIFICATION_ID, createNotification())
        logger.d("onStartCommand: ${intent?.action}")
        when (intent?.action) {
            Constants.ACTION_START_SERVICE -> {
                val folderUriString = intent.getStringExtra(Constants.EXTRA_FOLDER_URI)
                if (folderUriString != null) {
                    currentSharedFolderUri = folderUriString.toUri()
                    startKtorServer()
                } else {
                    logger.e("Folder URI missing, stopping service")
                    _serverState.value = ServerState.Error("Folder URI missing.")
                    stopSelf()
                }
            }

            Constants.ACTION_STOP_SERVICE -> {
                stopKtorServer(ServerState.UserStopped)
                stopSelf()
            }

            ACTION_IP_PERMISSION_RESPONSE -> handleIpPermissionResponse(intent)
        }
        return START_NOT_STICKY
    }

    private fun handleIpPermissionResponse(intent: Intent) {
        val ipAddress = intent.getStringExtra(EXTRA_IP_ADDRESS)
        val approved = intent.getBooleanExtra(EXTRA_IP_PERMISSION_APPROVED, false)
        if (ipAddress == null) {
            logger.e("IP address missing in permission response intent.")
            return
        }
        val pair = pendingNotificationRequests.remove(ipAddress)
        if (pair != null) {
            val deferred = pair.second
            if (!deferred.isCompleted) {
                logger.i("Completing permission for $ipAddress with result: $approved via notification.")
                deferred.complete(approved)
            }
        }
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(ipAddress.hashCode())
    }

    private fun startKtorServer() {
        serviceScope.launch {
            _serverState.value = ServerState.Starting
            updateNotification()

            if (ktorServer != null) {
                logger.i("Stopping existing Ktor server for restart...")
                ktorServer?.stop(500, 1000)
                ktorServer = null
            }

            if (currentSharedFolderUri == null) {
                _serverState.value = ServerState.Error("Shared folder not set.")
                updateNotification()
                return@launch
            }
            val baseDocFile =
                DocumentFile.fromTreeUri(this@FileServerService, currentSharedFolderUri!!)
            if (baseDocFile == null || !baseDocFile.canRead()) {
                _serverState.value = ServerState.Error("Shared folder not accessible.")
                updateNotification()
                return@launch
            }

            try {
                val networkState = networkHelper.networkInfo.value

                val ipAddress = networkState.mainIp
                if (ipAddress == null) {
                    _serverState.value = ServerState.AwaitNetwork
                    logger.e("Failed to get local IP address.")
                    updateNotification()
                    return@launch
                }

                val serviceProvider = { this@FileServerService }
                val portToUse = getServerPort()
                
                ktorServer = embeddedServer(CIO, port = portToUse, host = "0.0.0.0") {
                    this@embeddedServer.ktorServer(
                        applicationContext, serviceProvider, currentSharedFolderUri!!
                    )
                }.apply {
                    start(wait = false)
                }

                _serverState.value = ServerState.Running(networkState, portToUse)
                isServerRunning = true
                logger.i("Ktor Server started on $ipAddress:$portToUse")
                updateNotification()
                registerMdnsService(portToUse)
            } catch (e: Exception) {
                val cause = e.cause;
                if (cause is java.net.BindException){
                    val portToUse = getServerPort()
                    logger.e("Port $portToUse is already in use. ")
                    _serverState.value = ServerState.Error("Port $portToUse is already in use.")
                };
                else{
                logger.e(e)
                _serverState.value = ServerState.Error("INTERNAL: Failed to start server: ${e.localizedMessage}")

                }
                ktorServer?.stop(1000, 2000)
                ktorServer = null
                updateNotification()
            }
        }
    }

    private fun stopKtorServer(state: ServerState) {
        serviceScope.launch {
            try {
                ktorServer?.stop(1000, 2000)
            } catch (e: Exception) {
                logger.e(e, "Exception while stopping Ktor server $e")
            } finally {
                ktorServer = null
                _serverState.value = state
                isServerRunning = false
                unregisterMdnsService()
                logger.i("Ktor Server stopped.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (state != ServerState.UserStopped) updateNotification() // if user stopped, the notification can be removed
            }

        }
    }

    suspend fun requestIpApprovalFromClient(ipAddress: String, userAgent: String?): Boolean {
        logger.d("Requesting IP approval from $ipAddress")
        val now = System.currentTimeMillis()
        approvedIps.entries.removeIf { (_, v) -> v.first <= now }
        if (approvedIps.contains(ipAddress)) return true

        val deferred = CompletableDeferred<Boolean>()
        if (isActivityInForeground) {
            logger.d("Activity is in foreground. Emitting request to UI.")
            _ipPermissionRequests.emit(IpPermissionRequest(ipAddress, userAgent, deferred))
        } else {
            logger.d("Activity is in background. Showing notification for IP permission.")
            pendingNotificationRequests[ipAddress] = Pair(userAgent, deferred)
            showIpPermissionNotification(ipAddress, userAgent)
        }

        val approved = try {
            deferred.await()
        } catch (e: CancellationException) {
            logger.w("IP approval for $ipAddress was cancelled.")
            pendingNotificationRequests.remove(ipAddress)
            false
        }

        if (approved) {
            // Store the friendly device label parsed from User-Agent
            val label = parseUserAgentLabel(userAgent)
            approvedIps[ipAddress] = Pair(now + Constants.IP_PERMISSION_VALIDITY_MS, label)
        }
        return approved
    }

    /** Returns a list of active trusted devices as Pair(ipAddress, friendlyLabel?) */
    fun getTrustedDevices(): List<Pair<String, String?>> {
        val now = System.currentTimeMillis()
        approvedIps.entries.removeIf { (_, v) -> v.first <= now }
        return approvedIps.map { (ip, v) -> Pair(ip, v.second) }
    }

    /** Legacy: used internally */
    fun getTrustedIps(): List<String> = getTrustedDevices().map { it.first }

    fun revokeTrust(ipAddress: String) {
        approvedIps.remove(ipAddress)
        logger.i("Trust revoked for IP: $ipAddress")
    }

    /**
     * Parses a raw User-Agent string into a compact friendly label.
     * e.g. "Chrome on Android 13 (SM-A325F)"
     */
    private fun parseUserAgentLabel(userAgent: String?): String? {
        if (userAgent == null) return null
        val ua = userAgent
        val os = when {
            ua.contains("Android") -> {
                val v = Regex("Android ([0-9.]+)").find(ua)?.groupValues?.get(1)
                if (v != null) "Android $v" else "Android"
            }
            ua.contains("iPhone") || ua.contains("iPad") -> {
                val v = Regex("OS ([0-9_]+)").find(ua)?.groupValues?.get(1)?.replace('_', '.')
                if (v != null) "iOS $v" else "iOS"
            }
            ua.contains("Windows NT") -> {
                when (Regex("Windows NT ([0-9.]+)").find(ua)?.groupValues?.get(1)) {
                    "10.0" -> "Windows 10/11"; "6.3" -> "Windows 8.1"
                    "6.2" -> "Windows 8"; "6.1" -> "Windows 7"; else -> "Windows"
                }
            }
            ua.contains("Macintosh") -> "macOS"
            ua.contains("Linux") -> "Linux"
            else -> null
        }
        val browser = when {
            ua.contains("Edg/") -> "Edge"
            ua.contains("OPR/") || ua.contains("Opera") -> "Opera"
            ua.contains("Chrome/") -> "Chrome"
            ua.contains("Firefox/") -> "Firefox"
            ua.contains("Safari/") && !ua.contains("Chrome") -> "Safari"
            else -> null
        }
        val model = if (ua.contains("Android")) {
            Regex("Android [0-9.]+; ([^;)]+)").find(ua)?.groupValues?.get(1)?.trim()
        } else null
        return listOfNotNull(browser, if (os != null) "on $os" else null, if (model != null) "($model)" else null)
            .joinToString(" ").ifEmpty { null }
    }

    fun isIpPermissionRequired(): Boolean =
        sharedPreferences.getBoolean(getString(R.string.pref_key_ip_permission_enabled), true)

    fun isPasswordProtectionEnabled(): Boolean =
        !sharedPreferences.getString(getString(R.string.pref_key_server_password), null)
            .isNullOrEmpty()

    fun getServerPassword(): String? =
        sharedPreferences.getString(getString(R.string.pref_key_server_password), null)

    fun checkPassword(providedPassword: String): Boolean = getServerPassword() == providedPassword

    fun getServerPort(): Int {
        val portStr = sharedPreferences.getString(getString(R.string.pref_key_server_port), Constants.DEFAULT_SERVER_PORT.toString())
        return portStr?.toIntOrNull() ?: Constants.DEFAULT_SERVER_PORT
    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        serviceChannel.description = getString(R.string.notification_channel_description)
        val permissionChannel = NotificationChannel(
            PERMISSION_NOTIFICATION_CHANNEL_ID,
            "IP Permission Requests",
            NotificationManager.IMPORTANCE_HIGH
        )
        permissionChannel.description =
            "Shows notifications to allow or deny connections from new IP addresses."
        val uploadChannel = NotificationChannel(
            UPLOAD_NOTIFICATION_CHANNEL_ID,
            "Upload Notifications",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        uploadChannel.description = "Shows notifications when files are uploaded to the server."
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(serviceChannel)
        manager.createNotificationChannel(permissionChannel)
        manager.createNotificationChannel(uploadChannel)
    }

    private fun showIpPermissionNotification(ipAddress: String, userAgent: String?) {
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val uniqueId = ipAddress.hashCode()
        val contentIntent = Intent(this, MainActivity::class.java).let {
            PendingIntent.getActivity(this, uniqueId, it, pendingIntentFlags)
        }
        val allowIntent = Intent(this, FileServerService::class.java).apply {
            action = ACTION_IP_PERMISSION_RESPONSE
            putExtra(EXTRA_IP_ADDRESS, ipAddress)
            putExtra(EXTRA_IP_PERMISSION_APPROVED, true)
        }
        val allowPendingIntent =
            PendingIntent.getService(this, uniqueId * 2, allowIntent, pendingIntentFlags)
        val denyIntent = Intent(this, FileServerService::class.java).apply {
            action = ACTION_IP_PERMISSION_RESPONSE
            putExtra(EXTRA_IP_ADDRESS, ipAddress)
            putExtra(EXTRA_IP_PERMISSION_APPROVED, false)
        }
        val denyPendingIntent =
            PendingIntent.getService(this, uniqueId * 2 + 1, denyIntent, pendingIntentFlags)
        val deviceText = if (userAgent != null) "$ipAddress ($userAgent)" else ipAddress
        val notification = NotificationCompat.Builder(this, PERMISSION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.permission_request_title))
            .setContentText(getString(R.string.permission_request_message, deviceText))
            .setSmallIcon(R.drawable.ic_stat_name).setContentIntent(contentIntent)
            .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, getString(R.string.allow), allowPendingIntent)
            .addAction(0, getString(R.string.deny), denyPendingIntent).build()
        notificationManager.notify(uniqueId, notification)
    }

    private fun updateNotification() {
        val notification = createNotification()
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(Constants.NOTIFICATION_ID, notification)
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent =
            PendingIntent.getActivity(this, 0, notificationIntent, pendingIntentFlags)
        val stopIntent = Intent(this, FileServerService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, pendingIntentFlags)

        val (title, text) = when (val state = _serverState.value) {
            is ServerState.Running -> getString(R.string.file_server_notification_title) to getString(
                R.string.file_server_notification_text, state.hosts.mainIp, state.port
            )

            is ServerState.Starting -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_starting
            )

            is ServerState.UserStopped -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_stopped
            )
            is ServerState.AwaitNetwork -> getString(R.string.file_server_notification_title) to getString(
                R.string.waiting_for_network
            )

            is ServerState.Error -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_error_format, state.message
            )
        }

        return NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title).setContentText(text).setSmallIcon(R.drawable.ic_stat_name)
            .setContentIntent(pendingIntent).setOngoing(true)
            .addAction(R.drawable.ic_stop_black, getString(R.string.stop_server), stopPendingIntent)
            .build()
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun registerMdnsService(port: Int) {
        try {
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = "Transfer"
                serviceType = "_http._tcp."
                setPort(port)
            }
            nsdManager = (getSystemService(Context.NSD_SERVICE) as? NsdManager)
            nsdRegistrationListener = object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    logger.e("mDNS registration failed: $errorCode")
                }
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    logger.e("mDNS unregistration failed: $errorCode")
                }
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    logger.i("mDNS service registered: ${serviceInfo.serviceName}")
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    logger.i("mDNS service unregistered")
                }
            }
            nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, nsdRegistrationListener)
        } catch (e: Exception) {
            logger.e(e, "Failed to register mDNS service")
        }
    }

    private fun unregisterMdnsService() {
        try {
            nsdRegistrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (e: Exception) {
            logger.e(e, "Failed to unregister mDNS service")
        }
        nsdRegistrationListener = null
    }

    override fun onDestroy() {
        logger.d("FileServerService onDestroy")
        networkHelper.unregister()
        sharedPreferences.unregisterOnSharedPreferenceChangeListener(this)
        stopKtorServer(ServerState.UserStopped) // Ensure server is stopped
        serviceJob.cancel() // Cancel all coroutines in this scope
        super.onDestroy()
    }

}