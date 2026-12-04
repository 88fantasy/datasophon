#!/usr/bin/env bash

current_path=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
daemon_script="$current_path/dolphinscheduler-daemon.sh"
state=""

function prepareEnv() {
    local process_name=$1
    source /etc/profile
    local hadoop_conf="$HADOOP_HOME/etc/hadoop"
    # 无 Hadoop 的集群 profile 里仍可能导出 HADOOP_HOME,以配置目录是否存在判定 Hadoop 是否已安装
    if [ -n "$HADOOP_HOME" ] && [ -d "$hadoop_conf" ]; then
        echo "sync hive conf "
        cp "$hadoop_conf/core-site.xml" "$current_path/../$process_name/conf/" || return $?
        cp "$hadoop_conf/hdfs-site.xml" "$current_path/../$process_name/conf/" || return $?
    else
        echo "INFO: hadoop not installed (HADOOP_HOME=${HADOOP_HOME:-unset}); skip syncing hadoop conf"
    fi
}

function execStatus() {
    local process_name=$1
    local output
    output=$("$daemon_script" status "$process_name" 2>&1 || true)
    if [[ "$output" == *"RUNNING"* && "$output" != *"STOP"* ]]; then
        state=0
    elif [[ "$output" == *"STOP"* && "$output" != *"RUNNING"* ]]; then
        state=1
    else
        echo "ERROR: unable to determine $process_name status: $output" >&2
        state=2
    fi
}

function start() {
    local process_name=$1
    prepareEnv "$process_name" || return $?
    execStatus "$process_name"
    if [ "$state" -eq 0 ]; then
        echo "ERROR: $process_name is running" >&2
        return 1
    elif [ "$state" -eq 2 ]; then
        return 2
    fi
    "$daemon_script" start "$process_name"
}

function stop() {
    local process_name=$1
    execStatus "$process_name"
    if [ "$state" -eq 1 ]; then
        echo "ERROR: $process_name is not running" >&2
        return 1
    elif [ "$state" -eq 2 ]; then
        return 2
    fi
    "$daemon_script" stop "$process_name"
}

function status() {
    local process_name=$1
    execStatus "$process_name"
    if [ "$state" -eq 1 ]; then
        echo "INFO: $process_name is not running"
        return 1
    elif [ "$state" -eq 2 ]; then
        return 2
    fi
    echo "INFO: $process_name is running"
}

function restart() {
    local process_name=$1
    execStatus "$process_name"
    if [ "$state" -eq 0 ]; then
        "$daemon_script" stop "$process_name" || return $?
    elif [ "$state" -eq 1 ]; then
        echo "INFO: $process_name is stopped; skip stop"
    else
        return 2
    fi
    start "$process_name"
}

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 {start|stop|status|restart} <role>" >&2
    exit 2
fi

command=$1
process_name=$2
case "$command" in
    start)
        start "$process_name"
        ;;
    stop)
        stop "$process_name"
        ;;
    status)
        status "$process_name"
        ;;
    restart)
        restart "$process_name"
        ;;
    *)
        echo "Usage: $0 {start|stop|status|restart} <role>" >&2
        exit 2
        ;;
esac
