#!/usr/bin/env bash
# fetch-driver.sh —— 把达梦 JDBC 驱动取到 <repo>/lib/DmJdbcDriver18.jar
#
# 仓库里不放二进制（约 1.3MB 的 jar 不入 git），首次使用先跑一次本脚本。
# 取值优先级：
#   1) 命令行第一个参数（显式指定 jar 路径）或环境变量 DMQ_JAR
#   2) ~/.local/share/dmq/DmJdbcDriver18.jar
#   3) 本机 maven 库中版本号最高的 DmJdbcDriver18-*.jar
#   4) 从 Maven Central 下载（com.dameng:DmJdbcDriver18，默认 8.1.3.140）
# 达梦服务端容器镜像只有服务端，不含 JDBC 驱动，所以不从容器取。
#
# 环境变量：
#   DMQ_JAR              显式指定已有 jar
#   DMQ_DRIVER_VERSION   Maven Central 下载的版本（默认 8.1.3.140）
#   DMQ_DRIVER_URL       自定义下载地址（覆盖 Maven Central）
set -euo pipefail

src="${BASH_SOURCE[0]}"
while [ -L "$src" ]; do
  t="$(readlink "$src")"
  case "$t" in /*) src="$t" ;; *) src="$(cd "$(dirname "$src")" && pwd)/$t" ;; esac
done
DIR="$(cd "$(dirname "$src")" && pwd)"
DEST="$DIR/../lib/DmJdbcDriver18.jar"
mkdir -p "$(dirname "$DEST")"

VER="${DMQ_DRIVER_VERSION:-8.1.3.140}"
URL="${DMQ_DRIVER_URL:-https://repo1.maven.org/maven2/com/dameng/DmJdbcDriver18/$VER/DmJdbcDriver18-$VER.jar}"

pick=""
if [ $# -ge 1 ]; then
  pick="$1"
elif [ -n "${DMQ_JAR:-}" ]; then
  pick="$DMQ_JAR"
elif [ -f "$HOME/.local/share/dmq/DmJdbcDriver18.jar" ]; then
  pick="$HOME/.local/share/dmq/DmJdbcDriver18.jar"
else
  m2="$HOME/.m2/repository/com/dameng/DmJdbcDriver18"
  if [ -d "$m2" ]; then
    pick="$(ls -1 "$m2"/*/DmJdbcDriver18-*.jar 2>/dev/null | grep -v -- '-sources' | sort -V | tail -1 || true)"
  fi
fi

verify() {
  local f="$1"
  [ -s "$f" ] || return 1
  unzip -l "$f" >/dev/null 2>&1 || return 1
  unzip -p "$f" META-INF/MANIFEST.MF 2>/dev/null | grep -qi 'Dameng\|dm.jdbc' || return 1
  return 0
}

if [ -n "$pick" ] && [ -f "$pick" ]; then
  cp -f "$pick" "$DEST"
  echo "已安装驱动：$pick → $DEST"
else
  if [ -n "$pick" ]; then
    echo "fetch-driver.sh: 指定的驱动不存在：$pick" >&2
  fi
  command -v curl >/dev/null 2>&1 || {
    cat >&2 <<EOF
fetch-driver.sh: 本地没有可用的 DmJdbcDriver18.jar，且没有 curl 无法下载。
  可选来源：
  · 从达梦安装包取：<DM安装目录>/drivers/jdbc/DmJdbcDriver18.jar
  · 从有达梦依赖的项目复制：~/.m2/repository/com/dameng/DmJdbcDriver18/<版本>/DmJdbcDriver18-<版本>.jar
  · 手动下载：$URL
  · 显式指定：scripts/fetch-driver.sh /path/to/DmJdbcDriver18.jar
EOF
    exit 2
  }
  echo "本地未找到驱动，从 Maven Central 下载 $VER ……"
  tmp="$(mktemp "${TMPDIR:-/tmp}/DmJdbcDriver18.XXXXXX.jar")"
  trap 'rm -f "$tmp"' EXIT
  if ! curl -fL --retry 2 --connect-timeout 15 -o "$tmp" "$URL"; then
    echo "fetch-driver.sh: 下载失败（$URL）。请从达梦安装包或 Maven 本地库拷贝，然后用参数显式指定。" >&2
    exit 2
  fi
  verify "$tmp" || { echo "fetch-driver.sh: 下载内容不是有效的达梦 JDBC 驱动，已中止" >&2; exit 2; }
  cp -f "$tmp" "$DEST"
  echo "已下载驱动：$URL → $DEST"
fi

verify "$DEST" || { echo "fetch-driver.sh: $DEST 校验失败（不是有效 jar）" >&2; exit 2; }
printf '驱动自检：'
unzip -p "$DEST" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' | grep -i -E '^(Implementation-)?Version' | head -2 || echo "(无法读取版本信息)"
