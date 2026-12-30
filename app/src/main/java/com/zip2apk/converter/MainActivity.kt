package com.zip2apk.converter

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.provider.OpenableColumns
import android.widget.*
import androidx.core.content.FileProvider
import org.json.JSONObject
import org.json.JSONArray
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.TimeZone
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("zip2apk_settings", MODE_PRIVATE) }
    private val pickCode = 70
    private val maxUploadBytes = 20L * 1024L * 1024L
    private var selectedZip: Uri? = null
    private var selectedZipName = ""
    private var lastRunId = 0L
    private var dispatchMillis = 0L
    private var buildCompleted = false
    private var lastApk: File? = null
    private val working = AtomicBoolean(false)
    private lateinit var status: TextView
    private lateinit var chooseButton: Button
    private lateinit var configureButton: Button
    private lateinit var submitButton: Button
    private lateinit var refreshButton: Button
    private lateinit var downloadButton: Button
    private lateinit var installButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastRunId = prefs.getLong("last_run_id", 0L)
        dispatchMillis = prefs.getLong("dispatch_millis", 0L)
        buildCompleted = prefs.getBoolean("build_completed", false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 28, 22, 22)
            setBackgroundColor(0xFF0C1424.toInt())
        }
        val title = TextView(this).apply {
            text = "ZIP2APK"
            textSize = 30f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(this).apply {
            text = "压缩包智能识别 · 云端构建 · APK 安装"
            textSize = 13f
            setTextColor(0xFF9FB5D2.toInt())
            setPadding(0, 5, 0, 18)
        }
        chooseButton = makeButton("① 选择 ZIP 压缩包") { chooseZip() }
        configureButton = makeButton("② 配置 GitHub 云端编译") { showSettings() }
        submitButton = makeButton("③ 上传并开始云端转换") { submitToCloud() }
        refreshButton = makeButton("④ 刷新云端构建状态") { refreshStatus() }
        downloadButton = makeButton("⑤ 下载转换结果") { downloadResult() }
        installButton = makeButton("⑥ 安装生成的 APK") { installApk() }
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFE2EAF5.toInt())
            setPadding(2, 18, 2, 12)
            text = initialHelp()
        }
        root.addView(title)
        root.addView(subtitle)
        root.addView(chooseButton)
        root.addView(configureButton)
        root.addView(submitButton)
        root.addView(refreshButton)
        root.addView(downloadButton)
        root.addView(installButton)
        root.addView(ScrollView(this).apply { addView(status) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        submitButton.isEnabled = hasConfig()
        refreshButton.isEnabled = hasConfig()
        downloadButton.isEnabled = lastRunId > 0 && buildCompleted
        lastApk = File(cacheDir, "zip2apk-output.apk").takeIf { it.exists() }
        installButton.isEnabled = lastApk != null
    }

    private fun initialHelp() = """
ZIP2APK 0.3.0

工作流程：选择 ZIP → 配置 GitHub → 手机上传 → 云端识别/构建 → 下载 APK → 系统安装。

当前转换能力：
• ZIP 内已有 APK：提取已有安装包
• 静态 HTML/CSS/JS：云端包装成独立 WebView APK
• Android/Gradle 项目：尝试云端 Gradle 构建
• Python：识别并提示移植要求
• Windows EXE/DLL：识别，但不能直接转换

安全提示：Android/Gradle 工程构建会执行项目自带构建脚本，只上传可信项目。其他未知 ZIP 不会被直接运行。
首次使用请点击“配置 GitHub 云端编译”，按随附 README 配置仓库和 Token。
""".trimIndent()

    private fun makeButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 7 }
    }

    private fun chooseZip() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        startActivityForResult(intent, pickCode)
    }

    @Deprecated("Compatibility with older Android versions")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == pickCode && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            selectedZip = uri
            selectedZipName = displayName(uri)
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            analyzeSelectedZip(uri)
        }
    }

    private fun displayName(uri: Uri): String {
        var name = "input.zip"
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
        }
        return name
    }

    private fun analyzeSelectedZip(uri: Uri) {
        setBusy(true, "正在读取 ZIP 文件目录……")
        Thread {
            var count = 0
            var hasHtml = false
            var hasGradle = false
            var hasApk = false
            var hasPython = false
            var hasWindows = false
            var error: String? = null
            try {
                contentResolver.openInputStream(uri).use { raw ->
                    requireNotNull(raw) { "无法读取文件" }
                    ZipInputStream(BufferedInputStream(raw)).use { zip ->
                        var entry = zip.nextEntry
                        var expanded = 0L
                        val buffer = ByteArray(8192)
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                count++
                                val n = entry.name.lowercase(Locale.ROOT)
                                if (n.endsWith(".html") || n.endsWith(".htm")) hasHtml = true
                                if (n.endsWith("settings.gradle") || n.endsWith("settings.gradle.kts") || n.endsWith("build.gradle") || n.endsWith("build.gradle.kts")) hasGradle = true
                                if (n.endsWith(".apk")) hasApk = true
                                if (n.endsWith(".py") || n.endsWith("requirements.txt") || n.endsWith("pyproject.toml")) hasPython = true
                                if (n.endsWith(".exe") || n.endsWith(".dll") || n.endsWith(".msi")) hasWindows = true
                            }
                            if (count > 20000) throw Exception("文件数量超过 20,000，已停止分析")
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                expanded += n
                                if (expanded > 200L * 1024L * 1024L) throw Exception("压缩包展开内容超过 200 MB，已停止本地分析")
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
            } catch (e: Exception) { error = e.message ?: "读取失败" }
            val description = if (error != null) {
                "已选择：$selectedZipName\n\n本地分析失败：$error\n请确认文件是有效、未加密的 ZIP。"
            } else {
                val types = mutableListOf<String>()
                if (hasApk) types.add("已包含 APK")
                if (hasGradle) types.add("Android / Gradle")
                if (hasHtml) types.add("HTML 网页")
                if (hasPython) types.add("Python")
                if (hasWindows) types.add("Windows 程序")
                if (types.isEmpty()) types.add("未知或混合项目")
                "已选择：$selectedZipName\n文件数：$count\n初步识别：${types.joinToString("、")}\n\n下一步：点击“上传并开始云端转换”。云端会再次检查文件结构并执行适用的构建流程。"
            }
            runOnUiThread { status.text = description; setBusy(false) }
        }.start()
    }

    private fun hasConfig() = prefs.getString("owner", "").orEmpty().isNotBlank() &&
        prefs.getString("repo", "").orEmpty().isNotBlank() && prefs.getString("token", "").orEmpty().isNotBlank()

    private fun showSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 12, 28, 4) }
        fun field(hintText: String, value: String, password: Boolean = false): EditText {
            val e = EditText(this).apply {
                hint = hintText; setSingleLine(true); setText(value)
                if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            box.addView(e); return e
        }
        val owner = field("GitHub 用户名或组织", prefs.getString("owner", "") ?: "")
        val repo = field("仓库名称，例如 ZIP2APK", prefs.getString("repo", "") ?: "")
        val branch = field("分支名称，例如 main", prefs.getString("branch", "main") ?: "main")
        val token = field("GitHub Fine-grained Personal Access Token", prefs.getString("token", "") ?: "", true)
        box.addView(TextView(this).apply {
            text = "Token 保存在应用私有数据中。建议只授予此仓库 Contents: Read and write、Actions: Read and write 权限。不要把 Token 发给任何人。"
            textSize = 12f; setTextColor(0xFF667085.toInt()); setPadding(0, 8, 0, 0)
        })
        AlertDialog.Builder(this).setTitle("配置云端编译").setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putString("owner", owner.text.toString().trim())
                    .putString("repo", repo.text.toString().trim())
                    .putString("branch", branch.text.toString().trim().ifBlank { "main" })
                    .putString("token", token.text.toString().trim()).apply()
                submitButton.isEnabled = hasConfig(); refreshButton.isEnabled = hasConfig()
                status.text = if (hasConfig()) "GitHub 配置已保存。现在可以选择 ZIP 并提交云端转换。" else "配置不完整，请填写用户名、仓库、分支和 Token。"
            }.show()
    }

    private fun submitToCloud() {
        val uri = selectedZip
        if (uri == null) { status.text = "请先选择 ZIP 压缩包。"; return }
        if (!hasConfig()) { showSettings(); return }
        if (!working.compareAndSet(false, true)) return
        setBusy(true, "正在读取压缩包并准备上传……")
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "无法打开所选文件" }
                    val out = ByteArrayOutputStream(); val buffer = ByteArray(64 * 1024); var total = 0L
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total += n
                        if (total > maxUploadBytes) throw Exception("当前手机直传上限为 20 MB。更大的 ZIP 需要对象存储分片上传。")
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                val owner = prefs.getString("owner", "")!!
                val repo = prefs.getString("repo", "")!!
                val branch = prefs.getString("branch", "main")!!
                val safeName = (System.currentTimeMillis().toString() + "_" + selectedZipName)
                    .replace(Regex("[^A-Za-z0-9._-]"), "_").take(90).ifBlank { "input.zip" }
                var releaseId = 0L
                try {
                    val release = api("POST", "/repos/$owner/$repo/releases", JSONObject()
                        .put("tag_name", "zip2apk-${System.currentTimeMillis()}")
                        .put("name", "ZIP2APK temporary upload")
                        .put("target_commitish", branch)
                        .put("draft", true)
                        .put("prerelease", true))
                    releaseId = release.getLong("id")
                    runOnUiThread { status.text = "已创建临时上传空间，正在上传 ZIP……" }
                    val asset = uploadReleaseAsset(release, safeName, bytes)
                    val assetId = asset.getLong("id")
                    runOnUiThread { status.text = "ZIP 已安全上传为临时附件，正在触发云端工作流……" }
                    val dispatch = JSONObject().put("ref", branch).put("inputs", JSONObject()
                        .put("release_id", releaseId.toString())
                        .put("asset_id", assetId.toString()))
                    val dispatchResult = api("POST", "/repos/$owner/$repo/actions/workflows/zip2apk.yml/dispatches", dispatch)
                    dispatchMillis = System.currentTimeMillis()
                    lastRunId = dispatchResult.optLong("workflow_run_id", 0L)
                    buildCompleted = false
                    prefs.edit().putLong("dispatch_millis", dispatchMillis).putLong("last_run_id", lastRunId).putBoolean("build_completed", false).apply()
                    runOnUiThread { status.text = "已成功提交云端转换任务。\n输入文件：$safeName\n仓库：$owner/$repo\n分支：$branch\n\n请点击“刷新云端构建状态”。临时附件会在任务结束后自动清理。"; downloadButton.isEnabled = false }
                } catch (e: Exception) {
                    if (releaseId > 0) try { api("DELETE", "/repos/$owner/$repo/releases/$releaseId", null) } catch (_: Exception) {}
                    throw e
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "提交失败：${e.message}\n\n请检查网络、仓库名、Token 权限、工作流是否已在默认分支。" }
            } finally { working.set(false); runOnUiThread { setBusy(false) } }
        }.start()
    }

    private fun refreshStatus() {
        if (!hasConfig()) { showSettings(); return }
        if (!working.compareAndSet(false, true)) return
        setBusy(true, "正在查询 GitHub Actions……")
        Thread {
            try {
                val owner = prefs.getString("owner", "")!!; val repo = prefs.getString("repo", "")!!
                var runId = lastRunId; var runJson: JSONObject? = null
                if (runId > 0) runJson = api("GET", "/repos/$owner/$repo/actions/runs/$runId", null)
                else {
                    val runs = api("GET", "/repos/$owner/$repo/actions/workflows/zip2apk.yml/runs?event=workflow_dispatch&per_page=10", null)
                    val arr = runs.optJSONArray("workflow_runs") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val candidate = arr.getJSONObject(i)
                        if (parseIso(candidate.optString("created_at")) >= dispatchMillis - 120000 && dispatchMillis > 0) {
                            runJson = candidate; runId = candidate.optLong("id"); break
                        }
                    }
                }
                if (runJson == null || runId == 0L) runOnUiThread { status.text = "暂时还没有查到本次构建记录。\n请等待工作流启动后再次刷新，或检查 Actions 是否启用。" }
                else {
                    lastRunId = runId
                    val state = runJson.optString("status"); val conclusion = runJson.optString("conclusion")
                    buildCompleted = state == "completed"
                    prefs.edit().putLong("last_run_id", runId).putBoolean("build_completed", buildCompleted).apply()
                    val message = when {
                        state != "completed" -> "云端构建进行中\n状态：$state\n运行编号：$runId\n\n稍后再次刷新。"
                        conclusion == "success" -> "云端工作流执行成功。\n运行编号：$runId\n\n点击“下载转换结果”获取 APK 或诊断报告。"
                        else -> "云端构建未成功。\n状态：$state\n结果：$conclusion\n运行编号：$runId\n\n可在 GitHub Actions 中查看详细日志。"
                    }
                    runOnUiThread { status.text = message; downloadButton.isEnabled = state == "completed" }
                }
            } catch (e: Exception) { runOnUiThread { status.text = "查询失败：${e.message}" } }
            finally { working.set(false); runOnUiThread { setBusy(false) } }
        }.start()
    }

    private fun downloadResult() {
        if (lastRunId <= 0L) { status.text = "还没有可下载的构建记录，请先刷新状态。"; return }
        if (!working.compareAndSet(false, true)) return
        setBusy(true, "正在查找云端构建产物……")
        Thread {
            try {
                val owner = prefs.getString("owner", "")!!; val repo = prefs.getString("repo", "")!!
                val data = api("GET", "/repos/$owner/$repo/actions/runs/$lastRunId/artifacts", null)
                val artifacts = data.optJSONArray("artifacts") ?: JSONArray(); var downloadUrl: String? = null
                for (i in 0 until artifacts.length()) {
                    val a = artifacts.getJSONObject(i)
                    if (a.optString("name") == "zip2apk-output" && !a.optBoolean("expired")) { downloadUrl = a.optString("archive_download_url"); break }
                }
                if (downloadUrl == null) throw Exception("找不到 zip2apk-output 产物。请查看 Actions 日志。")
                val apk = fetchApkFromArtifact(downloadUrl!!); lastApk = apk
                runOnUiThread { installButton.isEnabled = true; status.text = "结果已下载：${apk.name}\n文件大小：${apk.length() / 1024} KB\n\n点击“安装生成的 APK”继续。" }
            } catch (e: Exception) { runOnUiThread { status.text = "下载失败：${e.message}" } }
            finally { working.set(false); runOnUiThread { setBusy(false) } }
        }.start()
    }

    private fun fetchApkFromArtifact(archiveUrl: String): File {
        val token = prefs.getString("token", "")!!
        val first = URL(archiveUrl).openConnection() as HttpURLConnection
        first.instanceFollowRedirects = false
        first.setRequestProperty("Authorization", "Bearer $token")
        first.setRequestProperty("Accept", "application/vnd.github+json")
        first.setRequestProperty("User-Agent", "ZIP2APK-Android")
        first.connectTimeout = 20000; first.readTimeout = 60000
        val code = first.responseCode
        val stream: InputStream = if (code in 300..399) {
            val location = first.getHeaderField("Location") ?: throw Exception("GitHub 未返回下载地址")
            first.disconnect()
            (URL(location).openConnection() as HttpURLConnection).apply { connectTimeout = 20000; readTimeout = 60000 }.inputStream
        } else if (code in 200..299) first.inputStream else {
            val msg = first.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
            first.disconnect(); throw Exception(msg)
        }
        val apkFile = File(cacheDir, "zip2apk-output.apk"); var reportText: String? = null
        ZipInputStream(BufferedInputStream(stream)).use { zip ->
            var entry = zip.nextEntry; var found = false
            while (entry != null) {
                if (!entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".apk")) {
                    apkFile.outputStream().use { out -> zip.copyTo(out) }; found = true
                } else if (!entry.isDirectory && entry.name.endsWith(".txt", true)) {
                    val out = ByteArrayOutputStream(); zip.copyTo(out); reportText = out.toString("UTF-8")
                }
                zip.closeEntry(); entry = zip.nextEntry
            }
            if (!found) throw Exception("云端产物中没有 APK。\n${reportText ?: "请在 GitHub Actions 查看 report.txt 或构建日志。"}")
        }
        if (!apkFile.exists() || apkFile.length() == 0L) throw Exception("下载到的 APK 文件为空")
        return apkFile
    }

    private fun uploadReleaseAsset(release: JSONObject, assetName: String, bytes: ByteArray): JSONObject {
        val owner = prefs.getString("owner", "")!!
        val repo = prefs.getString("repo", "")!!
        val releaseId = release.getLong("id")
        val template = release.optString("upload_url")
        if (template.isBlank()) throw Exception("GitHub 未返回 Release 上传地址")
        val base = template.substringBefore("{")
        val url = URL(base + "?name=" + URLEncoder.encode(assetName, "UTF-8").replace("+", "%20"))
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 30000
        c.readTimeout = 120000
        c.doOutput = true
        c.setFixedLengthStreamingMode(bytes.size)
        c.setRequestProperty("Authorization", "Bearer ${prefs.getString("token", "")!!}")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        c.setRequestProperty("User-Agent", "ZIP2APK-Android")
        c.setRequestProperty("Content-Type", "application/zip")
        c.outputStream.use { it.write(bytes) }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        c.disconnect()
        if (code !in 200..299) throw Exception("Release 附件上传失败（HTTP $code）：$body")
        return JSONObject(body)
    }

    private fun installApk() {
        val apk = lastApk ?: File(cacheDir, "zip2apk-output.apk")
        if (!apk.exists()) { status.text = "尚未下载 APK，请先完成云端构建并下载结果。"; return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            status.text = "请在系统设置中允许 ZIP2APK 安装应用，然后返回再次点击安装。"; return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.provider", apk)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { status.text = "无法启动系统安装器：${e.message}" }
    }

    private fun setBusy(busy: Boolean, message: String? = null) {
        if (message != null) status.text = message
        chooseButton.isEnabled = !busy; configureButton.isEnabled = !busy
        submitButton.isEnabled = !busy && hasConfig(); refreshButton.isEnabled = !busy && hasConfig()
        downloadButton.isEnabled = !busy && lastRunId > 0 && buildCompleted
        installButton.isEnabled = !busy && (lastApk?.exists() == true)
    }

    private fun parseIso(value: String): Long = try {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US); f.timeZone = TimeZone.getTimeZone("UTC")
        f.parse(value)?.time ?: 0L
    } catch (_: Exception) { 0L }

    private fun api(method: String, path: String, body: JSONObject?): JSONObject {
        val token = prefs.getString("token", "")!!
        val c = URL("https://api.github.com$path").openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 20000; c.readTimeout = 60000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        c.setRequestProperty("User-Agent", "ZIP2APK-Android")
        if (body != null) {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty(); c.disconnect()
        if (code !in 200..299) {
            val message = try { JSONObject(text).optString("message", text) } catch (_: Exception) { text }
            throw Exception("GitHub API HTTP $code：$message")
        }
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }
}
