#!/bin/bash
# ============================================================
# dm8-graceful-stop.sh —— 达梦 DM8 容器优雅停库（物理备份/数据目录拷贝前置）
#
# 背景（2026-11-16 实测）：
#   hanyf/damengdb:v1.2 镜像的 PID 1 是 `sh -c bash -l -c /opt/startup.sh`，
#   startup.sh 末尾是 `tail -F ... ; tail -f /dev/null`，
#   **不转发 SIGTERM** ⇒ `docker compose stop dm8` 必然超时后 SIGKILL，
#   容器 ExitCode=137（unclean），数据目录不可直接物理拷贝。
#   正确姿势：对容器内的 dmserver 进程直接发 SIGTERM，
#   DM8 会走完整优雅关机（日志出现 SYSTEM SHUTDOWN SUCCESS），
#   实测 3.7 秒内完成：全部 shutdown 子系统 + 3 次 checkpoint。
#
# 用法：
#   dm8-graceful-stop.sh [容器名]        # 默认 dm8
#   退出码：0=优雅停库成功；1=失败
# ============================================================
set -u

CONTAINER="${1:-dm8}"
DM_HOME="/home/dmdba/dmdbms/bin"
LOG="/home/dmdba/dmdbms/log"

# 容器 ExitCode 取值可能为空（容器已被删除等），统一兜底
get_exit_code() {
  docker inspect "$CONTAINER" --format '{{.State.ExitCode}}' 2>/dev/null | tr -d '\r\n ' || true
}

echo "[dm8-stop] 目标容器: $CONTAINER"

# 1) 容器必须在运行
if ! docker inspect "$CONTAINER" >/dev/null 2>&1; then
  echo "[dm8-stop] 错误：容器 $CONTAINER 不存在" >&2
  exit 1
fi
STATE=$(docker inspect "$CONTAINER" --format '{{.State.Status}}' 2>/dev/null)
if [ "$STATE" != "running" ]; then
  echo "[dm8-stop] 容器当前状态=$STATE，无需停库"
  exit 0
fi

# 2) 定位 dmserver PID（容器内）；容器刚起时 dmserver 可能尚未就绪，最多等 180s
DMPID=""
for i in $(seq 1 60); do
  DMPID=$(docker exec "$CONTAINER" sh -c \
    "ps -eo pid,args | grep -F './dmserver /dmdata/data/DAMENG/dm.ini' | grep -v grep | tail -1 | awk '{print \$1}'" 2>/dev/null | tr -d '\r\n ')
  if [ -n "$DMPID" ]; then
    break
  fi
  sleep 3
done
if [ -z "$DMPID" ]; then
  # dmserver 不在：可能是①刚启动还没拉起 ②已被优雅关闭但容器因 startup.sh 末尾
  # `tail -f /dev/null` 仍存活（僵尸态，容器 unhealthy）。
  # 两种情况都直接停容器：②的数据目录已由先前的优雅关闭保证一致性。
  echo "[dm8-stop] 容器内无 dmserver 进程（僵尸态或尚未拉起），直接停容器"
  docker stop "$CONTAINER" >/dev/null 2>&1
  CODE=$(get_exit_code)
  echo "[dm8-stop] 容器已停止，ExitCode=${CODE}"
  exit 0
fi
echo "[dm8-stop] dmserver PID = $DMPID"

# 2.5) 等 dmserver 完成启动（SYSTEM IS READY）再停，否则关的是未开库的进程
#      判据用 compose healthcheck（其内部就是 disql 探活），比嵌套 heredoc 可靠
echo "[dm8-stop] 等待 dmserver 就绪（healthcheck）..."
READY=0
for i in $(seq 1 60); do
  sleep 3
  HEALTH=$(docker inspect "$CONTAINER" --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' 2>/dev/null | tr -d '\r\n ')
  if [ "$HEALTH" = "healthy" ]; then
    READY=1
    echo "[dm8-stop] dmserver 已就绪（第 $((i*3)) 秒，health=healthy）"
    break
  fi
done
if [ "$READY" -ne 1 ]; then
  echo "[dm8-stop] ⚠️ dmserver 未在 180s 内就绪，仍尝试停库（可能是启动失败，请另行检查日志）" >&2
fi

# 3) 记录停库前的日志行数，便于校验关机成功
BEFORE=$(docker exec "$CONTAINER" sh -c "wc -l < $LOG/dm_DMSERVER_*.log 2>/dev/null | tail -1" 2>/dev/null | tr -d ' ')

# 4) 优雅停库：SIGTERM 直发 dmserver
docker exec "$CONTAINER" kill -TERM "$DMPID" 2>&1

# 5) 等待 dmserver 退出（最多 120s）
echo "[dm8-stop] 等待 dmserver 优雅退出..."
EXITED=0
for i in $(seq 1 60); do
  sleep 2
  if ! docker exec "$CONTAINER" sh -c "kill -0 $DMPID 2>/dev/null"; then
    echo "[dm8-stop] dmserver 已在第 $((i*2)) 秒退出"
    EXITED=1
    break
  fi
done

if [ "$EXITED" -ne 1 ]; then
  echo "[dm8-stop] 错误：dmserver 未在 120s 内退出，中止（不执行物理拷贝）" >&2
  exit 1
fi

# 6) 校验日志里有 SHUTDOWN SUCCESS 标记（干净关库的铁证）
SHUT=$(docker exec "$CONTAINER" sh -c \
  "tail -n 200 $LOG/dm_DMSERVER_*.log 2>/dev/null | grep -c 'SYSTEM SHUTDOWN SUCCESS'" 2>/dev/null | tr -d ' \r')
if [ "${SHUT:-0}" -ge 1 ]; then
  echo "[dm8-stop] ✅ 日志确认 SYSTEM SHUTDOWN SUCCESS —— 数据目录处于一致状态，可物理拷贝"
else
  echo "[dm8-stop] ⚠️ 警告：未在日志中找到 SYSTEM SHUTDOWN SUCCESS，请人工复核后再拷贝" >&2
  exit 1
fi

# 7) 停掉容器（dmserver 已退出，容器只剩 tail -f /dev/null，秒退）
docker stop "$CONTAINER" >/dev/null 2>&1
CODE=$(get_exit_code)
echo "[dm8-stop] 容器已停止，ExitCode=${CODE}（137 表示被 SIGKILL，需复查）"

if [ "${CODE}" = "137" ]; then
  echo "[dm8-stop] ⚠️ 容器仍为 137，但 dmserver 已优雅关机，数据目录一致性以日志为准" >&2
fi
exit 0
