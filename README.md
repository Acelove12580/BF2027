# 备份工具箱

基于 Jetpack Compose 的 ARM64 Android Root 应用备份工具。每次打开或返回应用时检查 Root 权限并重新扫描备份目录；应用列表合并已安装应用和备份记录，只显示应用名称。备份时保存应用名称、包名和图标，未安装但有备份的应用也会显示。可选择备份 `apk`、`data`、`user`、`user_de`，多选窗口默认全选。最近备份时间显示在应用列表中，长按应用可删除该应用的全部备份。还原时可多选已存在的备份组件；应用已安装时跳过 APK 安装，仅还原所选数据；应用未安装时先从备份 APK 安装，再还原所选数据。

应用 ID：`com.example.backup`。最低支持 Android 10（API 29），使用 Android 15（API 35）编译并设置目标版本，兼容 Android 10 及以上系统（包括 Android 17）；Android 17 设备上的实际运行表现仍需真机调试确认。仅构建 `arm64-v8a`。

## 构建

GitHub Actions 会在推送到 `main`、针对 `main` 创建 Pull Request，或手动触发时构建 APK。Debug 构建启用 R8 代码压缩与资源收缩；构建成功后，可从对应 workflow run 的 **Artifacts** 下载 `arm64-v8a`。本项目以 GitHub Actions 构建为准。
