package initcmd

import (
	"os"
	"os/exec"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"github.com/88fantasy/datasophon/datasophon-cli-go/internal/executor"
)

func TestInitJdk8_AlreadyInstalledOutsidePath(t *testing.T) {
	exec := &recordingExec{existPaths: map[string]bool{"/usr/local/jdk8/bin/java": true}}
	require.NoError(t, (&InitJdk8{}).doRun(exec))
	assert.Empty(t, exec.commands, "已有 JDK 8 时不应依赖 PATH 或重写控制节点的配置")
}

func TestInitJdk_StopsBeforeReplacingAliasOnFailedExtraction(t *testing.T) {
	for name, run := range map[string]func(executor.Executor) error{
		"jdk8":  (&InitJdk8{PackagePath: "/packages", InstallPath: "/install"}).doRun,
		"jdk17": (&InitJdk17{PackagePath: "/packages", InstallPath: "/install"}).doRun,
		"jdk21": (&InitJdk21{PackagePath: "/packages", InstallPath: "/install"}).doRun,
	} {
		t.Run(name, func(t *testing.T) {
			exec := &recordingExec{failCmds: []string{"tar -zxf"}}
			require.Error(t, run(exec))
			assert.True(t, hasCmd(exec.commands, "tar -zxf"))
			assert.False(t, hasCmd(exec.commands, "ln -s"))
			assert.False(t, hasCmd(exec.commands, "sed -i"))
		})
	}
}

func TestInstallJDKArchive_ValidatesExecutableBeforeReplacingAlias(t *testing.T) {
	root := t.TempDir()
	archive := filepath.Join(root, "jdk.tar.gz")
	source := filepath.Join(root, "jdk", "bin")
	require.NoError(t, os.MkdirAll(source, 0o755))
	require.NoError(t, os.WriteFile(filepath.Join(source, "java"), []byte("#!/bin/sh\n"), 0o755))
	require.NoError(t, exec.Command("tar", "-czf", archive, "-C", root, "jdk").Run())

	local := executor.NewLocalExecutor(false)
	install := filepath.Join(root, "node's install")
	alias := filepath.Join(root, "jdk17")
	require.NoError(t, os.Symlink("old", alias))
	require.Error(t, installJDKArchive(local, archive, install, "missing", alias))
	target, err := os.Readlink(alias)
	require.NoError(t, err)
	assert.Equal(t, "old", target)

	require.NoError(t, installJDKArchive(local, archive, install, "jdk", alias))
	target, err = os.Readlink(alias)
	require.NoError(t, err)
	assert.Equal(t, filepath.Join(install, "jdk"), target)
	require.FileExists(t, filepath.Join(alias, "bin", "java"))
}
