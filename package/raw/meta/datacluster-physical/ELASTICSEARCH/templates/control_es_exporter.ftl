#!/bin/bash
#
#  Licensed to the Apache Software Foundation (ASF) under one or more
#  contributor license agreements.  See the NOTICE file distributed with
#  this work for additional information regarding copyright ownership.
#  The ASF licenses this file to You under the Apache License, Version 2.0
#  (the "License"); you may not use this file except in compliance with
#  the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
#  limitations under the License.
#

if [ "$1" = status ]; then
  base_dir=$(cd "$(dirname "$0")" && pwd) || exit 4
  [ "$2" = es_exporter ] || exit 4
  binary=$base_dir/elasticsearch_exporter
  pid=$base_dir/pid/es_exporter.pid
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

usage="Usage: start.sh (start|stop|restart) <command> "

# if no args specified, show usage
if [ $# -le 1 ]; then
  echo $usage
  exit 1
fi
startStop=$1
shift
command=$1
SH_DIR=$(cd `dirname $0`;pwd)

export LOG_DIR=$SH_DIR/logs
export PID_DIR=$SH_DIR/pid

export HOSTNAME=`hostname`

log=$LOG_DIR/$command-$HOSTNAME.out
pid=$PID_DIR/$command.pid


if [ ! -d "$LOG_DIR" ]; then
  mkdir $LOG_DIR
fi

start(){
	[ -w "$PID_DIR" ] ||  mkdir -p "$PID_DIR"
  if [ -f $pid ]; then
    if kill -0 `cat $pid` > /dev/null 2>&1; then
      echo $command running as process `cat $pid`.  Stop it first.
      exit 1
    fi
  fi
  echo starting $command, logging to $log
  # --es.uri=<proto>://<user>:<password>@<host>:<port>。password包含特殊字符,需要URLEncoder.encode("password")编码
  exec_command="$SH_DIR/elasticsearch_exporter --es.all --es.indices --collector.clustersettings --es.indices_settings --es.shards --collector.snapshots --es.timeout=10s --web.listen-address=:${esExporterPort} --web.telemetry-path=/metrics --es.uri http://elastic:dafU%26%25Ukabm12@${"$"}{HOSTNAME}:9200"
  echo "nohup $exec_command > $log 2>&1 &"
  nohup $exec_command > $log 2>&1 &
  echo $! > $pid

}
stop(){
	if [ -f $pid ]; then
        TARGET_PID=`cat $pid`
        if kill -0 $TARGET_PID > /dev/null 2>&1; then
          echo stopping $command
          kill $TARGET_PID
          sleep 3s
          if kill -0 $TARGET_PID > /dev/null 2>&1; then
            echo "$command did not stop gracefully after 3 seconds: killing with kill -9"
            kill -9 $TARGET_PID
          fi
        else
          echo no $command to stop
        fi
        rm -f $pid
      else
        echo no $command to stop
      fi
}
restart(){
	stop
	sleep 10
	start
}
case $startStop in
  (start)
    start
    ;;
  (stop)
    stop
      ;;
  (restart)
	  restart
      ;;
  (*)
    echo $usage
    exit 1
    ;;
esac


echo "End $startStop $command."
