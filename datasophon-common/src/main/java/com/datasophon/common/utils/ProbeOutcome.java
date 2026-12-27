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

import java.util.List;

/** 只解释已核验的 statusRunner 退出码，普通命令的成败不能证明角色状态。 */
public enum ProbeOutcome {
    RUNNING,
    STOPPED,
    UNKNOWN;

    public static final String OTEL_HOME = "otelcol-contrib_0.157.0";

    /** 巡检使用稳定链接，Worker 还须验证链接实际指向的版本和脚本内容。 */
    public static boolean isOtelStatus(List<String> command) {
        return command.equals(List.of("otelcollector/control.sh", "status"))
                || command.equals(List.of(OTEL_HOME + "/control.sh", "status"));
    }

    /** OTELCOLLECTOR 0.157.0/script/control.sh status。1、4 及未声明的值均无明确结论。 */
    public static ProbeOutcome fromOtelStatusExit(int code) {
        return switch (code) {
            case 0 -> RUNNING;
            case 3 -> STOPPED;
            default -> UNKNOWN;
        };
    }
}
