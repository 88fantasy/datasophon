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

usage="Usage: start.sh (start|stop|restart) <command> "

# if no args specified, show usage
if [ $# -le 1 ]; then
  echo $usage
  [ "$1" != status ] || exit 4
  exit 1
fi
startStop=$1
shift
command=$1
SH_DIR=`dirname $0`
export LOG_DIR=$SH_DIR/logs
export PID_DIR=$SH_DIR/pid


log=$LOG_DIR/$command.out
pid=$PID_DIR/$command.pid
ident=$SH_DIR/ident.id

if [ "$startStop" != status ] && [ ! -d "$LOG_DIR" ]; then
  mkdir $LOG_DIR
fi
if [ $command = "hiveserver2" ]
  then
	  cmd="$SH_DIR/bin/hiveserver2"
fi
if [ $command = "hivemetastore" ]
  then
	  cmd="$SH_DIR/bin/hive --service metastore"
fi


start(){
	[ -w "$PID_DIR" ] ||  mkdir -p "$PID_DIR"
  if [ -f $pid ]; then
    if kill -0 `cat $pid` > /dev/null 2>&1; then
      echo $command running as process `cat $pid`.  Stop it first.
      exit 1
    fi
  fi
  if [ $command = "hiveserver2" ]
  then
      /data/install_datasophon/hadoop/bin/hdfs dfs -mkdir -p /user/hive/warehouse
      /data/install_datasophon/hadoop/bin/hdfs dfs -chmod g+w /user/hive/warehouse
  fi
  echo starting $command, logging to $log
  echo "nohup $cmd > $log 2>&1 &"
  nohup $cmd > $log 2>&1 &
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
status() {
  case "$command" in
    hiveserver2) main=org.apache.hive.service.server.HiveServer2 ;;
    hivemetastore) main=org.apache.hadoop.hive.metastore.HiveMetaStore ;;
    *) exit 4 ;;
  esac
  # Missing PID alone is inconclusive. Only a successful, independent process scan can prove absence.
  home=$(cd "$SH_DIR" && pwd -P) || exit 4
  pid_dir=${pid%/*}
  if [ -e "$pid_dir" ] || [ -L "$pid_dir" ]; then
    [ -d "$pid_dir" ] && [ -x "$pid_dir" ] || exit 4
  fi
  target=
  [ ! -L "$pid" ] || exit 4
  if [ -e "$pid" ]; then
    [ -f "$pid" ] || exit 4
    target=$(cat "$pid") || exit 4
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
  (status)
	  status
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