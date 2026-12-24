#!/bin/bash

if [ "$1" = status ]; then
  base_dir='${nginxBasePath?replace("'", "'\\''")}/nginx-exporter'
  [ "$base_dir/bin" -ef "$(dirname "$0")" ] || exit 4
  binary=$base_dir/nginx-prometheus-exporter
  pid=$base_dir/nginx-exporter.pid
  # Read the process table even if the PID file is missing or stale.
  [ -x "$binary" ] && [ -f "$binary" ] || exit 4
  pid_dir=$(dirname "$pid") || exit 4
  if [ -L "$pid_dir" ] || { [ -e "$pid_dir" ] && [ ! -x "$pid_dir" ]; }; then exit 4; fi
  target=
  if [ -e "$pid" ] || [ -L "$pid" ]; then
    [ -f "$pid" ] && [ ! -L "$pid" ] || exit 4
    target=$(cat "$pid") || exit 4
    [[ $target =~ ^[1-9][0-9]{0,8}$ ]] || exit 4
  fi
  name=$(basename "$binary") || exit 4
  set -o pipefail
  result=$(ps -Aww -o pid=,comm=,args= | LC_ALL=C awk -v self="$$" -v target="$target" -v binary="$binary" -v name="$name" '
    $1 == self { seen = 1 }
    $1 == target {
      running = ($3 == binary ? "running" : "other")
      next
    }
    {
      sub(/^.*\//, "", $2)
      sub(/^.*\//, "", $3)
      if ($2 == substr(name, 1, 15) || $3 == name) unknown = 1
    }
    END {
      if (!seen || unknown) print "unknown"
      else if (running) print running
      else print "absent"
    }') || exit 4
  case "$result" in
    running|other)
      kill -0 "$target" 2>/dev/null || exit 4
      if [ -d /proc/self ]; then
        [ "$binary" -ef "/proc/$target/exe" ] || exit 4
      else
        [ "$result" = running ] || exit 4
      fi
      exit 0 ;;
    absent)
      if [ -n "$target" ] && { [ -d "/proc/$target" ] || kill -0 "$target" 2>/dev/null; }; then exit 4; fi
      exit 3 ;;
    *) exit 4 ;;
  esac
fi
# DDH_STATUS_END

# 定义服务启动命令
BASE_DIR="${nginxBasePath}/nginx-exporter"
LOG_DIR="$BASE_DIR/logs"
LOG_FILE="$LOG_DIR/exporter.log"
PID_FILE="$BASE_DIR/nginx-exporter.pid"

START_CMD="nohup $BASE_DIR/nginx-prometheus-exporter --web.listen-address=:${nginxExporterPort} -nginx.scrape-uri=http://127.0.0.1:${nginxStatusPort}/nginx_status > $LOG_FILE 2>&1 &"

# 检查并创建必要的目录
ensure_dirs_exist() {
    mkdir -p "$LOG_DIR"
}

# 检查进程是否运行
is_running() {
    if [ -f "$PID_FILE" ]; then
        PID=$(cat "$PID_FILE")
        if ps -p $PID > /dev/null; then
            return 0
        fi
    fi
    return 1
}

start() {
    ensure_dirs_exist # 确保所有需要的目录都存在

    if is_running; then
        echo "nginx-exporter is already running."
        exit 1
    fi

    # 启动服务
    eval $START_CMD
    echo $! > "$PID_FILE"
    echo "nginx-exporter started, pid: $(cat $PID_FILE)"
    exit 0
}

stop() {
    if ! is_running; then
        echo "nginx-exporter is not running."
        exit 1
    fi

    # 停止服务
    PID=$(cat "$PID_FILE")
    kill $PID
    rm -f "$PID_FILE"
    echo "nginx-exporter stopped."
    exit 0
}

restart() {
    stop
    start
}

case "$1" in
    start)
        start
        ;;
    stop)
        stop
        ;;
    restart)
        restart
        ;;
    *)
        echo "Usage: $0 {start|stop|status|restart}"
        exit 1
        ;;
esac

exit 0