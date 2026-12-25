package com.example.backup

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.example.backup.backup.BackupComponent
import com.example.backup.backup.BackupResult
import com.example.backup.backup.RootBackupManager
import com.example.backup.backup.RootCheckResult
import com.example.backup.backup.BackupRecord
import com.example.backup.ui.BackupToolkitApp
import com.example.backup.ui.InstalledApp
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val installedIconCache = mutableMapOf<String, CachedInstalledIcon>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val prefs = remember { getSharedPreferences("backup_toolkit", MODE_PRIVATE) }
            val defaultBase = RootBackupManager.DEFAULT_BACKUP_BASE_DIRECTORY
            var customBaseDirectory by remember {
                mutableStateOf(prefs.getString(KEY_BASE_DIRECTORY, defaultBase) ?: defaultBase)
            }
            val effectiveBaseDirectory = customBaseDirectory.ifBlank { defaultBase }
            val backupManager = remember(effectiveBaseDirectory) {
                RootBackupManager(cacheDir, effectiveBaseDirectory)
            }
            val executor = remember { Executors.newSingleThreadExecutor() }
            var rootCheck by remember { mutableStateOf<RootCheckResult?>(null) }
            var apps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }
            var latestBackups by remember { mutableStateOf<Map<String, BackupRecord>>(emptyMap()) }
            var isLoadingApps by remember { mutableStateOf(true) }

            DisposableEffect(executor) {
                onDispose { executor.shutdownNow() }
            }

            val refreshData = remember(executor, backupManager) {
                {
                    runOnUiThread { isLoadingApps = true }
                    executor.execute {
                        val rootResult = backupManager.checkRoot()
                        val backupIndex = if (rootResult.granted) {
                            backupManager.listLatestBackups().also { result ->
                                result.error?.let { Log.e("BackupToolkit", it) }
                            }
                        } else {
                            null
                        }
                        val records = backupIndex?.latestByPackage.orEmpty()
                        val combinedApps = mergeApps(loadInstalledApps(records.keys), records)
                        runOnUiThread {
                            rootCheck = rootResult
                            latestBackups = records
                            apps = combinedApps
                            isLoadingApps = false
                        }
                    }
                }
            }

            LaunchedEffect(executor, effectiveBaseDirectory) {
                refreshData()
            }

            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF087C83),
                    onPrimary = Color.White,
                    secondary = Color(0xFF3A7774),
                    background = Color(0xFFF2F6F7),
                    surface = Color.White,
                    onSurface = Color(0xFF1C2529),
                    onSurfaceVariant = Color(0xFF59666B)
                )
            ) {
                BackupToolkitApp(
                    rootCheck = rootCheck,
                    installedApps = apps,
                    latestBackups = latestBackups,
                    isLoadingApps = isLoadingApps,
                    backupDirectory = backupManager.backupDirectory,
                    onRequestRoot = {
                        rootCheck = null
                        refreshData()
                    },
                    onRefreshApps = { refreshData() },
                    onChangeBackupDirectory = { newBaseDirectory ->
                        val normalized = newBaseDirectory.trim().trimEnd('/')
                        if (normalized.isEmpty() || !normalized.startsWith("/")) {
                            showMessage("目录必须以 / 开头的绝对路径")
                            false
                        } else if (normalized.contains("..")) {
                            showMessage("目录不能包含 ..")
                            false
                        } else {
                            prefs.edit().putString(KEY_BASE_DIRECTORY, normalized).apply()
                            customBaseDirectory = normalized
                            true
                        }
                    },
                    onResetBackupDirectory = {
                        prefs.edit().putString(KEY_BASE_DIRECTORY, defaultBase).apply()
                        customBaseDirectory = defaultBase
                    },
                    onBackupApp = { app, components, onComplete ->
                        executor.execute {
                            val result = try {
                                if (app.isInstalled == false) {
                                    BackupResult(null, "未安装应用无法执行备份。")
                                } else {
                                    val info = packageManager.getApplicationInfo(app.packageName, 0)
                                    val icon = drawableToBitmap(info.loadIcon(packageManager))
                                    backupManager.backup(info, app.name, bitmapToPng(icon), components)
                                }
                            } catch (exception: PackageManager.NameNotFoundException) {
                                BackupResult(null, "应用已卸载，请刷新应用列表后重试。")
                            }
                            result.error?.let { Log.e("BackupToolkit", it) }
                            result.warning?.let { Log.w("BackupToolkit", it) }
                            if (result.error == null) {
                                refreshData()
                            }
                            runOnUiThread { onComplete(result) }
                        }
                    },
                    onRestoreApp = { app, record, components, onComplete ->
                        executor.execute {
                            val installedInfo = try {
                                packageManager.getApplicationInfo(app.packageName, 0)
                            } catch (_: PackageManager.NameNotFoundException) {
                                null
                            }
                            val result = if (installedInfo != null) {
                                backupManager.restore(installedInfo, record, components)
                            } else {
                                // Validate all selected data archives before installing the APK.
                                val preflightResult = backupManager.validateRestoreArchives(
                                    record,
                                    components - BackupComponent.APK
                                )
                                if (preflightResult.error != null) {
                                    preflightResult
                                } else {
                                    val installResult = backupManager.installFromBackup(
                                        record,
                                        forceInstall = true
                                    )
                                    if (installResult.error != null || installResult.filePath == null) {
                                        installResult
                                    } else {
                                        var newInfo: ApplicationInfo? = null
                                        for (attempt in 0 until 6) {
                                            newInfo = try {
                                                packageManager.getApplicationInfo(app.packageName, 0)
                                            } catch (_: PackageManager.NameNotFoundException) {
                                                null
                                            }
                                            if (newInfo != null) break
                                            try {
                                                Thread.sleep(300)
                                            } catch (_: InterruptedException) {
                                                Thread.currentThread().interrupt()
                                                break
                                            }
                                        }
                                        val dataComponents = components - BackupComponent.APK
                                        if (newInfo == null) {
                                            BackupResult(null, "APK 已安装，但系统未找到 ${app.packageName}。")
                                        } else if (dataComponents.isEmpty()) {
                                            installResult
                                        } else {
                                            val restoreResult = backupManager.restore(newInfo!!, record, dataComponents)
                                            if (restoreResult.error == null) {
                                                val warning = listOfNotNull(
                                                    installResult.warning,
                                                    restoreResult.warning
                                                ).takeIf { it.isNotEmpty() }?.joinToString("；")
                                                BackupResult(restoreResult.filePath, null, warning)
                                            } else {
                                                restoreResult
                                            }
                                        }
                                    }
                                }
                            }
                            result.error?.let { Log.e("BackupToolkit", it) }
                            result.warning?.let { Log.w("BackupToolkit", it) }
                            if (result.error == null) {
                                refreshData()
                            }
                            runOnUiThread { onComplete(result) }
                        }
                    },
                    onDeleteBackup = { app, onComplete ->
                        executor.execute {
                            val result = backupManager.deleteBackup(app.packageName)
                            if (result.error == null) {
                                refreshData()
                            }
                            runOnUiThread { onComplete(result) }
                        }
                    },
                    onMessage = { message ->
                        showMessage(message)
                    }
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun loadInstalledApps(backupPackages: Set<String> = emptySet()): List<InstalledApp> {
        val applicationInfos = packageManager.getInstalledApplications(0)
            .filter {
                it.packageName != packageName &&
                    ((it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName in backupPackages)
            }
        val visiblePackages = applicationInfos.mapTo(mutableSetOf()) { it.packageName }
        installedIconCache.keys.retainAll(visiblePackages)
        return applicationInfos.map { applicationInfo ->
            val sourceDir = applicationInfo.sourceDir
            val sourceModified = File(sourceDir).lastModified()
            val firstInstallTime = try {
                packageManager.getPackageInfo(applicationInfo.packageName, 0).firstInstallTime
            } catch (_: PackageManager.NameNotFoundException) {
                0L
            }
            val icon = installedIconCache[applicationInfo.packageName]
                ?.takeIf { it.sourceDir == sourceDir && it.sourceModified == sourceModified }
                ?.image
                ?: drawableToBitmap(applicationInfo.loadIcon(packageManager))
                    .asImageBitmap()
                    .also { image ->
                        installedIconCache[applicationInfo.packageName] =
                            CachedInstalledIcon(sourceDir, sourceModified, image)
                    }
            InstalledApp(
                packageName = applicationInfo.packageName,
                name = applicationInfo.loadLabel(packageManager).toString(),
                icon = icon,
                isInstalled = true,
                installTime = firstInstallTime
            )
        }
    }

    private fun mergeApps(
        installedApps: List<InstalledApp>,
        backups: Map<String, BackupRecord>
    ): List<InstalledApp> {
        val installedPackages = installedApps.mapTo(mutableSetOf()) { it.packageName }
        val canDetermineNotInstalled = installedApps.isNotEmpty()
        val backupOnlyApps = backups.values
            .filter { it.packageName != packageName && it.packageName !in installedPackages }
            .map { record ->
                val bitmap = record.iconPng
                    ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    ?: drawableToBitmap(packageManager.defaultActivityIcon)
                InstalledApp(
                    packageName = record.packageName,
                    name = record.appName?.takeIf { it.isNotBlank() } ?: record.packageName,
                    icon = bitmap.asImageBitmap(),
                    isInstalled = if (canDetermineNotInstalled) false else null,
                    installTime = 0L
                )
            }
        return installedApps + backupOnlyApps
    }

    private fun drawableToBitmap(drawable: android.graphics.drawable.Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    private fun bitmapToPng(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }

    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private data class CachedInstalledIcon(
        val sourceDir: String,
        val sourceModified: Long,
        val image: ImageBitmap
    )

    private companion object {
        const val KEY_BASE_DIRECTORY = "base_directory"
    }
}
