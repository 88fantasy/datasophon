#!/bin/sh
usage="Usage: control.sh (start|stop|restart|status)"
if [ $# -le 0 ]; then echo $usage; exit 1; fi

current_path=$(CDPATH= cd -P "$(dirname "$0")" && pwd) || exit 4
startStop=$1; shift
echo "Begin $startStop ......"

export PID_DIR=$current_path/pid
export LOG_DIR=$current_path/logs
export STOP_TIMEOUT=10
[ -d "$LOG_DIR" ] || mkdir -p "$LOG_DIR"
[ -d "$PID_DIR" ] || mkdir -p "$PID_DIR"

# 同一节点上并发触发的 start/stop/restart/status 会竞争同一个 pid 文件
# （常见于多个中间件角色相继安装、各自触发一次共享 OtelCollector 重启），
# 用 flock 串行化，避免 pid 文件记录的进程与实际存活进程错位。
lockfile=$PID_DIR/control.lock
exec 9>"$lockfile"
flock -w 60 9 || { echo "another control.sh operation holds the lock, giving up"; exit 4; }

log=$LOG_DIR/otelcol.out
pid=$PID_DIR/otelcol.pid
bin=$current_path/otelcol-contrib
conf=$current_path/config/otelcol.yaml

start() {
  [ -w "$PID_DIR" ] || mkdir -p "$PID_DIR"
  if [ -f $pid ] && kill -0 `cat $pid` >/dev/null 2>&1; then
    echo "otelcol running as `cat $pid`. Stop it first."; exit 1
  fi
  env_file=$current_path/config/otelcol.env
  if [ -f "$env_file" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
      case "$line" in
        ''|'#'*)
          ;;
        *=*)
          key=${line%%=*}
          value=${line#*=}
          case "$key" in
            ''|[0-9]*|*[!A-Za-z0-9_]*)
              echo "invalid environment key in $env_file: $key"; exit 1
              ;;
            *)
              export "$key=$value"
              ;;
          esac
          ;;
        *)
          echo "invalid environment entry in $env_file"; exit 1
          ;;
      esac
    done < "$env_file"
  fi
  echo "starting otelcol, logging to $log"
  nohup $bin --config=$conf > $log 2>&1 9>&- &
  echo $! > $pid
}

stop() {
  if [ -f $pid ]; then
    TARGET_PID=`cat $pid`
    case "$TARGET_PID" in
      ''|*[!0-9]*)
        echo "invalid otelcol pid"
        exit 1
        ;;
    esac
    if kill -0 "$TARGET_PID" >/dev/null 2>&1; then
      echo "stopping otelcol"
      kill "$TARGET_PID"
      waited=0
      while kill -0 "$TARGET_PID" >/dev/null 2>&1; do
        if [ "$waited" -ge "$STOP_TIMEOUT" ]; then
          echo "force kill"
          kill -9 "$TARGET_PID"
          break
        fi
        sleep 1
        waited=`expr "$waited" + 1`
      done
    else echo "no otelcol to stop"; fi
    rm -f $pid
  else echo "no otelcol to stop"; fi
}

status() {
  # A PID alone can be stale or reused. Require a complete process snapshot.
  [ -d "$PID_DIR" ] && [ -x "$PID_DIR" ] && [ ! -L "$PID_DIR" ] && [ ! -L "$pid" ] || exit 4
  expected=
  if [ -e "$pid" ]; then
    [ -f "$pid" ] && [ -r "$pid" ] || exit 4
    expected=$(cat "$pid") || exit 4
    case "$expected" in ''|0*|*[!0-9]*) exit 4 ;; esac
    [ "$expected" -le 2147483647 ] 2>/dev/null || exit 4
  fi
  snapshot=$(ps -axww -o pid= -o args=) || exit 4
  state=$(printf '%s\n' "$snapshot" | awk -v self="$$" -v pid="$expected" -v bin="$bin" '
    $1 !~ /^[0-9]+$/ || NF < 2 { ambiguous=1 }
    $1 ~ /^[0-9]+$/ {
      if ($1 == self) seen=1
      if ($1 == pid) found=1
      if ($2 == bin || ($2 ~ /\/python[0-9.]*$/ && $3 == bin)) {
        if ($1 == pid) running=1
        else ambiguous=1
      } else if (index($2, "otelcol-contrib") || $2 == "[otelcol-contrib]") ambiguous=1
    }
    END {
      if (!seen || ambiguous || (found && !running)) print "unknown"
      else if (running) print "running"
      else print "absent"
    }') || exit 4
  case "$state" in
    running) kill -0 "$expected" 2>/dev/null || exit 4; echo "otelcol is running" ;;
    absent)
      if [ -n "$expected" ] && { [ -d "/proc/$expected" ] || kill -0 "$expected" 2>/dev/null; }; then exit 4; fi
      echo "otelcol is not running"; exit 3 ;;
    *) exit 4 ;;
  esac
}

case $startStop in
  (start) start ;;
  (stop) stop ;;
  (restart) stop; sleep 2; start ;;
  (status) status ;;
  (*) echo $usage; exit 1 ;;
esac
echo "End $startStop otelcol."
