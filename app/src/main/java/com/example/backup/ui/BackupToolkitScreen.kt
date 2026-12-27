package com.example.backup.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.backup.backup.BackupResult
import com.example.backup.backup.RootCheckResult
import com.example.backup.backup.BackupComponent
import com.example.backup.backup.BackupRecord

private enum class AppSort(val label: String) {
    Name("按应用名称排序"),
    InstallTime("按安装时间排序"),
    BackupTime("按备份时间排序")
}

@Composable
fun BackupToolkitApp(
    rootCheck: RootCheckResult?,
    installedApps: List<InstalledApp>,
    latestBackups: Map<String, BackupRecord>,
    isLoadingApps: Boolean,
    backupDirectory: String,
    onRequestRoot: () -> Unit,
    onRefreshApps: () -> Unit,
    onChangeBackupDirectory: (String) -> Boolean,
    onResetBackupDirectory: () -> Unit,
    onBackupApp: (InstalledApp, Set<BackupComponent>, (BackupResult) -> Unit) -> Unit,
    onRestoreApp: (InstalledApp, BackupRecord, Set<BackupComponent>, (BackupResult) -> Unit) -> Unit,
    onDeleteBackup: (InstalledApp, (BackupResult) -> Unit) -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var rootDialogVisible by rememberSaveable { mutableStateOf(false) }
    var directoryDialogVisible by rememberSaveable { mutableStateOf(false) }
    var activePackage by rememberSaveable { mutableStateOf<String?>(null) }
    var backupDialogApp by remember { mutableStateOf<InstalledApp?>(null) }
    var restoreDialogApp by remember { mutableStateOf<InstalledApp?>(null) }
    var deleteDialogApp by remember { mutableStateOf<InstalledApp?>(null) }
    var selectedComponents by remember {
        mutableStateOf(
            setOf(
                BackupComponent.APK,
                BackupComponent.DATA,
                BackupComponent.USER_DE
            )
        )
    }

    LaunchedEffect(rootCheck?.granted) {
        if (rootCheck?.granted == false) rootDialogVisible = true
    }
    val startBackup: (InstalledApp) -> Unit = { app ->
        if (rootCheck?.granted == false) {
            onRequestRoot()
        } else if (rootCheck?.granted == true && activePackage == null && app.isInstalled != false) {
            selectedComponents = BackupComponent.entries.toSet()
            backupDialogApp = app
        }
    }
    val startRestore: (InstalledApp) -> Unit = { app ->
        if (rootCheck?.granted == false) {
            onRequestRoot()
        } else if (rootCheck?.granted == true && activePackage == null && latestBackups[app.packageName] != null) {
            selectedComponents = latestBackups[app.packageName]?.components?.keys ?: emptySet()
            restoreDialogApp = app
        }
    }

    HomeScreen(
        installedApps = installedApps,
        latestBackups = latestBackups,
        isLoadingApps = isLoadingApps,
        activePackage = activePackage,
        backupDirectory = backupDirectory,
        onRequestRoot = onRequestRoot,
        onRefreshApps = onRefreshApps,
        onOpenDirectoryDialog = { directoryDialogVisible = true },
        onAppBackupClick = startBackup,
        onAppRestoreClick = startRestore,
        onAppLongClick = { app -> deleteDialogApp = app },
        onMessage = onMessage,
        modifier = modifier
    )

    if (rootDialogVisible && rootCheck?.granted == false) {
        AlertDialog(
            onDismissRequest = { rootDialogVisible = false },
            icon = { Icon(Icons.Default.Security, contentDescription = null) },
            title = { Text("需要 Root 权限") },
            text = {
                Text("请在 Root 管理器中允许本应用获取 Root 权限后重试。")
            },
            confirmButton = {
                TextButton(onClick = {
                    rootDialogVisible = false
                    onRequestRoot()
                }) {
                    Text("重新检查")
                }
            },
            dismissButton = {
                TextButton(onClick = { rootDialogVisible = false }) {
                    Text("稍后")
                }
            }
        )
    }

    if (directoryDialogVisible) {
        DirectoryDialog(
            currentDirectory = backupDirectory,
            onDismiss = { directoryDialogVisible = false },
            onConfirm = { newDirectory ->
                if (onChangeBackupDirectory(newDirectory)) {
                    directoryDialogVisible = false
                }
            },
            onReset = {
                onResetBackupDirectory()
                directoryDialogVisible = false
            }
        )
    }

    backupDialogApp?.let { app ->
        ComponentDialog(
            title = "备份",
            appName = app.name,
            selectedComponents = selectedComponents,
            onSelectionChange = { selectedComponents = it },
            confirmText = "备份",
            onDismiss = { backupDialogApp = null },
            onConfirm = {
                backupDialogApp = null
                activePackage = app.packageName
                onBackupApp(app, selectedComponents) { result ->
                    activePackage = null
                    onMessage(
                        when {
                            result.error != null -> "备份失败：${result.error}"
                            result.warning != null -> "备份成功：${result.warning}"
                            else -> "备份成功"
                        }
                    )
                }
            }
        )
    }

    restoreDialogApp?.let { app ->
        latestBackups[app.packageName]?.let { record ->
            val available = record.components.keys
            val locked = if (app.isInstalled == false) available.intersect(setOf(BackupComponent.APK)) else emptySet()
            val restoreSelection = selectedComponents.intersect(available)
            val effectiveSelection = if (app.isInstalled == false) restoreSelection + locked else restoreSelection
            ComponentDialog(
                title = if (app.isInstalled != false) "还原（版本一致或更低将跳过 APK）" else "还原（需要时从备份安装应用）",
                appName = app.name,
                selectedComponents = effectiveSelection,
                availableComponents = available,
                lockedComponents = locked,
                onSelectionChange = { selectedComponents = it },
                confirmText = "恢复",
                onDismiss = { restoreDialogApp = null },
                onConfirm = {
                    restoreDialogApp = null
                    activePackage = app.packageName
                    val componentsToRestore = if (app.isInstalled == false) {                    
                        selectedComponents.intersect(available) + locked
                    } else {
                        selectedComponents.intersect(available)
                    }
                    onRestoreApp(app, record, componentsToRestore) { result ->
                        activePackage = null
                        onMessage(
                            when {
                                result.error != null -> "还原失败：${result.error}"
                                result.warning != null -> result.warning
                                else -> "还原成功"
                            }
                        )
                    }
                }
            )
        }
    }

    deleteDialogApp?.let { app ->
        AlertDialog(
            onDismissRequest = { deleteDialogApp = null },
            title = { Text(app.name) },
            text = { Text("删除此应用的全部备份数据？") },
            confirmButton = {
                TextButton(onClick = {
                    deleteDialogApp = null
                    activePackage = app.packageName
                    onDeleteBackup(app) { result ->
                        activePackage = null
                        onMessage(if (result.filePath != null) "删除成功" else "删除失败")
                    }
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteDialogApp = null }) { Text("取消") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    installedApps: List<InstalledApp>,
    latestBackups: Map<String, BackupRecord>,
    isLoadingApps: Boolean,
    activePackage: String?,
    backupDirectory: String,
    onRequestRoot: () -> Unit,
    onRefreshApps: () -> Unit,
    onOpenDirectoryDialog: () -> Unit,
    onAppBackupClick: (InstalledApp) -> Unit,
    onAppRestoreClick: (InstalledApp) -> Unit,
    onAppLongClick: (InstalledApp) -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier
) {
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchText by rememberSaveable { mutableStateOf("") }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var overflowMenuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val sortPrefs = remember(context) {
        context.getSharedPreferences("backup_toolkit", Context.MODE_PRIVATE)
    }
    var savedSortName by remember {
        mutableStateOf(sortPrefs.getString("app_sort", AppSort.Name.name) ?: AppSort.Name.name)
    }
    val sort = AppSort.entries.firstOrNull { it.name == savedSortName } ?: AppSort.Name
    val setSort: (AppSort) -> Unit = { option ->
        savedSortName = option.name
        sortPrefs.edit().putString("app_sort", option.name).apply()
    }

    val visibleApps = remember(installedApps, latestBackups, searchText, sort) {
        installedApps
            .filter {
                searchText.isBlank() ||
                    it.name.contains(searchText, ignoreCase = true) ||
                    it.packageName.contains(searchText, ignoreCase = true)
            }
            .let { apps ->
                when (sort) {
                    AppSort.Name -> apps.sortedBy { it.name.lowercase() }
                    AppSort.InstallTime -> apps.sortedWith(
                        compareByDescending<InstalledApp> { it.installTime }
                            .thenBy { it.name.lowercase() }
                    )
                    AppSort.BackupTime -> apps.sortedWith(
                        compareByDescending<InstalledApp> { latestBackups[it.packageName]?.timestamp ?: 0L }
                            .thenBy { it.name.lowercase() }
                    )
                }
            }
    }

    Scaffold(
        modifier = modifier,
        containerColor = Color(0xFFF2F6F7),
        topBar = {
            TopAppBar(
                title = {
                    if (searchOpen) {
                        BasicTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = searchText,
                            onValueChange = { searchText = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            decorationBox = { innerTextField ->
                                Box {
                                    if (searchText.isEmpty()) {
                                        Text(
                                            "搜索应用或包名",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    }
                                    innerTextField()
                                }
                            }
                        )
                    } else {
                        Column {
                            Text("备份工具箱", style = MaterialTheme.typography.titleLarge)
                        }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) searchText = ""
                    }) {
                        Icon(Icons.Default.Search, contentDescription = "搜索应用")
                    }
                    IconButton(
                        onClick = onRefreshApps,
                        enabled = !isLoadingApps
                    ) {
                        if (isLoadingApps) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新应用列表")
                        }
                    }
                    Box {
                        IconButton(onClick = { sortMenuOpen = true }) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "排序")
                        }
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false }
                        ) {
                            AppSort.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    trailingIcon = {
                                        RadioButton(
                                            selected = sort == option,
                                            onClick = null
                                        )
                                    },
                                    onClick = {
                                        setSort(option)
                                        sortMenuOpen = false
                                    }
                                )
                            }
                        }
                    }
                    Box {
                        IconButton(onClick = { overflowMenuOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                        }
                        DropdownMenu(
                            expanded = overflowMenuOpen,
                            onDismissRequest = { overflowMenuOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("自定义备份目录") },
                                leadingIcon = { Icon(Icons.Default.CreateNewFolder, contentDescription = null) },
                                onClick = {
                                    overflowMenuOpen = false
                                    onOpenDirectoryDialog()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("重新检查 Root") },
                                leadingIcon = { Icon(Icons.Default.Security, contentDescription = null) },
                                onClick = {
                                    overflowMenuOpen = false
                                    onRequestRoot()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("关于") },
                                leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                                onClick = {
                                    overflowMenuOpen = false
                                    onMessage("备份工具箱 · ARM64 · Android 10 及以上")
                                }
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFFE8EEF0))
            )
        }
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(contentPadding),
            contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                BackupLocationCard(backupDirectory = backupDirectory)
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("应用列表", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        "${installedApps.size} 个应用",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            when {
                isLoadingApps && installedApps.isEmpty() -> item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
                visibleApps.isEmpty() -> item { EmptyAppList(searchText.isNotBlank()) }
                else -> items(visibleApps, key = { it.packageName }) { app ->
                    InstalledAppCard(
                        app = app,
                        record = latestBackups[app.packageName],
                        isBusy = activePackage == app.packageName,
                        onBackup = { onAppBackupClick(app) },
                        onRestore = { onAppRestoreClick(app) },
                        onLongClick = { if (latestBackups.containsKey(app.packageName)) onAppLongClick(app) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupLocationCard(backupDirectory: String) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("备份数据目录", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "由 Root 写入，无需额外存储权限",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                backupDirectory,
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFF2F6F7))
                    .padding(12.dp),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DirectoryDialog(
    currentDirectory: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onReset: () -> Unit
) {
    var text by remember(currentDirectory) {
        mutableStateOf(currentDirectory.removeSuffix("/AppBackup"))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义备份目录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "输入新的根目录，应用备份数据将存放在其下的 AppBackup 子目录中。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFFF2F6F7))
                        .padding(12.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
                Text(
                    "实际路径：${text.trim().trimEnd('/')}/AppBackup",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.trim().trimEnd('/')) }) {
                Text("保存")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onReset) { Text("恢复默认") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

@Composable
private fun InstalledAppCard(
    app: InstalledApp,
    record: BackupRecord?,
    isBusy: Boolean,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    onLongClick: () -> Unit
) {
    Card(
        modifier = Modifier.combinedClickable(
            onClick = if (app.isInstalled != false) onBackup else onRestore,
            onLongClick = onLongClick
        ),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                bitmap = app.icon,
                contentDescription = app.name,
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp))
            )
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(app.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (app.isInstalled == false) {
                    Text(
                        "未安装",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                record?.let {
                    Text(
                        "备份时间：${it.displayTime}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            if (isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Row {
                    if (record != null) {
                        IconButton(onClick = onRestore) {
                            Icon(Icons.Default.CloudDownload, contentDescription = "还原${app.name}")
                        }
                    }
                    if (app.isInstalled != false) {
                        IconButton(onClick = onBackup) {
                            Icon(Icons.Default.CloudUpload, contentDescription = "备份${app.name}")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyAppList(searching: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(if (searching) "没有找到匹配应用" else "没有已安装应用或可用备份")
        Text(
            if (searching) "尝试其他应用名称或包名" else "安装应用或检查 Root 备份目录后重新打开",
            modifier = Modifier.padding(top = 6.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ComponentDialog(
    title: String,
    appName: String,
    selectedComponents: Set<BackupComponent>,
    availableComponents: Set<BackupComponent> = BackupComponent.entries.toSet(),
    lockedComponents: Set<BackupComponent> = emptySet(),
    onSelectionChange: (Set<BackupComponent>) -> Unit,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(appName) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                BackupComponent.entries.filter { it in availableComponents }.forEach { component ->
                    val selected = component in selectedComponents
                    val locked = component in lockedComponents
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                enabled = !locked,
                                onClick = {
                                    onSelectionChange(
                                        if (selected) selectedComponents - component
                                        else selectedComponents + component
                                    )
                                }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = selected,
                            enabled = !locked,
                            onCheckedChange = { checked ->
                                onSelectionChange(
                                    if (checked) selectedComponents + component
                                    else selectedComponents - component
                                )
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(component.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selectedComponents.isNotEmpty() || lockedComponents.isNotEmpty(),
                onClick = onConfirm
            ) { Text(confirmText) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
