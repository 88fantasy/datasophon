"""Exercise the downloaded status scripts without requiring a live cluster."""

import hashlib
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

META = Path(__file__).resolve().parent / "raw/meta/datacluster-physical"

# Each entry gives a PID path and a representative command line.
ROLES = {
    "DorisFE": ("fe/bin/fe.pid", "java -cp {home}/fe/lib org.apache.doris.DorisFE"),
    "DorisBE": ("be/bin/be.pid", "{home}/be/lib/doris_be"),
    "ElasticSearch": ("pid/elasticsearch.pid", "java -Des.path.home={home} org.elasticsearch.bootstrap.Elasticsearch"),
    "FlinkHistory": ("flink-hive-historyserver.pid", "java -cp {home}/lib org.apache.flink.runtime.webmonitor.history.HistoryServer"),
    "HiveServer2": ("pid/hiveserver2.pid", "java -cp {home}/lib org.apache.hive.service.server.HiveServer2"),
    "HiveMetaStore": ("pid/hivemetastore.pid", "java -cp {home}/lib org.apache.hadoop.hive.metastore.HiveMetaStore"),
    "NacosServer": (None, "java -Dnacos.home={home} -jar {home}/target/nacos-server.jar"),
    "Nginx": ("nginx/sbin/nginx.pid", "nginx: master process {home}/nginx/sbin/nginx"),
}
for name, user, main in [
    ("JournalNode", "hdfs", "hdfs.qjournal.server.JournalNode"),
    ("NameNode", "hdfs", "hdfs.server.namenode.NameNode"),
    ("DataNode", "hdfs", "hdfs.server.datanode.DataNode"),
    ("ZKFC", "hdfs", "hdfs.tools.DFSZKFailoverController"),
    ("HttpFs", "hdfs", "fs.http.server.HttpFSServerWebServer"),
    ("ResourceManager", "yarn", "yarn.server.resourcemanager.ResourceManager"),
    ("NodeManager", "yarn", "yarn.server.nodemanager.NodeManager"),
    ("HistoryServer", "mapred", "mapreduce.v2.hs.JobHistoryServer"),
]:
    ROLES[name] = (f"pid/hadoop-{user}-{name.lower()}.pid", "java -cp {home}/lib org.apache.hadoop." + main)
for role in ("master", "worker"):
    ROLES["SeaTunnel" + role.title()] = (
        f"pid/seatunnel-{role}.pid",
        "java -Dseatunnel.home={home} seatunnel-engine-" + role
        + " org.apache.seatunnel.core.starter.seatunnel.SeaTunnelServer",
    )


class DownloadStatusTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name).resolve()
        self.env = dict(os.environ, PATH=f"{self.home}:/bin:/usr/bin")
        for cmd in ("ps", "curl", "systemctl"):
            stub = self.home / cmd
            stub.write_text(f'#!/bin/sh\nprintf "%s\\n" "${cmd}_result"\nexit "${{{cmd}_code:-0}}"\n')
            stub.chmod(0o755)

    def prepare(self, service, role):
        runner = role["statusRunner"]
        program = runner["program"]
        src = META / service / "script" / Path(program).name
        dst = self.home / program
        dst.parent.mkdir(exist_ok=True, parents=True)
        if service == "NGINX":
            (self.home / "nginx/sbin").mkdir(parents=True)
        # Redirect only the fixed absolute installation and PID paths to the sandbox.
        dst.write_text(src.read_text().replace("/data/install_datasophon/nginx", str(self.home))
                       .replace("PID_DIR=/tmp", f"PID_DIR={self.home}"))
        shell = "dash" if service == "FLINK" else "bash"
        subprocess.run([shell, "-n", dst], check=True)
        self.cmd = [shell, program, *runner["args"]]

    def check(self, expected, **kwargs):
        proc = subprocess.run(self.cmd, cwd=self.home, env={**self.env, **kwargs},
                              capture_output=True, text=True, timeout=5)
        self.assertEqual(proc.returncode, expected, (self.cmd, proc.stdout, proc.stderr))

    def test_apisix(self):
        self.prepare("APISIX", ddl("APISIX")[0])
        inactive = "LoadState=loaded\nActiveState=inactive\nMainPID=0\nControlPID=0"
        self.check(3, systemctl_result=inactive)
        self.check(4, systemctl_result=inactive, systemctl_code="3")
        self.check(4, systemctl_result=inactive.replace("loaded", "not-found"))
        self.check(4, systemctl_result=inactive.replace("MainPID=0", "MainPID=123"))
        self.check(0, systemctl_result=inactive.replace("inactive", "active").replace("MainPID=0", "MainPID=123"))

    def test_unusable_pid_directory(self):
        self.prepare("HDFS", ddl("HDFS")[0])
        (self.home / "pid").write_text("not a directory")
        self.check(4, ps_result="1 /sbin/init")

    def test_process_checks(self):
        visited = set()
        for service in ("DORIS", "ELASTICSEARCH", "FLINK", "HDFS", "YARN", "HIVE", "NACOS", "NGINX", "SEATUNNEL"):
            for role in ddl(service):
                name = role["name"]
                if name not in ROLES:
                    continue
                visited.add(name)
                source = "HDFS" if service == "YARN" else service
                with self.subTest(name=name):
                    self.prepare(source, role)
                    path, command = ROLES[name]
                    snapshot = "1 /sbin/init\n"
                    live = snapshot + f"{os.getpid()} " + command.format(home=self.home)
                    self.check(3, ps_result=snapshot)
                    self.check(4, ps_result="")
                    self.check(4, ps_result=snapshot, ps_code="3")
                    if path:
                        self.check(4, ps_result=live)  # left-over process with no PID
                        pid = self.home / path
                        pid.parent.mkdir(parents=True, exist_ok=True)
                        pid.symlink_to("missing")
                        self.check(4, ps_result=snapshot)
                        pid.unlink()
                        pid.write_text("invalid\n")
                        self.check(4, ps_result=snapshot)
                        pid.write_text(f"{os.getpid()}\n")
                        self.check(4, ps_result=snapshot)  # a known live PID missing from ps
                        self.check(4, ps_result=snapshot + f"{os.getpid()} /bin/sleep")
                    if name.startswith("Doris"):
                        conf = pid.parent.parent / "conf"
                        conf.mkdir(exist_ok=True)
                        (conf / f"{role['statusRunner']['args'][1]}.conf").write_text(
                            "http_port = 8030\nwebserver_port = 8040\n")
                        self.check(4, ps_result=live, curl_code="3")
                    self.check(0, ps_result=live, curl_result='{"code": 0, "status": "OK"}')
        self.assertEqual(visited, ROLES.keys())

    def test_download_digests(self):
        refs = 0
        for service in ("APISIX", "DORIS", "ELASTICSEARCH", "FLINK", "HDFS", "HIVE", "NACOS", "NGINX", "SEATUNNEL"):
            for role in ddl(service):
                program = (role.get("statusRunner") or {}).get("program")
                for hook in role.get("hooks", []):
                    params = hook["params"]
                    if hook["action"] == "download" and params["to"] == program:
                        refs += 1
                        with self.subTest(role=role["name"]):
                            data = (META / service / params["from"]).read_bytes()
                            self.assertEqual(params["md5"], hashlib.md5(data).hexdigest())
        self.assertEqual(refs, 16)


def ddl(service):
    return json.loads((META / service / "service_ddl.json").read_text())["roles"]


if __name__ == "__main__":
    unittest.main()
