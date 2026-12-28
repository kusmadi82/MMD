#!/usr/bin/env python3
"""Build manual APK MayaMadi Downloader (MMD) 1.24 (offline, NewPipeExtractor). Tanpa Gradle.
Pakai: python3 build-v23.py
"""
import glob
import os
import shutil
import subprocess
import sys

HOME = os.path.expanduser("~")
ROOT = os.path.dirname(os.path.abspath(__file__))
SDK = os.path.join(HOME, "Android/Sdk")
BT = os.path.join(SDK, "build-tools/34.0.0")
ANDROID_JAR = os.path.join(SDK, "platforms/android-34/android.jar")
JAVAC = os.path.join(HOME, ".local/jdk17/bin/javac")
KEYSTORE = os.path.join(HOME, ".android/debug.keystore")
LIBS = os.path.join(os.path.dirname(ROOT), "libs")
BUILD = os.path.join(ROOT, "build")

JARS = sorted(glob.glob(os.path.join(LIBS, "*.jar")))
print("LIBS:", [os.path.basename(j) for j in JARS])
assert len(JARS) >= 7, "jar dependency tidak lengkap"

for d in ["gen", "classes", "dex"]:
    shutil.rmtree(os.path.join(BUILD, d), ignore_errors=True)
    os.makedirs(os.path.join(BUILD, d), exist_ok=True)
for f in ["compiled.zip", "app-unsigned.apk"]:
    p = os.path.join(BUILD, f)
    if os.path.exists(p):
        os.remove(p)


def run(cmd, cwd=None):
    print("+ " + " ".join(cmd), flush=True)
    env = dict(os.environ)
    env["PATH"] = os.path.join(HOME, ".local/jdk17/bin") + ":" + env.get("PATH", "")
    env["JAVA_HOME"] = os.path.join(HOME, ".local/jdk17")
    r = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, env=env)
    if r.stdout:
        print(r.stdout[-2000:])
    if r.stderr:
        print(r.stderr[-2000:])
    if r.returncode != 0:
        print("FAILED:", cmd[0], "exit", r.returncode)
        sys.exit(1)


run([os.path.join(BT, "aapt2"), "compile", "--dir", os.path.join(ROOT, "res"),
     "-o", os.path.join(BUILD, "compiled.zip")])
run([os.path.join(BT, "aapt2"), "link", "-o", os.path.join(BUILD, "app-unsigned.apk"),
     "--manifest", os.path.join(ROOT, "AndroidManifest.xml"),
     "-I", ANDROID_JAR,
     "--java", os.path.join(BUILD, "gen"),
     "--min-sdk-version", "24", "--target-sdk-version", "34",
     "--version-code", "24", "--version-name", "1.24",
     os.path.join(BUILD, "compiled.zip")])

r_java = glob.glob(os.path.join(BUILD, "gen/com/maya/ytdl/*.java"))
print("R.java files:", r_java)
cp = ANDROID_JAR + ":" + ":".join(JARS)
run([JAVAC, "--release", "17", "-encoding", "UTF-8",
     "-classpath", cp,
     "-d", os.path.join(BUILD, "classes"),
     os.path.join(ROOT, "src/com/maya/ytdl/MainActivity.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/DownloadService.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/DownloadState.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/StreamPicker.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/AndroidClient.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/ParallelDownloader.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/Mp4Muxer.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/SourceResolver.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/HlsDownloader.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/ResumableDownloader.java"),
     os.path.join(ROOT, "src/com/maya/ytdl/SubtitleDownloader.java")] + r_java)

classes = sorted(glob.glob(os.path.join(BUILD, "classes/com/maya/ytdl/*.class")))
print("class files:", [os.path.basename(c) for c in classes])
run([os.path.join(BT, "d8"), "--lib", ANDROID_JAR,
     "--output", os.path.join(BUILD, "dex")] + classes + JARS)

apk_unsigned = os.path.join(BUILD, "app-unsigned.apk")
dexes = sorted(glob.glob(os.path.join(BUILD, "dex/*.dex")))
print("dex files:", [os.path.basename(d) for d in dexes])
for dex in dexes:
    run(["zip", "-j", apk_unsigned, dex])

apk = os.path.join(os.path.dirname(ROOT), "MMD-Android-v1.24.apk")
run([os.path.join(BT, "zipalign"), "-f", "4", apk_unsigned, apk])
run([os.path.join(BT, "apksigner"), "sign",
     "--ks", KEYSTORE, "--ks-pass", "pass:android",
     "--key-pass", "pass:android", apk])
run([os.path.join(BT, "apksigner"), "verify", "--verbose", apk])
print("APK OK:", apk, os.path.getsize(apk), "bytes")
