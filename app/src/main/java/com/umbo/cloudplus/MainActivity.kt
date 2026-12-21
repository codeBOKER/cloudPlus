package com.umbo.cloudplus

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Collections
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material3.FabPosition
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.umbo.cloudplus.data.DownloadedFile
import com.umbo.cloudplus.data.DownloadedFileRepository
import com.umbo.cloudplus.data.FileRepository
import com.umbo.cloudplus.data.JinaVectorManager
import com.umbo.cloudplus.data.OnboardingRepository
import com.umbo.cloudplus.data.SettingsRepository
import com.umbo.cloudplus.data.TelegramUploader
import com.umbo.cloudplus.data.UploadedFile
import com.umbo.cloudplus.data.WhatsAppBackupScheduler
import com.umbo.cloudplus.ui.components.BottomNavigationBar
import com.umbo.cloudplus.ui.components.TopSearchBar
import com.umbo.cloudplus.ui.components.UploadFloatingActionButton
import com.umbo.cloudplus.ui.components.UploadProgressBar
import com.umbo.cloudplus.ui.screens.AppLockScreen
import com.umbo.cloudplus.ui.screens.DownloadsTabContent
import com.umbo.cloudplus.ui.screens.FilesTabContent
import com.umbo.cloudplus.ui.screens.GalleryTabContent
import com.umbo.cloudplus.ui.screens.MenuTabContent
import com.umbo.cloudplus.ui.screens.OnboardingScreen
import com.umbo.cloudplus.ui.screens.SplashScreen
import com.umbo.cloudplus.ui.theme.cloudPlusTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            cloudPlusTheme {
                AppRootScreenHost()
            }
        }
    }
}

enum class AppRootState { SPLASH, ONBOARDING, MAIN }

enum class NavigationTab(val title: String, val selectedIcon: ImageVector, val unselectedIcon: ImageVector) {
    MENU("Menu", Icons.Filled.Menu, Icons.Outlined.Menu),
    FILES("Files", Icons.Filled.Folder, Icons.Outlined.Folder),
    DOWNLOADS("Downloads", Icons.Filled.Download, Icons.Outlined.Download),
    GALLERY("Gallery", Icons.Filled.Collections, Icons.Outlined.Collections),
}

@Composable
fun AppRootScreenHost() {
    val context = LocalContext.current
    val onboardingRepository = remember { OnboardingRepository(context) }
    var rootState by remember { mutableStateOf(AppRootState.SPLASH) }

    AnimatedContent(
        targetState = rootState,
        transitionSpec = {
            fadeIn() togetherWith fadeOut()
        },
        label = "AppRootTransition"
    ) { state ->
        when (state) {
            AppRootState.SPLASH -> {
                SplashScreen(
                    onSplashFinished = {
                        if (onboardingRepository.isFirstLaunch()) {
                            rootState = AppRootState.ONBOARDING
                        } else {
                            rootState = AppRootState.MAIN
                        }
                    }
                )
            }
            AppRootState.ONBOARDING -> {
                OnboardingScreen(
                    onFinishOnboarding = {
                        onboardingRepository.setFirstLaunchCompleted()
                        rootState = AppRootState.MAIN
                    }
                )
            }
            AppRootState.MAIN -> {
                MainScreen(
                    onReopenOnboarding = {
                        rootState = AppRootState.ONBOARDING
                    }
                )
            }
        }
    }
}

@Composable
fun MainScreen(
    onReopenOnboarding: () -> Unit = {}
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val settingsRepository = remember { SettingsRepository(context) }
    val fileRepository = remember { FileRepository(context) }
    val downloadedFileRepository = remember { DownloadedFileRepository(context) }
    val telegramUploader = remember { TelegramUploader(context) }
    val jinaVectorManager = remember { JinaVectorManager(context) }

    var currentTab by remember { mutableStateOf(NavigationTab.FILES) }
    var searchQuery by remember { mutableStateOf("") }

    var settings by remember { mutableStateOf(settingsRepository.getSettings()) }
    var uploadedFiles by remember { mutableStateOf(fileRepository.getUploadedFiles()) }
    var downloadedFiles by remember { mutableStateOf(downloadedFileRepository.getDownloadedFiles()) }

    var isAppLocked by remember { mutableStateOf(settings.isAppLockEnabled) }

    var vectorScores by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var isVectorSearching by remember { mutableStateOf(false) }

    var isUploading by remember { mutableStateOf(false) }
    var currentUploadingFileName by remember { mutableStateOf("") }
    var uploadProgress by remember { mutableFloatStateOf(0f) }

    // Synchronize WhatsApp Backup Schedule whenever settings change
    LaunchedEffect(settings.isWhatsAppBackupEnabled, settings.backupIntervalMonths, settings.isConfigured) {
        WhatsAppBackupScheduler.updateBackupSchedule(context, settings)
    }

    // Dynamic FLAG_SECURE window flag management
    LaunchedEffect(settings.isScreenSecurityEnabled) {
        activity?.let { act ->
            if (settings.isScreenSecurityEnabled) {
                act.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                act.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    // Auto-lock when app goes to background
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (settings.isAppLockEnabled) {
                    isAppLocked = true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(searchQuery, settings.jinaApiKey, uploadedFiles) {
        val trimmedQuery = searchQuery.trim()
        if (trimmedQuery.isBlank()) {
            vectorScores = emptyMap()
            isVectorSearching = false
            return@LaunchedEffect
        }

        if (!settings.isJinaConfigured) {
            vectorScores = emptyMap()
            isVectorSearching = false
            return@LaunchedEffect
        }

        delay(300)

        val missingVectorFiles = uploadedFiles.filter { it.vector.isNullOrEmpty() }
        if (missingVectorFiles.isNotEmpty()) {
            isVectorSearching = true
            for (file in missingVectorFiles) {
                val textContent = "File Name: ${file.name}\nMime Type: ${file.mimeType}"
                val vecRes = jinaVectorManager.getEmbedding(
                    text = textContent,
                    apiKey = settings.jinaApiKey,
                    task = "retrieval.passage"
                )
                vecRes.onSuccess { vec ->
                    val updatedFile = file.copy(vector = vec)
                    fileRepository.saveFile(updatedFile)
                }
            }
            uploadedFiles = fileRepository.getUploadedFiles()
        }

        isVectorSearching = true
        val queryEmbeddingRes = jinaVectorManager.getEmbedding(
            text = trimmedQuery,
            apiKey = settings.jinaApiKey,
            task = "retrieval.query"
        )
        isVectorSearching = false

        queryEmbeddingRes.onSuccess { queryVector ->
            val scoresMap = mutableMapOf<String, Float>()
            val latestFiles = fileRepository.getUploadedFiles()
            for (file in latestFiles) {
                val fileVec = file.vector
                if (!fileVec.isNullOrEmpty()) {
                    val similarity = jinaVectorManager.computeCosineSimilarity(queryVector, fileVec)
                    scoresMap[file.id] = similarity
                }
            }
            vectorScores = scoresMap
        }.onFailure { error ->
            vectorScores = emptyMap()
            scope.launch {
                snackbarHostState.showSnackbar("Jina Vector Search: ${error.message}")
            }
        }
    }

    fun refreshFiles() {
        uploadedFiles = fileRepository.getUploadedFiles()
    }

    fun reindexFilesWithoutVectors() {
        if (!settings.isJinaConfigured) return
        val filesToProcess = uploadedFiles.filter { it.vector == null }
        if (filesToProcess.isEmpty()) return

        scope.launch {
            isUploading = true
            var processed = 0
            for (file in filesToProcess) {
                currentUploadingFileName = "⚡ Indexing Vector: ${file.name}"
                uploadProgress = processed.toFloat() / filesToProcess.size.toFloat()

                val textContent = "File Name: ${file.name}\nMime Type: ${file.mimeType}"
                val embeddingRes = jinaVectorManager.getEmbedding(
                    text = textContent,
                    apiKey = settings.jinaApiKey,
                    task = "retrieval.passage"
                )

                embeddingRes.onSuccess { vec ->
                    val updatedFile = file.copy(vector = vec)
                    fileRepository.saveFile(updatedFile)
                }
                processed++
            }
            isUploading = false
            refreshFiles()
            snackbarHostState.showSnackbar("تم توليد المتجهات لـ $processed ملف بنجاح!")
        }
    }

    fun refreshDownloadedFiles() {
        downloadedFiles = downloadedFileRepository.getDownloadedFiles()
    }

    fun handleUploadUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (!settings.isConfigured) {
            scope.launch {
                snackbarHostState.showSnackbar("الرجاء إعداد بيانات التلجرام (Bot Token و Chat ID) أولاً من قائمة Menu.")
            }
            currentTab = NavigationTab.MENU
            return
        }

        scope.launch {
            isUploading = true
            var successCount = 0
            for (uri in uris) {
                val metadata = getFileMetadata(context, uri)
                currentUploadingFileName = metadata.name
                uploadProgress = 0f

                val result = telegramUploader.uploadFile(
                    uri = uri,
                    fileName = metadata.name,
                    mimeType = metadata.mimeType,
                    fileSize = metadata.size,
                    settings = settings,
                    onProgress = { progress ->
                        uploadProgress = progress
                    }
                )

                result.onSuccess { file ->
                    fileRepository.saveFile(file)
                    refreshFiles()
                    successCount++
                }.onFailure { error ->
                    Toast.makeText(context, "خطأ في الرفع والتشفير: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
            isUploading = false
            if (successCount > 0) {
                snackbarHostState.showSnackbar("تم تشفير ورفع $successCount ملف بنجاح إلى التلجرام!")
            }
        }
    }

    fun handleDownloadFile(file: UploadedFile) {
        if (!settings.isConfigured) {
            scope.launch {
                snackbarHostState.showSnackbar("الرجاء إعداد بيانات التلجرام (Bot Token) أولاً من قائمة Menu.")
            }
            currentTab = NavigationTab.MENU
            return
        }

        scope.launch {
            isUploading = true
            currentUploadingFileName = "تنزيل وفك تشفير: ${file.name}"
            uploadProgress = 0f

            val publicDownloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!publicDownloadsDir.exists()) {
                publicDownloadsDir.mkdirs()
            }
            var destFile = File(publicDownloadsDir, file.name)
            if (destFile.exists()) {
                destFile = File(publicDownloadsDir, "${System.currentTimeMillis()}_${file.name}")
            }

            val result = telegramUploader.downloadAndDecryptFile(
                uploadedFile = file,
                settings = settings,
                destinationFile = destFile,
                onProgress = { progress ->
                    uploadProgress = progress
                }
            )

            isUploading = false

            result.onSuccess { downloadedFile ->
                try {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(downloadedFile.absolutePath),
                        arrayOf(file.mimeType.ifBlank { "*/*" }),
                        null
                    )
                } catch (_: Exception) {}

                val savedRecord = DownloadedFile(
                    name = file.name,
                    mimeType = file.mimeType,
                    size = downloadedFile.length(),
                    localPath = downloadedFile.absolutePath,
                    telegramFileId = file.telegramFileId
                )
                downloadedFileRepository.saveDownloadedFile(savedRecord)
                refreshDownloadedFiles()

                scope.launch {
                    snackbarHostState.showSnackbar("تم التنزيل وحفظ الملف في التنزيلات بنجاح!")
                }

                try {
                    val fileUri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.provider",
                        downloadedFile
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(fileUri, file.mimeType.ifBlank { "*/*" })
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(context, "تم حفظ الملف في: ${downloadedFile.absolutePath}", Toast.LENGTH_LONG).show()
                }
            }.onFailure { error ->
                Toast.makeText(context, "خطأ في تنزيل وفك تشفير الملف: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun handleOpenDownloadedFile(file: DownloadedFile) {
        try {
            val physicalFile = File(file.localPath)
            if (!physicalFile.exists()) {
                Toast.makeText(context, "الملف غير موجود على الجهاز", Toast.LENGTH_SHORT).show()
                return
            }
            val fileUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                physicalFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, file.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "لم يتم العثور على تطبيق لفتح هذا الملف", Toast.LENGTH_SHORT).show()
        }
    }

    fun handleShareDownloadedFile(file: DownloadedFile) {
        try {
            val physicalFile = File(file.localPath)
            if (!physicalFile.exists()) {
                Toast.makeText(context, "الملف غير موجود على الجهاز", Toast.LENGTH_SHORT).show()
                return
            }
            val fileUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                physicalFile
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = file.mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, fileUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "مشاركة الملف"))
        } catch (e: Exception) {
            Toast.makeText(context, "فشل مشاركة الملف: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        handleUploadUris(uris)
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        handleUploadUris(uris)
    }

    if (isAppLocked && settings.isAppLockEnabled) {
        AppLockScreen(
            onVerifyPasscode = { pin ->
                settingsRepository.verifyPasscode(pin)
            },
            onSuccess = {
                isAppLocked = false
            }
        )
    } else {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    TopSearchBar(
                        query = searchQuery,
                        onQueryChange = { newQuery ->
                            searchQuery = newQuery
                            if (newQuery.isNotBlank() && currentTab != NavigationTab.FILES) {
                                currentTab = NavigationTab.FILES
                            }
                        },
                        placeholder = if (settings.isJinaConfigured) "⚡ Jina Vector Search files..." else "Search files..."
                    )
                }
            },
            bottomBar = {
                BottomNavigationBar(
                    currentTab = currentTab,
                    onTabSelected = { currentTab = it }
                )
            },
            floatingActionButton = {
                UploadFloatingActionButton(
                    onClick = {
                        filePickerLauncher.launch("*/*")
                    }
                )
            },
            floatingActionButtonPosition = FabPosition.Start
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (isUploading) {
                        UploadProgressBar(
                            fileName = currentUploadingFileName,
                            progress = uploadProgress
                        )
                    }

                    Box(modifier = Modifier.weight(1f)) {
                        when (currentTab) {
                            NavigationTab.MENU -> {
                                MenuTabContent(
                                    settings = settings,
                                    onSaveSettings = { newSettings ->
                                        settingsRepository.saveSettings(newSettings)
                                        settings = newSettings
                                        scope.launch {
                                            snackbarHostState.showSnackbar("تم حفظ الإعدادات بنجاح!")
                                        }
                                    },
                                    onTestConnection = { settingsToTest, onResult ->
                                        scope.launch {
                                            val result = telegramUploader.testConnection(settingsToTest)
                                            onResult(result)
                                        }
                                    },
                                    onTestJinaConnection = { apiKeyToTest, onResult ->
                                        scope.launch {
                                            val result = jinaVectorManager.testConnection(apiKeyToTest)
                                            onResult(result)
                                        }
                                    },
                                    onSetPasscode = { pin ->
                                        val newSettings = settingsRepository.setPasscode(pin)
                                        settings = newSettings
                                        scope.launch {
                                            snackbarHostState.showSnackbar("تم تعيين رمز PIN وقفل التطبيق بنجاح!")
                                        }
                                    },
                                    onRemovePasscode = {
                                        val newSettings = settingsRepository.removePasscode()
                                        settings = newSettings
                                        isAppLocked = false
                                        scope.launch {
                                            snackbarHostState.showSnackbar("تم إلغاء قفل التطبيق.")
                                        }
                                    },
                                    onRunWhatsAppBackupNow = {
                                        if (!settings.isConfigured) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar("يرجى إعداد بيانات التلجرام أولاً.")
                                            }
                                        } else {
                                            WhatsAppBackupScheduler.runImmediateBackup(context)
                                            scope.launch {
                                                snackbarHostState.showSnackbar("تم بدء النسخ الاحتياطي لوسائط الواتساب في الخلفية!")
                                            }
                                        }
                                    },
                                    onReindexFiles = {
                                        reindexFilesWithoutVectors()
                                    },
                                    onReopenOnboarding = onReopenOnboarding,
                                    filesWithoutVectorsCount = uploadedFiles.count { it.vector == null },
                                    totalFilesCount = uploadedFiles.size
                                )
                            }
                            NavigationTab.FILES -> {
                                FilesTabContent(
                                    searchQuery = searchQuery,
                                    files = uploadedFiles,
                                    vectorScores = vectorScores,
                                    isVectorSearching = isVectorSearching,
                                    onDownloadFile = { file ->
                                        handleDownloadFile(file)
                                    },
                                    onDeleteFile = { id ->
                                        fileRepository.deleteFile(id)
                                        refreshFiles()
                                    },
                                    onUploadClick = {
                                        filePickerLauncher.launch("*/*")
                                    }
                                )
                            }
                            NavigationTab.DOWNLOADS -> {
                                DownloadsTabContent(
                                    searchQuery = searchQuery,
                                    downloadedFiles = downloadedFiles,
                                    onOpenFile = { file ->
                                        handleOpenDownloadedFile(file)
                                    },
                                    onShareFile = { file ->
                                        handleShareDownloadedFile(file)
                                    },
                                    onDeleteFile = { id ->
                                        downloadedFileRepository.deleteDownloadedFile(id)
                                        refreshDownloadedFiles()
                                    }
                                )
                            }
                            NavigationTab.GALLERY -> {
                                GalleryTabContent(
                                    onPickPhotos = {
                                        photoPickerLauncher.launch("image/*")
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class FileMetadata(val name: String, val mimeType: String, val size: Long)

private fun getFileMetadata(context: Context, uri: Uri): FileMetadata {
    var name = "file_${System.currentTimeMillis()}"
    var size = 0L
    val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"

    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (cursor.moveToFirst()) {
            if (nameIndex != -1) name = cursor.getString(nameIndex) ?: name
            if (sizeIndex != -1) size = cursor.getLong(sizeIndex)
        }
    }
    return FileMetadata(name, mimeType, size)
}

@Preview(showBackground = true, backgroundColor = 0xFF16191B)
@Composable
fun MainScreenPreview() {
    cloudPlusTheme {
        MainScreen()
    }
}
