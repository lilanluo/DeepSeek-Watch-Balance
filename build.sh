#!/usr/bin/env bash
# 纯命令行构建：aapt2 -> javac -> d8 -> zipalign -> apksigner
# 依赖：JDK 17+、Android SDK（build-tools 34 + platforms;android-33）
#   export ANDROID_HOME=/path/to/android-sdk
#   ./build.sh
set -e

VERSION=${VERSION:-1.2}
SDK=${ANDROID_HOME:-/root/android-sdk}
ROOT=$(cd "$(dirname "$0")" && pwd)
APP=$ROOT/app/src/main
OUT=$ROOT/build/$(date +%H%M%S)

# Windows / Git Bash 下 pwd 给的是 /d/... 这种路径，javac、aapt2 这些原生程序认不了，
# 统一转成 D:/... 这种两边都认的写法
if command -v cygpath >/dev/null 2>&1; then
  SDK=$(cygpath -m "$SDK")
  ROOT=$(cygpath -m "$ROOT")
  APP=$(cygpath -m "$APP")
  OUT=$(cygpath -m "$OUT")
fi

BT=$SDK/build-tools/34.0.0
PLATFORM=$SDK/platforms/android-33/android.jar

# Windows 上 aapt2/zipalign 是 .exe，d8/apksigner 是 .bat，按实际存在的挑
AAPT2=$BT/aapt2
D8=$BT/d8
ZIPALIGN=$BT/zipalign
APKSIGNER=$BT/apksigner
if [ -f "$BT/aapt2.exe" ]; then AAPT2=$BT/aapt2.exe; fi
if [ -f "$BT/d8.bat" ]; then D8=$BT/d8.bat; fi
if [ -f "$BT/zipalign.exe" ]; then ZIPALIGN=$BT/zipalign.exe; fi
if [ -f "$BT/apksigner.bat" ]; then APKSIGNER=$BT/apksigner.bat; fi

if ! command -v javac >/dev/null 2>&1; then
  echo "缺少 JDK：请先安装 JDK 17+ 并把 bin 放进 PATH（或设置 JAVA_HOME 后 source 一下）" >&2
  exit 1
fi
# d8.bat / apksigner.bat 依赖 JAVA_HOME，没设就从 javac 位置反推
if [ -z "$JAVA_HOME" ]; then
  JH=$(dirname "$(dirname "$(command -v javac)")")
  if command -v cygpath >/dev/null 2>&1; then JH=$(cygpath -w "$JH"); fi
  export JAVA_HOME=$JH
fi

# 不删除任何目录：每次用一个带时间戳的新目录，避免误删用户文件
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "[1/6] 编译资源"
"$AAPT2" compile --dir "$APP/res" -o "$OUT/res.zip"

echo "[2/6] 链接资源"
"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -A "$APP/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 33 \
  "$OUT/res.zip"

echo "[3/6] 编译 Java"
find "$APP/java" "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
javac -source 8 -target 8 -encoding UTF-8 -nowarn \
  -bootclasspath "$PLATFORM" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "[4/6] 生成 dex"
find "$OUT/classes" -name "*.class" > "$OUT/classes.txt"
"$D8" --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" @"$OUT/classes.txt"

echo "[5/6] 打包"
# 不要用 zip 往 aapt2 的产物里追加：会留下 header mismatch，
# 导致 v1(JAR) 签名校验失败。这里按条目原压缩方式重写一个干净的包。
python - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import sys, zipfile
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base) as src, zipfile.ZipFile(out, 'w') as dst:
    for info in src.infolist():
        data = src.read(info.filename)
        zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
        zi.compress_type = info.compress_type      # resources.arsc 必须保持 STORED
        zi.external_attr = info.external_attr
        dst.writestr(zi, data)
    data = open(dex, 'rb').read()
    zi = zipfile.ZipInfo('classes.dex', date_time=(2026, 1, 1, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = 0o644 << 16
    dst.writestr(zi, data)
PY
"$ZIPALIGN" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] 签名"
# 签名密码从环境变量读取，避免把私钥密码写进仓库
#   KEYSTORE_PASS=你的密码 ./build.sh
KS_PASS=${KEYSTORE_PASS:-}
KEY_PASS=${KEY_PASS:-$KS_PASS}
if [ -z "$KS_PASS" ]; then
  echo "缺少签名密码：请先 export KEYSTORE_PASS=你的密码（首次生成密钥时设置并记住它）" >&2
  exit 1
fi

KS=$ROOT/keystore.jks
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -alias dswatch -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -dname "CN=DSWatch, OU=Dev, O=DS, L=CN, S=CN, C=CN" >/dev/null 2>&1
fi

APK=$ROOT/DeepSeekBalance-v$VERSION.apk
"$APKSIGNER" sign \
  --ks "$KS" --ks-key-alias dswatch \
  --ks-pass pass:"$KS_PASS" --key-pass pass:"$KEY_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$APK" "$OUT/aligned.apk"

"$APKSIGNER" verify --print-certs "$APK" | head -4
ls -lh "$APK"
echo "构建完成：$APK"
