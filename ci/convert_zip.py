#!/usr/bin/env python3
import os, stat, shutil, subprocess, sys, zipfile
from pathlib import Path, PurePosixPath

WORK = Path("work/input").resolve()
DIST = Path("dist").resolve()
MAX_FILES = 20000
MAX_TOTAL = 500 * 1024 * 1024

def report(message):
    DIST.mkdir(parents=True, exist_ok=True)
    (DIST / "report.txt").write_text(message.strip() + "\n", encoding="utf-8")
    print(message, flush=True)

def safe_extract(archive):
    WORK.mkdir(parents=True, exist_ok=True)
    total = count = 0
    actual_total = 0
    with zipfile.ZipFile(archive) as zf:
        for info in zf.infolist():
            name = info.filename.replace("\\", "/")
            p = PurePosixPath(name)
            if p.is_absolute() or any(part in ("..", "") for part in p.parts):
                raise ValueError(f"Unsafe archive path rejected: {name}")
            mode = (info.external_attr >> 16) & 0o170000
            if mode == stat.S_IFLNK or info.is_dir():
                continue
            count += 1
            total += info.file_size
            if count > MAX_FILES:
                raise ValueError("Archive contains more than 20,000 files")
            if total > MAX_TOTAL:
                raise ValueError("Expanded archive exceeds 500 MB")
            dest = (WORK / Path(*p.parts)).resolve()
            if WORK not in dest.parents:
                raise ValueError(f"Path escaped extraction folder: {name}")
            dest.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(info) as src, dest.open("wb") as out:
                while True:
                    chunk = src.read(1024 * 1024)
                    if not chunk:
                        break
                    actual_total += len(chunk)
                    if actual_total > MAX_TOTAL:
                        raise ValueError("Actual expanded data exceeds 500 MB")
                    out.write(chunk)
    return count, total

def find_files(suffix):
    return [p for p in WORK.rglob("*") if p.is_file() and p.name.lower().endswith(suffix)]

def run_gradle(project):
    wrapper = project / "gradlew"
    if wrapper.exists():
        wrapper.chmod(wrapper.stat().st_mode | stat.S_IXUSR)
        cmd = ["./gradlew", "--no-daemon", "assembleDebug"]
    else:
        cmd = ["gradle", "--no-daemon", "assembleDebug"]
    print("Running:", " ".join(cmd), "in", project, flush=True)
    subprocess.run(cmd, cwd=project, check=True, timeout=1800)

def copy_built_apk(project, description):
    found = list(project.rglob("build/outputs/apk/**/*.apk"))
    if not found:
        raise RuntimeError("Gradle completed but no APK was found under build/outputs/apk")
    found.sort(key=lambda p: ("debug" not in p.name.lower(), len(str(p))))
    DIST.mkdir(parents=True, exist_ok=True)
    shutil.copy2(found[0], DIST / "app.apk")
    report(f"SUCCESS\nType: {description}\nAPK: app.apk\nSource build output: {found[0]}")

def locate_android_project():
    candidates = []
    for p in WORK.rglob("*"):
        if p.is_file() and p.name.lower() in ("settings.gradle", "settings.gradle.kts"):
            candidates.append(p.parent)
    if not candidates:
        for p in WORK.rglob("build.gradle"):
            if (p.parent / "app").is_dir(): candidates.append(p.parent)
    return sorted(candidates, key=lambda x: len(x.parts))[0] if candidates else None

def build_html(index):
    project = Path("work/generated-webapp")
    assets = project / "app/src/main/assets/site"
    assets.mkdir(parents=True, exist_ok=True)
    for p in index.parent.rglob("*"):
        if p.is_file():
            target = assets / p.relative_to(index.parent)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(p, target)
    (project / "settings.gradle").write_text("""pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "ZIP2APKGeneratedWebApp"
include(":app")
""", encoding="utf-8")
    (project / "build.gradle").write_text("""plugins {
    id 'com.android.application' version '8.7.3' apply false
    id 'org.jetbrains.kotlin.android' version '2.0.21' apply false
}
""", encoding="utf-8")
    (project / "gradle.properties").write_text("android.useAndroidX=true\norg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8\n", encoding="utf-8")
    (project / "app/build.gradle").write_text("""plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
}
android {
    namespace 'com.zip2apk.generated'
    compileSdk 35
    defaultConfig {
        applicationId 'com.zip2apk.generated'
        minSdk 23
        targetSdk 35
        versionCode 1
        versionName '1.0'
    }
}
""", encoding="utf-8")
    manifest = project / "app/src/main/AndroidManifest.xml"
    manifest.parent.mkdir(parents=True, exist_ok=True)
    manifest.write_text("""<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.INTERNET"/>
    <application android:theme="@android:style/Theme.Material.Light.NoActionBar" android:label="ZIP2APK Web App">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
        </activity>
    </application>
</manifest>
""", encoding="utf-8")
    activity = project / "app/src/main/java/com/zip2apk/generated/MainActivity.kt"
    activity.parent.mkdir(parents=True, exist_ok=True)
    activity.write_text("""package com.zip2apk.generated
import android.app.Activity
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.loadUrl(\"file:///android_asset/site/index.html\")
        setContentView(web)
    }
}
""", encoding="utf-8")
    run_gradle(project)
    copy_built_apk(project, "HTML/CSS/JS static site packaged into WebView APK")

def main():
    if len(sys.argv) != 2: raise SystemExit("Usage: convert_zip.py <zip path>")
    archive = Path(sys.argv[1])
    if not archive.exists(): report(f"Input ZIP not found: {archive}"); return
    try:
        count, total = safe_extract(archive)
        print(f"Extracted {count} files ({total} bytes)", flush=True)
        apks = find_files(".apk")
        if apks:
            DIST.mkdir(parents=True, exist_ok=True); shutil.copy2(apks[0], DIST / "app.apk")
            report(f"SUCCESS\nType: ZIP already contained an APK\nAPK: app.apk\nSource: {apks[0]}"); return
        android_project = locate_android_project()
        if android_project:
            run_gradle(android_project); copy_built_apk(android_project, "Android/Gradle project"); return
        html = [p for p in WORK.rglob("*") if p.is_file() and p.name.lower() == "index.html"]
        if html:
            build_html(sorted(html, key=lambda p: len(p.parts))[0]); return
        if find_files(".py"):
            report("NOT CONVERTED\nDetected: Python project\nReason: Python code and native dependencies must be ported or packaged with an Android-compatible runtime; this pipeline does not pretend to convert it.")
        elif find_files(".exe") or find_files(".dll") or find_files(".msi"):
            report("NOT CONVERTED\nDetected: Windows executable/library\nReason: Windows PE binaries cannot be directly converted into Android APKs. Source code porting or an Android version is required.")
        else:
            report("NOT CONVERTED\nDetected: unknown or unsupported project\nReason: No existing APK, Gradle Android project, or index.html was found.")
    except Exception as exc:
        report(f"BUILD FAILED\n{type(exc).__name__}: {exc}"); raise

if __name__ == "__main__": main()
