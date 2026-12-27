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

package com.datasophon.api.controller.v2;

import com.datasophon.api.controller.ApiController;
import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.dto.extrepo.RunDagDto;
import com.datasophon.api.dto.v2.DagCommandPageResponse;
import com.datasophon.api.dto.v2.DagCommandResponse;
import com.datasophon.api.master.recovery.CommandJournal;
import com.datasophon.api.master.recovery.CommandJournal.Detail;
import com.datasophon.api.master.recovery.CommandReconciliation;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.security.ImportedReadOnly;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.extrepo.ExtRepoInstallDelegateService;
import com.datasophon.api.vo.extrepo.InstallProgressDAG;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.UserInfoEntity;
import com.datasophon.dao.enums.dag.DagStatus;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

/**
 * v2 DAG 命令相关接口（命令历史列表 + DAG 图数据 + 重新运行）。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v2/cluster/{clusterId}")
public class ClusterDagV2Controller extends ApiController {

    private final DAGService dagService;

    private final ExtRepoInstallDelegateService extRepoInstallDelegateService;

    private final CommandReconciliation reconciliation;
    private final CommandJournal journal;
    private final ClusterManagerGuard guard;

    @GetMapping("/dag/{dagId}/reconciliation")
    public ApiResponse<List<Detail>> details(@PathVariable Integer clusterId, @PathVariable String dagId,
                                             @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        guard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(reconciliation.details(clusterId, dagId));
    }

    @ImportedReadOnly("重新核查命令")
    @PostMapping("/dag/{dagId}/reconciliation")
    public ApiResponse<Void> recheck(@PathVariable Integer clusterId, @PathVariable String dagId,
                                     @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        guard.requireClusterManager(clusterId, user);
        reconciliation.manual(clusterId, dagId);
        return ApiResponse.ok(null);
    }

    // ── 命令历史列表（切片 6a）─────────────────────────────────────

    /**
     * 分页查询集群命令历史列表。
     */
    @GetMapping("/command/list")
    public ApiResponse<DagCommandPageResponse> listCommands(
                                                            @PathVariable Integer clusterId,
                                                            @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user,
                                                            @RequestParam(defaultValue = "1") Integer page,
                                                            @RequestParam(defaultValue = "20") Integer pageSize) {
        var result = DagCommandPageResponse.of(dagService.findDagByPage(clusterId, page, pageSize));
        var pending = reconciliation.byDag(clusterId, result.getRecords().stream().filter(row -> row.getStatus() == DagStatus.RUNNING)
                .map(DagCommandResponse::getId).toList());
        boolean manager = !pending.isEmpty() && guard.canManage(clusterId, user);
        for (DagCommandResponse row : result.getRecords()) {
            if (pending.containsKey(row.getId())) {
                row.setReconciliation(pending.get(row.getId()).getFirst());
                row.setCanReconcile(manager);
            }
        }
        return ApiResponse.ok(result);
    }

    // ── DAG 图可视化（切片 6b）────────────────────────────────────

    /**
     * 获取指定 DAG 的节点/边/状态数据（用于前端 x6 图渲染）。
     */
    @GetMapping("/dag/{dagId}/graph")
    public ApiResponse<InstallProgressDAG> getDagGraph(
                                                       @PathVariable Integer clusterId,
                                                       @PathVariable String dagId,
                                                       @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        List<Detail> details = reconciliation.details(clusterId, dagId);
        var graph = extRepoInstallDelegateService.getDeployProgressDAG2(dagId);
        graph.setJournaled(journal.enrolled(dagId));
        if (!details.isEmpty() && graph.getNodes() != null) {
            graph.setCanReconcile(guard.canManage(clusterId, user));
            for (var node : graph.getNodes()) {
                details.stream().filter(detail -> node.getId().equals(detail.nodeId())).findFirst().ifPresent(detail -> {
                    node.setReconciliation(detail);
                    node.setRoles(List.of());
                    node.setExecutionLog(null);
                });
            }
        }
        return ApiResponse.ok(graph);
    }

    /**
     * 重新运行指定 DAG（restart=true 跳过已成功节点）。
     */
    @ImportedReadOnly("重新下发 DAG")
    @PostMapping("/dag/{dagId}/redeploy")
    public ApiResponse<Void> redeployDag(
                                         @PathVariable Integer clusterId,
                                         @PathVariable String dagId) {
        RunDagDto dto = new RunDagDto();
        dto.setDagId(dagId);
        dto.setRestart(true);
        extRepoInstallDelegateService.redeploy(dto);
        return ApiResponse.ok(null);
    }
}
