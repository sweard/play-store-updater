# Play 商店更新

面向国区 Android 系统的 Google Play 商店安装与更新工具。它读取本机的系统版本、CPU 架构和 Google Play 商店版本，从 APKMirror 获取适合本机的 APKM，并交由 Android 系统安装器安装。

## 使用方法

1. 安装并打开本工具。工具支持 Android 9（API 28）及以上。
2. 已安装 Google Play 商店时，点击 **检查并下载更新**。首次安装时，点击 **检查并下载安装包**。
3. 下载和校验完成后，点击 **安装更新** 或 **安装 Google Play**，然后在系统界面确认。首次使用时，Android 可能会要求为本工具开启「允许从此来源安装应用」。

在线检查和下载需要设备能够访问 APKMirror。已有 APKM 时，也可以点击 **导入 APKM 文件** 并选取本地文件。

Google Play 商店的包名为 `com.android.vending`。安装后能否登录和正常使用，取决于设备本身的 Google Play 服务和系统兼容性。

## 检查工具更新

点击首页右上角的 **检查工具更新**，从 [GitHub Releases](https://github.com/sweard/play-store-updater/releases/latest) 查询本工具的最新正式版。发现新版本后，点击 **下载并安装**。工具会核对 APK 的 SHA-256、包名、版本、最低系统要求和签名，再由 Android 系统弹出安装确认界面。

工具升级成功后会自动清理自身的 APK。取消安装后，再次点击 **检查工具更新 → 重新安装** 即可复用缓存。若系统已回收缓存或校验失败，工具会重新下载。

## 选包规则

1. 从 APKMirror 的 Google Play Store 列表取最高的发布版本。
2. 在该发布版中筛选普通 Android 设备的 `[0]` 变体。变体必须是 `BUNDLE`，仅包含设备首选 ABI，且最低 Android API 小于或等于本机 API。
3. 优先选最低 Android API 最高的兼容变体。最低 API 相同时，选 `versionCode` 最大的变体。
4. 已安装商店时，仅下载 `versionCode` 更高的包。最新版缺少兼容变体时，工具会提示没有适合本机的 APKM。[APKMirror 版本列表](https://www.apkmirror.com/apk/google-inc/google-play-store/)

安装前会校验包名、版本代码、最低 API、架构和签名。首次安装会核对 Google Play 的签名证书链，更新时会检查与本机已装商店的签名兼容性。

下载文件保存在工具的私有目录。安装成功后清理 APKM，取消安装时保留文件供重试。

## 本地构建

项目使用 Kotlin 和 Jetpack Compose。使用 JDK 17 构建，并安装 Android SDK Platform 36。配置好 SDK 后，在项目根目录运行以下命令。

```bash
./gradlew :app:assembleRelease
```

生成的 APK 位于 `app/build/outputs/apk/release/app-release.apk`。工具包名为 `dev.zole.playstoreupdater`，Release 已开启 R8 代码裁剪。

本地默认使用调试密钥签名。覆盖安装已有工具时，两个 APK 的签名需要一致。

## 发布到 GitHub

在仓库的 **Settings → Secrets and variables → Actions** 添加以下仓库 Secrets。

| Secret | 内容 |
| --- | --- |
| `ANDROID_RELEASE_KEYSTORE_BASE64` | 发布密钥文件的 Base64，可用 `base64 < release.jks \| tr -d '\n'` 转换 |
| `ANDROID_RELEASE_STORE_PASSWORD` | 密钥库密码 |
| `ANDROID_RELEASE_KEY_ALIAS` | 发布签名的密钥别名 |
| `ANDROID_RELEASE_KEY_PASSWORD` | 发布签名的密钥密码 |

后续版本请沿用同一个发布签名密钥。发布签名与之前安装的本地调试版签名不同时，Android 会拒绝覆盖安装。

在 `app/build.gradle` 中同时递增 `versionCode` 和 `versionName`（格式为 `主版本.次版本.修订号`）。推送到 `master` 后，工作流会自动创建对应的版本标签并发布 GitHub Release。工作流会核对 APK 的版本和发布证书 SHA-256 指纹。

也可以手动推送对应的版本标签触发发布。

如果标签已经推送，在 GitHub Actions 打开 **Publish Android release**，从默认分支运行工作流并输入标签名。也可以在项目根目录运行以下命令。

```bash
gh workflow run release.yml --ref master -f tag=v1.0.7
```

工作流会构建并校验签名后的 R8 APK，创建带发布说明的 GitHub Release，并附上 `PlayStoreUpdater-v1.0.7.apk` 和供应用内更新校验的同名 `.sha256` 文件。
