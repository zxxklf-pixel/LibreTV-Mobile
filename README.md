# LibreTV Mobile

原生 Android 客户端，支持 Android 8.0 及以上。可在 [GitHub Releases](https://github.com/zxxklf-pixel/LibreTV-Mobile/releases) 下载 APK。自建站点请使用 [LibreTV Server 网页及 API](https://github.com/zxxklf-pixel/LibreTV-Server)。

客户端支持腾讯视频与 TMDB 推荐、按片名搜索点播源、聚合同名结果、选集、换源、批量下载和边下边播。全屏时双击可暂停或继续，横滑可调整播放进度，长按画面可临时以 2 倍速播放。右侧按钮支持长按锁定和解锁。

## 构建 Android 客户端

需要 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 35.0.0。最低支持 Android 8.0。用 Android Studio 打开 `android/`，或在命令行构建：

```sh
cd android
./gradlew :app:assembleDebug -PlibretvServerUrl=https://tv.example.org/tv
```

将示例地址替换为自己的站点。地址在构建时写入 APK，手机端直接使用该站点登录。也可将 `libretvServerUrl=https://tv.example.org/tv` 写入自己的 `~/.gradle/gradle.properties`。未指定时，Android 模拟器默认通过 `http://10.0.2.2:8080/tv` 访问开发机。调试包在 `android/app/build/outputs/apk/debug/app-debug.apk`。

如需在 GitHub 上自动构建 Android 调试包，将[构建检查示例](docs/examples/github-actions.yml)复制到 `.github/workflows/checks.yml` 并提交。

## 来源与许可

本客户端配合基于 [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) 的服务端使用。本项目沿用 AGPL-3.0-or-later，完整条款见 [LICENSE](LICENSE)。

This product uses the TMDB API but is not endorsed or certified by TMDB.
