#!/usr/bin/env python3
"""Build the KiraFan offline APK.

Steps:
  1. Decode the original 3.7.0 APK (local/original.apk) with apktool.
  2. Rename the package to com.sparkle.kirarafantasia.offline and add a
     launcher SetupActivity (the Unity activity loses its launcher filter).
  3. Embed key.d, o.d and the S3 asset manifest into assets/offline/.
  4. Compile SetupActivity.java with javac + d8 into classes2.dex.
  5. Rebuild, add classes2.dex, zipalign and sign with the persistent keystore.

Requirements: JDK (java, javac, keytool), Android SDK (build-tools 34+,
platform android-33/34+), Python 3.
"""

import glob
import os
import re
import shutil
import subprocess
import sys
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# Local-only inputs live under local/ (ignored by git).
LOCAL_DIR = os.path.join(ROOT, "local")
ORIG_APK_NAME = "original.apk"
ORIG_APK = os.path.join(LOCAL_DIR, ORIG_APK_NAME)
KEY_D = os.path.join(LOCAL_DIR, "key.d")
O_D = os.path.join(LOCAL_DIR, "o.d")
SRC_DIR = os.path.join(ROOT, "app", "src")
MANIFEST_TSV = os.path.join(ROOT, "assets", "offline_assets.tsv")

APKTOOL_VERSION = "3.0.3"
APKTOOL_URL = (
    "https://github.com/iBotPeaches/Apktool/releases/download/v%s/apktool_%s.jar"
    % (APKTOOL_VERSION, APKTOOL_VERSION)
)
TOOLS_DIR = os.path.join(ROOT, "tools")
APKTOOL_JAR = os.path.join(TOOLS_DIR, "apktool.jar")

KEYSTORE = os.path.join(LOCAL_DIR, "keystore", "offline.p12")
KS_PASS = "kirafan-offline"
KS_ALIAS = "kirafan-offline"

OLD_PKG = "com.aniplex.kirarafantasia"
NEW_PKG = "com.sparkle.kirarafantasia.offline"
SETUP_ACTIVITY = NEW_PKG + ".SetupActivity"
SETUP_ALIAS = NEW_PKG + ".SetupLauncher"
GAME_ALIAS = NEW_PKG + ".GameLauncher"
GAME_AFFINITY = NEW_PKG + ".game"
UNITY_ACTIVITY = "com.google.firebase.MessagingUnityPlayerActivity"

BUILD_DIR = os.path.join(ROOT, "build")
DIST_DIR = os.path.join(ROOT, "dist")
OUT_APK = os.path.join(DIST_DIR, "kirafan-offline-3.7.0.apk")


def run(cmd, cwd=None, capture=False):
    print("> " + " ".join(str(c) for c in cmd))
    res = subprocess.run(cmd, cwd=cwd, text=True, capture_output=capture)
    if res.returncode != 0:
        if capture:
            if res.stdout:
                print(res.stdout)
            if res.stderr:
                print(res.stderr)
        raise SystemExit("command failed (%d): %s" % (res.returncode, cmd[0]))
    return res


def find_sdk():
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(env)
        if sdk and os.path.isdir(sdk):
            return sdk
    local = os.environ.get("LOCALAPPDATA")
    if local:
        cand = os.path.join(local, "Android", "Sdk")
        if os.path.isdir(cand):
            return cand
    cand = os.path.expanduser("~/Android/Sdk")
    if os.path.isdir(cand):
        return cand
    raise SystemExit("Android SDK not found (set ANDROID_HOME)")


def version_key(name):
    parts = []
    for p in name.split("."):
        try:
            parts.append(int(p))
        except ValueError:
            parts.append(0)
    return tuple(parts)


def pick_build_tools(sdk):
    root = os.path.join(sdk, "build-tools")
    if not os.path.isdir(root):
        raise SystemExit("build-tools not found in SDK")
    dirs = [d for d in os.listdir(root) if os.path.isdir(os.path.join(root, d))]
    dirs.sort(key=version_key, reverse=True)
    for d in dirs:
        p = os.path.join(root, d)
        if (
            os.path.isfile(os.path.join(p, "lib", "d8.jar"))
            and os.path.isfile(os.path.join(p, "lib", "apksigner.jar"))
        ):
            return p
    raise SystemExit("build-tools with d8.jar and apksigner.jar not found")


def pick_android_jar(sdk):
    root = os.path.join(sdk, "platforms")
    dirs = []
    if os.path.isdir(root):
        for d in os.listdir(root):
            if d.startswith("android-") and os.path.isfile(os.path.join(root, d, "android.jar")):
                dirs.append(d)
    if not dirs:
        raise SystemExit("android.jar not found in SDK platforms")
    for pref in ("android-34", "android-33"):
        if pref in dirs:
            return os.path.join(root, pref, "android.jar")
    dirs.sort(key=lambda d: int(d.split("-")[1]) if d.split("-")[1].isdigit() else 0)
    return os.path.join(root, dirs[-1], "android.jar")


def find_java_tool(name):
    exe = name + (".exe" if os.name == "nt" else "")
    candidates = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(os.path.join(java_home, "bin", exe))
    which = shutil.which(name)
    if which:
        candidates.append(which)
        candidates.append(os.path.join(os.path.dirname(os.path.realpath(which)), exe))
    if os.name == "nt":
        bases = [
            r"C:\Program Files\Java",
            r"C:\Program Files\Eclipse Adoptium",
            r"C:\Program Files\Microsoft",
            r"C:\Program Files\Android\Android Studio\jbr",
        ]
        for base in bases:
            if os.path.isdir(base):
                entries = sorted(os.listdir(base), reverse=True)
                if os.path.isfile(os.path.join(base, "bin", exe)):
                    candidates.append(os.path.join(base, "bin", exe))
                for entry in entries:
                    candidates.append(os.path.join(base, entry, "bin", exe))
    if name == "java" and not any(os.path.isfile(c) for c in candidates):
        javac = find_java_tool("javac")
        candidates.append(os.path.join(os.path.dirname(javac), exe))
    for c in candidates:
        if c and os.path.isfile(c):
            return c
    raise SystemExit("cannot find Java tool: " + name)


def ensure_apktool():
    if os.path.isfile(APKTOOL_JAR):
        return
    os.makedirs(TOOLS_DIR, exist_ok=True)
    print("Downloading apktool %s ..." % APKTOOL_VERSION)
    req = urllib.request.Request(APKTOOL_URL, headers={"User-Agent": "curl/8.0"})
    part = APKTOOL_JAR + ".part"
    with urllib.request.urlopen(req, timeout=180) as resp, open(part, "wb") as f:
        shutil.copyfileobj(resp, f)
    os.replace(part, APKTOOL_JAR)


def ensure_manifest():
    if os.path.isfile(MANIFEST_TSV):
        return
    print("Asset manifest missing; fetching from S3 ...")
    run([sys.executable, os.path.join(ROOT, "scripts", "fetch_asset_manifest.py")])


def ensure_keystore(keytool):
    if os.path.isfile(KEYSTORE):
        return
    os.makedirs(os.path.dirname(KEYSTORE), exist_ok=True)
    run([
        keytool, "-genkeypair",
        "-keystore", KEYSTORE,
        "-storetype", "PKCS12",
        "-alias", KS_ALIAS,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10000",
        "-storepass", KS_PASS,
        "-keypass", KS_PASS,
        "-dname", "CN=KiraFan Offline, OU=, O=, L=, ST=, C=JP",
    ])


def patch_manifest(path):
    with open(path, "r", encoding="utf-8") as f:
        text = f.read()

    if OLD_PKG not in text:
        raise SystemExit("package name not found in manifest")
    text = text.replace(OLD_PKG, NEW_PKG)

    launcher_pattern = re.compile(
        r"\s*<intent-filter>\s*"
        r"<action android:name=\"android\.intent\.action\.MAIN\"/>\s*"
        r"<category android:name=\"android\.intent\.category\.LAUNCHER\"/>\s*"
        r"<category android:name=\"android\.intent\.category\.LEANBACK_LAUNCHER\"/>\s*"
        r"</intent-filter>"
    )
    m = launcher_pattern.search(text)
    if not m:
        raise SystemExit("Unity launcher intent-filter not found in manifest")
    text = text[:m.start()] + text[m.end():]

    # SetupActivity has no launcher filter now; the launcher is provided by
    # two activity-aliases. SetupLauncher is enabled first. When all assets
    # are ready, SetupActivity enables GameLauncher (the Unity activity) and
    # disables SetupLauncher, so later launches go straight to Unity exactly
    # like the original app.
    setup_activity = (
        "\n        <activity"
        " android:configChanges=\"keyboardHidden|orientation|screenLayout|screenSize\""
        " android:exported=\"true\""
        " android:label=\"@string/app_name\""
        " android:launchMode=\"singleTask\""
        " android:name=\"" + SETUP_ACTIVITY + "\""
        " android:screenOrientation=\"portrait\""
        " android:theme=\"@android:style/Theme.DeviceDefault.Light.NoActionBar\"/>"
    )
    app_match = re.search(r"<application\b[^>]*>", text)
    if not app_match:
        raise SystemExit("<application> not found in manifest")
    pos = app_match.end()
    text = text[:pos] + setup_activity + text[pos:]

    unity_idx = text.find("android:name=\"" + UNITY_ACTIVITY + "\"")
    if unity_idx < 0:
        raise SystemExit("Unity activity not found in manifest")
    # Run Unity in its own process so its long native init does not block the
    # setup activity's main thread (which would trigger an ANR while the
    # setup screen closes). Give it its own task affinity so that launching
    # Unity from the setup task always creates a separate task; a task based
    # on the SetupLauncher alias is closed by the system when that alias is
    # disabled after the switch.
    unity_tag_end = text.find(">", unity_idx)
    unity_start = text.rfind("<activity", 0, unity_idx)
    if unity_start < 0 or unity_tag_end < 0:
        raise SystemExit("Unity activity tag not found in manifest")
    text = (text[:unity_tag_end]
            + " android:process=\":game\""
            + " android:taskAffinity=\"" + GAME_AFFINITY + "\""
            + text[unity_tag_end:])
    unity_end = text.find("</activity>", unity_idx)
    if unity_end < 0:
        raise SystemExit("Unity activity end not found in manifest")
    insert_at = unity_end + len("</activity>")

    def launcher_alias(name, target, enabled):
        return (
            "\n        <activity-alias"
            " android:name=\"" + name + "\""
            " android:targetActivity=\"" + target + "\""
            " android:exported=\"true\""
            " android:enabled=\"" + ("true" if enabled else "false") + "\""
            " android:label=\"@string/app_name\">\n"
            "            <intent-filter>\n"
            "                <action android:name=\"android.intent.action.MAIN\"/>\n"
            "                <category android:name=\"android.intent.category.LAUNCHER\"/>\n"
            "                <category android:name=\"android.intent.category.LEANBACK_LAUNCHER\"/>\n"
            "            </intent-filter>\n"
            "        </activity-alias>"
        )

    aliases = (
        launcher_alias(SETUP_ALIAS, SETUP_ACTIVITY, True)
        + launcher_alias(GAME_ALIAS, UNITY_ACTIVITY, False)
    )
    text = text[:insert_at] + aliases + text[insert_at:]

    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def add_classes2_dex(apk_in, apk_out, dex_file):
    with zipfile.ZipFile(apk_in, "r") as zin, zipfile.ZipFile(apk_out, "w") as zout:
        for item in zin.infolist():
            name = item.filename
            if name == "classes2.dex":
                continue
            upper = name.upper()
            if upper.startswith("META-INF/") and upper.endswith((".RSA", ".DSA", ".EC", ".SF", ".MF")):
                continue
            data = zin.read(name)
            info = zipfile.ZipInfo(name, date_time=item.date_time)
            info.compress_type = item.compress_type
            info.external_attr = item.external_attr
            zout.writestr(info, data)
        zout.write(dex_file, "classes2.dex", compress_type=zipfile.ZIP_DEFLATED)


def main():
    for path, label in (
        (ORIG_APK, "original APK"),
        (KEY_D, "key.d"),
        (O_D, "o.d"),
    ):
        if not os.path.isfile(path):
            raise SystemExit("missing %s: %s" % (label, path))

    sdk = find_sdk()
    build_tools = pick_build_tools(sdk)
    android_jar = pick_android_jar(sdk)
    java = find_java_tool("java")
    javac = find_java_tool("javac")
    keytool = find_java_tool("keytool")
    d8_jar = os.path.join(build_tools, "lib", "d8.jar")
    apksigner_jar = os.path.join(build_tools, "lib", "apksigner.jar")
    zipalign = os.path.join(build_tools, "zipalign.exe" if os.name == "nt" else "zipalign")
    aapt2 = os.path.join(build_tools, "aapt2.exe" if os.name == "nt" else "aapt2")

    print("SDK: %s" % sdk)
    print("build-tools: %s" % build_tools)
    print("java: %s" % java)

    ensure_apktool()
    ensure_manifest()
    ensure_keystore(keytool)

    if os.path.isdir(BUILD_DIR):
        shutil.rmtree(BUILD_DIR)
    os.makedirs(BUILD_DIR)
    os.makedirs(DIST_DIR, exist_ok=True)

    decoded = os.path.join(BUILD_DIR, "decoded")
    run([java, "-jar", APKTOOL_JAR, "d", "-f", "-o", decoded, ORIG_APK])

    patch_manifest(os.path.join(decoded, "AndroidManifest.xml"))

    embed_dir = os.path.join(decoded, "assets", "offline")
    os.makedirs(embed_dir, exist_ok=True)
    shutil.copyfile(KEY_D, os.path.join(embed_dir, "key.d"))
    shutil.copyfile(O_D, os.path.join(embed_dir, "o.d"))
    shutil.copyfile(MANIFEST_TSV, os.path.join(embed_dir, "offline_assets.tsv"))

    classes_dir = os.path.join(BUILD_DIR, "classes")
    os.makedirs(classes_dir)
    java_files = sorted(glob.glob(os.path.join(SRC_DIR, "**", "*.java"), recursive=True))
    if not java_files:
        raise SystemExit("Java source files not found")
    run([
        javac, "--release", "8", "-encoding", "UTF-8",
        "-classpath", android_jar, "-d", classes_dir,
    ] + java_files)
    class_files = sorted(glob.glob(os.path.join(classes_dir, "**", "*.class"), recursive=True))
    dex_dir = os.path.join(BUILD_DIR, "dex")
    os.makedirs(dex_dir)
    run([
        java, "-cp", d8_jar, "com.android.tools.r8.D8",
        "--release", "--min-api", "19", "--lib", android_jar,
        "--output", dex_dir,
    ] + class_files)
    dex_file = os.path.join(dex_dir, "classes.dex")
    if not os.path.isfile(dex_file):
        raise SystemExit("classes.dex was not produced")

    unsigned_apk = os.path.join(BUILD_DIR, "unsigned.apk")
    run([java, "-jar", APKTOOL_JAR, "b", decoded, "-o", unsigned_apk])

    with_dex_apk = os.path.join(BUILD_DIR, "with_dex.apk")
    add_classes2_dex(unsigned_apk, with_dex_apk, dex_file)

    aligned_apk = os.path.join(BUILD_DIR, "aligned.apk")
    run([zipalign, "-f", "-p", "4", with_dex_apk, aligned_apk])

    if os.path.isfile(OUT_APK):
        os.remove(OUT_APK)
    run([
        java, "-jar", apksigner_jar, "sign",
        "--ks", KEYSTORE,
        "--ks-type", "PKCS12",
        "--ks-key-alias", KS_ALIAS,
        "--ks-pass", "pass:" + KS_PASS,
        "--key-pass", "pass:" + KS_PASS,
        "--v1-signing-enabled", "true",
        "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true",
        "--v4-signing-enabled", "false",
        "--out", OUT_APK,
        aligned_apk,
    ])

    verify = run([java, "-jar", apksigner_jar, "verify", "--verbose", "--print-certs", OUT_APK], capture=True)
    print(verify.stdout.strip())

    badging = run([aapt2, "dump", "badging", OUT_APK], capture=True)
    for line in badging.stdout.splitlines():
        if line.startswith(("package:", "launchable-activity:", "sdkVersion:", "targetSdkVersion:")):
            print(line)

    print("")
    print("Built: %s" % OUT_APK)
    print("Size: %.1f MB" % (os.path.getsize(OUT_APK) / (1024.0 * 1024.0)))


if __name__ == "__main__":
    main()
