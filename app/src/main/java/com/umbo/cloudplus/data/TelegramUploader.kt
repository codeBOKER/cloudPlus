package com.umbo.cloudplus.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class TelegramUploader(private val context: Context) {
    private val jinaVectorManager = JinaVectorManager(context)

    private fun sanitizeToken(rawToken: String): String {
        var cleaned = rawToken.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .trim()
        val prefixes = listOf(
            "https://api.telegram.org/bot",
            "http://api.telegram.org/bot",
            "api.telegram.org/bot",
            "https://api.telegram.org/",
            "http://api.telegram.org/",
            "api.telegram.org/"
        )
        for (prefix in prefixes) {
            if (cleaned.startsWith(prefix, ignoreCase = true)) {
                cleaned = cleaned.substring(prefix.length)
                break
            }
        }
        if (cleaned.startsWith("bot", ignoreCase = true) && cleaned.length > 3 && cleaned[3].isDigit()) {
            cleaned = cleaned.substring(3)
        }
        return cleaned.trim().trimEnd('/')
    }

    suspend fun uploadFile(
        uri: Uri,
        fileName: String,
        mimeType: String,
        fileSize: Long,
        settings: Settings,
        onProgress: (Float) -> Unit
    ): Result<UploadedFile> = withContext(Dispatchers.IO) {
        var tempPlainFile: File? = null
        var tempEncryptedFile: File? = null
        try {
            val token = sanitizeToken(settings.botToken)
            val chatId = settings.chatId.trim()

            if (token.isBlank() || chatId.isBlank()) {
                return@withContext Result.failure(Exception("لم يتم ضبط Telegram Bot Token أو Chat ID في الإعدادات"))
            }

            val maxTelegramSize = 50 * 1024 * 1024L
            if (fileSize > maxTelegramSize) {
                return@withContext Result.failure(
                    Exception("حجم الملف ($fileName) يتجاوز الحد الأقصى المسموح به لـ Telegram Bot API (50 ميجابايت).")
                )
            }

            // Step 1: Copy from Uri to plain temp file
            tempPlainFile = File(context.cacheDir, "plain_${System.currentTimeMillis()}_$fileName")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempPlainFile).use { output ->
                    val buffer = ByteArray(8192)
                    var read: Int
                    var totalRead = 0L
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        totalRead += read
                        if (fileSize > 0) {
                            val copyProgress = (totalRead.toFloat() / fileSize.toFloat()) * 0.15f
                            onProgress(copyProgress.coerceIn(0f, 0.15f))
                        }
                    }
                }
            } ?: return@withContext Result.failure(Exception("فشل فتح ملف المصدر"))

            // Step 2: Encrypt file using AES-256
            onProgress(0.15f)
            tempEncryptedFile = File(context.cacheDir, "enc_${System.currentTimeMillis()}_$fileName")
            val encryptResult = CryptoManager.encryptFile(
                inputFile = tempPlainFile,
                outputFile = tempEncryptedFile,
                password = settings.encryptionPassword
            )

            if (encryptResult.isFailure) {
                return@withContext Result.failure(
                    encryptResult.exceptionOrNull() ?: Exception("فشل تشفير الملف")
                )
            }
            onProgress(0.3f)

            // Step 3: Upload encrypted file to Telegram sendDocument API with fixed length streaming
            val encryptedFileSize = tempEncryptedFile.length()
            val boundary = "Boundary_" + System.currentTimeMillis()

            val part1Str = "--$boundary\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n$chatId\r\n"
            val part2Str = "--$boundary\r\nContent-Disposition: form-data; name=\"document\"; filename=\"$fileName\"\r\nContent-Type: application/octet-stream\r\n\r\n"
            val part3Str = "\r\n--$boundary--\r\n"

            val part1Bytes = part1Str.toByteArray(Charsets.UTF_8)
            val part2Bytes = part2Str.toByteArray(Charsets.UTF_8)
            val part3Bytes = part3Str.toByteArray(Charsets.UTF_8)

            val totalPayloadLength = part1Bytes.size.toLong() + part2Bytes.size.toLong() + encryptedFileSize + part3Bytes.size.toLong()

            val urlStr = "https://api.telegram.org/bot$token/sendDocument"
            val url = URL(urlStr)
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 25000
                readTimeout = 120000
                if (totalPayloadLength > 0) {
                    setFixedLengthStreamingMode(totalPayloadLength)
                }
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }

            connection.outputStream.use { outputStream ->
                outputStream.write(part1Bytes)
                outputStream.write(part2Bytes)

                tempEncryptedFile.inputStream().use { fileInput ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalUploaded = 0L
                    while (fileInput.read(buffer).also { bytesRead = it } != -1) {
                        outputStream.write(buffer, 0, bytesRead)
                        totalUploaded += bytesRead
                        if (encryptedFileSize > 0) {
                            val uploadProgress = 0.3f + (totalUploaded.toFloat() / encryptedFileSize.toFloat()) * 0.7f
                            onProgress(uploadProgress.coerceIn(0.3f, 1f))
                        }
                    }
                }
                outputStream.write(part3Bytes)
            }

            val responseCode = connection.responseCode
            val responseText = if (responseCode == HttpURLConnection.HTTP_OK) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "Unknown error"
            }

            if (responseCode == HttpURLConnection.HTTP_OK) {
                var telegramFileId = ""
                try {
                    val json = JSONObject(responseText)
                    if (json.optBoolean("ok")) {
                        val resultObj = json.optJSONObject("result")
                        val docObj = resultObj?.optJSONObject("document")
                            ?: resultObj?.optJSONObject("video")
                            ?: resultObj?.optJSONObject("audio")
                            ?: resultObj?.optJSONObject("animation")
                            ?: resultObj?.optJSONObject("voice")
                        telegramFileId = docObj?.optString("file_id", "") ?: ""
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                if (telegramFileId.isBlank()) {
                    return@withContext Result.failure(Exception("لم يتم العثور على معرف الملف (file_id) في استجابة التلجرام"))
                }

                var vectorEmbedding: List<Float>? = null
                if (settings.isJinaConfigured) {
                    try {
                        val textContent = jinaVectorManager.extractTextFromFile(uri, fileName, mimeType)
                        val jinaRes = jinaVectorManager.getEmbedding(
                            text = textContent,
                            apiKey = settings.jinaApiKey,
                            task = "retrieval.passage"
                        )
                        vectorEmbedding = jinaRes.getOrNull()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                val uploadedFile = UploadedFile(
                    name = fileName,
                    mimeType = mimeType,
                    size = fileSize,
                    telegramFileId = telegramFileId,
                    isEncrypted = true,
                    vector = vectorEmbedding
                )
                onProgress(1f)
                Result.success(uploadedFile)
            } else {
                var errorDetail = responseText
                try {
                    val json = JSONObject(responseText)
                    errorDetail = json.optString("description", responseText)
                } catch (_: Exception) {}

                val finalErrorMessage = when {
                    responseCode == 403 || errorDetail.contains("Forbidden", ignoreCase = true) -> {
                        when {
                            errorDetail.contains("admin", ignoreCase = true) -> {
                                "خطأ (403 Forbidden): البوت ليس مشرفاً (Admin) في القناة/المجموعة.\nيرجى إضافة البوت كـ Admin وتفعيل صلاحية نشر الرسائل والملفات في القناة."
                            }
                            errorDetail.contains("blocked", ignoreCase = true) -> {
                                "خطأ (403 Forbidden): البوت محظور من قِبل المستخدم.\nيرجى فتح محادثة البوت في التليجرام والضغط على /start إلغاء الحظر."
                            }
                            errorDetail.contains("member", ignoreCase = true) -> {
                                "خطأ (403 Forbidden): البوت ليس عضواً في المجموعة/القناة.\nيرجى إضافة البوت إلى القناة أو المجموعة أولاً."
                            }
                            else -> {
                                "خطأ (403 Forbidden): التليجرام يرفض رفع الملفات لـ Chat ID ($chatId).\nالتفاصيل: $errorDetail\nتأكد من إضافة البوت كـ Admin في القناة أو البدء بمحادثة معه (/start)."
                            }
                        }
                    }
                    responseCode == 404 || errorDetail.equals("Not Found", ignoreCase = true) -> {
                        "خطأ (404 Not Found): Bot Token غير صحيح أو منتهي الصلاحية في التلجرام.\nيرجى التأكد من نسخ الـ Bot Token الصحيح من BotFather وإدخاله في الإعدادات بدون أخطاء."
                    }
                    errorDetail.contains("chat not found", ignoreCase = true) -> {
                        "خطأ: لم يتم العثور على Chat ID المتربط بالحساب ($chatId).\nيرجى التأكد من كتابة Chat ID صحيح وبدء محادثة (/start) مع البوت أولاً."
                    }
                    else -> {
                        "خطأ في Telegram API ($responseCode): $errorDetail"
                    }
                }

                Result.failure(Exception(finalErrorMessage))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            tempPlainFile?.delete()
            tempEncryptedFile?.delete()
        }
    }

    suspend fun downloadAndDecryptFile(
        uploadedFile: UploadedFile,
        settings: Settings,
        destinationFile: File,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var tempEncryptedFile: File? = null
        try {
            val token = sanitizeToken(settings.botToken)
            if (token.isBlank()) {
                return@withContext Result.failure(Exception("لم يتم ضبط Telegram Bot Token في الإعدادات"))
            }
            if (uploadedFile.telegramFileId.isBlank()) {
                return@withContext Result.failure(Exception("معرف الملف على التلجرام غير متوفر (File ID missing)"))
            }

            destinationFile.parentFile?.mkdirs()

            onProgress(0.05f)

            // Step 1: getFile API to get file_path from Telegram
            val getFileUrl = "https://api.telegram.org/bot$token/getFile?file_id=${uploadedFile.telegramFileId}"
            val getFileConn = (URL(getFileUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
            }

            val getFileCode = getFileConn.responseCode
            if (getFileCode != HttpURLConnection.HTTP_OK) {
                val errText = getFileConn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $getFileCode"
                var detail = errText
                try {
                    val json = JSONObject(errText)
                    detail = json.optString("description", errText)
                } catch (_: Exception) {}
                if (getFileCode == 404 || detail.equals("Not Found", ignoreCase = true)) {
                    detail = "Bot Token غير صحيح أو منتهي الصلاحية (404 Not Found)"
                }
                return@withContext Result.failure(Exception("فشل الحصول على معلومات الملف من تلجرام: $detail"))
            }

            val getFileResponseBody = getFileConn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(getFileResponseBody)
            if (!json.optBoolean("ok")) {
                val desc = json.optString("description", "خطأ غير معروف")
                return@withContext Result.failure(Exception("خطأ من تلجرام: $desc"))
            }

            val resultObj = json.getJSONObject("result")
            val filePath = resultObj.getString("file_path")
            val downloadUrl = "https://api.telegram.org/file/bot$token/$filePath"

            onProgress(0.15f)

            // Step 2: Download encrypted file
            tempEncryptedFile = File(context.cacheDir, "dl_enc_${System.currentTimeMillis()}_${uploadedFile.name}")
            val downloadConn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 120000
            }

            val downloadCode = downloadConn.responseCode
            if (downloadCode != HttpURLConnection.HTTP_OK) {
                return@withContext Result.failure(Exception("فشل تنزيل الملف من تلجرام (HTTP $downloadCode)"))
            }

            val totalSize = downloadConn.contentLengthLong.takeIf { it > 0 } ?: uploadedFile.size
            downloadConn.inputStream.use { input ->
                FileOutputStream(tempEncryptedFile).use { output ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalDownloaded = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalDownloaded += bytesRead
                        if (totalSize > 0) {
                            val dlProgress = 0.15f + (totalDownloaded.toFloat() / totalSize.toFloat()) * 0.65f
                            onProgress(dlProgress.coerceIn(0.15f, 0.8f))
                        }
                    }
                }
            }

            onProgress(0.85f)

            // Step 3: Decrypt encrypted file to destination
            val decryptResult = CryptoManager.decryptFile(
                inputFile = tempEncryptedFile,
                outputFile = destinationFile,
                password = settings.encryptionPassword
            )

            if (decryptResult.isFailure) {
                destinationFile.delete()
                return@withContext Result.failure(
                    decryptResult.exceptionOrNull() ?: Exception("فشل فك تشفير الملف")
                )
            }

            onProgress(1.0f)
            Result.success(destinationFile)
        } catch (e: Exception) {
            destinationFile.delete()
            Result.failure(e)
        } finally {
            tempEncryptedFile?.delete()
        }
    }

    suspend fun testConnection(settings: Settings): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val token = sanitizeToken(settings.botToken)
            val chatId = settings.chatId.trim()

            if (token.isBlank() || chatId.isBlank()) {
                return@withContext Result.failure(Exception("Bot Token و Chat ID مطلوبان ولا يمكن إبقاؤهما فارغين"))
            }

            // 1. Verify Bot Token
            val getMeUrl = "https://api.telegram.org/bot$token/getMe"
            val meConn = (URL(getMeUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
            }
            if (meConn.responseCode != HttpURLConnection.HTTP_OK) {
                val errText = meConn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                var detail = "Bot Token غير صحيح (HTTP ${meConn.responseCode})"
                try {
                    val json = JSONObject(errText)
                    detail = json.optString("description", detail)
                } catch (_: Exception) {}
                if (meConn.responseCode == 404 || detail.equals("Not Found", ignoreCase = true)) {
                    detail = "Bot Token غير صحيح أو غير موجود على التلجرام (404 Not Found)"
                }
                return@withContext Result.failure(Exception(detail))
            }

            // 2. Verify Chat ID access & upload permissions
            val sendActionUrl = "https://api.telegram.org/bot$token/sendChatAction?chat_id=$chatId&action=upload_document"
            val actionConn = (URL(sendActionUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
            }
            if (actionConn.responseCode != HttpURLConnection.HTTP_OK) {
                val errText = actionConn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                var detail = "Chat ID Error (HTTP ${actionConn.responseCode})"
                try {
                    val json = JSONObject(errText)
                    detail = json.optString("description", detail)
                } catch (_: Exception) {}

                val userFriendlyMessage = when {
                    actionConn.responseCode == 403 || detail.contains("Forbidden", ignoreCase = true) -> {
                        when {
                            detail.contains("admin", ignoreCase = true) -> {
                                "البوت ليس مشرفاً (Admin) في القناة/المجموعة. يرجى إضافة البوت كـ Admin وتفعيل صلاحية نشر الرسائل والملفات."
                            }
                            detail.contains("blocked", ignoreCase = true) -> {
                                "البوت محظور من قِبل المستخدم. يرجى فتح محادثة البوت وإلغاء الحظر ثم الضغط على /start."
                            }
                            detail.contains("member", ignoreCase = true) -> {
                                "البوت ليس عضواً في القناة/المجموعة. يرجى إضافة البوت إلى القناة/المجموعة أولاً."
                            }
                            else -> {
                                "التليجرام يرفض الوصول لـ Chat ID (403 Forbidden): $detail"
                            }
                        }
                    }
                    detail.contains("chat not found", ignoreCase = true) -> {
                        "لم يتم العثور على Chat ID ($chatId). يرجى التأكد من كتابته بدقة وبدء المحادثة مع البوت."
                    }
                    else -> {
                        "البوت لا يستطيع إرسال الملفات لـ Chat ID: $detail"
                    }
                }

                return@withContext Result.failure(Exception(userFriendlyMessage))
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
