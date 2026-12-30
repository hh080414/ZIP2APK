# ZIP2APK 0.3.0 — 手机提交、GitHub 云端构建

Android 应用通过 GitHub Release 临时附件上传 ZIP（不提交到源码历史），触发 GitHub Actions，在云端执行识别和构建，再由手机查询状态、下载 APK 并交给系统安装器。

## 已实现的链路
- Android 文件选择器选择 ZIP。
- 手机本地初步识别文件类型。
- 通过 GitHub Release 附件 API 上传 ZIP（当前客户端单文件上限 20 MB）。
- 触发 `.github/workflows/zip2apk.yml`；构建任务仅有仓库读取权限，单独清理任务才有删除临时 Release 的写权限。
- Actions 安全解压并识别 ZIP。
- 已有 APK：提取原 APK。
- 含 `index.html` 的静态网页：生成独立 WebView APK。
- Android/Gradle 项目：尝试执行 `assembleDebug`。
- Python/Windows 项目：生成诊断报告，不伪称转换成功。
- 手机查询 Actions 状态、下载 artifact 中的 APK、调用 Android 安装器。

## 首次配置（必须完成一次）
1. 创建 GitHub 空仓库，建议命名 `ZIP2APK`，默认分支 `main`。
2. 将本项目所有文件上传到仓库根目录；必须包含 `.github/workflows/zip2apk.yml` 和 `ci/convert_zip.py`。
3. 确认 `.github/workflows/zip2apk.yml` 已经存在于仓库默认分支；GitHub 的 `workflow_dispatch` 只能从默认分支上的工作流文件启动。然后 GitHub → Settings → Developer settings → Personal access tokens → Fine-grained tokens 创建 Token：
   - Repository access：Only select repositories，选择该仓库。
   - Repository permissions → Contents：Read and write。
   - Repository permissions → Actions：Read and write。
   - 设置较短有效期，不要分享 Token。
4. 安装应用，点“配置 GitHub 云端编译”，填写 Owner、Repository、Branch、Token。
5. 选择 ZIP → 上传并开始云端转换 → 刷新构建状态 → 下载结果 → 安装 APK。

## 支持范围
| ZIP 内容 | 处理方式 |
|---|---|
| 已有 APK | 提取原 APK，不改变签名 |
| 静态 HTML/CSS/JS，含 index.html | 云端生成独立 WebView APK |
| Android Studio / Gradle 工程 | 尝试云端 assembleDebug |
| Python | 检测并说明需要移植，暂不自动打包 |
| Windows EXE/DLL/MSI | 检测并说明不能直接转换 |
| 其他 | 诊断报告 |

## 限制和安全
- 不是任何 ZIP 都能自动转换成 APK；只有已有 APK、网页包装或可正常构建的 Android 项目可生成 APK。
- 客户端直传上限 20 MB；后续可接入对象存储分片上传。
- 云端解压限制 20,000 个文件和 500 MB 展开大小，并拒绝目录穿越路径与符号链接。分类阶段不会运行 ZIP 内程序；但对 Android/Gradle 项目，为了构建 APK，云端会执行项目自带的 Gradle Wrapper 和构建脚本，因此只上传你信任的项目。
- 网页包装面向静态网页。PHP、数据库、Node 服务端逻辑需要迁移。
- 网页生成 APK 暂用通用包名 `com.zip2apk.generated`、名称 `ZIP2APK Web App`。
- Android 项目可能因 Gradle/AGP/SDK/第三方仓库兼容问题失败。构建任务运行在独立 GitHub 托管 runner，只有仓库读取权限；清理临时 Release 的写权限由另一个 job 单独持有。
- Token 当前存放在应用私有 SharedPreferences 中；卸载应用会清除设置。正式公开发布前建议改为 Android Keystore 加密存储。

## 编译 ZIP2APK 本身
推荐用随项目附带的 `Build ZIP2APK Android App` GitHub Actions 工作流云端编译；需要 JDK 17、Android SDK 35 和 Gradle 8.9（与当前 Android Gradle Plugin 8.7.3 相匹配）。

## 生成并安装 ZIP2APK 本体
项目推送到 GitHub 后会自动运行 `Build ZIP2APK Android App` 工作流：
1. 打开仓库 Actions。
2. 进入最近一次 `Build ZIP2APK Android App` 成功记录。
3. 下载 `zip2apk-android-app` artifact 并解压，得到 `app-debug.apk`。
4. 将 APK 传到 vivo 手机安装。

也可以在 Actions 中手动运行该工作流。

临时 release 上传和附件下载遵循 GitHub Releases REST API：上传时发送原始二进制，下载时处理 200/302 响应。
