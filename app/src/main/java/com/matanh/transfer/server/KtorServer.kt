package com.matanh.transfer.server

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.matanh.transfer.util.FileUtils
import com.matanh.transfer.R
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.resolveResource
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.jvm.javaio.toOutputStream
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.json.JSONObject
import timber.log.Timber
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.channels.Channels
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val TAG_KTOR_MODULE = "TransferKtorModule"
private val logger = Timber.tag(TAG_KTOR_MODULE)

// --- Connected Clients Tracking ---
private val connectedClients = java.util.concurrent.ConcurrentHashMap<String, Long>()

// --- Activity Log ---
data class LogEntry(val timestamp: Long, val action: String, val fileName: String, val clientIp: String)
private val activityLog = java.util.Collections.synchronizedList(mutableListOf<LogEntry>())

fun addLogEntry(action: String, fileName: String, clientIp: String) {
    activityLog.add(LogEntry(System.currentTimeMillis(), action, fileName, clientIp))
    // Keep last 500 entries
    while (activityLog.size > 500) activityLog.removeAt(0)
}

// --- Custom Plugins (CurlDetectorPlugin, IpAddressApprovalPlugin) ---
private val IsCurlRequestKey = AttributeKey<Boolean>("IsCurlRequestKey")

val CurlDetectorPlugin = createApplicationPlugin(name = "CurlDetectorPlugin") {
    onCall { call ->
        val userAgent = call.request.headers[HttpHeaders.UserAgent]
        if (userAgent != null && userAgent.contains("curl", ignoreCase = true)) {
            call.attributes.put(IsCurlRequestKey, true)
        }
    }
}

val IpAddressApprovalPlugin = createApplicationPlugin(name = "IpAddressApprovalPlugin") {
    val serviceProvider = application.attributes[KEY_SERVICE_PROVIDER]
    onCall { call ->
        val service = serviceProvider() ?: run {
            logger.e("FileServerService not available to IPAddressApprovalPlugin")
            call.respond(HttpStatusCode.InternalServerError, "Server configuration error.")
            return@onCall
        }
        val clientIp = call.request.origin.remoteHost
        val userAgent = call.request.headers["User-Agent"]
        logger.d("IP Approval: Checking IP $clientIp (User-Agent: $userAgent)")
        if (service.isIpPermissionRequired()) {
            val approved = service.requestIpApprovalFromClient(clientIp, userAgent)
            if (!approved) {
                logger.w("IP Approval: IP $clientIp denied access.")
                call.respond(HttpStatusCode.Forbidden, "Access denied by host device.")
                return@onCall
            } else {
                logger.d("IP Approval: IP $clientIp approved.")
            }
        }
    }
}
private val KEY_SERVICE_PROVIDER = AttributeKey<() -> FileServerService?>("ServiceProviderKey")

// --- Shared File Handling Functions ---
suspend fun handleFileDownload(
    call: RoutingCall,
    context: Context,
    baseDocumentFile: DocumentFile,
    fileName: String,
    relativePath: String = ""
) {
    // 1. URL Decode filename - done automatically by the browser
    // 2. Locate & validate
    var currentDir = baseDocumentFile
    if (relativePath.isNotEmpty()) {
        val parts = relativePath.split("/")
        for (part in parts) {
            if (part.isEmpty()) continue
            val nextDir = currentDir.findFile(part)
            if (nextDir != null && nextDir.isDirectory) {
                currentDir = nextDir
            } else {
                return call.respond(HttpStatusCode.NotFound, "Directory not found: $relativePath")
            }
        }
    }

    val target = currentDir.findFile(fileName)
    if (target == null || !target.isFile || !target.canRead()) {
        return call.respond(HttpStatusCode.NotFound, "File not found: $fileName")
    }
    // 3. Determine mime & optional length
    val mime = ContentType.parse(target.type ?: ContentType.Application.OctetStream.toString())
    val length = target.length().takeIf { it > 0L }

    // 4. Open the Android stream once
    val inputStream = context.contentResolver.openInputStream(target.uri)
        ?: return call.respond(HttpStatusCode.InternalServerError, "Could not open file stream.")

    // 5. Respond with full control over headers & streaming - should be fast.
    try {
        call.respond(object : OutgoingContent.WriteChannelContent() {
            override val contentType: ContentType = mime
            override val contentLength: Long? = length
            override val headers: Headers = headersOf(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment
                    .withParameter(ContentDisposition.Parameters.FileName, fileName)
                    .toString()
            )

            override suspend fun writeTo(channel: ByteWriteChannel) {
                // Stream in a single IO-optimized coroutine
                withContext(Dispatchers.IO) {
                    inputStream.use { stream ->
                        val buffer = ByteArray(1024 * 1024) // 1 MB chunks
                        while (true) {
                            val bytesRead = stream.read(buffer)
                            if (bytesRead == -1) break
                            channel.writeFully(buffer, 0, bytesRead)
                        }
                    }
                }
            }
        })
    } catch (e: Exception) {
        logger.e("Error streaming file $fileName")
        call.respond(
            HttpStatusCode.InternalServerError,
            "Error serving file: ${e.localizedMessage}"
        )
    } finally {
        inputStream.close()
    }
}


suspend fun handleFileUpload(
    context: Context,
    baseDocumentFile: DocumentFile,
    originalFileName: String,
    byteReadChannelProvider: suspend () -> ByteReadChannel,
    notifyService: () -> Unit,
    relativePath: String = ""
): Pair<String?, String?> {

    var currentDir = baseDocumentFile
    var finalFileName = originalFileName

    if (relativePath.isNotEmpty() && relativePath.contains("/")) {
        val parts = relativePath.split("/")
        finalFileName = parts.last()
        
        for (i in 0 until parts.size - 1) {
            val folderName = parts[i].replace(Regex("""(^\s+|\s+$|^\.\.|[\\/])"""), "_")
            if (folderName.isEmpty()) continue
            
            val nextDir = currentDir.findFile(folderName)
            if (nextDir != null && nextDir.isDirectory) {
                currentDir = nextDir
            } else if (nextDir == null) {
                currentDir = currentDir.createDirectory(folderName) ?: currentDir
            }
        }
    }

    // 1. Sanitize and ensure unique filename
    val sanitizedFileName = finalFileName.replace(Regex("""(^\s+|\s+$|^\.\.|[\\/])"""), "_")
    /*
    ^\s+ - Leading whitespace
    \s+$ - Trailing whitespace
    ^\.\. - ".." at start
    [\\/] - Path separators
     */

    // 2. Generate a unique filename
    val nameWithoutExt = sanitizedFileName.substringBeforeLast('.', sanitizedFileName)
    val extension = sanitizedFileName.substringAfterLast('.', "")
    val uniqueFileName =
        FileUtils.generateUniqueFileName(currentDir, nameWithoutExt, extension)

    // Always create with no specific mime (prevent the provider from adding a file extension)
    val effectiveMimeType = ContentType.Application.OctetStream.toString()
    val newFileDoc = currentDir.createFile(effectiveMimeType, uniqueFileName)
    if (newFileDoc == null || !newFileDoc.canWrite()) {
        logger.e("Failed to create document file for upload: $uniqueFileName")
        return null to "Failed to create file."
    }
    // 5) Stream upload with a buffer
    try {
        val byteReadChannel = byteReadChannelProvider()

        context.contentResolver.openOutputStream(newFileDoc.uri)?.use { outputStream ->
            val buffer = ByteArray(1024 * 1024) // 1MB buffer for speed
            val inputStream = byteReadChannel.toInputStream()
            var bytesRead: Int
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                outputStream.write(buffer, 0, bytesRead)
            }
            outputStream.flush()
        } ?: throw Exception("Cannot open output stream for ${newFileDoc.uri}")

        logger.i("File '$uniqueFileName' uploaded successfully.")
        notifyService()
        return uniqueFileName to null
    } catch (e: Exception) {
        newFileDoc.delete() // Clean up
        logger.e("Error during file upload: $uniqueFileName")
        return null to e.localizedMessage
    }
}

suspend fun handleFileChunkUpload(
    context: Context,
    baseDocumentFile: DocumentFile,
    originalFileName: String,
    chunkIndex: Int,
    totalChunks: Int,
    byteReadChannelProvider: suspend () -> ByteReadChannel,
    notifyService: () -> Unit,
    relativePath: String = ""
): Pair<String?, String?> {
    val tempFile = java.io.File(context.cacheDir, "upload_part_$originalFileName")

    if (chunkIndex == 0 && tempFile.exists()) {
        tempFile.delete()
    }

    try {
        val byteReadChannel = byteReadChannelProvider()
        java.io.FileOutputStream(tempFile, true).use { outputStream ->
            val buffer = ByteArray(1024 * 1024)
            val inputStream = byteReadChannel.toInputStream()
            var bytesRead: Int
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                outputStream.write(buffer, 0, bytesRead)
            }
            outputStream.flush()
        }

        if (chunkIndex == totalChunks - 1) {
            // All chunks received, move to final DocumentFile
            var currentDir = baseDocumentFile
            var finalFileName = originalFileName

            if (relativePath.isNotEmpty() && relativePath.contains("/")) {
                val parts = relativePath.split("/")
                finalFileName = parts.last()
                
                for (i in 0 until parts.size - 1) {
                    val folderName = parts[i].replace(Regex("""(^\s+|\s+$|^\.\.|[\\/])"""), "_")
                    if (folderName.isEmpty()) continue
                    
                    val nextDir = currentDir.findFile(folderName)
                    if (nextDir != null && nextDir.isDirectory) {
                        currentDir = nextDir
                    } else if (nextDir == null) {
                        currentDir = currentDir.createDirectory(folderName) ?: currentDir
                    }
                }
            }

            val sanitizedFileName = finalFileName.replace(Regex("""(^\s+|\s+$|^\.\.|[\\/])"""), "_")
            val nameWithoutExt = sanitizedFileName.substringBeforeLast('.', sanitizedFileName)
            val extension =  sanitizedFileName.substringAfterLast('.', "")
            val uniqueFileName = FileUtils.generateUniqueFileName(currentDir, nameWithoutExt, extension)

            val newFileDoc = currentDir.createFile(ContentType.Application.OctetStream.toString(), uniqueFileName)
                ?: throw Exception("Failed to create final document file")

            context.contentResolver.openOutputStream(newFileDoc.uri)?.use { outputStream ->
                tempFile.inputStream().use { input ->
                    input.copyTo(outputStream)
                }
            } ?: throw Exception("Cannot open output stream for final file")

            tempFile.delete()
            notifyService()
            return uniqueFileName to null
        } else {
            return "chunk_received" to null
        }
    } catch (e: Exception) {
        logger.e(e, "Error during chunk upload")
        return null to e.localizedMessage
    }
}

fun handleFileDelete(
    baseDocumentFile: DocumentFile,
    fileName: String,
    notifyService: () -> Unit,
    relativePath: String = ""
): Pair<Boolean, String?> {
    var currentDir = baseDocumentFile
    if (relativePath.isNotEmpty()) {
        val parts = relativePath.split("/")
        for (part in parts) {
            if (part.isEmpty()) continue
            currentDir = currentDir.findFile(part) ?: return false to "Directory not found: $relativePath"
        }
    }

    val fileToDeleteDoc = currentDir.findFile(fileName)
    if (fileToDeleteDoc == null || (!fileToDeleteDoc.exists())) {
        return false to "File/Folder not found: $fileName"
    }
    return if (fileToDeleteDoc.delete()) {
        logger.i("File deleted successfully: $fileName")
        notifyService()
        true to null
    } else {
        logger.e("Failed to delete file: $fileName")
        false to "Failed to delete file: $fileName"
    }
}

fun handleFileRename(
    baseDocumentFile: DocumentFile,
    oldName: String,
    newName: String,
    notifyService: () -> Unit,
    relativePath: String = ""
): Pair<Boolean, String?> {
    var currentDir = baseDocumentFile
    if (relativePath.isNotEmpty()) {
        val parts = relativePath.split("/")
        for (part in parts) {
            if (part.isEmpty()) continue
            currentDir = currentDir.findFile(part) ?: return false to "Directory not found: $relativePath"
        }
    }

    val fileToRenameDoc = currentDir.findFile(oldName)
    if (fileToRenameDoc == null || !fileToRenameDoc.exists()) {
        return false to "File not found: $oldName"
    }
    
    // Check if newName already exists
    if (currentDir.findFile(newName) != null) {
        return false to "A file with the name '$newName' already exists."
    }

    return try {
        if (fileToRenameDoc.renameTo(newName)) {
            logger.i("File renamed successfully from $oldName to $newName")
            notifyService()
            true to null
        } else {
            logger.e("Failed to rename file: $oldName")
            false to "Failed to rename file."
        }
    } catch (e: Exception) {
        logger.e(e, "Exception during file rename")
        false to "Error renaming file: ${e.localizedMessage}"
    }
}

suspend fun handleZipDownload(
    call: RoutingCall,
    context: Context,
    baseDocumentFile: DocumentFile,
    requestedFileNames: List<String>?,
    relativePath: String = ""
) {
    var currentDir = baseDocumentFile
    if (relativePath.isNotEmpty()) {
        val parts = relativePath.split("/")
        for (part in parts) {
            if (part.isEmpty()) continue
            val nextDir = currentDir.findFile(part)
            if (nextDir != null && nextDir.isDirectory) {
                currentDir = nextDir
            } else {
                return call.respond(HttpStatusCode.NotFound, "Directory not found: $relativePath")
            }
        }
    }

    val allFiles = currentDir.listFiles().filter { it.isFile && it.canRead() }

    // Logic: If requestedFileNames is null or empty, take everything.
    // Otherwise, filter allFiles to match the names in requestedFileNames.
    val filesToZip = if (requestedFileNames.isNullOrEmpty()) {
        allFiles
    } else {
        allFiles.filter { it.name in requestedFileNames }
    }

    if (filesToZip.isEmpty()) {
        return call.respondText(
            text = "No files found to zip",
            status = HttpStatusCode.UnprocessableEntity
        )
    }

    val totalZipSize = filesToZip.sumOf { it.length() }
    val maxZipSize = 4L * 1024 * 1024 * 1024 // 4GB
    if (totalZipSize > maxZipSize) {
        return call.respondText(
            text = "Total size of requested files exceeds the 4GB limit for zip downloads.",
            status = HttpStatusCode.PayloadTooLarge
        )
    }

    val zipFileName = "transfer_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.zip"

    try {
        call.respond(object : OutgoingContent.WriteChannelContent() {
            override val contentType: ContentType = ContentType.Application.Zip
            override val headers: Headers = headersOf(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(
                    ContentDisposition.Parameters.FileName,
                    zipFileName
                ).toString()
            )

            override suspend fun writeTo(channel: ByteWriteChannel) {
                withContext(Dispatchers.IO) {
                    val outputStream: OutputStream = channel.toOutputStream()
                    ZipOutputStream(outputStream).use { zipOut ->
                        val buffer = ByteArray(1024 * 1024) // 1MB buffer for speed
                        for (file in filesToZip) {
                            val name = file.name ?: continue
                            zipOut.putNextEntry(ZipEntry(name))
                            context.contentResolver.openInputStream(file.uri)?.use { input ->
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    zipOut.write(buffer, 0, read)
                                }
                            }
                            zipOut.closeEntry()
                        }
                    }
                }
            }
        })
    } catch (e: Exception) {
        logger.e(e, "Error zipping files")
        if (!call.response.isCommitted) {
            call.respond(HttpStatusCode.InternalServerError, "Zip Error: ${e.localizedMessage}")
        }
    }
}

// --- Ktor Application Module ---
fun Application.ktorServer(
    context: Context,
    serviceProviderLambda: () -> FileServerService?,
    sharedDirUri: Uri
) {
    val applicationContext = context
    attributes.put(KEY_SERVICE_PROVIDER, serviceProviderLambda)
    val fileServerService = serviceProviderLambda()
    if (fileServerService == null) {
        log.error("FileServerService is null in Ktor module. Server might not function correctly.")
        return
    }
    val baseDocumentFile = DocumentFile.fromTreeUri(applicationContext, sharedDirUri)
    if (baseDocumentFile == null || !baseDocumentFile.isDirectory || !baseDocumentFile.canRead()) {
        log.error("Shared directory URI is not accessible: $sharedDirUri")
        return
    }

    // Install Plugins
    install(CurlDetectorPlugin)
    install(CallLogging)
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            logger.e("Unhandled error: ${cause.localizedMessage}")
            call.respondText(
                text = "500: ${cause.localizedMessage}",
                status = HttpStatusCode.InternalServerError
            )
        }
        status(HttpStatusCode.NotFound) { call, status ->
            call.respondText(text = "404: Page Not Found", status = status)
        }
    }
    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("X-File-Name")
        allowHeader("X-Relative-Path")
        anyHost()
        allowCredentials = true
    }
    install(Authentication) {
        basic("auth-basic") {
            realm = applicationContext.getString(R.string.app_name)
            validate { credentials ->
                if (fileServerService.isPasswordProtectionEnabled()) {
                    if (fileServerService.checkPassword(credentials.password)) {
                        UserIdPrincipal(credentials.name)
                    } else {
                        null
                    }
                } else {
                    UserIdPrincipal(credentials.name)
                }
            }
        }
    }
    install(IpAddressApprovalPlugin)
    install(ContentNegotiation) { json() }

    // Routing
    routing {
        staticResources("/assets", "assets") {
            preCompressed(CompressedFileType.GZIP)
            default("index.html")
        }

        authenticate("auth-basic", optional = !fileServerService.isPasswordProtectionEnabled()) {
            get("/") {
                val isCurl = call.attributes.getOrNull(IsCurlRequestKey) == true
                if (isCurl) {
                    val fileNames = baseDocumentFile.listFiles()
                        .filter { it.isFile }
                        .joinToString("\n") { it.name ?: "unknown_file" }
                    call.respondText(fileNames, ContentType.Text.Plain)
                }
                val resource = call.resolveResource("index.html", "assets")
                if (resource != null) {
                    call.respond(resource)
                } else {
                    call.respond(
                        HttpStatusCode.NotFound,
                        "UI not found (index.html missing in assets)."
                    )
                }
            }

            route("/api") {
                get("/ping") {
                    call.respondText("pong")
                }

                get("/files") {
                    try {
                        val relativePath = call.request.queryParameters["path"] ?: ""
                        var currentDir = baseDocumentFile

                        // Traverse path to find the requested directory
                        if (relativePath.isNotEmpty()) {
                            val parts = relativePath.split("/")
                            for (part in parts) {
                                if (part.isEmpty()) continue
                                val nextDir = currentDir?.findFile(part)
                                if (nextDir != null && nextDir.isDirectory) {
                                    currentDir = nextDir
                                } else {
                                    // Path not found or is not a directory
                                    call.respond(HttpStatusCode.NotFound, "Directory not found")
                                    return@get
                                }
                            }
                        }

                        val filesList = (currentDir?.listFiles() ?: emptyArray())
                            .filter { it.canRead() } // Include both files and directories
                            .mapNotNull { docFile ->
                                val lastModifiedDate = Date(docFile.lastModified())
                                val dateFormat = SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss",
                                    Locale.getDefault()
                                ).apply {
                                    timeZone = TimeZone.getDefault()
                                }
                                val isDir = docFile.isDirectory
                                FileInfo(
                                    name = docFile.name ?: "Unknown",
                                    size = if (isDir) 0L else docFile.length(),
                                    formattedSize = if (isDir) "" else FileUtils.formatFileSize(docFile.length()),
                                    lastModified = dateFormat.format(lastModifiedDate),
                                    type = if (isDir) "directory" else (docFile.type ?: "unknown"),
                                    downloadUrl = if (isDir) "" else "/api/download/${
                                        URLEncoder.encode(docFile.name ?: "", "UTF-8").replace("+", "%20")
                                    }",
                                    isDirectory = isDir
                                )
                            }
                        logger.d("Files list: $filesList")
                        call.respond(FileListResponse(filesList))
                    } catch (e: Exception) {
                        logger.e("Error listing files")
                        call.respond(
                            HttpStatusCode.InternalServerError,
                            ErrorResponse("Error listing files: ${e.localizedMessage}")
                        )
                    }
                }

                get("/download/{fileNameEncoded}") {
                    val fileNameEncoded = call.parameters["fileNameEncoded"] ?: run {
                        call.respond(HttpStatusCode.BadRequest, "File name missing.")
                        return@get
                    }
                    val path = call.request.queryParameters["path"] ?: ""
                    handleFileDownload(call, applicationContext, baseDocumentFile, fileNameEncoded, path)
                }
                get("/zip") {
                    val path = call.request.queryParameters["path"] ?: ""
                    handleZipDownload(call, applicationContext, baseDocumentFile, null, path)
                }
                post("/zip") {
                    val files = call.receiveParameters().getAll("f")
                    val path = call.request.queryParameters["path"] ?: ""
                    handleZipDownload(call, applicationContext, baseDocumentFile, files, path)
                }

                get("/clients") {
                    val now = System.currentTimeMillis()
                    val clientIp = call.request.origin.remoteAddress
                    connectedClients[clientIp] = now
                    connectedClients.entries.removeIf { (_, ts) -> now - ts > 30_000 }
                    val clientList = connectedClients.keys.toList()
                    call.respondText(
                        org.json.JSONObject().apply {
                            put("count", clientList.size)
                            put("clients", org.json.JSONArray(clientList))
                        }.toString(),
                        ContentType.Application.Json
                    )
                }

                get("/encryption-key") {
                    val prefs = applicationContext.getSharedPreferences(
                        com.matanh.transfer.util.Constants.SHARED_PREFS_NAME, Context.MODE_PRIVATE
                    )
                    val enabled = prefs.getBoolean("pref_key_encryption_enabled", false)
                    if (!enabled) {
                        call.respond(HttpStatusCode.OK, mapOf("enabled" to false, "key" to ""))
                        return@get
                    }
                    var key = com.matanh.transfer.util.EncryptionUtils.getKeyBase64()
                    if (key == null) {
                        key = com.matanh.transfer.util.EncryptionUtils.generateKey()
                    }
                    call.respond(HttpStatusCode.OK, mapOf("enabled" to true, "key" to key))
                }

                get("/logs") {
                    val logs = activityLog.toList().reversed().map { entry ->
                        mapOf(
                            "timestamp" to entry.timestamp,
                            "action" to entry.action,
                            "fileName" to entry.fileName,
                            "clientIp" to entry.clientIp
                        )
                    }
                    call.respond(HttpStatusCode.OK, mapOf("logs" to logs))
                }

                get("/storage") {
                    try {
                        val path = applicationContext.getExternalFilesDir(null) ?: applicationContext.filesDir
                        val stat = android.os.StatFs(path.path)
                        val blockSize = stat.blockSizeLong
                        val totalBlocks = stat.blockCountLong
                        val availableBlocks = stat.availableBlocksLong

                        val totalBytes = totalBlocks * blockSize
                        val availableBytes = availableBlocks * blockSize
                        val usedBytes = totalBytes - availableBytes
                        val usagePercentage = if (totalBytes > 0) ((usedBytes * 100) / totalBytes).toInt() else 0

                        call.respond(StorageResponse(totalBytes, availableBytes, usedBytes, usagePercentage))
                    } catch (e: Exception) {
                        call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Failed to get storage info"))
                    }
                }

                post("/upload") {
                    var filesUploadedCount = 0
                    val uploadedFileNames = mutableListOf<String>()
                    val headerRelativePath = call.request.headers["X-Relative-Path"] ?: ""
                    try {
                        val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE) // allow more then 50MB (#3)
                        multipart.forEachPart { part ->
                            when (part) {
                                is PartData.FileItem -> {
                                    val originalFileName = part.originalFileName ?: "uploaded_file"
                                    logger.d("Receiving file: $originalFileName")
                                    val (fileName, error) = handleFileUpload(
                                        context = applicationContext,
                                        baseDocumentFile = baseDocumentFile,
                                        originalFileName = originalFileName,
                                        byteReadChannelProvider = { part.provider() },
                                        notifyService = { fileServerService.notifyFilePushed(originalFileName) },
                                        relativePath = headerRelativePath
                                    )
                                    if (fileName != null) {
                                        uploadedFileNames.add(fileName)
                                        filesUploadedCount++
                                        addLogEntry("upload", fileName, call.request.origin.remoteAddress)
                                    } else {
                                        logger.e("Upload failed for $originalFileName: $error")
                                    }
                                }

                                is PartData.FormItem -> {
                                    logger.d("Form item: ${part.name} = ${part.value}")
                                }

                                else -> {}
                            }
                            part.dispose()
                        }
                        if (filesUploadedCount > 0) {
                            call.respondText(
                                "Successfully uploaded: ${
                                    uploadedFileNames.joinToString(
                                        ", "
                                    )
                                }"
                            )
                        } else {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                "No files were uploaded or upload failed."
                            )
                        }
                    } catch (e: Exception) {
                        logger.e("Exception during file upload")
                        call.respond(
                            HttpStatusCode.InternalServerError,
                            "Upload error: ${e.localizedMessage}"
                        )
                    }
                }

                post("/upload/chunk") {
                    try {
                        val fileName = call.request.headers["X-File-Name"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                        val chunkIndex = call.request.headers["X-Chunk-Index"]?.toIntOrNull()
                        val totalChunks = call.request.headers["X-Total-Chunks"]?.toIntOrNull()
                        val relativePath = call.request.headers["X-Relative-Path"]?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""

                        if (fileName == null || chunkIndex == null || totalChunks == null) {
                            call.respond(HttpStatusCode.BadRequest, "Missing chunk headers")
                            return@post
                        }

                        val multipart = call.receiveMultipart()
                        var chunkUploaded = false
                        var finalFileName: String? = null
                        var uploadError: String? = null

                        multipart.forEachPart { part ->
                            if (part is PartData.FileItem) {
                                val (result, error) = handleFileChunkUpload(
                                    context = applicationContext,
                                    baseDocumentFile = baseDocumentFile,
                                    originalFileName = fileName,
                                    chunkIndex = chunkIndex,
                                    totalChunks = totalChunks,
                                    byteReadChannelProvider = { part.provider() },
                                    notifyService = { fileServerService.notifyFilePushed(fileName) },
                                    relativePath = relativePath
                                )
                                if (result != null) {
                                    chunkUploaded = true
                                    if (result != "chunk_received") {
                                        finalFileName = result
                                    }
                                } else {
                                    uploadError = error
                                }
                            }
                            part.dispose()
                        }

                        if (chunkUploaded) {
                            if (finalFileName != null) {
                                addLogEntry("upload", finalFileName!!, call.request.origin.remoteAddress)
                                call.respond(HttpStatusCode.OK, "File fully uploaded: $finalFileName")
                            } else {
                                call.respond(HttpStatusCode.OK, "Chunk $chunkIndex received")
                            }
                        } else {
                            call.respond(HttpStatusCode.InternalServerError, "Chunk upload failed: $uploadError")
                        }
                    } catch (e: Exception) {
                        logger.e(e, "Exception during chunk upload")
                        call.respond(HttpStatusCode.InternalServerError, "Chunk upload error: ${e.localizedMessage}")
                    }
                }

                post("/delete") {
                    try {
                        val requestBody = call.receiveText()
                        val jsonObject = JSONObject(requestBody)
                        val fileNameToDelete = jsonObject.optString("filename", "")
                        val path = jsonObject.optString("path", "")
                        if (fileNameToDelete.isEmpty()) {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                ErrorResponse("Filename not provided.")
                            )
                            return@post
                        }
                        val (success, error) = handleFileDelete(
                            baseDocumentFile = baseDocumentFile,
                            fileName = fileNameToDelete,
                            notifyService = { fileServerService.notifyFilePushed(fileNameToDelete) },
                            relativePath = path
                        )
                        if (success) {
                            addLogEntry("delete", fileNameToDelete, call.request.origin.remoteAddress)
                            call.respond(
                                HttpStatusCode.OK,
                                SuccessResponse("File '$fileNameToDelete' deleted.")
                            )
                        } else {
                            call.respond(
                                HttpStatusCode.InternalServerError,
                                ErrorResponse(error ?: "Failed to delete file.")
                            )
                        }
                    } catch (e: Exception) {
                        logger.e(e,"Error processing delete request")
                        call.respond(
                            HttpStatusCode.InternalServerError,
                            ErrorResponse("Server error during delete: ${e.localizedMessage}")
                        )
                    }
                }

                post("/rename") {
                    try {
                        val requestBody = call.receiveText()
                        val jsonObject = JSONObject(requestBody)
                        val oldName = jsonObject.optString("oldName", "")
                        val newName = jsonObject.optString("newName", "")
                        val path = jsonObject.optString("path", "")
                        if (oldName.isEmpty() || newName.isEmpty()) {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                ErrorResponse("oldName and newName must be provided.")
                            )
                            return@post
                        }
                        val (success, error) = handleFileRename(
                            baseDocumentFile = baseDocumentFile,
                            oldName = oldName,
                            newName = newName,
                            notifyService = { fileServerService.notifyFilePushed(newName) },
                            relativePath = path
                        )
                        if (success) {
                            addLogEntry("rename", "$oldName -> $newName", call.request.origin.remoteAddress)
                            call.respond(
                                HttpStatusCode.OK,
                                SuccessResponse("File '$oldName' renamed to '$newName'.")
                            )
                        } else {
                            call.respond(
                                HttpStatusCode.InternalServerError,
                                ErrorResponse(error ?: "Failed to rename file.")
                            )
                        }
                    } catch (e: Exception) {
                        logger.e(e,"Error processing rename request")
                        call.respond(
                            HttpStatusCode.InternalServerError,
                            ErrorResponse("Server error during rename: ${e.localizedMessage}")
                        )
                    }
                }
            }

            // HTTP Interface
            put("/{fileName}") {
                val fileName = call.parameters["fileName"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, "Filename missing in path for PUT.")
                    return@put
                }
                // handle simple override
                val targetFileDoc = baseDocumentFile.findFile(fileName)
                if (targetFileDoc != null && targetFileDoc.exists()) {
                    targetFileDoc.delete()
                }

                val (uploadedFileName, error) = handleFileUpload(
                    context = applicationContext,
                    baseDocumentFile = baseDocumentFile,
                    originalFileName = fileName,
                    byteReadChannelProvider = { call.receiveChannel() },
                    notifyService = { fileServerService.notifyFilePushed(fileName) }
                )
                if (uploadedFileName != null) {
                    call.respond(
                        HttpStatusCode.Created,
                        "File '$uploadedFileName' uploaded via PUT."
                    )
                } else {
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        "Error during PUT upload: $error"
                    )
                }
            }

            get("/{fileName}") {
                val fileNameEncoded = call.parameters["fileName"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, "Filename missing in path.")
                    return@get
                }
                handleFileDownload(call, applicationContext, baseDocumentFile, fileNameEncoded)
            }

            delete("/{fileName}") {
                val fileName = call.parameters["fileName"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, "Filename missing in path.")
                    return@delete
                }
                val (success, error) = handleFileDelete(
                    baseDocumentFile = baseDocumentFile,
                    fileName = fileName,
                    notifyService = { fileServerService.notifyFilePushed(fileName) }
                )
                if (success) {
                    call.respondText("File '$fileName' deleted.", status = HttpStatusCode.OK)
                } else {
                    call.respondText(
                        "Error: ${error ?: "Could not delete file '$fileName'."}",
                        status = HttpStatusCode.InternalServerError
                    )
                }
            }
        }
    }
}

// --- Serializable Data Classes ---
@Serializable
data class FileInfo(
    val name: String,
    val size: Long,
    val formattedSize: String,
    val lastModified: String,
    val type: String,
    val downloadUrl: String,
    val isDirectory: Boolean = false
)

@Serializable
data class FileListResponse(val files: List<FileInfo>)

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class SuccessResponse(val message: String)

@Serializable
data class StorageResponse(
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long,
    val usagePercentage: Int
)