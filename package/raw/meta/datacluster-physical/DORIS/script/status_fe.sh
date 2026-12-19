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
curdir=$(cd "$(dirname "$0")" && pwd -P) || exit 4
pid=$curdir/fe.pid

status() {
  [ "$command" = fe ] || exit 4
  main=org.apache.doris.DorisFE
  # Missing PID alone is inconclusive. Only a successful, independent process scan can prove absence.
  home=$(cd "$curdir/.." && pwd -P) || exit 4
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
  port=$(awk -F= '/^[[:space:]]*http_port[[:space:]]*=/ {gsub(/[[:space:]]/, "", $2); print $2}' "$curdir/../conf/fe.conf") || exit 4
  [[ "$port" =~ ^[0-9]+$ ]] || exit 4
  response=$(curl -fsS --max-time 10 "http://127.0.0.1:$port/api/bootstrap") || exit 4
  [[ "$response" =~ \"code\"[[:space:]]*:[[:space:]]*0[[:space:]]*[,\}] ]] || exit 4
  echo "$command is OK"
}
case $startStop in
  (status)
	  status
	;;
  (*)
    echo $usage
    exit 1
    ;;
esac


echo "End $startStop $command."
