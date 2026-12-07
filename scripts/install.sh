#!/usr/bin/env bash
# install.sh —— 把 dmq 挂到 PATH（默认 ~/.local/bin），并确保驱动到位
#
#   scripts/install.sh              # 软链到 ~/.local/bin/dmq
#   scripts/install.sh /usr/local/bin   # 指定目录
#
# 只建符号链接，不复制文件：仓库里改了 Dmq.java，PATH 上的 dmq 立即生效。
set -euo pipefail

src="${BASH_SOURCE[0]}"
while [ -L "$src" ]; do
  t="$(readlink "$src")"
  case "$t" in /*) src="$t" ;; *) src="$(cd "$(dirname "$src")" && pwd)/$t" ;; esac
done
SCRIPTS="$(cd "$(dirname "$src")" && pwd)"
TARGET="${1:-$HOME/.local/bin}"
LINK="$TARGET/dmq"

[ -f "$SCRIPTS/Dmq.java" ] || { echo "install.sh: 缺少 $SCRIPTS/Dmq.java" >&2; exit 2; }
[ -f "$SCRIPTS/../lib/DmJdbcDriver18.jar" ] || {
  echo "驱动还没就位，先取驱动……"
  "$SCRIPTS/fetch-driver.sh"
}

mkdir -p "$TARGET"
chmod +x "$SCRIPTS/dmq"
ln -sfn "$SCRIPTS/dmq" "$LINK"
echo "已安装：$LINK → $SCRIPTS/dmq"
case ":$PATH:" in
  *":$TARGET:"*) echo "提示：$TARGET 已在 PATH 中，直接运行 dmq -h" ;;
  *) echo "⚠️  $TARGET 不在 PATH 中，请把下面这行加进 ~/.zshrc：export PATH=\"$TARGET:\$PATH\"" ;;
esac
