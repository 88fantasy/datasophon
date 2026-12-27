/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.common.utils;

import com.datasophon.common.Constants;
import com.datasophon.common.enums.ArchType;
import com.datasophon.common.enums.OsType;

import org.apache.commons.lang3.StringUtils;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.io.IoUtil;
import cn.hutool.core.util.StrUtil;

public class ShellUtils {

    private static final Logger logger = LoggerFactory.getLogger(ShellUtils.class);

    /**
     * 执行 shell 命令（通过 sh -c 包装）
     *
     * @param workPath        工作目录（可为 null 或空，表示不切换目录）
     * @param processCmdArgs    命令及其参数列表，例如 ["mkdir", "-p", "tmp"]
     * @param timeoutInSecond 超时时间（秒）
     * @return 执行结果封装对象
     */
    public static ExecResult execWithBash(String workPath, List<String> processCmdArgs, long timeoutInSecond) {
        if (CollectionUtils.isEmpty(processCmdArgs)) {
            throw new IllegalArgumentException("Command must not be null or empty");
        }
        String osName = System.getProperty("os.name").toLowerCase();
        if (osName.contains("windows")) {
            List<String> targets = new ArrayList<>();
            targets.add("cmd");
            targets.add("/c");
            targets.addAll(processCmdArgs);
            return exec(workPath, targets, timeoutInSecond);
        } else {
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (String command : processCmdArgs) {
                if (first) {
                    first = false;
                } else {
                    sb.append(" ");
                }
                if (command.contains(" ")) {
                    String escape = "\"" + command.replace("\"", "\\\"") + "\"";
                    sb.append(escape);
                } else {
                    sb.append(command);
                }
            }
            String cmd = sb.toString();
            return exec(workPath, Arrays.asList("bash", "-c", cmd), timeoutInSecond);
        }
    }

    /**
     * 执行命令，不使用shell执行
     *
     */
    public static ExecResult exec(String workPath, List<String> processCmdArgs, long timeout) {
        return execWithStdin(workPath, processCmdArgs, null, timeout);
    }

    /**
     * 执行命令，通过 stdin 传递输入
     *
     * @param workPath        工作目录（可为 null 或空，表示不切换目录）
     * @param processCmdArgs  命令及其参数列表
     * @param stdinInput      要通过 stdin 传递的输入内容
     * @param timeout         超时时间（秒）
     * @return 执行结果封装对象
     */
    public static ExecResult execWithStdin(String workPath, List<String> processCmdArgs, String stdinInput, long timeout) {
        return execWithOutcome(workPath, processCmdArgs, stdinInput, timeout).result();
    }

    public enum ProcessStatus {
        EXITED, START_FAILED, TIMED_OUT, UNKNOWN
    }

    public record Outcome(ExecResult result, ProcessStatus status, Integer exitCode) {
        public Outcome {
            if ((status == ProcessStatus.EXITED) != (exitCode != null)) {
                throw new IllegalArgumentException("Only an exited process has an exit code");
            }
        }
    }

    public static Outcome execWithOutcome(String workPath, List<String> command, long timeout) {
        return execWithOutcome(workPath, command, null, timeout);
    }

    private static Outcome execWithOutcome(String workPath, List<String> processCmdArgs, String stdinInput, long timeout) {
        if (CollectionUtils.isEmpty(processCmdArgs)) {
            throw new IllegalArgumentException("Command must not be null or empty");
        }

        ExecResult result = new ExecResult();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Process process = null;
        Thread outputReader = null;
        try {
            ProcessBuilder processBuilder = new ProcessBuilder();

            if (StrUtil.isNotBlank(workPath)) {
                processBuilder.directory(new File(workPath));
            }

            processBuilder.command(processCmdArgs);
            processBuilder.redirectErrorStream(true);

            logger.info("exec cmd: {}, workspace: {}", StrUtil.join(" ", processCmdArgs), workPath);
            process = processBuilder.start();

            Process finalProcess = process;
            outputReader = new Thread(() -> {
                try {
                    IoUtil.copy(finalProcess.getInputStream(), out);
                } catch (IORuntimeException ignore) {

                }
            });
            outputReader.setDaemon(true);
            outputReader.start();

            if (stdinInput != null) {
                try (var input = process.getOutputStream()) {
                    input.write(stdinInput.getBytes(StandardCharsets.UTF_8));
                }
            }

            boolean finished;
            if (timeout <= 0) {
                process.waitFor();
                finished = true;
            } else {
                finished = process.waitFor(timeout, TimeUnit.SECONDS);
            }
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                result.setExecOut(out.toString(Charset.defaultCharset()) + "\nCommand timed out after " + timeout + " seconds");
                return new Outcome(result, ProcessStatus.TIMED_OUT, null);
            }
            int code = process.exitValue();
            // 等待读完尾部输出，限制后台子进程继承管道时的等待时间。
            outputReader.join(1000);
            result.setExecResult(code == 0);
            result.setExecOut(out.toString(Charset.defaultCharset()));
            logger.info("exec cmd {} {}", String.join(" ", processCmdArgs), result.isSuccess() ? "success" : "fail");
            return new Outcome(result, ProcessStatus.EXITED, code);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            logger.error("exec cmd fail, cmd: {}, message: {}", String.join(" ", processCmdArgs), e.getMessage(), e);
            StringWriter sw = new StringWriter();
            e.printStackTrace(new PrintWriter(sw));
            result.setExecErrOut(sw.toString());
            return new Outcome(result, failureStatus(process, e), null);
        } finally {
            destroy(process, Thread.currentThread().isInterrupted());
            if (outputReader != null && outputReader.isAlive()) {
                outputReader.interrupt();
            }
        }
    }

    private static ProcessStatus failureStatus(Process process, Exception error) {
        return process == null && error instanceof IOException ? ProcessStatus.START_FAILED : ProcessStatus.UNKNOWN;
    }

    /**
     * @param pathOrCommand 脚本路径或者命令
     */
    public static ExecResult execShell(String pathOrCommand) {
        return execShellWithOutcome(pathOrCommand).result();
    }

    public static Outcome execShellWithOutcome(String pathOrCommand) {
        logger.info("command:{}", pathOrCommand);
        ExecResult result = new ExecResult();
        StringBuilder stringBuffer = new StringBuilder();
        Process ps = null;
        try {
            // 保留单行命令仅读取 stdout 的约定，避免未消费的 stderr 堵塞进程。
            ps = new ProcessBuilder("sh", "-c", pathOrCommand).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            // 只能接收脚本echo打印的数据，并且是echo打印的最后一次数据
            BufferedInputStream in = new BufferedInputStream(ps.getInputStream());
            BufferedReader br = new BufferedReader(new InputStreamReader(in));
            String line;
            while ((line = br.readLine()) != null) {
                stringBuffer.append(line);
                stringBuffer.append(System.lineSeparator());
            }
            // 去除尾部的换行符
            if (stringBuffer.length() > 0 && stringBuffer.charAt(stringBuffer.length() - 1) == '\n') {
                stringBuffer.setLength(stringBuffer.length() - 1);
            }
            in.close();
            br.close();
            String execOut = stringBuffer.toString();
            int exitValue = ps.waitFor();
            if (0 == exitValue) {
                logger.info("exec command: {}, cmd output is : {} {},exitValue:{}", pathOrCommand, System.lineSeparator(), execOut, exitValue);
                result.setExecResult(true);
                result.setExecOut(execOut);
            } else {
                result.setExecOut("call shell failed. error code is :" + exitValue);
                logger.error("exec command {}, cmd out is : {} {},exitValue:{}", pathOrCommand, System.lineSeparator(), execOut, exitValue);
            }

            return new Outcome(result, ProcessStatus.EXITED, exitValue);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            result.setExecOut(e.getMessage());
            logger.error(e.getMessage(), e);
            return new Outcome(result, failureStatus(ps, e), null);
        } finally {
            destroy(ps, Thread.currentThread().isInterrupted());
        }
    }

    // 获取cpu架构 arm或x86
    public static String getCpuArchitecture() {
        try {
            Process ps = Runtime.getRuntime().exec("arch");
            StringBuilder stringBuffer = new StringBuilder();
            int exitValue = ps.waitFor();
            if (0 == exitValue) {
                // 只能接收脚本echo打印的数据，并且是echo打印的最后一次数据
                BufferedInputStream in = new BufferedInputStream(ps.getInputStream());
                BufferedReader br = new BufferedReader(new InputStreamReader(in));
                String line;
                while ((line = br.readLine()) != null) {
                    logger.info("脚本返回的数据如下： {}", line);
                    stringBuffer.append(line);
                }
                in.close();
                br.close();
                return stringBuffer.toString();
            }
        } catch (Exception e) {
            logger.error(e.getMessage(), e);
        }
        return null;
    }

    /**
     * @see #exec(String, List, long)
     * @deprecated
     */
    @Deprecated
    public static ExecResult execWithStatus(String workPath, List<String> command, long timeout) {
        Process process = null;
        ExecResult result = new ExecResult();
        try {
            ProcessBuilder processBuilder = new ProcessBuilder();
            processBuilder.directory(new File(workPath));
            processBuilder.command(command);
            processBuilder.redirectErrorStream(true);
            process = processBuilder.start();
            getOutput(process);
            boolean execResult = process.waitFor(timeout, TimeUnit.SECONDS);
            if (execResult && process.exitValue() == 0) {
                logger.info("exec cmd success, cmd: {}", String.join(" ", command));
                result.setExecResult(true);
                result.setExecOut("script execute success");
            } else {
                result.setExecOut("script execute failed");
            }
            return result;
        } catch (Exception e) {
            result.setExecErrOut(e.getMessage());
            logger.error("exec cmd fail, cmd: {}, message: {}", String.join(" ", command), e.getMessage(), e);
        }
        return result;
    }

    public static ExecResult execWithStatus(String workPath, List<String> command, long timeout, Logger logger) {
        return executeWithExitCode(workPath, command, timeout, logger).result();
    }

    /** Only a completed process has an exit code. Output text is never a status signal. */
    public record Execution(ExecResult result, Integer exitCode, boolean timedOut) {
    }

    public static Execution executeWithExitCode(String workPath, List<String> command, long timeout, Logger logger) {
        logger.info("exec cmd, workdir: {}, commands {}", workPath, StrUtil.join(" ", command));
        Process process = null;
        try {
            process = new ProcessBuilder(command).directory(new File(workPath)).redirectErrorStream(true).start();
            getOutput(workPath, command, process, logger);
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                return new Execution(ExecResult.error("script execute failed"), null, true);
            }
            int code = process.exitValue();
            return new Execution(code == 0 ? ExecResult.success("script execute success")
                    : ExecResult.error("script execute failed"), code, false);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            ExecResult result = new ExecResult();
            result.setExecErrOut(e.getMessage());
            logger.error(e.getMessage(), e);
            return new Execution(result, null, false);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    public static void getOutput(String workPath, List<String> command, Process process, Logger logger) {
        ExecutorService getOutputLogService = Executors.newSingleThreadExecutor();

        getOutputLogService.submit(() -> {
            BufferedReader inReader = null;
            try {
                inReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                String line;
                StringBuilder stringBuffer = new StringBuilder();
                while ((line = inReader.readLine()) != null) {
                    stringBuffer.append(line);
                    stringBuffer.append(System.lineSeparator());
                }
                String out = stringBuffer.toString();
                if (StringUtils.isNotBlank(out)) {
                    out = String.format("执行命令行: %s\n\t workdir: %s\n\t标准输出流输出: %s", StrUtil.join(" ", command), workPath, out);
                    logger.info(out);
                }
            } catch (Exception e) {
                logger.error(e.getMessage(), e);
            } finally {
                IoUtil.close(inReader);
            }
            BufferedReader errorReader = null;
            try {
                errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()));
                String line;
                StringBuilder stringBuffer = new StringBuilder();
                while ((line = errorReader.readLine()) != null) {
                    stringBuffer.append(line);
                    stringBuffer.append(System.lineSeparator());
                }
                String out = stringBuffer.toString();
                if (StringUtils.isNotBlank(out)) {
                    out = String.format("执行命令行: %s\n\t workdir: %s\n\t错误输出流输出: %s", StrUtil.join(" ", command), workPath, out);
                    logger.error(out);
                }
            } catch (Exception e) {
                logger.error(e.getMessage(), e);
            } finally {
                IoUtil.close(errorReader);
            }
        });
        getOutputLogService.shutdown();
    }

    public static void getOutput(Process process) {
        ExecutorService getOutputLogService = Executors.newSingleThreadExecutor();
        getOutputLogService.submit(() -> {
            BufferedReader inReader = null;
            try {
                inReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                String line;
                StringBuilder stringBuffer = new StringBuilder();
                while ((line = inReader.readLine()) != null) {
                    stringBuffer.append(line);
                    stringBuffer.append(System.lineSeparator());
                }
                logger.trace(stringBuffer.toString());
            } catch (Exception e) {
                logger.error(e.getMessage(), e);
            } finally {
                IoUtil.close(inReader);
            }
        });
        getOutputLogService.shutdown();
    }

    public static void destroy(Process process, boolean force) {
        if (process == null) {
            return;
        }
        IOUtils.closeQuietly(process.getInputStream());
        IOUtils.closeQuietly(process.getErrorStream());
        IOUtils.closeQuietly(process.getOutputStream());

        boolean stop = false;
        if (!force) {
            process.destroy();
            try {
                stop = process.waitFor(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignore) {
            }
        }
        if (!stop) {
            process.destroyForcibly();
        }
    }

    public static void addChmod(String path, String chmod) {
        ArrayList<String> command = new ArrayList<>();
        command.add("chmod");
        command.add("-R");
        command.add(chmod);
        command.add(path);
        execWithStatus(Constants.INSTALL_PATH, command, 60, logger);
    }

    public static void addChown(String path, String user, String group) {
        ArrayList<String> command = new ArrayList<>();
        command.add("chown");
        command.add("-R");
        command.add(user + ":" + group);
        command.add(path);
        execWithStatus(Constants.INSTALL_PATH, command, 60, logger);
    }

    public static ArchType getArch() {
        String result = execShell(Constants.OS_ARCH_CMD).getExecOut();
        return OsUtils.getArch(result);
    }

    public static OsType getOs() {
        String result = execShell(Constants.OS_VERSION_CMD).getExecOut();
        return OsUtils.getOs(result);
    }
}
