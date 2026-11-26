#!/usr/bin/env bash
# 停止本项目启动的后端 / 前端进程（macOS / Linux）
# 安全规则：先 docker stop 发布 8080/5173 的容器，再杀普通监听进程；
# Docker/系统相关进程只提示、不强杀。
set -uo pipefail

echo "==> 停止占用 8080 / 5173 的进程"
for PORT in 8080 5173; do
  # 1) 停掉发布该端口的 Docker 容器
  if command -v docker >/dev/null 2>&1; then
    docker ps --format '{{.Names}} {{.Ports}}' 2>/dev/null | grep ":${PORT}->" | awk '{print $1}' | while read -r C; do
      [ -n "$C" ] || continue
      echo "    [Docker] 停止容器 $C - 端口 $PORT"
      docker stop "$C" >/dev/null 2>&1 && echo "            恢复命令: docker start $C"
    done
    sleep 1
  fi

  # 2) 普通监听进程（macOS / Linux: lsof）
  if command -v lsof >/dev/null 2>&1; then
    PIDS=$(lsof -nP -tiTCP:"$PORT" -sTCP:LISTEN 2>/dev/null || true)
    for PID in $PIDS; do
      NAME=$(ps -p "$PID" -o comm= 2>/dev/null || echo unknown)
      case "$NAME" in
        *docker*|*com.docker*|*OrbStack*|*vpnkit*)
          echo "    [跳过] 端口 $PORT PID $PID 是 $NAME - Docker/系统进程不强杀"
          continue
          ;;
      esac
      kill "$PID" >/dev/null 2>&1 && echo "    停止端口 $PORT PID $PID - $NAME" || true
      sleep 0.3
      if kill -0 "$PID" 2>/dev/null; then
        kill -9 "$PID" >/dev/null 2>&1 && echo "    强杀端口 $PORT PID $PID - $NAME" || true
      fi
    done
  fi
done

LEFT=0
for PORT in 8080 5173; do
  if command -v lsof >/dev/null 2>&1 && lsof -nP -tiTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "    [WARN] 端口 $PORT 仍被占用"
    LEFT=1
  fi
done
[ "$LEFT" = "0" ] && echo "==> 完成，8080 / 5173 已释放"
exit 0
