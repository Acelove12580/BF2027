package com.example.backup.backup

import android.content.pm.ApplicationInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import com.github.luben.zstd.ZstdException
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.json.JSONException
import org.json.JSONObject

data class RootCheckResult(
    val granted: Boolean,
    val message: String
)

data class BackupResult(
    val filePath: String?,
    val error: String?,
    val warning: String? = null
)

data class BackupIndexResult(
    val latestByPackage: Map<String, BackupRecord>,
    val error: String?
)

enum class BackupComponent(val label: String) {
    APK("apk"),
    DATA("data"),
    USER_DE("user_de")
}

data class BackupRecord(
    val packageName: String,
    val timestamp: Long,
    val components: Map<BackupComponent, String>,
    val appName: String? = null,
    val iconPng: ByteArray? = null,
    val versionCode: Long? = null,
    val versionName: String? = null
) {
    val displayTime: String
        get() = java.text.SimpleDateFormat(
            "yyyy-MM-dd HH:mm",
            java.util.Locale.CHINA
        ).format(java.util.Date(timestamp))
}

private data class ParseBackupFileResult(
    val packageName: String,
    val timestamp: Long,
    val component: BackupComponent,
    val archivePath: String
)

private data class ArchiveSource(
    val path: String,
    val entryName: String
)

private data class ComponentLayout(
    val sources: List<ArchiveSource>,
    val extractionRoot: String,
    val currentEntries: Map<String, String>,
    val legacyEntries: Map<String, String>,
    val isAppData: Boolean
)

private data class SnapshotSource(
    val path: String,
    val isExistingBackup: Boolean
)

private data class BackupAppMetadata(
    val name: String,
    val iconPng: ByteArray?,
    val versionCode: Long,
    val versionName: String
)

class RootBackupManager(
    private val cacheDirectory: File,
    private val backupBaseDirectory: String = DEFAULT_BACKUP_BASE_DIRECTORY
) {
    @Volatile
    private var mountMasterSupported: Boolean? = null

    val backupDirectory: String
        get() = "$backupBaseDirectory/AppBackup"

    fun checkRoot(): RootCheckResult {
        return try {
            val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            if (!process.waitFor(ROOT_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                RootCheckResult(false, "Root 授权请求超时，请确认已安装并配置 Root 管理器。")
            } else {
                val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
                if (process.exitValue() == 0 && output.contains("uid=0")) {
                    RootCheckResult(true, "已获得 Root 权限")
                } else {
                    RootCheckResult(false, "未获得 Root 权限。请在 Root 管理器中允许本应用。")
                }
            }
        } catch (exception: IOException) {
            RootCheckResult(false, "未检测到可用的 su：${exception.localizedMessage ?: "Root 不可用"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            RootCheckResult(false, "Root 检查已取消。")
        } catch (exception: SecurityException) {
            RootCheckResult(false, "系统阻止了 Root 检查：${exception.localizedMessage ?: "权限不足"}")
        }
    }

    fun listLatestBackups(): BackupIndexResult {
        val errorLog = File(cacheDirectory, "backup-index-${UUID.randomUUID()}.log")
        return try {
            val command = "if [ -d ${shellQuote(backupDirectory)} ]; then " +
                "find ${shellQuote(backupDirectory)} -mindepth 2 -maxdepth 2 -type f -name '*.tar.zst' " +
                "-print; else " +
                "echo ${shellQuote("NO_APP_BACKUP_DIR")} >&2; exit 3; fi"
            val process = ProcessBuilder("su", "-c", command)
                .redirectError(errorLog)
                .start()
            val files = process.inputStream.bufferedReader().use { it.readLines() }
            if (!process.waitFor(ROOT_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return BackupIndexResult(emptyMap(), "读取备份列表超时。")
            }
            if (process.exitValue() != 0) {
                if (process.exitValue() == 3) {
                    return BackupIndexResult(emptyMap(), null)
                }
                return BackupIndexResult(emptyMap(), "读取备份列表失败：${readError(errorLog)}")
            }

            val records = mutableMapOf<String, MutableMap<BackupComponent, ParseBackupFileResult>>()
            files.forEach { path ->
                parseBackupFile(path)?.let { parsed ->
                    val latestByComponent = records.getOrPut(parsed.packageName) { mutableMapOf() }
                    val previous = latestByComponent[parsed.component]
                    if (previous == null || parsed.timestamp > previous.timestamp) {
                        latestByComponent[parsed.component] = parsed
                    }
                }
            }
            val latest = mutableMapOf<String, BackupRecord>()
            records.forEach { (packageName, componentFiles) ->
                val timestamp = componentFiles.values.maxOfOrNull { it.timestamp } ?: 0L
                latest[packageName] = BackupRecord(
                    packageName,
                    timestamp,
                    componentFiles.mapValues { it.value.archivePath }
                )
            }
            val metadataErrors = mutableListOf<String>()
            val recordsWithMetadata = latest.mapValues { (packageName, record) ->
                try {
                    val metadata = readAppMetadata(packageName, errorLog)
                    record.copy(
                        appName = metadata?.name,
                        iconPng = metadata?.iconPng,
                        versionCode = metadata?.versionCode,
                        versionName = metadata?.versionName
                    )
                } catch (exception: IOException) {
                    metadataErrors += "$packageName: ${exception.localizedMessage ?: "读取应用信息失败"}"
                    record
                }
            }
            BackupIndexResult(
                recordsWithMetadata,
                metadataErrors.takeIf { it.isNotEmpty() }?.joinToString("；")
            )
        } catch (exception: IOException) {
            BackupIndexResult(emptyMap(), "读取备份列表失败：${exception.localizedMessage ?: "I/O 错误"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupIndexResult(emptyMap(), "读取备份列表已取消。")
        } catch (exception: SecurityException) {
            BackupIndexResult(emptyMap(), "系统阻止了备份列表读取。")
        } finally {
            errorLog.delete()
        }
    }

    fun backup(
        applicationInfo: ApplicationInfo,
        appName: String,
        iconPng: ByteArray,
        components: Set<BackupComponent>
    ): BackupResult {
        val packageName = applicationInfo.packageName
        if (!PACKAGE_NAME.matches(packageName)) {
            return BackupResult(null, "应用包名格式无效。")
        }
        if (components.isEmpty()) {
            return BackupResult(null, "请至少选择一项。")
        }

        val errorLog = File(cacheDirectory, "$packageName-${UUID.randomUUID()}.log")
        val packageDirectory = "$backupDirectory/$packageName"
        val createdFiles = mutableMapOf<BackupComponent, File>()
        val componentErrors = mutableListOf<String>()

        return try {
            runRootCommand("mkdir -p ${shellQuote(packageDirectory)}", errorLog)
            val previousFiles = packageBackupFiles(packageName, errorLog)
            val latestFiles = previousFiles
                .groupBy { it.component }
                .mapValues { (_, files) -> files.maxBy { it.timestamp } }
            val timestamp = maxOf(
                System.currentTimeMillis(),
                (previousFiles.maxOfOrNull { it.timestamp } ?: 0L) + 1L
            )
            if (components.any { it != BackupComponent.APK }) {
                runRootCommand("am force-stop ${shellQuote(packageName)}", errorLog)
            }

            components.sortedBy { backupPriority(it) }.forEach { component ->
                val temporaryFile = File(cacheDirectory, "$packageName-$timestamp-${component.label}.tar.zst")
                var keepTemporaryFile = false
                try {
                    val layout = componentLayout(applicationInfo, component)
                    if (layout.sources.isNotEmpty()) {
                        val created = createTarZst(
                            layout.sources,
                            temporaryFile,
                            errorLog,
                            layout.isAppData
                        )
                        if (!created) {
                            return@forEach
                        }
                        createdFiles[component] = temporaryFile
                        keepTemporaryFile = true
                    } else {
                        componentErrors += "${component.label}: 没有可备份的数据目录。"
                    }
                } catch (exception: IOException) {
                    if (Thread.currentThread().isInterrupted) {
                        throw exception
                    }
                    componentErrors += "${component.label}: ${exception.localizedMessage ?: "归档失败"}"
                } catch (exception: ZstdException) {
                    componentErrors += "${component.label}: Zstandard 压缩失败：${exception.localizedMessage ?: "格式错误"}"
                } catch (exception: SecurityException) {
                    componentErrors += "${component.label}: 系统阻止了备份：${exception.localizedMessage ?: "权限不足"}"
                } finally {
                    if (!keepTemporaryFile) temporaryFile.delete()
                }
            }
            if (createdFiles.isEmpty()) {
                throw IOException(componentErrors.takeIf { it.isNotEmpty() }?.joinToString("；") ?: "没有可备份的数据。")
            }
            val snapshotSources = BackupComponent.entries.mapNotNull { component ->
                val source = createdFiles[component]?.absolutePath?.let {
                    SnapshotSource(it, isExistingBackup = false)
                } ?: latestFiles[component]?.archivePath?.let {
                    SnapshotSource(it, isExistingBackup = true)
                }
                source?.let { component to it }
            }.toMap()
            val outputFiles = commitBackupSnapshot(
                packageDirectory,
                timestamp,
                snapshotSources,
                previousFiles.map { it.archivePath },
                errorLog
            )
            try {
                val versionCode = readInstalledVersionCode(packageName, errorLog)
                if (versionCode == null) {
                    componentErrors += "无法读取应用版本号，应用配置文件未更新"
                } else {
                    val versionName = readAppVersionName(packageName, errorLog) ?: versionCode.toString()
                    saveAppMetadata(
                        packageName,
                        appName,
                        iconPng,
                        versionCode,
                        versionName,
                        packageDirectory,
                        timestamp,
                        errorLog
                    )
                }
            } catch (exception: IOException) {
                componentErrors += "应用名称、图标或版本信息保存失败：${exception.localizedMessage ?: "I/O 错误"}"
            } catch (exception: SecurityException) {
                componentErrors += "应用名称、图标或版本信息保存失败：${exception.localizedMessage ?: "权限不足"}"
            }
            BackupResult(
                outputFiles.values.firstOrNull(),
                null,
                componentErrors.takeIf { it.isNotEmpty() }?.joinToString("；")
            )
        } catch (exception: IOException) {
            BackupResult(null, exception.localizedMessage ?: "备份失败。")
        } catch (exception: ZstdException) {
            BackupResult(null, "Zstandard 压缩失败：${exception.localizedMessage ?: "格式错误"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupResult(null, "备份已取消。")
        } catch (exception: SecurityException) {
            BackupResult(null, "系统阻止了备份：${exception.localizedMessage ?: "权限不足"}")
        } finally {
            createdFiles.values.forEach { it.delete() }
            errorLog.delete()
        }
    }

    /**
     * Validates every selected data archive before any destructive restore operation.
     * A successful result means all selected archives are structurally safe to extract.
     */
    fun validateRestoreArchives(
        record: BackupRecord,
        components: Set<BackupComponent>
    ): BackupResult {
        if (!PACKAGE_NAME.matches(record.packageName)) {
            return BackupResult(null, "备份文件无效。")
        }
        val dataComponents = components - BackupComponent.APK
        if (dataComponents.isEmpty()) return BackupResult(null, null)

        val errorLog = File(cacheDirectory, "preflight-${UUID.randomUUID()}.log")
        return try {
            dataComponents.sortedBy { it.ordinal }.forEach { component ->
                val archivePath = record.components[component]
                    ?: throw IOException("缺少 ${component.label} 备份文件。")
                val expectedDirectory = "$backupDirectory/${record.packageName}"
                val expectedName = Regex("[0-9]+-${Regex.escape(component.label)}\\.tar\\.zst")
                if (File(archivePath).parent != expectedDirectory ||
                    !expectedName.matches(File(archivePath).name)
                ) {
                    throw IOException("${component.label} 备份路径无效。")
                }
                runRootCommand(
                    "test -f ${shellQuote(archivePath)} && test ! -L ${shellQuote(archivePath)}",
                    errorLog,
                    mountMaster = true
                )
                validateTarZstdArchive(archivePath, record.packageName, errorLog, mountMaster = true)
            }
            BackupResult(null, null)
        } catch (exception: IOException) {
            BackupResult(null, exception.localizedMessage ?: "备份预检失败。")
        } catch (exception: ZstdException) {
            BackupResult(null, "备份文件无法解压：${exception.localizedMessage ?: "Zstandard 格式错误"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupResult(null, "备份预检已取消。")
        } catch (exception: SecurityException) {
            BackupResult(null, "系统阻止了备份预检：${exception.localizedMessage ?: "权限不足"}")
        } finally {
            errorLog.delete()
        }
    }

    fun restore(
        applicationInfo: ApplicationInfo,
        record: BackupRecord,
        components: Set<BackupComponent>
    ): BackupResult {
        val packageName = applicationInfo.packageName
        if (!PACKAGE_NAME.matches(packageName) || record.packageName != packageName || components.isEmpty()) {
            return BackupResult(null, "备份文件无效。")
        }

        val selectedDataComponents = components - BackupComponent.APK
        // Preflight all selected data archives before APK installation, force-stop, or data deletion.
        val preflightResult = validateRestoreArchives(record, selectedDataComponents)
        if (preflightResult.error != null) return preflightResult

        val backupVersionCode = record.versionCode
            ?: return BackupResult(null, "备份缺少版本号信息，无法校验，请重新备份。")
        val versionLog = File(cacheDirectory, "version-${UUID.randomUUID()}.log")
        val installedVersionCode = try {
            readInstalledVersionCode(packageName, versionLog)
        } finally {
            versionLog.delete()
        }

        val warnings = mutableListOf<String>()
        val restoreApkRequested = BackupComponent.APK in components

        if (selectedDataComponents.isEmpty()) {
            if (!restoreApkRequested) return BackupResult(null, "没有选择可还原的组件。")
            if (installedVersionCode != null && backupVersionCode < installedVersionCode) {
                return BackupResult(
                    record.components[BackupComponent.APK],
                    null,
                    "备份版本（${record.versionName ?: backupVersionCode.toString()}，versionCode=$backupVersionCode）低于已安装版本（versionCode=$installedVersionCode），已跳过 APK 安装以防降级。"
                )
            }
            if (installedVersionCode != null && backupVersionCode == installedVersionCode) {
                return BackupResult(
                    record.components[BackupComponent.APK],
                    null,
                    "备份版本与当前已安装版本一致（versionCode=$backupVersionCode），已跳过 APK 安装。"
                )
            }
            return installFromBackupInternal(record)
        }

        if (installedVersionCode == null) {
            warnings += "无法读取已安装版本号，继续还原数据"
        } else if (backupVersionCode < installedVersionCode) {
            warnings += "备份版本低于已安装版本（versionCode=$backupVersionCode < $installedVersionCode），已跳过 APK 安装，继续还原数据"
        } else if (backupVersionCode > installedVersionCode && restoreApkRequested) {
            val installResult = installFromBackupInternal(record)
            if (installResult.error != null) return installResult
            installResult.warning?.let { warnings += it }
        }

        val errorLog = File(cacheDirectory, "restore-${UUID.randomUUID()}.log")
        return try {
            // A failed force-stop must abort before touching application data.
            runRootCommand("am force-stop ${shellQuote(packageName)}", errorLog)
            val componentErrors = mutableListOf<String>()
            selectedDataComponents.sortedBy { it.ordinal }.forEach { component ->
                try {
                    val archivePath = record.components[component]
                        ?: throw IOException("缺少 ${component.label} 备份文件。")
                    val layout = componentLayout(applicationInfo, component)
                    val entries = layout.currentEntries.keys.toList()
                    val targets = layout.currentEntries.values.toList()

                    // Keep the data directory inode (fscrypt policy) but remove its contents.
                    val clearContentsCommand = targets.joinToString("; ") { target ->
                        val quotedTarget = shellQuote(target)
                        "if [ -L $quotedTarget ]; then echo 'Refusing symlink data directory' >&2; exit 1; " +
                            "elif [ -d $quotedTarget ]; then " +
                            "for entry in $quotedTarget/* $quotedTarget/.[!.]* $quotedTarget/..?*; do " +
                            "[ -e \"\$entry\" ] || [ -L \"\$entry\" ] || continue; " +
                            "rm -rf \"\$entry\"; done; " +
                            "else mkdir -p $quotedTarget; fi"
                    }
                    if (clearContentsCommand.isNotEmpty()) {
                        runRootCommand("set -e; $clearContentsCommand", errorLog, layout.isAppData)
                    }

                    val extractCommand = "set -e; tar -xpf - -C ${shellQuote(layout.extractionRoot)} " +
                        entries.joinToString(" ") { shellQuote(it) }
                    pipeArchiveToTar(archivePath, extractCommand, errorLog, layout.isAppData)

                    val appUid = applicationInfo.uid
                    val restoreCommands = targets.joinToString("; ") { target ->
                        "if [ -L ${shellQuote(target)} ] || [ ! -d ${shellQuote(target)} ]; then " +
                            "echo ${shellQuote("Restored data directory missing or unsafe: $target")} >&2; exit 1; fi; " +
                            "chown -R ${shellQuote("$appUid:$appUid")} ${shellQuote(target)} && " +
                            "chmod 0700 ${shellQuote(target)} && restorecon -RF ${shellQuote(target)}"
                    }
                    runRootCommand("set -e; $restoreCommands", errorLog, layout.isAppData)
                } catch (exception: IOException) {
                    if (Thread.currentThread().isInterrupted) throw exception
                    componentErrors += "${component.label}: ${exception.localizedMessage ?: "还原失败"}"
                } catch (exception: ZstdException) {
                    componentErrors += "${component.label}: 备份文件无法解压：${exception.localizedMessage ?: "格式错误"}"
                } catch (exception: SecurityException) {
                    componentErrors += "${component.label}: 系统阻止了还原：${exception.localizedMessage ?: "权限不足"}"
                }
            }

            if (componentErrors.isNotEmpty()) {
                if (warnings.isNotEmpty()) componentErrors.add(0, "部分组件还原失败")
                return BackupResult(null, componentErrors.joinToString("；"))
            }

            val restoredPath = selectedDataComponents.firstNotNullOfOrNull { record.components[it] }
                ?: record.components[BackupComponent.APK]
            BackupResult(
                restoredPath,
                null,
                warnings.takeIf { it.isNotEmpty() }?.joinToString("；")
            )
        } catch (exception: IOException) {
            BackupResult(null, exception.localizedMessage ?: "还原失败。")
        } catch (exception: ZstdException) {
            BackupResult(null, "备份文件无法解压：${exception.localizedMessage ?: "格式错误"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupResult(null, "还原已取消。")
        } catch (exception: SecurityException) {
            BackupResult(null, "系统阻止了还原：${exception.localizedMessage ?: "权限不足"}")
        } finally {
            errorLog.delete()
        }
    }

    fun installFromBackup(record: BackupRecord, forceInstall: Boolean = false): BackupResult {
        return installFromBackupInternal(record, forceInstall)
    }

    private fun installFromBackupInternal(record: BackupRecord, forceInstall: Boolean = false): BackupResult {
        if (!PACKAGE_NAME.matches(record.packageName)) {
            return BackupResult(null, "应用包名格式无效。")
        }
        val backupVersionCode = record.versionCode
            ?: return BackupResult(null, "备份缺少版本号信息，无法校验，请重新备份。")
        val apkPath = record.components[BackupComponent.APK]
            ?: return BackupResult(null, "备份中没有 APK，无法安装应用。")

        val temporaryDirectory = File(cacheDirectory, "install-${UUID.randomUUID()}")
        val listingFile = File(cacheDirectory, "install-${UUID.randomUUID()}.list")
        val errorLog = File(cacheDirectory, "install-${UUID.randomUUID()}.log")
        return try {
            if (!forceInstall) {
                val installedVersionCode = readInstalledVersionCode(record.packageName, errorLog)
                if (installedVersionCode != null) {
                    if (backupVersionCode == installedVersionCode) {
                        return BackupResult(
                            apkPath,
                            null,
                            "已安装版本与备份版本一致（versionCode=$installedVersionCode），已跳过 APK 安装。"
                        )
                    }
                    if (backupVersionCode < installedVersionCode) {
                        return BackupResult(
                            apkPath,
                            null,
                            "备份版本（versionCode=$backupVersionCode）低于已安装版本（versionCode=$installedVersionCode），已跳过 APK 安装以防降级。"
                        )
                   }
                }
            }

            if (!temporaryDirectory.mkdirs()) {
                throw IOException("无法创建 APK 临时目录。")
            }
            if (!listingFile.createNewFile()) {
                throw IOException("无法创建 APK 文件列表。")
            }
            pipeArchiveToTar(apkPath, "tar -tf - > ${shellQuote(listingFile.absolutePath)}", errorLog)
            val entries = listingFile.readLines()
                .map { it.removeSuffix("/") }
                .filter { it.isNotEmpty() && !it.startsWith(".") }
            if (
                entries.isEmpty() ||
                entries.any { '/' in it || it == "." || it == ".." || !APK_ENTRY_NAME.matches(it) } ||
                entries.distinct().size != entries.size
            ) {
                throw IOException("APK 备份中的文件列表无效。")
            }
            val extractCommand = "tar -xpf - -C ${shellQuote(temporaryDirectory.absolutePath)} " +
                entries.joinToString(" ") { shellQuote(it) }
            pipeArchiveToTar(apkPath, extractCommand, errorLog)
            val sortedEntries = entries.sortedWith(
                compareBy(
                    { if (it.equals("base.apk", ignoreCase = true)) 0 else if (it.startsWith("split_", ignoreCase = true)) 2 else 1 },
                    { it }
                )
            )
            val installCommand = if (sortedEntries.size == 1) {
                val originalApk = File(temporaryDirectory, sortedEntries.first())
                val normalizedApk = if (sortedEntries.first().equals("base.apk", ignoreCase = true)) {
                    originalApk
                } else {
                    File(temporaryDirectory, "base.apk").also { target ->
                        if (!originalApk.renameTo(target)) {
                            originalApk.copyTo(target, overwrite = true)
                            originalApk.delete()
                        }
                    }
                }
                "pm install -r -d ${shellQuote(normalizedApk.absolutePath)}"
            } else {
                val apkFiles = sortedEntries.map { shellQuote("${temporaryDirectory.absolutePath}/$it") }
                "pm install-multiple -r -d ${apkFiles.joinToString(" ")}"
            }
            runRootCommandWithOutput(installCommand, errorLog)
            BackupResult(apkPath, null)
        } catch (exception: IOException) {
            BackupResult(null, exception.localizedMessage ?: "安装备份 APK 失败。")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupResult(null, "安装已取消。")
        } catch (exception: ZstdException) {
            BackupResult(null, "APK 备份无法解压：${exception.localizedMessage ?: "格式错误"}")
        } catch (exception: SecurityException) {
            BackupResult(null, "系统阻止了 APK 安装：${exception.localizedMessage ?: "权限不足"}")
        } finally {
            temporaryDirectory.deleteRecursively()
            listingFile.delete()
            errorLog.delete()
        }
    }

    fun deleteBackup(packageName: String): BackupResult {
        if (!PACKAGE_NAME.matches(packageName)) {
            return BackupResult(null, "应用包名格式无效。")
        }
        val errorLog = File(cacheDirectory, "delete-$packageName.log")
        return try {
            runRootCommand(
                "rm -rf ${shellQuote("$backupDirectory/$packageName")}",
                errorLog
            )
            BackupResult("$backupDirectory/$packageName", null)
        } catch (exception: IOException) {
            BackupResult(null, "删除备份失败：${exception.localizedMessage ?: "I/O 错误"}")
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            BackupResult(null, "删除备份已取消。")
        } catch (exception: SecurityException) {
            BackupResult(null, "系统阻止了删除备份。")
        } finally {
            errorLog.delete()
        }
    }

    private fun componentLayout(
        applicationInfo: ApplicationInfo,
        component: BackupComponent
    ): ComponentLayout {
        val packageName = applicationInfo.packageName
        return when (component) {
            BackupComponent.APK -> {
                val paths = buildList {
                    add(applicationInfo.sourceDir)
                    applicationInfo.splitSourceDirs?.forEach { add(it) }
                }.distinct()
                if (paths.any { !isSafeAbsolutePath(it) }) {
                    throw IOException("APK 路径无效。")
                }
                val names = paths.map { File(it).name }
                if (names.toSet().size != names.size) {
                    throw IOException("APK 文件名重复，无法创建归档。")
                }
                val currentEntries = paths.associate { path -> File(path).name to path }
                ComponentLayout(
                    sources = paths.map { ArchiveSource(it, File(it).name) },
                    extractionRoot = "/",
                    currentEntries = currentEntries,
                    legacyEntries = paths.associate { it.removePrefix("/") to it },
                    isAppData = false
                )
            }
            BackupComponent.DATA -> appDataLayout(
                packageName,
                "/data/user/0/$packageName",
                mapOf(
                    "data/user/0/$packageName" to "/data/user/0/$packageName"
                )
            )
            BackupComponent.USER_DE -> appDataLayout(
                packageName,
                "/data/user_de/0/$packageName",
                mapOf("data/user_de/0/$packageName" to "/data/user_de/0/$packageName")
            )
        }
    }

    private fun appDataLayout(
        packageName: String,
        dataDirectory: String?,
        legacyEntries: Map<String, String>
    ): ComponentLayout {
        if (dataDirectory.isNullOrBlank() || !isSafeAbsolutePath(dataDirectory)) {
            throw IOException("应用数据目录无效。")
        }
        val directory = File(dataDirectory).absoluteFile
        if (directory.name != packageName || directory.parent.isNullOrBlank()) {
            throw IOException("应用数据目录与包名不匹配。")
        }
        val parentDirectory = directory.parent
            ?: throw IOException("应用数据目录的父目录无效。")
        return ComponentLayout(
            sources = listOf(ArchiveSource(dataDirectory, packageName)),
            extractionRoot = parentDirectory,
            currentEntries = mapOf(packageName to dataDirectory),
            legacyEntries = legacyEntries,
            isAppData = true
        )
    }

    private fun isSafeAbsolutePath(path: String): Boolean =
        path.startsWith("/") && path.split('/').none { it == ".." }

    private fun backupPriority(component: BackupComponent): Int =
        when (component) {
            BackupComponent.APK -> 0
            BackupComponent.USER_DE -> 1
            BackupComponent.DATA -> 2
        }

    /**
     * Streams the archive through Zstandard and validates the complete TAR before extraction.
     * Only regular files and directories beneath the expected package directory are accepted.
     * Links, devices, FIFOs, PAX/GNU extension records and path traversal are rejected.
     */
    private fun validateTarZstdArchive(
        archivePath: String,
        packageName: String,
        errorLog: File,
        mountMaster: Boolean
    ) {
        val process = rootProcessBuilder("cat ${shellQuote(archivePath)}", errorLog, mountMaster).start()
        try {
            ZstdInputStream(BufferedInputStream(process.inputStream)).use { input ->
                validateTarStream(input, packageName)
            }
            if (!process.waitFor(COPY_TIMEOUT_SECONDS, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw IOException("备份预检超时。")
            }
            if (process.exitValue() != 0) {
                throw IOException("读取备份文件失败：${readError(errorLog)}")
            }
        } catch (exception: InterruptedException) {
            process.destroyForcibly()
            throw exception
        } catch (exception: IOException) {
            process.destroyForcibly()
            throw exception
        } catch (exception: ZstdException) {
            process.destroyForcibly()
            throw exception
        }
    }

    private fun validateTarStream(input: java.io.InputStream, packageName: String) {
        val header = ByteArray(TAR_BLOCK_SIZE)
        val seenPaths = mutableSetOf<String>()
        val regularFiles = mutableSetOf<String>()
        val directories = mutableSetOf<String>()
        var entryCount = 0
        var packageRootSeen = false

        while (true) {
            if (!readTarBlock(input, header)) {
                throw IOException("TAR 归档缺少结束标记。")
            }
            if (isZeroTarBlock(header)) {
                val secondEndBlock = ByteArray(TAR_BLOCK_SIZE)
                if (!readTarBlock(input, secondEndBlock) || !isZeroTarBlock(secondEndBlock)) {
                    throw IOException("TAR 归档结束标记无效。")
                }
                val trailing = ByteArray(TAR_BLOCK_SIZE)
                while (true) {
                    val count = input.read(trailing)
                    if (count < 0) break
                    for (index in 0 until count) {
                        if (trailing[index].toInt() != 0) {
                            throw IOException("TAR 结束标记后存在额外数据。")
                        }
                    }
                }
                break
            }

            entryCount++
            if (entryCount > MAX_TAR_ENTRIES) throw IOException("TAR 文件数量超出安全限制。")

            val storedChecksum = readTarOctal(header, 148, 8)
            var calculatedChecksum = 0L
            for (index in header.indices) {
                calculatedChecksum += if (index in 148..155) 32 else (header[index].toInt() and 0xff)
            }
            if (storedChecksum != calculatedChecksum) {
                throw IOException("TAR 文件头校验失败。")
            }

            val name = readTarString(header, 0, 100)
            val prefix = readTarString(header, 345, 155)
            val rawPath = if (prefix.isNotEmpty()) "$prefix/$name" else name
            val type = header[156].toInt().toChar()
            val size = readTarOctal(header, 124, 12)
            if (rawPath.isBlank() || rawPath.startsWith("/") || rawPath.contains("//") ||
                rawPath.any { it.code < 0x20 }
            ) {
                throw IOException("TAR 包含无效路径。")
            }
            if (type.code != 0 && type != '0' && type != '5') {
                throw IOException("TAR 包含不允许的链接或特殊文件：$rawPath")
            }
            if (type == '5' && size != 0L) throw IOException("TAR 目录条目大小无效。")

            val normalizedPath = if (type == '5') rawPath.removeSuffix("/") else rawPath
            val segments = normalizedPath.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." } ||
                segments.firstOrNull() != packageName
            ) {
                throw IOException("TAR 路径超出应用数据目录：$rawPath")
            }
            if (!seenPaths.add(normalizedPath)) {
                throw IOException("TAR 包含重复路径：$normalizedPath")
            }

            val ancestors = (1 until segments.size).map { depth -> segments.take(depth).joinToString("/") }
            if (ancestors.any { it in regularFiles }) {
                throw IOException("TAR 文件路径与普通文件冲突：$normalizedPath")
            }

            when (type) {
                '5' -> {
                    if (normalizedPath in regularFiles) throw IOException("TAR 目录与文件冲突：$normalizedPath")
                    directories += normalizedPath
                    if (normalizedPath == packageName) packageRootSeen = true
                    if (regularFiles.any { it.startsWith("$normalizedPath/") }) {
                        throw IOException("TAR 目录与文件路径冲突：$normalizedPath")
                    }
                }
                else -> {
                    if (directories.any { it.startsWith("$normalizedPath/") }) {
                        throw IOException("TAR 普通文件与目录路径冲突：$normalizedPath")
                    }
                    regularFiles += normalizedPath
                }
            }

            skipTarBytes(input, size)
            val padding = (TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE
            skipTarBytes(input, padding)
        }

        if (!packageRootSeen || seenPaths.isEmpty()) {
            throw IOException("TAR 缺少应用数据根目录。")
        }
    }

    private fun readTarBlock(input: java.io.InputStream, block: ByteArray): Boolean {
        var offset = 0
        while (offset < block.size) {
            val count = input.read(block, offset, block.size - offset)
            if (count < 0) {
                if (offset == 0) return false
                throw IOException("TAR 数据被截断。")
            }
            if (count == 0) continue
            offset += count
        }
        return true
    }

    private fun isZeroTarBlock(block: ByteArray): Boolean = block.all { it.toInt() == 0 }

    private fun readTarString(block: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && block[end].toInt() != 0) end++
        return String(block, offset, end - offset, Charsets.UTF_8)
    }

    private fun readTarOctal(block: ByteArray, offset: Int, length: Int): Long {
        if ((block[offset].toInt() and 0x80) != 0) {
            throw IOException("TAR 使用了不支持的数值编码。")
        }
        var value = 0L
        var foundDigit = false
        for (index in offset until offset + length) {
            val character = block[index].toInt().toChar()
            if (character.code == 0 || character == ' ') {
                if (foundDigit) break
                continue
            }
            if (character !in '0'..'7') throw IOException("TAR 数值字段无效。")
            foundDigit = true
            if (value > (Long.MAX_VALUE - (character.code - 48)) / 8L) {
                throw IOException("TAR 文件大小超出范围。")
            }
            value = value * 8L + (character.code - 48)
        }
        return value
    }

    private fun skipTarBytes(input: java.io.InputStream, byteCount: Long) {
        var remaining = byteCount
        val buffer = ByteArray(8192)
        while (remaining > 0L) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("TAR 数据被截断。")
            if (count == 0) continue
            remaining -= count.toLong()
        }
    }

    private fun pipeArchiveToTar(
        archivePath: String,
        tarCommand: String,
        errorLog: File,
        mountMaster: Boolean = false
    ) {
        val reader = rootProcessBuilder("cat ${shellQuote(archivePath)}", errorLog, mountMaster).start()
        val tar = rootProcessBuilder(tarCommand, errorLog, mountMaster).start()
        try {
            reader.inputStream.use { compressed ->
                ZstdInputStream(BufferedInputStream(compressed)).use { input ->
                    tar.outputStream.use { output -> input.copyTo(output) }
                }
            }
            val readerExited = reader.waitFor(COPY_TIMEOUT_SECONDS, TimeUnit.MINUTES)
            val tarExited = tar.waitFor(COPY_TIMEOUT_SECONDS, TimeUnit.MINUTES)
            if (!readerExited || !tarExited) {
                reader.destroyForcibly()
                tar.destroyForcibly()
                throw IOException("还原操作超时。")
            }
            if (reader.exitValue() != 0 || tar.exitValue() != 0) {
                throw IOException("读取或解包备份失败：${readError(errorLog)}")
            }
        } catch (exception: InterruptedException) {
            reader.destroyForcibly()
            tar.destroyForcibly()
            throw exception
        } catch (exception: IOException) {
            reader.destroyForcibly()
            tar.destroyForcibly()
            throw exception
        } catch (exception: ZstdException) {
            reader.destroyForcibly()
            tar.destroyForcibly()
            throw exception
        }
    }

    private fun runRootCommand(command: String, errorLog: File, mountMaster: Boolean = false) {
        val process = rootProcessBuilder(command, errorLog, mountMaster).start()
        if (!process.waitFor(COPY_TIMEOUT_SECONDS, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw IOException("Root 操作超时。")
        }
        if (process.exitValue() != 0) {
            throw IOException(readError(errorLog))
        }
    }

    private fun runRootCommandWithOutput(command: String, outputFile: File) {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .redirectOutput(outputFile)
            .start()
        if (!process.waitFor(COPY_TIMEOUT_SECONDS, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw IOException("APK 安装操作超时。")
        }
        if (process.exitValue() != 0) {
            throw IOException("安装备份 APK 失败：${readError(outputFile)}")
        }
    }

    private fun createTarZst(
        sources: List<ArchiveSource>,
        outputFile: File,
        errorLog: File,
        mountMaster: Boolean = false
    ): Boolean {
        val tarCommand = buildString {
            append("set -eu; set --")
            sources.forEach { source ->
                val parent = File(source.path).absoluteFile.parent ?: ""
                if (parent.isBlank()) {
                    throw IOException("归档文件路径无效。")
                }
                append("; if [ -e ${shellQuote(source.path)} ]; then ")
                append("set -- \"${'$'}@\" -C ${shellQuote(parent)} ${shellQuote(source.entryName)}; fi")
            }
            append("; if [ \"${'$'}#\" -eq 0 ]; then exit $NO_ARCHIVE_SOURCES_EXIT_CODE; fi")
            append(
                "; tar --exclude='*/cache' --exclude='*/code_cache' " +
                    "-cpf - \"${'$'}@\""
            )
        }
        val tarProcess = rootProcessBuilder(tarCommand, errorLog, mountMaster).start()
        val copyFailure = AtomicReference<Exception?>(null)
        val outputThread = Thread({
            try {
                tarProcess.inputStream.use { input ->
                    ZstdOutputStream(
                        BufferedOutputStream(FileOutputStream(outputFile)),
                        DEFAULT_COMPRESSION_LEVEL
                    ).use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (exception: Exception) {
                copyFailure.set(exception)
            }
        }, "bf2027-tar-backup-output").apply {
            isDaemon = true
            start()
        }

        return try {
            if (!tarProcess.waitFor(TAR_BACKUP_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                tarProcess.destroyForcibly()
                runCatching { tarProcess.inputStream.close() }
                outputThread.interrupt()
                outputThread.join(PROCESS_CLEANUP_TIMEOUT_MILLIS)
                outputFile.delete()
                throw IOException("TAR 备份进程超时（" + TAR_BACKUP_TIMEOUT_MINUTES + " 分钟），已终止。")
            }

            outputThread.join(OUTPUT_DRAIN_TIMEOUT_MILLIS)
            if (outputThread.isAlive) {
                tarProcess.destroyForcibly()
                runCatching { tarProcess.inputStream.close() }
                outputThread.interrupt()
                outputThread.join(PROCESS_CLEANUP_TIMEOUT_MILLIS)
                outputFile.delete()
                throw IOException("TAR 备份输出读取超时，已终止归档。")
            }

            copyFailure.get()?.let { exception ->
                outputFile.delete()
                throw IOException(
                    "TAR 数据压缩或写入失败：" + (exception.localizedMessage ?: "输出流异常"),
                    exception
                )
            }

            when (val exitCode = tarProcess.exitValue()) {
                0 -> true
                NO_ARCHIVE_SOURCES_EXIT_CODE -> {
                    outputFile.delete()
                    false
                }
                else -> {
                    outputFile.delete()
                    val detail = readError(errorLog)
                    throw IOException("TAR 备份进程异常退出（退出码 " + exitCode + "）：" + detail)
                }
            }
        } catch (exception: InterruptedException) {
            tarProcess.destroyForcibly()
            runCatching { tarProcess.inputStream.close() }
            outputThread.interrupt()
            runCatching { outputThread.join(PROCESS_CLEANUP_TIMEOUT_MILLIS) }
            outputFile.delete()
            Thread.currentThread().interrupt()
            throw IOException("备份已取消。", exception)
        } catch (exception: IOException) {
            if (tarProcess.isAlive) {
                tarProcess.destroyForcibly()
            }
            runCatching { tarProcess.inputStream.close() }
            if (outputThread.isAlive) {
                outputThread.interrupt()
                runCatching { outputThread.join(PROCESS_CLEANUP_TIMEOUT_MILLIS) }
            }
            outputFile.delete()
            throw exception
        }
    }

    private fun rootProcessBuilder(
        command: String,
        errorLog: File,
        mountMaster: Boolean
    ): ProcessBuilder {
        val useMountMaster = mountMaster && supportsMountMaster(errorLog)
        val process = if (useMountMaster) {
            ProcessBuilder("su", "-M", "-c", command)
        } else {
            ProcessBuilder("su", "-c", command)
        }
        return process.redirectError(errorLog)
    }

    @Synchronized
    private fun supportsMountMaster(errorLog: File): Boolean {
        mountMasterSupported?.let { return it }
        val process = ProcessBuilder("su", "-M", "-c", "id -u")
            .redirectError(errorLog)
            .start()
        if (!process.waitFor(ROOT_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("切换 Root 挂载命名空间超时。")
        }
        val supported = process.exitValue() == 0 &&
            process.inputStream.bufferedReader().use { it.readText().trim() } == "0"
        mountMasterSupported = supported
        return supported
    }

    private fun packageBackupFiles(
        packageName: String,
        errorLog: File
    ): List<ParseBackupFileResult> {
        val packageDirectory = "$backupDirectory/$packageName"
        val command = "if [ -d ${shellQuote(packageDirectory)} ]; then " +
            "find ${shellQuote(packageDirectory)} -mindepth 1 -maxdepth 1 -type f -name '*.tar.zst' -print; fi"
        val process = ProcessBuilder("su", "-c", command)
            .redirectError(errorLog)
            .start()
        val paths = process.inputStream.bufferedReader().use { it.readLines() }
        if (!process.waitFor(ROOT_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("读取旧备份文件超时。")
        }
        if (process.exitValue() != 0) {
            throw IOException("读取旧备份文件失败：${readError(errorLog)}")
        }
        return paths.mapNotNull(::parseBackupFile).filter { it.packageName == packageName }
    }

    private fun readAppMetadata(
        packageName: String,
        errorLog: File
    ): BackupAppMetadata? {
        val packageDirectory = "$backupDirectory/$packageName"
        val configPath = "$packageDirectory/app.json"
        val configText = readRootOutput(
            "if [ -f ${shellQuote(configPath)} ]; then cat ${shellQuote(configPath)}; fi",
            errorLog
        ).trim()
        if (configText.isEmpty()) return null
        val json = try {
            JSONObject(configText)
        } catch (exception: JSONException) {
            throw IOException("应用配置文件格式无效。", exception)
        }
        if (json.optString("packageName") != packageName) {
            throw IOException("应用配置包名与备份目录不匹配。")
        }
        if (!json.has("versionCode")) {
            throw IOException("应用配置文件缺少版本号，不兼容旧备份，请重新备份。")
        }
        val versionCode = json.optLong("versionCode", -1L)
        if (versionCode < 0L) {
            throw IOException("应用配置文件中的 versionCode 无效。")
        }
        val versionName = json.optString("versionName").ifBlank { versionCode.toString() }
        val name = json.optString("appName").ifBlank { packageName }
        val iconFile = File(cacheDirectory, "backup-icon-${UUID.randomUUID()}.png")
        return try {
            val latestIconPath = readRootOutput(
                "find ${shellQuote(packageDirectory)} -mindepth 1 -maxdepth 1 -type f -name '*.icon' -print",
                errorLog
            ).lineSequence()
                .mapNotNull { path ->
                    val fileName = File(path).name
                    val timestamp = fileName.removeSuffix(".icon").toLongOrNull() ?: return@mapNotNull null
                    if (timestamp < 0L) return@mapNotNull null
                    timestamp to "$packageDirectory/$fileName"
                }
                .maxByOrNull { it.first }
                ?.second
            if (latestIconPath != null) {
                runRootCommand(
                    "if [ -f ${shellQuote(latestIconPath)} ]; then " +
                        "cp ${shellQuote(latestIconPath)} ${shellQuote(iconFile.absolutePath)} && " +
                        "chmod 0644 ${shellQuote(iconFile.absolutePath)}; fi",
                    errorLog
                )
            }
            BackupAppMetadata(
                name,
                iconFile.takeIf { it.isFile }?.readBytes(),
                versionCode,
                versionName
            )
        } finally {
            iconFile.delete()
        }
    }

    private fun saveAppMetadata(
        packageName: String,
        appName: String,
        iconPng: ByteArray,
        versionCode: Long,
        versionName: String,
        packageDirectory: String,
        timestamp: Long,
        errorLog: File
    ) {
        if (appName.isBlank() || iconPng.isEmpty()) {
            throw IOException("应用名称或图标为空。")
        }
        if (versionCode < 0L) {
            throw IOException("应用版本号无效。")
        }
        val configFile = File(cacheDirectory, "app-${UUID.randomUUID()}.json")
        val iconFile = File(cacheDirectory, "icon-${UUID.randomUUID()}.png")
        try {
            val config = try {
                JSONObject()
                    .put("packageName", packageName)
                    .put("appName", appName)
                    .put("versionCode", versionCode)
                    .put("versionName", versionName)
                    .toString()
            } catch (exception: JSONException) {
                throw IOException("无法生成应用配置文件。", exception)
            }
            configFile.writeText(config)
            iconFile.writeBytes(iconPng)

            val configPath = "$packageDirectory/app.json"
            val iconPath = "$packageDirectory/$timestamp.icon"
            val configStagingPath = "$configPath.partial"
            val iconStagingPath = "$iconPath.partial"
            val existingIcon = readRootOutput(
                "find ${shellQuote(packageDirectory)} -mindepth 1 -maxdepth 1 -type f -name '*.icon' -print | head -n 1", errorLog
            ).trim()
            val iconCommand = when {
                existingIcon.isEmpty() -> {
                    "cp ${shellQuote(iconFile.absolutePath)} ${shellQuote(iconStagingPath)} && " +
                        "chmod 0644 ${shellQuote(iconStagingPath)} && " +
                        "mv -f ${shellQuote(iconStagingPath)} ${shellQuote(iconPath)}"
                }
                existingIcon == iconPath -> "true"
                else -> "mv -f ${shellQuote(existingIcon)} ${shellQuote(iconPath)}"
            }
            val command =
                "cp ${shellQuote(configFile.absolutePath)} ${shellQuote(configStagingPath)} && " +
                    "chmod 0644 ${shellQuote(configStagingPath)} && " +
                    "mv -f ${shellQuote(configStagingPath)} ${shellQuote(configPath)} && " +
                    "$iconCommand"
            runRootCommand(command, errorLog)
        } finally {
            configFile.delete()
            iconFile.delete()
        }
    }

    private fun readRootOutput(command: String, errorLog: File): String {
        val process = ProcessBuilder("su", "-c", command)
            .redirectError(errorLog)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(ROOT_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("读取 Root 文件超时。")
        }
        if (process.exitValue() != 0) {
            throw IOException(readError(errorLog))
        }
        return output
    }

    private fun readAppVersionName(packageName: String, errorLog: File): String? {
        return try {
            val output = readRootOutput(
                "dumpsys package ${shellQuote(packageName)} | " +
                    "grep -m1 'versionName=' | sed 's/.*versionName=//'",
                errorLog
            ).trim()
            output.takeIf { it.isNotEmpty() && !it.contains('\n') }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun readInstalledVersionCode(packageName: String, errorLog: File): Long? {
        return try {
            val output = readRootOutput(
                "dumpsys package ${shellQuote(packageName)} | " +
                    "grep -m1 'versionCode=' | sed 's/.*versionCode=//' | awk '{print $1}'",
                errorLog
            ).trim()
            output.toLongOrNull()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun commitBackupSnapshot(
        packageDirectory: String,
        timestamp: Long,
        sources: Map<BackupComponent, SnapshotSource>,
        oldFiles: List<String>,
        errorLog: File
    ): Map<BackupComponent, String> {
        if (sources.isEmpty()) {
            throw IOException("没有可保存的备份组件。")
        }
        val stagingDirectory = "$packageDirectory/.staging-$timestamp"
        val outputFiles = sources.keys.associateWith { component ->
            "$packageDirectory/$timestamp-${component.label}.tar.zst"
        }
        val rollbackCommands = mutableListOf<String>()
        sources.forEach { (component, source) ->
            val stagedPath = "$stagingDirectory/$timestamp-${component.label}.tar.zst"
            val outputPath = outputFiles.getValue(component)
            if (source.isExistingBackup) {
                rollbackCommands +=
                    "if [ -f ${shellQuote(outputPath)} ]; then " +
                        "mv -f ${shellQuote(outputPath)} ${shellQuote(source.path)}; " +
                        "elif [ -f ${shellQuote(stagedPath)} ]; then " +
                        "mv -f ${shellQuote(stagedPath)} ${shellQuote(source.path)}; fi"
            } else {
                rollbackCommands += "rm -f ${shellQuote(stagedPath)} ${shellQuote(outputPath)}"
            }
        }
        rollbackCommands += "rm -rf ${shellQuote(stagingDirectory)}"
        val rollbackCommand = rollbackCommands.joinToString("; ")
        val command = buildString {
            append("set -e; rm -rf ${shellQuote(stagingDirectory)}")
            append("; mkdir -p ${shellQuote(stagingDirectory)}")
            append("; trap ${shellQuote(rollbackCommand)} 0")
            sources.forEach { (component, source) ->
                val stagedPath = "$stagingDirectory/$timestamp-${component.label}.tar.zst"
                val operation = if (source.isExistingBackup) "mv" else "cp"
                append("; $operation ${shellQuote(source.path)} ${shellQuote(stagedPath)}")
                append("; chmod 0644 ${shellQuote(stagedPath)}")
            }
            sources.keys.forEach { component ->
                val stagedPath = "$stagingDirectory/$timestamp-${component.label}.tar.zst"
                append("; mv -f ${shellQuote(stagedPath)} ${shellQuote(outputFiles.getValue(component))}")
            }
            append("; trap - 0; rm -rf ${shellQuote(stagingDirectory)}")
            val obsoleteFiles = oldFiles.filter { it !in outputFiles.values }
            if (obsoleteFiles.isNotEmpty()) {
                append("; rm -f ${obsoleteFiles.joinToString(" ") { shellQuote(it) }}")
            }
        }
        runRootCommand(command, errorLog)
        return outputFiles
    }

    private fun parseBackupFile(
        path: String
    ): ParseBackupFileResult? {
        val prefix = "$backupDirectory/"
        if (!path.startsWith(prefix)) return null
        val relative = path.removePrefix(prefix)
        val parts = relative.split('/')
        if (parts.size != 2) return null
        val packageDirectory = parts[0]
        if (!PACKAGE_NAME.matches(packageDirectory)) return null
        val match = COMPONENT_BACKUP_FILE_NAME.matchEntire(parts[1]) ?: return null
        val timestamp = match.groupValues[1].toLongOrNull() ?: return null
        val component = BackupComponent.entries.firstOrNull { it.label == match.groupValues[2] } ?: return null
        return ParseBackupFileResult(packageDirectory, timestamp, component, path)
    }

    private fun readError(file: File): String =
        file.takeIf(File::exists)?.readText()?.trim()?.takeIf(String::isNotEmpty)
            ?: "请检查 Root 授权和存储空间。"

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    companion object {
        const val DEFAULT_BACKUP_BASE_DIRECTORY = "/storage/emulated/0/BackupToolkit"
        const val APP_BACKUP_SUBDIRECTORY = "AppBackup"
        private const val ROOT_CHECK_TIMEOUT_SECONDS = 15L
        private const val COPY_TIMEOUT_SECONDS = 10L
        private const val TAR_BACKUP_TIMEOUT_MINUTES = 30L
        private const val OUTPUT_DRAIN_TIMEOUT_MILLIS = 30_000L
        private const val PROCESS_CLEANUP_TIMEOUT_MILLIS = 2_000L
        private const val NO_ARCHIVE_SOURCES_EXIT_CODE = 73
        private const val DEFAULT_COMPRESSION_LEVEL = 5
        private const val TAR_BLOCK_SIZE = 512
        private const val MAX_TAR_ENTRIES = 1_000_000
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
        private val APK_ENTRY_NAME = Regex("[A-Za-z0-9._+\\-]+\\.apk", RegexOption.IGNORE_CASE)
        private val COMPONENT_BACKUP_FILE_NAME = Regex("([0-9]+)-(apk|data|user_de)\\.tar\\.zst")
    }
}
