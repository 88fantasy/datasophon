#!/bin/sh

if [ "$1" = status ]; then
  root=$(cd "$(dirname "$0")/.." && pwd) || exit 4
  mounts=$(findmnt -rn -o TARGET,FSTYPE) || exit 4
  mounted=0
  absent=0
  check_mount() {
    case "$1" in
      /*) ;;
      *) exit 4 ;;
    esac
    [ -d "$1" ] && [ -x "$1" ] || exit 4
    path=$(cd -P "$1" && pwd) || exit 4
    case "$path" in *[!a-zA-Z0-9_./-]*) exit 4 ;; esac
    type=$(printf '%s\n' "$mounts" | awk -v path="$path" '
      $1 == "/" { root = 1 }
      $1 == path { print $2 }
      END { if (!root) exit 1 }
    ') || exit 4
    case "$type" in
      fuse.juicefs)
        "$root/juicefs" info "$path" >/dev/null 2>&1 || exit 4
        mounted=1 ;;
      '') absent=1 ;;
      *) exit 4 ;;
    esac
  }
<#list juicefsMounts as item>
  check_mount '${item.path?replace("'", "'\\''")}'
</#list>
  case "$mounted$absent" in
    10) exit 0 ;;
    01) exit 3 ;;
    *) exit 4 ;;
  esac
fi
# DDH_STATUS_END

usage="Usage: start.sh (start|stop|restart|status) "

# if no args specified, show usage
if [ $# -le 0 ]; then
  echo $usage
  exit 1
fi

BIN_PATH=$(cd `dirname $0`; pwd)
cd `dirname $0`
cd ..
current_path=`pwd`
startStop=$1
shift

echo "Begin $startStop ......"


export LOG_DIR=$current_path/logs

if [ ! -d "$LOG_DIR" ]; then
  mkdir $LOG_DIR
fi


start() {

  echo "start juicefs"

<#list juicefsMounts as item>
  $current_path/juicefs mount "${juicefsMeta}" ${item.path} -d --log=$LOG_DIR/${item.log} --metrics=0.0.0.0:${juicefsJmxPort}
</#list>

}

stop() {
  echo "stop juicefs"
<#list juicefsMounts as item>
  $current_path/juicefs umount ${item.path} -f
</#list>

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
  (*)
    echo $usage
    exit 1
    ;;

esac

echo "End $startStop juicefs."




