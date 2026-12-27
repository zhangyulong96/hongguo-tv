#!/usr/bin/env bash
# 从 develope 构建签名 APK 并发布到本仓库 release 分支（电视「检查更新」的数据源）。
# 用法：VERSION=1.0.66 bash tools/publish-release.sh
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="${VERSION:-1.0.66}"
: "${ANDROID_HOME:?需要设置 ANDROID_HOME}"
export JAVA_HOME="${JAVA_HOME:-D:/dev/jdk}"
export HONGGUOTV_VERSION_NAME="$VERSION"
export HONGGUOTV_KEYSTORE="${HONGGUOTV_KEYSTORE:-C:/Users/97832/Documents/deepseek-harness/default-workspace/hongguo-keys/hongguo-release.jks}"
export HONGGUOTV_STORE_PASSWORD="${HONGGUOTV_STORE_PASSWORD:-hongguo2026}"
export HONGGUOTV_KEY_ALIAS="${HONGGUOTV_KEY_ALIAS:-hongguo}"
export HONGGUOTV_KEY_PASSWORD="${HONGGUOTV_KEY_PASSWORD:-hongguo2026}"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "== 1. 编译 release APK ($VERSION) =="
./gradlew ${GRADLE_INIT_SCRIPT:+-I "$GRADLE_INIT_SCRIPT"} :app:assembleRelease --console=plain --no-daemon

SRC="app/build/outputs/apk/release/app-release.apk"
OUT="$TMP/hongguotv-kotlin-${VERSION}-android7.apk"
cp "$SRC" "$OUT"

BUILD_TOOLS="$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)"
APKSIGNER="$BUILD_TOOLS/apksigner"; [ -f "$APKSIGNER" ] || APKSIGNER="$BUILD_TOOLS/apksigner.bat"
AAPT="$BUILD_TOOLS/aapt"; [ -f "$AAPT" ] || AAPT="$BUILD_TOOLS/aapt.exe"
echo "== 2. 校验 APK 签名与版本 =="
"$APKSIGNER" verify --print-certs "$OUT" | head -4
"$AAPT" dump badging "$OUT" | grep -E "^package:" | head -1

IFS=. read -r MAJOR MINOR PATCH <<< "$VERSION"
CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))
SHA="$(sha256sum "$OUT" | awk '{print $1}')"
SIZE="$(stat -c %s "$OUT")"
COMMIT="$(git rev-parse HEAD)"
TAG="kotlin-v${VERSION}"
cat > "$TMP/update.json" <<JSON
{
  "schema": 1,
  "packageName": "com.hongguotv.nativeapp",
  "versionCode": ${CODE},
  "versionName": "${VERSION}",
  "minSdk": 24,
  "tag": "${TAG}",
  "sourceCommit": "${COMMIT}",
  "apk": {
    "name": "hongguotv-kotlin-${VERSION}-android7.apk",
    "size": ${SIZE},
    "sha256": "${SHA}"
  },
  "notes": "${RELEASE_NOTES:-自有发布通道：修复短剧取流与播放，电视检查更新只读取本仓库 release 分支。}"
}
JSON
(cd "$TMP" && sha256sum "hongguotv-kotlin-${VERSION}-android7.apk" update.json > SHA256SUMS)

echo "== 3. 发布到 origin 的 release 分支 =="
export GIT_INDEX_FILE="$TMP/release.index"
git --work-tree="$TMP" add -f "hongguotv-kotlin-${VERSION}-android7.apk" update.json SHA256SUMS
TREE="$(git write-tree)"
PARENT=""
if git fetch -q origin release; then
  PARENT="$(git rev-parse -q --verify FETCH_HEAD^{commit} || true)"
fi
if [ -n "$PARENT" ]; then
  COMMIT_SHA="$(git commit-tree "$TREE" -p "$PARENT" -m "发布红果TV ${VERSION} 到自有电视更新通道")"
else
  COMMIT_SHA="$(git commit-tree "$TREE" -m "发布红果TV ${VERSION} 到自有电视更新通道")"
fi
git push origin "${COMMIT_SHA}:refs/heads/release"
unset GIT_INDEX_FILE
echo "完成：versionName=$VERSION versionCode=$CODE sha256=$SHA"
