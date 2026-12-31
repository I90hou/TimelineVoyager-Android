#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
# 校验 Release APK 的包名、版本号、签名有效性及签名证书指纹。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RELEASE_DIR="$ROOT/app/build/outputs/apk/release"
if [[ $# -gt 0 ]]; then
  APK="$1"
elif [[ -f "$RELEASE_DIR/app-release.apk" ]]; then
  APK="$RELEASE_DIR/app-release.apk"
else
  # Release 默认按 ABI 分包（无 universal APK）；未传参数时校验主力 arm64-v8a 包。
  APK="$RELEASE_DIR/app-arm64-v8a-release.apk"
fi
[[ -f "$APK" ]] || { echo "APK 不存在: $APK" >&2; exit 1; }

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$SDK" && -f "$ROOT/local.properties" ]]; then
  SDK="$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | head -1)"
fi
[[ -n "$SDK" && -d "$SDK/build-tools" ]] || { echo "未找到 Android SDK build-tools，请设置 ANDROID_HOME" >&2; exit 1; }
BT="$(ls -1 "$SDK/build-tools" | sort -V | tail -1)"
AAPT2="$SDK/build-tools/$BT/aapt2"
APKSIGNER="$SDK/build-tools/$BT/apksigner"

EXPECTED_PKG="$(sed -n 's/.*applicationId[[:space:]]*"\([^"]*\)".*/\1/p' "$ROOT/app/build.gradle" | head -1)"
EXPECTED_CODE="$(sed -n 's/.*versionCode[[:space:]][[:space:]]*\([0-9][0-9]*\).*/\1/p' "$ROOT/app/build.gradle" | head -1)"
EXPECTED_NAME="$(sed -n 's/.*versionName[[:space:]][[:space:]]*"\([^"]*\)".*/\1/p' "$ROOT/app/build.gradle" | head -1)"

BADGE="$("$AAPT2" dump badging "$APK")"
PKG="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGE")"
CODE="$(sed -n "s/^package: .*versionCode='\([^']*\)'.*/\1/p" <<<"$BADGE")"
NAME="$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<<"$BADGE")"
echo "APK: $APK"
echo "package=$PKG versionCode=$CODE versionName=$NAME"
[[ "$PKG" == "$EXPECTED_PKG" ]] || { echo "包名不匹配: 期望 $EXPECTED_PKG" >&2; exit 1; }
[[ "$CODE" == "$EXPECTED_CODE" ]] || { echo "versionCode 不匹配: 期望 $EXPECTED_CODE" >&2; exit 1; }
[[ "$NAME" == "$EXPECTED_NAME" ]] || { echo "versionName 不匹配: 期望 $EXPECTED_NAME" >&2; exit 1; }

SIGN_INFO="$("$APKSIGNER" verify --verbose --print-certs "$APK")"
grep -q "Verifies" <<<"$SIGN_INFO" || { echo "APK 签名校验失败" >&2; exit 1; }
APK_CERT="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<<"$SIGN_INFO" | head -1 | tr 'A-F' 'a-f' | tr -d ':')"
[[ -n "$APK_CERT" ]] || { echo "无法读取 APK 签名证书指纹" >&2; exit 1; }
echo "APK signer SHA-256: $APK_CERT"

# 若配置了仓库外 Release Keystore，校验 APK 证书指纹与其一致，确保不是 debug 或临时密钥。
PROPS=""
if [[ -f "$ROOT/local.properties" ]]; then
  PROPS="$(sed -n 's/^tv\.release\.signingProperties=//p' "$ROOT/local.properties" | head -1)"
fi
PROPS="${TV_RELEASE_SIGNING_PROPERTIES:-$PROPS}"
if [[ -n "$PROPS" && -f "$PROPS" ]]; then
  storeFile="$(sed -n 's/^storeFile=//p' "$PROPS" | head -1)"
  storePassword="$(sed -n 's/^storePassword=//p' "$PROPS" | head -1)"
  keyAlias="$(sed -n 's/^keyAlias=//p' "$PROPS" | head -1)"
  export TV_VERIFY_STORE_PASS="$storePassword"
  KEY_CERT="$(keytool -list -v -keystore "$storeFile" -alias "$keyAlias" -storepass:env TV_VERIFY_STORE_PASS 2>/dev/null \
    | sed -n 's/^[[:space:]]*SHA256: //p' | head -1 | tr 'A-F' 'a-f' | tr -d ':')"
  unset TV_VERIFY_STORE_PASS
  [[ -n "$KEY_CERT" ]] || { echo "无法读取 Release Keystore 证书指纹" >&2; exit 1; }
  echo "Keystore SHA-256:   $KEY_CERT"
  [[ "$APK_CERT" == "$KEY_CERT" ]] || { echo "APK 签名指纹与 Release Keystore 不一致（不得使用 debug 或临时密钥）" >&2; exit 1; }
fi
echo "Release APK 校验通过"
