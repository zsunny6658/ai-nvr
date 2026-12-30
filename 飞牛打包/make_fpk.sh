#!/bin/bash
# macOS / Linux 版 fpk 打包脚本（等价于 Windows 的 build.bat）
# 关键：必须经由官方 fnpack 产出 fpk（内部为 app.tgz + manifest.checksum），
#       严禁手工 tar 整体打包（fnOS 安装会报「解压 app.tgz 失败」）。
# 用法：在 飞牛打包/ 目录下执行
#       bash make_fpk.sh                    # x86_64（默认）
#       ARCH=arm64 bash make_fpk.sh         # ARM64（需 input/jre-arm64 与 ainvr-fnos-arm.jar）
set -euo pipefail

cd "$(dirname "$0")"

REPO_ROOT="$(cd .. && pwd)"
# v2.3.3 C1：架构参数化。x86 用 input/jre + target/ainvr-fnos.jar；
# arm64 用 input/jre-arm64 + target/ainvr-fnos-arm.jar（-Pfnos -Dnative.classifier=linux-arm64 构建）。
ARCH="${ARCH:-x86}"
case "$ARCH" in
  x86)
    APP_JAR="${REPO_ROOT}/target/ainvr-fnos.jar"
    JRE_DIR="input/jre"
    PLATFORM="x86"
    FPK_SUFFIX=""
    ;;
  arm64)
    APP_JAR="${REPO_ROOT}/target/ainvr-fnos-arm.jar"
    JRE_DIR="input/jre-arm64"
    PLATFORM="arm"
    FPK_SUFFIX="-arm64"
    ;;
  *) echo "[ERROR] 未知架构 ${ARCH}（可选 x86 / arm64）"; exit 1 ;;
esac

echo "==> 检查前置文件（ARCH=${ARCH}）"
[ -f "$APP_JAR" ] || {
  echo "[ERROR] 未找到 $APP_JAR"
  if [ "$ARCH" = "arm64" ]; then
    echo "        请先执行: mvn clean package -Pfnos -Dnative.classifier=linux-arm64 -Dfnos.final.name=ainvr-fnos-arm"
  else
    echo "        请先执行: mvn clean package -Pfnos"
  fi
  echo "        （target/ainvr.jar 是双平台开发包，不用于 fpk）"
  exit 1
}
[ -f "$JRE_DIR/bin/java" ] || {
  echo "[ERROR] 未找到 $JRE_DIR/bin/java（需 Linux $([ "$ARCH" = "arm64" ] && echo ARM64 || echo x64) JRE）"
  if [ "$ARCH" = "arm64" ]; then
    echo "        请下载 Temurin JRE aarch64 解包到 input/jre-arm64（bin/java 可执行）"
  fi
  exit 1
}
# 防回归：误用双平台 jar 会让 fpk 白白大 23 MiB、启动还多解压一个 native 包
if command -v unzip >/dev/null 2>&1 && unzip -Z1 "$APP_JAR" | grep -q 'windows-x86_64'; then
  echo "[ERROR] $APP_JAR 仍含 Windows FFmpeg native，请用 mvn clean package -Pfnos 重新构建"
  exit 1
fi
# 防架构错配：arm 包里混入 x86 native（反之亦然）会在设备上 UnsatisfiedLinkError
if command -v unzip >/dev/null 2>&1; then
  if [ "$ARCH" = "arm64" ] && unzip -Z1 "$APP_JAR" | grep -q 'linux-x86_64'; then
    echo "[ERROR] $APP_JAR 含 linux-x86_64 native，ARM 包必须用 -Dnative.classifier=linux-arm64 构建"
    exit 1
  fi
  if [ "$ARCH" = "x86" ] && unzip -Z1 "$APP_JAR" | grep -q 'linux-arm64'; then
    echo "[ERROR] $APP_JAR 含 linux-arm64 native，请用默认 -Pfnos（x86）构建"
    exit 1
  fi
fi

# 从 manifest 解析占位符
MANIFEST=template/manifest
APP_NAME=$(grep '^appname=' "$MANIFEST" | cut -d= -f2 | tr -d '[:space:]')
PORT=$(grep '^service_port=' "$MANIFEST" | cut -d= -f2 | tr -d '[:space:]')
DISPLAY_NAME=$(grep '^display_name=' "$MANIFEST" | cut -d= -f2 | tr -d '[:space:]')
VERSION=$(grep '^version=' "$MANIFEST" | cut -d= -f2 | tr -d '[:space:]')
# 飞牛统一网关的公开路径必须是 appname 的点号转横杠形式（appname 本身带点号时）。
# 实证：fnOS 安装器对 gatewayPrefix=/app/top.zsunny.ainvr 判定 "not valid" 而拒绝注册，
# 导致 app_service.gateway_prefix 为空、桌面图标 404；官方应用 cn.scnet.client /
# trim.hermes 等带点号包名，网关路径均为点号转横杠（/app/cn-scnet-client 等）。
GATEWAY_PATH=$(echo "$APP_NAME" | tr '.' '-')
echo "    appname=$APP_NAME  gatewayPath=$GATEWAY_PATH  version=$VERSION  port=$PORT  platform=$PLATFORM"

# 非破坏式准备 build 目录（覆盖而非 rm -rf，避免误删/被安全钩子拦截）
mkdir -p build
rm -rf build/app build/cmd build/config build/wizard 2>/dev/null || true
rm -f build/manifest build/ICON.PNG build/ICON_256.PNG build/LICENSE 2>/dev/null || true

echo "==> 复制模板"
cp -R template/. build/
# GPLv2 分发要求随二进制附带许可证全文：fpk 顶层放一份（仓库根 LICENSE 为准）
[ -f "$REPO_ROOT/LICENSE" ] || { echo "[ERROR] 未找到仓库根 LICENSE，无法生成合规安装包"; exit 1; }
cp "$REPO_ROOT/LICENSE" build/LICENSE

echo "==> 复制 JRE 与 app.jar"
mkdir -p build/app/jre
rsync -a --exclude 'jmxremote.password.template' "$JRE_DIR/" build/app/jre/
cp "$APP_JAR" build/app/app.jar
cp template/manifest build/app/manifest

echo "==> 精简 JRE（只删 fnOS 永不命中的 CDS 变体）"
# Temurin JRE 自带 4 个 CDS 档案。classes_nocoops*.jsa 只在 -XX:-UseCompressedOops
# （堆 > 32GB）时使用；本应用向导 Xmx 默认 512m，永不命中，删除省约 7.4 MiB。
# classes.jsa / classes_coh.jsa 必须保留：-Xshare:auto 靠它们加速 JVM 启动。
# legal/ 与 NOTICE 是许可证声明，保留不动。
rm -f build/app/jre/lib/server/classes_nocoops.jsa \
      build/app/jre/lib/server/classes_nocoops_coh.jsa 2>/dev/null || true

echo "==> 同步 ui/config 占位符"
perl -pi -e "s/\{\{APP_NAME\}\}/$APP_NAME/g; s/\{\{GATEWAY_PATH\}\}/$GATEWAY_PATH/g; s/\{\{SERVICE_PORT\}\}/$PORT/g; s/\{\{DISPLAY_NAME\}\}/$DISPLAY_NAME/g" build/app/ui/config

# v2.3.3 C1：manifest 架构占位符（顶层与 app/manifest 两份都要替换）
perl -pi -e "s/^platform=\\{\\{PLATFORM\\}\\}/platform=$PLATFORM/" build/manifest build/app/manifest

echo "==> 复制图标"
mkdir -p build/app/ui/images
[ -f input/icons/ICON.PNG ] && cp input/icons/ICON.PNG build/ICON.PNG && cp input/icons/ICON.PNG build/app/ui/images/icon-64.png
[ -f input/icons/ICON_256.PNG ] && cp input/icons/ICON_256.PNG build/ICON_256.PNG && cp input/icons/ICON_256.PNG build/app/ui/images/icon-256.png

echo "==> 确保脚本为 LF + 可执行"
for f in build/cmd/*; do
  perl -pi -e 's/\r$//' "$f"
  chmod +x "$f"
done
chmod +x build/app/jre/bin/* 2>/dev/null || true

# ---------- 定位官方 fnpack（核心：fpsk 必须用官方 fnpack 产出） ----------
# 1.3.x 起强制开发者证书签名（应用中心上架要求），优先用带 cert 子命令的 1.3.4。
FNPACK_BIN=""
# 1) 环境变量优先
[ -n "${FNPACK:-}" ] && [ -x "$FNPACK" ] && FNPACK_BIN="$FNPACK"
# 2) 同目录下的 fnpack-1.3.4（签名版）
[ -z "$FNPACK_BIN" ] && [ -x "./fnpack-1.3.4" ] && FNPACK_BIN="./fnpack-1.3.4"
# 3) 同目录下的 fnpack 二进制
[ -z "$FNPACK_BIN" ] && [ -x "./fnpack" ] && FNPACK_BIN="./fnpack"
# 4) PATH 中
[ -z "$FNPACK_BIN" ] && FNPACK_BIN="$(command -v fnpack || true)"
# 5) 自动下载官方二进制（macOS / Linux 平台版）
if [ -z "$FNPACK_BIN" ]; then
  OS="$(uname -s)"; ARCH="$(uname -m)"
  case "$OS-$ARCH" in
    Darwin-arm64) FNPACK_URL="https://static2.fnnas.com/fnpack/fnpack-1.3.4-darwin-arm64" ;;
    Darwin-x86_64) FNPACK_URL="https://static2.fnnas.com/fnpack/fnpack-1.3.4-darwin-amd64" ;;
    Linux-x86_64) FNPACK_URL="https://static2.fnnas.com/fnpack/fnpack-1.3.4-linux-amd64" ;;
    *) echo "[ERROR] 不支持的平台 $OS-$ARCH，请手动下载 fnpack 并置于 ./fnpack-1.3.4 或设置 FNPACK 环境变量"; exit 1 ;;
  esac
  echo "==> 未找到 fnpack，自动下载官方二进制: $FNPACK_URL"
  if curl -fSL --max-time 120 -o ./fnpack-1.3.4 "$FNPACK_URL"; then
    chmod +x ./fnpack-1.3.4
    FNPACK_BIN="./fnpack-1.3.4"
  else
    echo "[ERROR] 下载 fnpack 失败，请手动下载后放置于 ./fnpack-1.3.4 或设置 FNPACK 环境变量"
    exit 1
  fi
fi

# 上架硬性要求：包必须带开发者签名。证书未导入时直接失败，不允许静默降级 --nosign。
if "$FNPACK_BIN" cert status >/dev/null 2>&1; then
  echo "==> 开发者证书已导入，打包将自动签名"
else
  echo "[ERROR] fnpack 未检测到开发者证书（fnpack cert import -key ./developer.key -crt ./developer.crt）。"
  echo "        未签名的 fpk 无法通过应用中心解析，禁止 --nosign 发布。"
  exit 1
fi

echo "==> 生成 fpk（官方 fnpack）"
# 统一为绝对路径，避免 ( cd build && ... ) 子 shell 中相对路径失效
FNPACK_BIN="$(cd "$(dirname "$FNPACK_BIN")" && pwd)/$(basename "$FNPACK_BIN")"
mkdir -p output
( cd build && "$FNPACK_BIN" build )
mv build/*.fpk output/
OUT=$(ls -t output/*.fpk | head -1)
if [ -n "$FPK_SUFFIX" ]; then
  # ARM 包改名避免与 x86 包同名混淆（安装器按 manifest platform 判别，文件名仅供分发区分）
  DEST="output/$(basename "$OUT" .fpk)$FPK_SUFFIX.fpk"
  mv "$OUT" "$DEST"
  OUT="$DEST"
fi

echo "==> 完成: $OUT"
ls -lh "$OUT"
echo "==> 校验内容（应含 app.tgz / manifest / cmd/main / app/app.jar）:"
tar -tzf "$OUT" | grep -E '^(app\.tgz|manifest|cmd/main|LICENSE|app/app\.jar)$'
