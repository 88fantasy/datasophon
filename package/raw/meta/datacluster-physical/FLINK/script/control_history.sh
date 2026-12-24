#!/bin/sh

usage="Usage: start.sh (start|stop|restart|status) "

# if no args specified, show usage
if [ $# -le 0 ]; then
  echo $usage
  exit 1
fi

current_path=$(cd `dirname $0`;pwd)
startStop=$1
shift

echo "Begin $startStop ......"

export PID_DIR=/tmp
export LOG_DIR=$current_path/log
export STOP_TIMEOUT=3

log=$LOG_DIR/history-start.log
pid=$PID_DIR/flink-hive-historyserver.pid

exec_command_start="$current_path/bin/historyserver.sh start"
exec_command_stop="$current_path/bin/historyserver.sh stop"

start() {

  [ -w "$PID_DIR" ] ||  mkdir -p "$PID_DIR"

  if [ -f $pid ]; then
    if kill -0 `tail -n 1 $pid` > /dev/null 2>&1; then
      echo history running as process `cat $pid`.  Stop it first.
      exit 1
    fi
  fi

  echo starting history

  echo "nohup $exec_command_start > $log 2>&1 &"
  nohup $exec_command_start > $log 2>&1 &
  echo $! > $pid

}

stop() {

  if [ -f $pid ]; then
    TARGET_PID=`tail -n 1 $pid`
    if kill -0 $TARGET_PID > /dev/null 2>&1; then
      echo stopping
      echo "nohup $exec_command_stop > $log 2>&1 &"
      nohup $exec_command_stop > $log 2>&1 &
      sleep $STOP_TIMEOUT
      if kill -0 $TARGET_PID > /dev/null 2>&1; then
        echo "history did not stop gracefully after $STOP_TIMEOUT seconds: killing with kill -9"
        kill -9 $TARGET_PID
      fi
    else
      echo no history to stop
    fi
    rm -f $pid
  else
    echo no history to stop
  fi

}

status() {
  main=org.apache.flink.runtime.webmonitor.history.HistoryServer
  # Missing PID alone is inconclusive. Only a successful, independent process scan can prove absence.
  home=$(cd "$current_path" && pwd -P) || exit 4
  pid_dir=${pid%/*}
  if [ -e "$pid_dir" ] || [ -L "$pid_dir" ]; then
    [ -d "$pid_dir" ] && [ -x "$pid_dir" ] || exit 4
  fi
  target=
  [ ! -L "$pid" ] || exit 4
  if [ -e "$pid" ]; then
    [ -f "$pid" ] || exit 4
    target=$(tail -n 1 "$pid") || exit 4
    case "$target" in ''|0*|*[!0-9]*) exit 4 ;; esac
    [ "$target" -le 2147483647 ] 2>/dev/null || exit 4
  fi
  processes=$(ps -ww -axo pid=,command=) || exit 4
  state=$(printf '%s\n' "$processes" | awk -v target="$target" -v home="$home" -v main="$main" '
    $1 !~ /^[0-9]+$/ || NF < 2 { invalid = 1 }
    $1 == 1 { init = 1 }
    $1 == target { occupied = 1 }
    index($0, main) {
      found = 1
      if ($1 == target && $2 ~ /(^|\/)java$/ && index($0, home "/")) running = 1
    }
    END {
      if (!invalid && init && running) print "running"
      if (!invalid && init && !found && !occupied) print "absent"
    }') || exit 4
  case "$state" in
    absent)
      if [ -n "$target" ] && kill -0 "$target" 2>/dev/null; then exit 4; fi
      exit 3 ;;
    running) kill -0 "$target" 2>/dev/null || exit 4 ;;
    *) exit 4 ;;
  esac
}

case $startStop in
  (start)
    start
    ;;

  (stop)
    stop
    ;;
  (restart)
    stop
    sleep 2s
    start
    ;;
  (status)
    status
    ;;
  (*)
    echo $usage
    exit 1
    ;;

esac

echo "End $startStop history."
