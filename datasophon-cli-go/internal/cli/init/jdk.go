package initcmd

import (
	"fmt"
	"path"

	"github.com/88fantasy/datasophon/datasophon-cli-go/internal/executor"
	"github.com/88fantasy/datasophon/datasophon-cli-go/internal/shellutil"
)

// 解压并检查实际的 Java 可执行文件后才能替换别名，避免损坏控制节点已有的 JDK。
func installJDKArchive(exec executor.Executor, tarPath, installPath, extractDir, javaHome string) error {
	root := shellutil.Quote(installPath)
	target := shellutil.Quote(path.Join(installPath, extractDir))
	alias := shellutil.Quote(javaHome)
	unpack := fmt.Sprintf("mkdir -p %s && tar -zxf %s -C %s && test -x %s/bin/java",
		root, shellutil.Quote(tarPath), root, target)
	if result := exec.ExecShell(unpack); !result.Success {
		return fmt.Errorf("解压或校验 JDK 安装包 %s 失败: %s", tarPath, result.ErrOutput)
	}
	link := fmt.Sprintf("rm -rf %s && ln -s %s %s && test -x %s/bin/java", alias, target, alias, alias)
	if result := exec.ExecShell(link); !result.Success {
		return fmt.Errorf("创建或校验 JDK 软链 %s 失败: %s", javaHome, result.ErrOutput)
	}
	return nil
}
