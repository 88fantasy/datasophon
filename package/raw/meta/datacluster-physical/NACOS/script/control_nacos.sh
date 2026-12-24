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

usage="Usage: control_nacos.sh (start|stop|restart) <command>"

# if no args specified, show usage
if [ $# -le 1 ]; then
  echo $usage
  [ "$1" != status ] || exit 4
  exit 1
fi
startStop=$1
shift
command=$1
NACOS_DIR=$(cd `dirname $0`;pwd)
export LOG_DIR=$NACOS_DIR/logs
export PID_DIR=$NACOS_DIR/pid

export HOSTNAME=`hostname`


if [ "$startStop" != status ] && [ ! -d "$LOG_DIR" ]; then
  mkdir $LOG_DIR
fi

restart(){
	stop
	sleep 10
	start
}
status() {
  [ "$command" = standalone ] || exit 4
  home=$(cd "$(dirname "$0")/.." && pwd -P) || exit 4
  processes=$(ps -ww -axo pid=,command=) || exit 4
  result=$(printf '%s\n' "$processes" | awk -v home="$home" '
    $1 !~ /^[0-9]+$/ || NF < 2 { invalid = 1 }
    $1 == 1 { init = 1 }
    index($0, "-Dnacos.home=") || index($0, "/target/nacos-server.jar") {
      found = 1
      if ($2 ~ /(^|\/)java$/ && index($0, "-Dnacos.home=" home " ") && index($0, home "/target/nacos-server.jar")) pid = $1
    }
    END {
      if (!invalid && init && !found) print "absent"
      if (!invalid && init && pid) print pid
    }') || exit 4
  case "$result" in
    absent) exit 3 ;;
    ''|0*|*[!0-9]*) exit 4 ;;
    *) kill -0 "$result" 2>/dev/null || exit 4 ;;
  esac
}

case $startStop in
  (start)
    start;;
  (stop)
    stop;;
  (status)
  	status;;
  (restart)
	  restart;;
  (*)
    echo $usage
    exit 1
    ;;
esac


echo "End $startStop $command."