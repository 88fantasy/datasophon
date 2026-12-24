#!/bin/bash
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
echo $SH_DIR
ident=$SH_DIR/ident.id
export LOG_DIR=$SH_DIR/logs
export PID_DIR=$SH_DIR/pid
pid=$PID_DIR/hadoop-hdfs-$command.pid

if [[ "$command" = "namenode"  ||  "$command" = "datanode" || "$command" = "secondarynamenode" ||  "$command" = "journalnode" || "$command" = "zkfc" || "$command" = "httpfs" ]]; then
   cmd=$SH_DIR/bin/hdfs
elif [[ "$command" = "resourcemanager" || "$command" = "nodemanager" ]]; then
   cmd=$SH_DIR/bin/yarn
   pid=$PID_DIR/hadoop-yarn-$command.pid
elif [[ "$command" = "historyserver" ]]; then
   cmd=$SH_DIR/bin/mapred
   pid=$PID_DIR/hadoop-mapred-$command.pid
else
  echo "Error: No command named \'$command' was found."
  [ "$startStop" != status ] || exit 4
  exit 1
fi

start(){
	echo "execute $cmd --daemon start $command"
	$cmd --daemon start $command
	if [ $? -eq 0 ]
    then
		echo "$command start success"
		if [ $command = "namenode" ]
	  then
		  echo "true" > $ident
		fi
	else
		echo "$command start failed"
		exit 1
	fi
}
stop(){
	$cmd --daemon stop $command
	if [ $? -eq 0 ]
    then
		echo "$command stop success"
	else
		echo "$command stop failed"
		exit 1
	fi
}
status() {
  case "$command" in
    namenode) main=org.apache.hadoop.hdfs.server.namenode.NameNode ;;
    secondarynamenode) main=org.apache.hadoop.hdfs.server.namenode.SecondaryNameNode ;;
    datanode) main=org.apache.hadoop.hdfs.server.datanode.DataNode ;;
    journalnode) main=org.apache.hadoop.hdfs.qjournal.server.JournalNode ;;
    zkfc) main=org.apache.hadoop.hdfs.tools.DFSZKFailoverController ;;
    httpfs) main=org.apache.hadoop.fs.http.server.HttpFSServerWebServer ;;
    resourcemanager) main=org.apache.hadoop.yarn.server.resourcemanager.ResourceManager ;;
    nodemanager) main=org.apache.hadoop.yarn.server.nodemanager.NodeManager ;;
    historyserver) main=org.apache.hadoop.mapreduce.v2.hs.JobHistoryServer ;;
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
  state=$(printf '%s\n' "$processes" | awk -v target="$target" -v home="$home" -v main="$main" -v role="$command" '
    $1 !~ /^[0-9]+$/ || NF < 2 { invalid = 1 }
    $1 == 1 { init = 1 }
    $1 == target { occupied = 1 }
    index($0, main) || index($0, "-Dproc_" role " ") {
      found = 1
      if ($1 == target && $2 ~ /(^|\/)java$/ && index($0, main) && index($0, home "/")) running = 1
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