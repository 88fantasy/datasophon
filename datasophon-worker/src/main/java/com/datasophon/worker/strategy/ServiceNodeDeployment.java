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

package com.datasophon.worker.strategy;

import com.datasophon.common.Constants;
import com.datasophon.common.command.BaseCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Performs bounded program-directory transitions for one physical-service upgrade attempt. */
public class ServiceNodeDeployment {

    public static final String OWNER_MARKER = ".datasophon-service-upgrade-owner";
    static final String STATE_DIRECTORY = ".datasophon-node-deployments";

    private static final String DEFAULT_SERVICE_NAME = "DS";
    private static final ObjectMapper NODE_STATE_MAPPER = new ObjectMapper();
    private static final ConcurrentHashMap<Path, ReentrantReadWriteLock> GLOBAL_GATES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ServiceGateKey, ReentrantReadWriteLock> SERVICE_GATES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, SharedFileLockCoordinator> SHARED_FILE_LOCKS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> HELD_NODE_LOCK = new ThreadLocal<>();
    private static final String STATE_KEY = "state";
    private static final String RESERVED = "RESERVED";
    private static final String INSTALLED = "INSTALLED";
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,254}");
    private static final Pattern VERSION_IN_DIRECTORY = Pattern.compile("(?:^|[-._])([0-9]+\\.[0-9]+\\.[0-9]+)(?:-bin)?$");

    private final Path installRoot;

    public ServiceNodeDeployment() {
        this(Paths.get(Constants.INSTALL_PATH));
    }

    ServiceNodeDeployment(Path installRoot) {
        this.installRoot = installRoot.toAbsolutePath().normalize();
    }

    public ServiceUpgradeReply execute(ServiceUpgradeRequest request) {
        return execute(request, LoggerFactory.getLogger(ServiceNodeDeployment.class), () -> false);
    }

    public ServiceUpgradeReply execute(ServiceUpgradeRequest request, BooleanSupplier cancelled) {
        return execute(request, LoggerFactory.getLogger(ServiceNodeDeployment.class), cancelled);
    }

    public ServiceUpgradeReply execute(ServiceUpgradeRequest request, Logger logger, BooleanSupplier cancelled) {
        Logger effectiveLogger = logger != null ? logger : LoggerFactory.getLogger(ServiceNodeDeployment.class);
        String upgradeId = request == null ? "" : request.getUpgradeId();
        String sha256 = request == null ? "" : request.getTargetPackageSha256();
        try {
            if (cancelled == null) {
                throw new RejectedException("取消状态探针不能为空");
            }
            RequestData data = validate(request);
            if (!Files.isDirectory(installRoot)) {
                throw new RejectedException("Worker 安装根目录不存在");
            }
            boolean exclusive = data.operation != ServiceUpgradeOperation.INSPECT_NODE;
            return withNodeOperationLock(installRoot, data.serviceName, exclusive, () -> {
                if (cancelled.getAsBoolean()) {
                    return reply(ServiceUpgradeResult.REJECTED, upgradeId, sha256,
                            "请求在获取节点锁后已取消，未更改程序目录或软链");
                }
                return switch (data.operation) {
                    case PREPARE_NODE -> prepare(data);
                    case INSPECT_NODE -> inspect(data);
                    default -> restore(data);
                };
            });
        } catch (RejectedException e) {
            return reply(ServiceUpgradeResult.REJECTED, upgradeId, sha256, e.getMessage());
        } catch (Exception e) {
            effectiveLogger.error("Service node deployment result is indeterminate for upgrade {}: {}",
                    upgradeId, e.getMessage(), e);
            return reply(ServiceUpgradeResult.INDETERMINATE, upgradeId, sha256, "节点目录操作结果不确定：" + e.getMessage());
        }
    }

    private ServiceUpgradeReply inspect(RequestData data) throws IOException, RejectedException {
        Path state = existingStateFile(data.upgradeId);
        if (state == null) {
            Record pristine = plan(data);
            return nodeReply(ServiceUpgradeResult.NODE_UNTOUCHED, data.upgradeId, data.sha256, "节点仍保持原状，未重放 PREPARE", pristine);
        }
        Record record = readRecord(state);
        assertSameAttempt(record, data);
        if ("RESTORED".equals(record.phase)) {
            verifyRestored(record);
            return nodeReply(ServiceUpgradeResult.NODE_RESTORED, data.upgradeId, data.sha256, "节点恢复原状已只读核实", record);
        }
        if (!"PREPARED".equals(record.phase)) {
            throw new IOException("节点日志处于未完成转换阶段，不能认定节点状态");
        }
        Path target = child(record.targetInstallDir);
        if (!matchesOwner(target, record.upgradeId, record.sha256)
                || record.targetFileKey.isEmpty() || !record.targetFileKey.equals(fileKey(target))) {
            throw new IOException("节点目标目录身份与日志不一致");
        }
        Path link = child(record.stableLink);
        String targetState = ownerState(target);
        if (!RESERVED.equals(targetState) && !INSTALLED.equals(targetState)) {
            throw new IOException("节点目标目录归属状态无效");
        }
        boolean noLink = Files.notExists(link, LinkOption.NOFOLLOW_LINKS);
        if (!noLink
                && (!Files.isSymbolicLink(link) || !resolveLinkTarget(link, Files.readSymbolicLink(link)).equals(target)
                        || !INSTALLED.equals(targetState))) {
            throw new IOException("节点稳定软链与目标身份不一致");
        }
        if (record.nodeKind == ServiceNodeKind.EXISTING) {
            requireSourceIdentity(child(record.previousInstallDir), record);
        }
        ServiceUpgradeReply prepared = nodeReply(ServiceUpgradeResult.NODE_PREPARED, data.upgradeId, data.sha256,
                "节点归属与原状已只读核实", record);
        if (noLink && RESERVED.equals(targetState)) {
            Path marker = resolveExistingOwnerMarker(target);
            try (var entries = Files.list(target)) {
                boolean onlyOwnerMarker = marker != null && entries.limit(2).toList().equals(List.of(marker));
                return prepared.toBuilder().setTargetInstallReserved(onlyOwnerMarker).build();
            }
        }
        return prepared;
    }

    /** Read-only status of a retained source directory, even after the unversioned home was renamed. */
    public <T> T withSourceRoleInspection(com.datasophon.common.command.ServiceRoleOperateCommand command,
                                          Callable<T> action) throws Exception {
        var identity = command.getDsCommandIdentity();
        if (identity == null || command.getUpgradeId() != null) {
            return withCommandOwnership(installRoot, command.getServiceName(), command.getUpgradeId(),
                    command.getExpectedPackageSha256(), command.getDecompressPackageName(),
                    DolphinSchedulerRoleStopVerifier.supports(command), checkedOwnerAction(installRoot, command, action));
        }
        if (command.getServiceName() == null || command.getServiceName().isBlank()
                || !Objects.equals(command.getClusterId(), identity.clusterId())) {
            throw new RejectedException("源角色状态请求与执行身份不匹配");
        }
        return withNodeOperationLock(installRoot, command.getServiceName(), false, () -> {
            Path state = existingStateFile(identity.upgradeId());
            String original = command.getDecompressPackageName();
            if (state == null) {
                return action.call();
            }
            Record record = readRecord(state);
            ServiceUpgradeRequest source = ServiceUpgradeRequest.newBuilder()
                    .setServiceName(normalizeServiceName(command.getServiceName()))
                    .setUpgradeId(identity.upgradeId())
                    .setClusterId(identity.clusterId())
                    .setServiceInstanceId(identity.serviceInstanceId())
                    .setCurrentInstallDir(original == null ? "" : original)
                    .setSourceProgramVersion(record.sourceProgramVersion)
                    .setTargetPackageSha256(record.sha256)
                    .build();
            ServiceUpgradeRequest resolved = resolveInspectionSource(source);
            command.setDecompressPackageName(resolved.getCurrentInstallDir());
            try {
                return action.call();
            } finally {
                command.setDecompressPackageName(original);
            }
        });
    }

    public boolean hasStateForUpgrade(String upgradeId) {
        return upgradeId != null && COMPONENT.matcher(upgradeId).matches() && existingStateFile(upgradeId) != null;
    }

    public <T> T withUnpreparedRecoverySource(DsCommandExecutionJournal.RecoveryGrant grant, Callable<T> action) throws Exception {
        return withNodeOperationLock(installRoot, grant.spec().serviceName(), false, () -> {
            if (existingStateFile(grant.identity().upgradeId()) != null
                    || !Files.notExists(child(grant.spec().targetInstallDir()), LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("Recovery source stop requires an untouched node");
            }
            return action.call();
        });
    }

    public <T> T withRestoredRecoverySource(DsCommandExecutionJournal.RecoveryGrant grant, Callable<T> action) throws Exception {
        return withNodeOperationLock(installRoot, grant.spec().serviceName(), false, () -> {
            assertRecoverySourceReady(grant);
            return action.call();
        });
    }

    public void assertReadyToStartRestoredSource(DsCommandExecutionJournal.RecoveryGrant grant) throws Exception {
        withRestoredRecoverySource(grant, () -> null);
    }

    private void assertRecoverySourceReady(DsCommandExecutionJournal.RecoveryGrant grant) throws IOException, RejectedException {
        var spec = grant.spec();
        if (spec.nodeKind() != ServiceNodeKind.EXISTING) {
            throw new RejectedException("Added nodes have no source role to start");
        }
        Path state = existingStateFile(grant.identity().upgradeId());
        if (state != null) {
            Record record = readRecord(state);
            if (!record.upgradeId.equals(grant.identity().upgradeId()) || record.clusterId != grant.identity().clusterId()
                    || record.serviceInstanceId != grant.identity().serviceInstanceId() || !record.serviceName.equals(spec.serviceName())
                    || !record.sha256.equals(spec.targetPackageSha256()) || !record.currentInstallDir.equals(spec.currentInstallDir())
                    || !record.targetInstallDir.equals(spec.targetInstallDir()) || !record.stableLink.equals(spec.stableLink())
                    || record.nodeKind != spec.nodeKind() || !"RESTORED".equals(record.phase)) {
                throw new RejectedException("Recovery source is not durably restored");
            }
            verifyRestored(record);
        } else {
            Path source = child(spec.currentInstallDir());
            Path link = child(spec.stableLink());
            if (!Files.notExists(child(spec.targetInstallDir()), LinkOption.NOFOLLOW_LINKS)
                    || !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) || !Files.isSymbolicLink(link)
                    || !resolveLinkTarget(link, Files.readSymbolicLink(link)).equals(source)) {
                throw new RejectedException("Recovery source is not physically untouched");
            }
        }
    }

    /** Only the retained source of an unrestored node may use the process-only inspection. */
    public static boolean requiresRetainedSourceInspection(com.datasophon.common.command.ServiceRoleOperateCommand command) throws IOException {
        if (command.getDsCommandIdentity() == null || command.getUpgradeId() != null) {
            return false;
        }
        ServiceNodeDeployment deployment = new ServiceNodeDeployment();
        Path state = deployment.existingStateFile(command.getDsCommandIdentity().upgradeId());
        return state != null && !"RESTORED".equals(deployment.readRecord(state).phase);
    }

    /** Resolves and uses the original program directory under the same lock as prepare and restore. */
    public <T> T withInspectionSource(ServiceUpgradeRequest request, Function<ServiceUpgradeRequest, T> action) throws Exception {
        ServiceUpgradeOperation operation = request.getOperation();
        if (operation != ServiceUpgradeOperation.INSPECT_SCHEMA
                && operation != ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE
                && operation != ServiceUpgradeOperation.MIGRATE_SCHEMA
                && operation != ServiceUpgradeOperation.INITIALIZE_SCHEMA
                && operation != ServiceUpgradeOperation.VERIFY_SCHEMA) {
            return action.apply(request);
        }
        if (!COMPONENT.matcher(request.getUpgradeId()).matches()) {
            throw new RejectedException("升级 ID 不是有效的单段标识");
        }
        boolean exclusive = operation == ServiceUpgradeOperation.MIGRATE_SCHEMA
                || operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA;
        String serviceName = normalizeServiceName(request.getServiceName());
        // VERIFY_SCHEMA 检查的是目标目录，新增节点没有旧程序目录，不能走 resolveInspectionSource。
        boolean skipSourceResolve = operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA
                || operation == ServiceUpgradeOperation.VERIFY_SCHEMA;
        return withNodeOperationLock(installRoot, serviceName, exclusive, () -> action.apply(
                skipSourceResolve ? request : resolveInspectionSource(request)));
    }

    private ServiceUpgradeRequest resolveInspectionSource(ServiceUpgradeRequest request) throws IOException, RejectedException {
        Path statePath = existingStateFile(request.getUpgradeId());
        if (statePath == null) {
            return request;
        }
        if (!Files.isRegularFile(statePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Worker 节点部署日志不可读");
        }
        Record record = readRecord(statePath);
        if (record.nodeKind != ServiceNodeKind.EXISTING) {
            throw new RejectedException("新增节点没有旧程序目录可供 schema 检查");
        }
        String requestedService = normalizeServiceName(request.getServiceName());
        if (!record.upgradeId.equals(request.getUpgradeId())
                || !record.serviceName.equalsIgnoreCase(requestedService)
                || record.clusterId != request.getClusterId()
                || record.serviceInstanceId != request.getServiceInstanceId()
                || !record.currentInstallDir.equals(request.getCurrentInstallDir())
                || !record.sourceProgramVersion.equals(request.getSourceProgramVersion())
                || (!request.getTargetInstallDir().isBlank() && !record.targetInstallDir.equals(request.getTargetInstallDir()))
                || (!request.getTargetPackageSha256().isBlank() && !record.sha256.equalsIgnoreCase(request.getTargetPackageSha256()))) {
            throw new RejectedException("原库检查请求与节点部署日志身份不一致");
        }
        Path source = child(record.currentInstallDir);
        Path retained = child(record.previousInstallDir);
        Path inspectionSource = source;
        if (!source.equals(retained) && !Files.notExists(retained, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("原程序目录与保留目录同时存在，无法确认原库配置来源");
            }
            inspectionSource = retained;
        }
        try {
            requireSourceIdentity(inspectionSource, record);
        } catch (IOException e) {
            throw new RejectedException(e.getMessage());
        }
        return inspectionSource.equals(source)
                ? request
                : request.toBuilder().setCurrentInstallDir(record.previousInstallDir).build();
    }

    /** Runs an upgrade role command under the node lock after rechecking target ownership. */
    public static <T> T withUpgradeOwnership(BaseCommand command, Callable<T> action) throws Exception {
        return withUpgradeOwnership(Paths.get(Constants.INSTALL_PATH), command, action);
    }

    static <T> T withUpgradeOwnership(Path root, BaseCommand command, Callable<T> action) throws Exception {
        if (command == null) {
            throw new IllegalArgumentException("服务角色命令不能为空");
        }
        return withCommandOwnership(root, command.getServiceName(), command.getUpgradeId(),
                command.getExpectedPackageSha256(), command.getDecompressPackageName(), false, checkedOwnerAction(root, command, action));
    }

    public static <T> T withUpgradeStopOwnership(com.datasophon.common.command.ServiceRoleOperateCommand command,
                                                 Callable<T> action) throws Exception {
        return withUpgradeStopOwnership(Paths.get(Constants.INSTALL_PATH), command, action);
    }

    static <T> T withUpgradeStopOwnership(Path root, com.datasophon.common.command.ServiceRoleOperateCommand command,
                                          Callable<T> action) throws Exception {
        if (command == null) {
            throw new IllegalArgumentException("服务角色命令不能为空");
        }
        return withCommandOwnership(root, command.getServiceName(), command.getUpgradeId(),
                command.getExpectedPackageSha256(), command.getDecompressPackageName(),
                DolphinSchedulerRoleStopVerifier.supports(command), checkedOwnerAction(root, command, action));
    }

    /** Only the authorized recovery-stop caller may admit a reserved Collector target. */
    public <T> T withRecoveryUpgradeStopOwnership(com.datasophon.common.command.ServiceRoleOperateCommand command,
                                                  boolean allowOtelReserved, Callable<T> action) throws Exception {
        if (command == null) {
            throw new IllegalArgumentException("服务角色命令不能为空");
        }
        return withCommandOwnership(installRoot, command.getServiceName(), command.getUpgradeId(),
                command.getExpectedPackageSha256(), command.getDecompressPackageName(),
                DolphinSchedulerRoleStopVerifier.supports(command) || (allowOtelReserved && OtelCollectorRoleStopVerifier.supports(command)),
                checkedOwnerAction(installRoot, command, action));
    }

    public boolean isReservedUpgradeTarget(com.datasophon.common.command.ServiceRoleOperateCommand command) throws IOException {
        return isReservedUpgradeTarget(installRoot, command);
    }

    /** Read-only, strict six-dimensional ownership and inode proof for the reserved recovery target. */
    String verifyReservedRecoveryTarget(DsCommandExecutionJournal.RecoveryGrant grant) throws IOException {
        Path target = child(grant.spec().targetInstallDir());
        Path marker = target.resolve(OWNER_MARKER);
        if (Files.isSymbolicLink(target) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("恢复目标目录或归属标记无效");
        }
        Properties owner = readOwner(target);
        if (!RESERVED.equals(owner.getProperty(STATE_KEY))
                || !grant.identity().upgradeId().equals(owner.getProperty("upgradeId"))
                || !grant.spec().targetPackageSha256().equals(owner.getProperty("targetPackageSha256"))
                || !grant.spec().serviceName().equals(owner.getProperty("serviceName"))
                || !Integer.toString(grant.identity().clusterId()).equals(owner.getProperty("clusterId"))
                || !Integer.toString(grant.identity().serviceInstanceId()).equals(owner.getProperty("serviceInstanceId"))
                || !grant.spec().targetInstallDir().equals(owner.getProperty("targetInstallDir"))) {
            throw new IOException("恢复目标归属与固定授权不一致");
        }
        Path states = installRoot.resolve(STATE_DIRECTORY);
        Path state = states.resolve(grant.identity().upgradeId() + ".properties");
        if (Files.isSymbolicLink(states) || Files.isSymbolicLink(state) || !Files.isRegularFile(state, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("恢复目标缺少可信节点部署日志");
        }
        Record record = readRecord(state);
        String key = fileKey(target);
        if (!("PREPARED".equals(record.phase) || "TARGET_RESERVED".equals(record.phase))
                || !record.upgradeId.equals(grant.identity().upgradeId()) || !record.sha256.equals(grant.spec().targetPackageSha256())
                || !record.serviceName.equals(grant.spec().serviceName()) || record.clusterId != grant.identity().clusterId()
                || record.serviceInstanceId != grant.identity().serviceInstanceId() || !record.targetInstallDir.equals(grant.spec().targetInstallDir())
                || record.targetFileKey == null || record.targetFileKey.isBlank() || key.isBlank() || !record.targetFileKey.equals(key)) {
            throw new IOException("恢复目标节点状态或目录inode不一致");
        }
        return key;
    }

    public static <T> T withUpgradeOwnership(InstallServiceRoleCommand command, Callable<T> action) throws Exception {
        if (command == null) {
            throw new IllegalArgumentException("安装命令不能为空");
        }
        Path root = Paths.get(Constants.INSTALL_PATH);
        return withCommandOwnership(root, command.getServiceName(), command.getUpgradeId(),
                command.getExpectedPackageSha256(), command.getDecompressPackageName(), true, checkedOwnerAction(root, command, () -> {
                    if (!Objects.equals(command.getNormalPkgDir(), command.getDecompressPackageName())) {
                        rejectMissingUpgradeIdForAttempt(root, command.getServiceName(), command.getUpgradeId(),
                                command.getExpectedPackageSha256(), command.getNormalPkgDir());
                    }
                    return action.call();
                }));
    }

    public static <T> T withUpgradeOwnership(GenerateServiceConfigCommand command, Callable<T> action) throws Exception {
        if (command == null) {
            throw new IllegalArgumentException("配置命令不能为空");
        }
        return withCommandOwnership(Paths.get(Constants.INSTALL_PATH), command.getServiceName(), command.getUpgradeId(),
                command.getExpectedPackageSha256(), command.getDecompressPackageName(), false,
                checkedOwnerAction(Paths.get(Constants.INSTALL_PATH), command, action));
    }

    private static <T> Callable<T> checkedOwnerAction(Path root, GenerateServiceConfigCommand command, Callable<T> action) {
        BaseCommand owner = new BaseCommand();
        owner.setServiceName(command.getServiceName());
        owner.setUpgradeId(command.getUpgradeId());
        owner.setDecompressPackageName(command.getDecompressPackageName());
        owner.setClusterId(command.getClusterId());
        owner.setDsCommandIdentity(command.getDsCommandIdentity());
        return checkedOwnerAction(root, owner, action);
    }

    private static <T> Callable<T> checkedOwnerAction(Path root, BaseCommand command, Callable<T> action) {
        return () -> {
            verifyCommandOwner(root, command);
            return action.call();
        };
    }

    private static void verifyCommandOwner(Path root, BaseCommand command) throws IOException {
        if (command.getUpgradeId() == null || command.getUpgradeId().isBlank()) {
            return;
        }
        Path target = root.resolve(command.getDecompressPackageName());
        Properties owner = new ServiceNodeDeployment(root).readOwner(target);
        if ((!owner.getProperty("serviceName", "").isBlank()
                && !normalizeServiceName(command.getServiceName()).equalsIgnoreCase(owner.getProperty("serviceName")))
                || (command.getClusterId() != null && !owner.getProperty("clusterId", "").isBlank()
                        && !command.getClusterId().toString().equals(owner.getProperty("clusterId")))
                || (command.getDsCommandIdentity() != null && !owner.getProperty("serviceInstanceId", "").isBlank()
                        && !Integer.toString(command.getDsCommandIdentity().serviceInstanceId()).equals(owner.getProperty("serviceInstanceId")))) {
            throw new IllegalStateException("目标目录归属与角色命令身份不一致");
        }
    }

    public static boolean isReservedUpgradeTarget(Path root, com.datasophon.common.command.ServiceRoleOperateCommand command) throws IOException {
        if (command.getUpgradeId() == null || command.getUpgradeId().isBlank() || command.getDecompressPackageName() == null
                || !COMPONENT.matcher(command.getDecompressPackageName()).matches() || !Sha256Utils.isValidHex(command.getExpectedPackageSha256())) {
            return false;
        }
        ServiceNodeDeployment deployment = new ServiceNodeDeployment(root);
        Path target = deployment.child(command.getDecompressPackageName());
        if (!deployment.matchesOwner(target, command.getUpgradeId(), command.getExpectedPackageSha256()) || !RESERVED.equals(deployment.ownerState(target))) {
            return false;
        }
        verifyCommandOwner(root, command);
        return true;
    }

    private static <T> T withCommandOwnership(Path root, String serviceName, String upgradeId, String sha256,
                                              String targetInstallDir, boolean allowReserved, Callable<T> action) throws Exception {
        root = root.toAbsolutePath().normalize();
        if (upgradeId == null || upgradeId.isBlank()) {
            boolean hasPinnedSha = sha256 != null && !sha256.isBlank();
            boolean hasTargetDir = targetInstallDir != null && !targetInstallDir.isBlank();
            boolean namedService = serviceName != null && !serviceName.isBlank();
            if (!namedService && !hasPinnedSha && !hasTargetDir) {
                return action.call();
            }
            Path operationRoot = root;
            // 安装根目录还不存在时不能创建业务目录。非 DS 且没有固定摘要时只取同一把内存锁。
            boolean memoryLockOnly = namedService && !hasPinnedSha && !Files.isDirectory(operationRoot)
                    && !DEFAULT_SERVICE_NAME.equalsIgnoreCase(serviceName);
            return withNodeOperationLock(operationRoot, serviceName, false, !memoryLockOnly, () -> {
                rejectMissingUpgradeIdForAttempt(operationRoot, serviceName, upgradeId, sha256, targetInstallDir);
                return action.call();
            });
        }
        return withUpgradeOwnership(root, serviceName, upgradeId, sha256, targetInstallDir, allowReserved, action);
    }

    static <T> T withNodeOperationLock(Path root, String serviceName, boolean exclusive, Callable<T> action) throws Exception {
        return withNodeOperationLock(root, serviceName, exclusive, true, action);
    }

    private static <T> T withNodeOperationLock(Path root, String serviceName, boolean exclusive, boolean requireRoot,
                                               Callable<T> action) throws Exception {
        if (action == null) {
            throw new IllegalArgumentException("节点操作不能为空");
        }
        if (HELD_NODE_LOCK.get() != null) {
            throw new RejectedException("当前线程已持有节点锁，拒绝嵌套获取");
        }
        HELD_NODE_LOCK.set(Boolean.TRUE);
        Lock globalLock = null;
        Lock serviceLock = null;
        boolean globalHeld = false;
        boolean serviceHeld = false;
        try {
            root = lockRoot(root);
            String serviceKey = serviceGateKey(serviceName);
            ReentrantReadWriteLock globalGate = GLOBAL_GATES.computeIfAbsent(root, ignored -> new ReentrantReadWriteLock());
            globalLock = serviceKey == null ? globalGate.writeLock() : globalGate.readLock();
            if (!globalLock.tryLock(5, TimeUnit.SECONDS)) {
                throw new RejectedException("节点有操作正在执行，请稍后重试");
            }
            globalHeld = true;
            if (serviceKey != null) {
                ReentrantReadWriteLock serviceGate = SERVICE_GATES.computeIfAbsent(new ServiceGateKey(root, serviceKey),
                        ignored -> new ReentrantReadWriteLock());
                serviceLock = exclusive ? serviceGate.writeLock() : serviceGate.readLock();
                if (!serviceLock.tryLock(5, TimeUnit.SECONDS)) {
                    throw new RejectedException("节点有操作正在执行，请稍后重试");
                }
                serviceHeld = true;
            }
            if (!requireRoot) {
                return action.call();
            }
            if (!Files.isDirectory(root)) {
                throw new RejectedException("Worker 安装根目录不存在，拒绝执行节点操作");
            }
            Path stateDirectory = root.resolve(STATE_DIRECTORY);
            if (Files.isSymbolicLink(stateDirectory)) {
                throw new RejectedException("Worker 节点部署日志目录不能是软链");
            }
            Files.createDirectories(stateDirectory);
            if (!Files.isDirectory(stateDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("Worker 节点部署日志目录必须是真实目录");
            }

            Path globalPath = stateDirectory.resolve("operation-GLOBAL.lock");
            if (serviceKey == null) {
                try (var globalFile = LockedFile.acquire(globalPath, false)) {
                    return action.call();
                }
            }
            // A service named GLOBAL must not open a second descriptor for the global lock inode.
            String lockName = "GLOBAL".equals(serviceKey) ? "operation-.GLOBAL.lock" : "operation-" + serviceKey + ".lock";
            Path servicePath = stateDirectory.resolve(lockName);
            try (var globalFile = acquireShared(globalPath);
                    var serviceFile = exclusive ? LockedFile.acquire(servicePath, false) : acquireShared(servicePath)) {
                return action.call();
            }
        } finally {
            if (serviceHeld) {
                serviceLock.unlock();
            }
            if (globalHeld) {
                globalLock.unlock();
            }
            HELD_NODE_LOCK.remove();
        }
    }

    private static Path lockRoot(Path root) throws IOException {
        Path normalized = root.toAbsolutePath().normalize();
        return Files.isDirectory(normalized) ? normalized.toRealPath() : normalized;
    }

    /** Called only after all operations on the test root have finished. */
    static void clearLockGatesForTest(Path root) throws IOException {
        Path key = lockRoot(root);
        GLOBAL_GATES.remove(key);
        SERVICE_GATES.keySet().removeIf(service -> service.root().equals(key));
        Path directory = key.resolve(STATE_DIRECTORY);
        SHARED_FILE_LOCKS.keySet().removeIf(path -> path.getParent().equals(directory));
    }

    private record ServiceGateKey(Path root, String service) {
    }

    private static Closeable acquireShared(Path path) throws IOException, RejectedException {
        return SHARED_FILE_LOCKS.computeIfAbsent(path, ignored -> new SharedFileLockCoordinator()).acquire(path);
    }

    private static final class SharedFileLockCoordinator {

        private int sharedHolders;
        private LockedFile sharedFile;

        synchronized Closeable acquire(Path path) throws IOException, RejectedException {
            // Closing any descriptor for this inode can drop all of this process's fcntl locks.
            if (sharedHolders == 0) {
                sharedFile = LockedFile.acquire(path, true);
            }
            sharedHolders++;
            return this::release;
        }

        private synchronized void release() throws IOException {
            if (--sharedHolders == 0) {
                LockedFile file = sharedFile;
                sharedFile = null;
                file.close();
            }
        }
    }

    private record LockedFile(FileChannel channel, FileLock lock) implements Closeable {

        static LockedFile acquire(Path path, boolean shared) throws IOException, RejectedException {
            FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                FileLock lock;
                try {
                    lock = channel.tryLock(0, Long.MAX_VALUE, shared);
                } catch (OverlappingFileLockException e) {
                    throw new RejectedException("节点有操作正在执行，请稍后重试");
                }
                if (lock == null) {
                    throw new RejectedException("节点有操作正在执行，请稍后重试");
                }
                return new LockedFile(channel, lock);
            } catch (IOException | RejectedException | RuntimeException | Error e) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            try (channel; lock) {
                // Resources close in reverse order, preserving any primary exception.
            }
        }
    }

    private static String serviceGateKey(String serviceName) throws RejectedException {
        if (serviceName == null || serviceName.isBlank()) {
            return null;
        }
        String trimmed = serviceName.trim();
        if (!COMPONENT.matcher(trimmed).matches()) {
            throw new RejectedException("service_name 必须是合法组件名");
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    static <T> T withUpgradeOwnership(Path root, String serviceName, String upgradeId, String sha256, String targetInstallDir,
                                      boolean allowReserved, Callable<T> action) throws Exception {
        if (action == null) {
            throw new IllegalArgumentException("升级操作不能为空");
        }
        if (upgradeId == null || upgradeId.isBlank()) {
            return action.call();
        }
        if (!COMPONENT.matcher(upgradeId).matches() || !Sha256Utils.isValidHex(sha256)
                || targetInstallDir == null || !COMPONENT.matcher(targetInstallDir).matches()) {
            throw new IllegalArgumentException("升级 ID、制品摘要或目标目录无效");
        }
        root = root.toAbsolutePath().normalize();
        if (!usableStateDirectoryExists(root)) {
            throw new IllegalStateException("节点部署日志目录不可用，拒绝升级角色操作");
        }
        Path target = root.resolve(targetInstallDir).normalize();
        if (!root.equals(target.getParent())) {
            throw new IllegalArgumentException("目标程序目录超出 Worker 安装根目录");
        }
        Path operationRoot = root;
        return withNodeOperationLock(operationRoot, serviceName, true, () -> {
            ServiceNodeDeployment deployment = new ServiceNodeDeployment(operationRoot);
            if (!deployment.matchesOwner(target, upgradeId, sha256)) {
                throw new IllegalStateException("目标目录不属于当前升级尝试，拒绝迟到的角色操作");
            }
            Properties owner = deployment.readOwner(target);
            if (!owner.getProperty("serviceName", "").isBlank()
                    && !normalizeServiceName(serviceName).equalsIgnoreCase(owner.getProperty("serviceName"))) {
                throw new IllegalStateException("目标目录不属于当前服务，拒绝角色操作");
            }
            String state = deployment.ownerState(target);
            if (!INSTALLED.equals(state) && !(allowReserved && RESERVED.equals(state))) {
                throw new IllegalStateException("目标目录尚未完成预留或状态无效，拒绝角色操作");
            }
            return action.call();
        });
    }

    public static void rejectMissingUpgradeIdForAttempt(Path root, String serviceName, String upgradeId, String sha256,
                                                        String targetInstallDir) throws IOException {
        if (upgradeId != null && !upgradeId.isBlank()) {
            return;
        }
        boolean pinned = sha256 != null && !sha256.isBlank();
        if (!pinned && (targetInstallDir == null || targetInstallDir.isBlank())) {
            return;
        }
        if (targetInstallDir == null || !COMPONENT.matcher(targetInstallDir).matches()) {
            throw new IllegalArgumentException("节点操作必须提供合法目标目录");
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path target = normalizedRoot.resolve(targetInstallDir).normalize();
        if (!normalizedRoot.equals(target.getParent())) {
            throw new IllegalArgumentException("目标程序目录超出 Worker 安装根目录");
        }
        Path marker = resolveExistingOwnerMarker(target);
        if (marker == null) {
            return;
        }
        Path actualTarget = target.toRealPath();
        if (pinned || !normalizedRoot.toRealPath().equals(actualTarget.getParent())) {
            throw new IllegalStateException("目标目录带有升级尝试归属，当前命令缺少 upgradeId");
        }
        Properties ownerProps = new ServiceNodeDeployment(normalizedRoot).readOwner(actualTarget);
        String state = ownerProps.getProperty(STATE_KEY, "");
        if (!INSTALLED.equals(state)) {
            throw new IllegalStateException("目标目录带有升级尝试归属，当前命令缺少 upgradeId");
        }
        String recordedService = ownerProps.getProperty("serviceName", "");
        if (!recordedService.isBlank() && serviceName != null && !serviceName.isBlank()
                && !recordedService.equalsIgnoreCase(serviceName.trim())) {
            throw new IllegalStateException("目标目录所属服务与当前命令不一致");
        }
    }

    private ServiceUpgradeReply prepare(RequestData data) throws IOException, RejectedException {
        Path stateFile = stateFile(data.upgradeId);
        Path existing = existingStateFile(data.upgradeId);
        if (existing != null) {
            stateFile = existing;
        }
        Record record;
        boolean newPlan = false;
        if (Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(stateFile)) {
                throw new IOException("升级日志不能是符号链接");
            }
            record = readRecord(stateFile);
            assertSameAttempt(record, data);
            if (isRestorePhase(record.phase)) {
                throw new RejectedException("该升级尝试已恢复，不能再次 PREPARE");
            }
            if ("CONFLICTED".equals(record.phase)) {
                throw new RejectedException("该升级尝试已因目标目录冲突拒绝");
            }
            if ("PREPARED".equals(record.phase)) {
                verifyPrepared(record);
                return nodeReply(ServiceUpgradeResult.NODE_PREPARED, data.upgradeId, data.sha256,
                        "本次升级尝试的节点准备状态已读回", record);
            }
        } else {
            record = plan(data);
            writeRecord(stateFile, record);
            newPlan = true;
        }

        reserveTarget(record, stateFile, newPlan);
        preserveSource(record, stateFile);
        removeStableLink(record, stateFile);
        record.phase = "PREPARED";
        writeRecord(stateFile, record);
        verifyPrepared(record);
        return nodeReply(ServiceUpgradeResult.NODE_PREPARED, data.upgradeId, data.sha256, "节点准备完成", record);
    }

    private ServiceUpgradeReply restore(RequestData data) throws IOException, RejectedException {
        Path stateFile = existingStateFile(data.upgradeId);
        if (stateFile == null) {
            throw new RejectedException("没有该升级尝试的本地 PREPARE 日志");
        }
        Record record = readRecord(stateFile);
        assertSameAttempt(record, data);
        if ("RESTORED".equals(record.phase)) {
            verifyRestored(record);
            return nodeReply(ServiceUpgradeResult.NODE_RESTORED, data.upgradeId, data.sha256,
                    "本次升级尝试的恢复状态已读回", record);
        }
        if ("CONFLICTED".equals(record.phase)) {
            throw new RejectedException("该升级尝试在 PREPARE 前因目标目录冲突被拒绝");
        }

        verifyTargetOwnershipIfPresent(record);
        record.phase = "RESTORING";
        writeRecord(stateFile, record);
        restoreSource(record, stateFile);
        restoreStableLink(record, stateFile);
        removeOwnedTarget(record);
        verifyRestored(record);
        record.phase = "RESTORED";
        writeRecord(stateFile, record);
        return nodeReply(ServiceUpgradeResult.NODE_RESTORED, data.upgradeId, data.sha256, "节点已恢复到原状", record);
    }

    private Record plan(RequestData data) throws IOException, RejectedException {
        Path target = child(data.targetInstallDir);
        Path link = child(data.stableLink);
        requireAbsent(target, "目标程序目录");

        String previousName = "";
        String originalLinkTarget = "";
        String sourceFileKey = "";
        boolean sourceWasRenamed = false;
        if (data.nodeKind == ServiceNodeKind.EXISTING) {
            Path source = child(data.currentInstallDir);
            if (!Files.isDirectory(source) || Files.isSymbolicLink(source)) {
                throw new RejectedException("旧程序目录不存在或不是普通目录");
            }
            if (!Files.isSymbolicLink(link)) {
                throw new RejectedException("旧稳定软链不存在或不是软链");
            }
            Path rawLinkTarget = Files.readSymbolicLink(link);
            if (!resolveLinkTarget(link, rawLinkTarget).equals(source)) {
                throw new RejectedException("旧稳定软链未指向请求中的旧程序目录");
            }

            Matcher versionMatcher = VERSION_IN_DIRECTORY.matcher(data.currentInstallDir);
            boolean versioned = versionMatcher.find();
            if (versioned && !versionMatcher.group(1).equals(data.sourceProgramVersion)) {
                throw new RejectedException("旧程序目录版本后缀与已核实版本不一致");
            }
            Path previous = versioned ? source : child(data.currentInstallDir + "-" + data.sourceProgramVersion);
            if (!versioned && (previous.equals(target) || previous.equals(link))) {
                throw new RejectedException("旧版本保留目录与目标目录或稳定软链冲突");
            }
            if (!versioned) {
                requireAbsent(previous, "旧版本保留目录");
            }
            Object fileKey = Files.readAttributes(source, BasicFileAttributes.class).fileKey();
            if (fileKey == null) {
                throw new RejectedException("文件系统未提供旧程序目录身份，无法安全恢复");
            }
            previousName = previous.getFileName().toString();
            originalLinkTarget = rawLinkTarget.toString();
            sourceFileKey = fileKey.toString();
            sourceWasRenamed = !versioned;
        } else {
            requireAbsent(link, "稳定软链");
        }

        Record record = new Record();
        record.serviceName = data.serviceName;
        record.upgradeId = data.upgradeId;
        record.clusterId = data.clusterId;
        record.serviceInstanceId = data.serviceInstanceId;
        record.currentInstallDir = data.currentInstallDir;
        record.targetInstallDir = data.targetInstallDir;
        record.stableLink = data.stableLink;
        record.nodeKind = data.nodeKind;
        record.sourceProgramVersion = data.sourceProgramVersion;
        record.sha256 = data.sha256;
        record.originalLinkTarget = originalLinkTarget;
        record.previousInstallDir = previousName;
        record.sourceFileKey = sourceFileKey;
        record.sourceWasRenamed = sourceWasRenamed;
        record.sourceExisted = data.nodeKind == ServiceNodeKind.EXISTING;
        record.stableLinkExisted = data.nodeKind == ServiceNodeKind.EXISTING;
        record.targetWasAbsent = true;
        record.phase = "PLANNED";
        record.nodeStateJson = nodeStateJson(record);
        return record;
    }

    private void requireAbsent(Path path, String label) throws RejectedException {
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new RejectedException(label + "已存在或无法确认不存在");
        }
    }

    private void reserveTarget(Record record, Path stateFile, boolean newPlan) throws IOException, RejectedException {
        Path target = child(record.targetInstallDir);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (matchesOwner(target, record.upgradeId, record.sha256)) {
                String targetFileKey = fileKey(target);
                if (!record.targetFileKey.isEmpty() && !record.targetFileKey.equals(targetFileKey)) {
                    throw new IOException("目标程序目录身份与升级日志不一致");
                }
                if (record.targetFileKey.isEmpty()) {
                    record.targetFileKey = targetFileKey;
                    record.phase = "TARGET_RESERVED";
                    writeRecord(stateFile, record);
                }
                return;
            }
            if ("TARGET_DIRECTORY_CREATED".equals(record.phase)
                    && !record.targetFileKey.isEmpty()
                    && record.targetFileKey.equals(fileKey(target))
                    && isEmptyDirectory(target)) {
                writeOwner(target, record, RESERVED);
                record.phase = "TARGET_RESERVED";
                writeRecord(stateFile, record);
                return;
            }
            if (newPlan) {
                record.phase = "CONFLICTED";
                writeRecord(stateFile, record);
                throw new RejectedException("目标目录在 PREPARE 后被其他操作创建且没有本次尝试标记");
            }
            throw new IOException("目标目录存在但缺少本次尝试标记，无法确认是否由先前操作创建");
        }

        try {
            Files.createDirectory(target);
        } catch (FileAlreadyExistsException e) {
            if (matchesOwner(target, record.upgradeId, record.sha256)) {
                String targetFileKey = fileKey(target);
                if (!record.targetFileKey.isEmpty() && !record.targetFileKey.equals(targetFileKey)) {
                    throw new IOException("目标程序目录身份与升级日志不一致");
                }
                if (record.targetFileKey.isEmpty()) {
                    record.targetFileKey = targetFileKey;
                }
                if (record.targetFileKey.isEmpty()) {
                    throw new IOException("文件系统未提供目标目录身份，无法安全恢复");
                }
                record.phase = "TARGET_RESERVED";
                writeRecord(stateFile, record);
                return;
            }
            if (newPlan) {
                record.phase = "CONFLICTED";
                writeRecord(stateFile, record);
                throw new RejectedException("目标目录在预留过程中被其他操作创建");
            }
            throw new IOException("目标目录在预留过程中出现，无法确认来源");
        }
        record.targetFileKey = fileKey(target);
        if (record.targetFileKey.isEmpty()) {
            throw new IOException("文件系统未提供目标目录身份，无法安全恢复");
        }
        record.phase = "TARGET_DIRECTORY_CREATED";
        writeRecord(stateFile, record);
        writeOwner(target, record, RESERVED);
        record.phase = "TARGET_RESERVED";
        writeRecord(stateFile, record);
    }

    private void preserveSource(Record record, Path stateFile) throws IOException {
        if (record.nodeKind == ServiceNodeKind.ADDED) {
            record.phase = "SOURCE_PRESERVED";
            writeRecord(stateFile, record);
            return;
        }
        Path source = child(record.currentInstallDir);
        Path previous = child(record.previousInstallDir);
        if (!record.sourceWasRenamed) {
            requireSourceIdentity(source, record);
            record.phase = "SOURCE_PRESERVED";
            writeRecord(stateFile, record);
            return;
        }

        boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
        boolean previousExists = Files.exists(previous, LinkOption.NOFOLLOW_LINKS);
        if (sourceExists && !previousExists) {
            requireSourceIdentity(source, record);
            Files.move(source, previous, StandardCopyOption.ATOMIC_MOVE);
        } else if (!sourceExists && previousExists) {
            requireSourceIdentity(previous, record);
        } else {
            throw new IOException("旧程序目录和版本保留目录状态冲突，无法确认来源");
        }
        record.phase = "SOURCE_PRESERVED";
        writeRecord(stateFile, record);
    }

    private void removeStableLink(Record record, Path stateFile) throws IOException {
        if (record.nodeKind == ServiceNodeKind.ADDED) {
            Path link = child(record.stableLink);
            if (!Files.notExists(link, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("新增节点稳定软链在 PREPARE 期间出现，拒绝删除");
            }
            record.phase = "PREPARED";
            writeRecord(stateFile, record);
            return;
        }
        Path link = child(record.stableLink);
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(link)
                    || !Files.readSymbolicLink(link).toString().equals(record.originalLinkTarget)) {
                throw new IOException("稳定软链在 PREPARE 期间发生变化，拒绝删除");
            }
            Files.delete(link);
        }
        record.phase = "PREPARED";
        writeRecord(stateFile, record);
    }

    private void verifyPrepared(Record record) throws IOException {
        Path target = child(record.targetInstallDir);
        if (!matchesOwner(target, record.upgradeId, record.sha256)) {
            throw new IOException("PREPARE 目标目录的尝试标记不匹配");
        }
        if (record.targetFileKey.isEmpty() || !record.targetFileKey.equals(fileKey(target))) {
            throw new IOException("PREPARE 目标目录身份与升级日志不一致");
        }
        if (Files.exists(child(record.stableLink), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("PREPARE 后稳定软链仍存在");
        }
        if (record.nodeKind == ServiceNodeKind.EXISTING) {
            Path previous = child(record.previousInstallDir);
            requireSourceIdentity(previous, record);
        } else {
            if (!record.currentInstallDir.isEmpty() || record.sourceExisted || record.stableLinkExisted
                    || !Files.notExists(child(record.stableLink), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("新增节点 PREPARE 状态与原始空状态不一致");
            }
        }
    }

    private void verifyRestored(Record record) throws IOException {
        Path target = child(record.targetInstallDir);
        Path link = child(record.stableLink);
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RESTORE 后目标程序目录仍存在");
        }
        if (record.nodeKind == ServiceNodeKind.ADDED) {
            if (!record.currentInstallDir.isEmpty() || record.sourceExisted || record.stableLinkExisted
                    || !Files.notExists(link, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("新增节点未恢复到初始空状态");
            }
            return;
        }
        Path source = child(record.currentInstallDir);
        requireSourceIdentity(source, record);
        if (!Files.isSymbolicLink(link)
                || !Files.readSymbolicLink(link).toString().equals(record.originalLinkTarget)
                || !resolveLinkTarget(link, Files.readSymbolicLink(link)).equals(source)) {
            throw new IOException("RESTORE 后稳定软链与原始值不一致");
        }
    }

    private void verifyTargetOwnershipIfPresent(Record record) throws IOException {
        Path target = child(record.targetInstallDir);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            boolean markerMatches = matchesOwner(target, record.upgradeId, record.sha256);
            boolean directoryMatches = !record.targetFileKey.isEmpty() && record.targetFileKey.equals(fileKey(target));
            boolean knownEmptyReservation = (isRestorePhase(record.phase) || "TARGET_DIRECTORY_CREATED".equals(record.phase))
                    && directoryMatches && isEmptyDirectory(target);
            if ((!markerMatches && !knownEmptyReservation)
                    || (markerMatches && !record.targetFileKey.isEmpty() && !directoryMatches)) {
                throw new IOException("目标目录存在但尝试标记或目录身份不匹配，保留来源不明路径");
            }
        }
    }

    private void restoreSource(Record record, Path stateFile) throws IOException {
        if (record.nodeKind == ServiceNodeKind.ADDED) {
            record.phase = "SOURCE_RESTORED";
            writeRecord(stateFile, record);
            return;
        }
        Path source = child(record.currentInstallDir);
        Path previous = child(record.previousInstallDir);
        if (!record.sourceWasRenamed) {
            requireSourceIdentity(source, record);
            return;
        }

        boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
        boolean previousExists = Files.exists(previous, LinkOption.NOFOLLOW_LINKS);
        if (!sourceExists && previousExists) {
            requireSourceIdentity(previous, record);
            Files.move(previous, source, StandardCopyOption.ATOMIC_MOVE);
        } else if (sourceExists && !previousExists) {
            requireSourceIdentity(source, record);
        } else {
            throw new IOException("旧程序目录恢复路径冲突，拒绝覆盖");
        }
        record.phase = "SOURCE_RESTORED";
        writeRecord(stateFile, record);
    }

    private void restoreStableLink(Record record, Path stateFile) throws IOException {
        Path link = child(record.stableLink);
        if (record.nodeKind == ServiceNodeKind.ADDED) {
            Path target = child(record.targetInstallDir);
            if (!Files.notExists(link, LinkOption.NOFOLLOW_LINKS)) {
                String targetKey = fileKey(target);
                if (!Files.isSymbolicLink(link)
                        || !resolveLinkTarget(link, Files.readSymbolicLink(link)).equals(target)
                        || record.targetFileKey.isBlank() || !record.targetFileKey.equals(targetKey)
                        || !matchesOwner(target, record.upgradeId, record.sha256)) {
                    throw new IOException("新增节点稳定软链指向来源不明的路径，拒绝修改");
                }
                Files.delete(link);
            }
            record.phase = "LINK_RESTORED";
            writeRecord(stateFile, record);
            return;
        }
        Path source = child(record.currentInstallDir);
        Path target = child(record.targetInstallDir);
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(link)) {
                throw new IOException("稳定软链路径被非软链对象占用，拒绝覆盖");
            }
            Path rawLinkTarget = Files.readSymbolicLink(link);
            Path linkedTo = resolveLinkTarget(link, rawLinkTarget);
            if (linkedTo.equals(source) && rawLinkTarget.toString().equals(record.originalLinkTarget)) {
                return;
            }
            if (!linkedTo.equals(source)
                    && (!linkedTo.equals(target) || !matchesOwner(target, record.upgradeId, record.sha256))) {
                throw new IOException("稳定软链指向来源不明的目录，拒绝修改");
            }
            Files.delete(link);
        }
        Path original = Paths.get(record.originalLinkTarget);
        Files.createSymbolicLink(link, original);
        record.phase = "LINK_RESTORED";
        writeRecord(stateFile, record);
    }

    private void removeOwnedTarget(Record record) throws IOException {
        if (!record.targetWasAbsent) {
            return;
        }
        Path target = child(record.targetInstallDir);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        boolean markerMatches = matchesOwner(target, record.upgradeId, record.sha256);
        boolean directoryMatches = !record.targetFileKey.isEmpty() && record.targetFileKey.equals(fileKey(target));
        if (!directoryMatches || (!markerMatches && !(isRestorePhase(record.phase) && isEmptyDirectory(target)))) {
            throw new IOException("恢复时目标目录尝试标记不匹配，拒绝删除");
        }
        if (markerMatches) {
            deleteContentsKeepingOwnerMarker(target);
        } else {
            Files.delete(target);
        }
    }

    private void assertSameAttempt(Record record, RequestData data) throws RejectedException {
        if (!record.upgradeId.equals(data.upgradeId)
                || !record.serviceName.equalsIgnoreCase(data.serviceName)
                || record.clusterId != data.clusterId
                || record.serviceInstanceId != data.serviceInstanceId
                || record.nodeKind != data.nodeKind
                || !record.currentInstallDir.equals(data.currentInstallDir)
                || !record.targetInstallDir.equals(data.targetInstallDir)
                || !record.stableLink.equals(data.stableLink)
                || !record.sourceProgramVersion.equals(data.sourceProgramVersion)
                || !record.sha256.equals(data.sha256)) {
            throw new RejectedException("请求参数与本地升级尝试日志不一致");
        }
    }

    private RequestData validate(ServiceUpgradeRequest request) throws RejectedException {
        if (request == null) {
            throw new RejectedException("升级请求不能为空");
        }
        ServiceUpgradeOperation operation = request.getOperation();
        if (operation != ServiceUpgradeOperation.PREPARE_NODE && operation != ServiceUpgradeOperation.RESTORE_NODE
                && operation != ServiceUpgradeOperation.INSPECT_NODE) {
            throw new RejectedException("ServiceNodeDeployment 只处理 PREPARE_NODE、RESTORE_NODE 和 INSPECT_NODE");
        }
        String rawServiceName = request.getServiceName();
        String serviceName;
        if (rawServiceName == null || rawServiceName.isBlank()) {
            serviceName = DEFAULT_SERVICE_NAME;
        } else {
            serviceName = requireComponent(rawServiceName.trim(), "service_name");
        }
        String upgradeId = request.getUpgradeId();
        if (upgradeId.isBlank() || !COMPONENT.matcher(upgradeId).matches()) {
            throw new RejectedException("upgrade_id 必须是安全的单段标识");
        }
        if (request.getClusterId() <= 0 || request.getServiceInstanceId() <= 0) {
            throw new RejectedException("cluster_id 和 service_instance_id 必须为正数");
        }
        ServiceNodeKind requestedKind = request.getNodeKind();
        if (requestedKind == ServiceNodeKind.UNRECOGNIZED) {
            throw new RejectedException("node_kind 是未知枚举");
        }
        String rawCurrent = request.getCurrentInstallDir();
        ServiceNodeKind nodeKind = requestedKind;
        if (requestedKind == ServiceNodeKind.SERVICE_NODE_KIND_UNSPECIFIED) {
            if (rawCurrent.isBlank()) {
                throw new RejectedException("缺少 node_kind 时必须提供合法旧程序目录");
            }
            nodeKind = ServiceNodeKind.EXISTING;
        }
        String current;
        if (nodeKind == ServiceNodeKind.ADDED) {
            if (!rawCurrent.isBlank()) {
                throw new RejectedException("ADDED 节点不得声明旧程序目录");
            }
            current = "";
        } else if (nodeKind == ServiceNodeKind.EXISTING) {
            current = requireComponent(rawCurrent, "current_install_dir");
        } else {
            throw new RejectedException("node_kind 必须是 EXISTING 或 ADDED");
        }
        String target = requireComponent(request.getTargetInstallDir(), "target_install_dir");
        String link = requireComponent(request.getStableLink(), "stable_link");
        if (link.equals(target) || (nodeKind == ServiceNodeKind.EXISTING && (current.equals(target) || link.equals(current)))) {
            throw new RejectedException("旧目录、目标目录和稳定软链必须使用不同单段名称");
        }
        String version = request.getSourceProgramVersion();
        if (!SemanticVersionUtils.isValid(version)) {
            throw new RejectedException("source_program_version 必须是已核实的三段数字版本");
        }
        String sha256 = request.getTargetPackageSha256();
        if (!Sha256Utils.isValidHex(sha256)) {
            throw new RejectedException("target_package_sha256 必须是 64 位十六进制摘要");
        }
        return new RequestData(operation, serviceName, upgradeId, request.getClusterId(), request.getServiceInstanceId(),
                nodeKind, current, target, link, version, Sha256Utils.normalizeHex(sha256));
    }

    private String requireComponent(String name, String fieldName) throws RejectedException {
        if (name.isBlank() || !COMPONENT.matcher(name).matches()) {
            throw new RejectedException(fieldName + " 必须是 Worker 安装根下的合法单段名称");
        }
        return name;
    }

    private Path child(String name) {
        Path child = installRoot.resolve(name).normalize();
        if (!installRoot.equals(child.getParent())) {
            throw new IllegalArgumentException("path escapes Worker install root");
        }
        return child;
    }

    private Path stateFile(String upgradeId) {
        return installRoot.resolve(STATE_DIRECTORY).resolve(upgradeId + ".properties");
    }

    private Path existingStateFile(String upgradeId) {
        Path primary = stateFile(upgradeId);
        return Files.exists(primary, LinkOption.NOFOLLOW_LINKS) ? primary : null;
    }

    private static boolean usableStateDirectoryExists(Path root) {
        Path primary = root.resolve(STATE_DIRECTORY);
        return Files.isDirectory(primary) && !Files.isSymbolicLink(primary);
    }

    private Path resolveLinkTarget(Path link, Path target) {
        return (target.isAbsolute() ? target : link.getParent().resolve(target)).normalize();
    }

    private void requireSourceIdentity(Path source, Record record) throws IOException {
        if (!record.sourceFileKey.equals(readSourceFileKey(source))) {
            throw new IOException("旧程序目录身份与 PREPARE 日志不一致");
        }
    }

    private String readSourceFileKey(Path source) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) {
            throw new IOException("旧程序目录缺失或不是普通目录");
        }
        if (attributes.fileKey() == null) {
            throw new IOException("文件系统未提供旧程序目录身份");
        }
        return attributes.fileKey().toString();
    }

    private boolean matchesOwner(Path directory, String upgradeId, String sha256) throws IOException {
        if (!Files.isDirectory(directory) || Files.isSymbolicLink(directory)) {
            return false;
        }
        Path marker = resolveExistingOwnerMarker(directory);
        if (marker == null) {
            return false;
        }
        Properties properties = new Properties();
        try (java.io.InputStream input = Files.newInputStream(marker)) {
            properties.load(input);
        }
        if (!upgradeId.equals(properties.getProperty("upgradeId"))
                || !sha256.equalsIgnoreCase(properties.getProperty("targetPackageSha256", ""))
                || (!properties.getProperty("targetInstallDir", "").isBlank()
                        && !directory.getFileName().toString().equals(properties.getProperty("targetInstallDir")))) {
            return false;
        }
        Path state = existingStateFile(upgradeId);
        if (state != null) {
            Record record = readRecord(state);
            return record.upgradeId.equals(upgradeId) && record.sha256.equalsIgnoreCase(sha256)
                    && record.targetInstallDir.equals(directory.getFileName().toString())
                    && (properties.getProperty("serviceName", "").isBlank() || record.serviceName.equalsIgnoreCase(properties.getProperty("serviceName")))
                    && (properties.getProperty("clusterId", "").isBlank() || Integer.toString(record.clusterId).equals(properties.getProperty("clusterId")))
                    && (properties.getProperty("serviceInstanceId", "").isBlank() || Integer.toString(record.serviceInstanceId).equals(properties.getProperty("serviceInstanceId")))
                    && !record.targetFileKey.isEmpty() && record.targetFileKey.equals(fileKey(directory));
        }
        return true;
    }

    private String ownerState(Path directory) throws IOException {
        Properties properties = readOwner(directory);
        return properties.getProperty(STATE_KEY, "");
    }

    private Properties readOwner(Path directory) throws IOException {
        if (!Files.isDirectory(directory) || Files.isSymbolicLink(directory)) {
            throw new IOException("目标目录所有权标记不存在或不是普通文件");
        }
        Path marker = resolveExistingOwnerMarker(directory);
        if (marker == null) {
            throw new IOException("目标目录所有权标记不存在或不是普通文件");
        }
        Properties properties = new Properties();
        try (java.io.InputStream input = Files.newInputStream(marker)) {
            properties.load(input);
        }
        return properties;
    }

    private static Path resolveExistingOwnerMarker(Path directory) {
        Path primary = directory.resolve(OWNER_MARKER);
        return Files.isRegularFile(primary, LinkOption.NOFOLLOW_LINKS) ? primary : null;
    }

    private void writeOwner(Path directory, Record record, String state) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("serviceName", record.serviceName);
        properties.setProperty("upgradeId", record.upgradeId);
        properties.setProperty("clusterId", Integer.toString(record.clusterId));
        properties.setProperty("serviceInstanceId", Integer.toString(record.serviceInstanceId));
        properties.setProperty("targetInstallDir", record.targetInstallDir);
        properties.setProperty("targetPackageSha256", record.sha256);
        properties.setProperty(STATE_KEY, state);
        writePropertiesAtomically(directory.resolve(OWNER_MARKER), properties);
    }

    public static boolean isOwnedTarget(Path directory, String upgradeId, String sha256) throws IOException {
        return new ServiceNodeDeployment(directory.getParent()).matchesOwner(directory, upgradeId, sha256);
    }

    public static String getTargetOwnerState(Path directory) throws IOException {
        return new ServiceNodeDeployment(directory.getParent()).ownerState(directory);
    }

    public static void markTargetInstalled(Path directory, String upgradeId, String sha256) throws IOException {
        ServiceNodeDeployment deployment = new ServiceNodeDeployment(directory.getParent());
        if (!deployment.matchesOwner(directory, upgradeId, sha256)) {
            throw new IOException("正式安装目标不属于该升级尝试");
        }
        Path marker = resolveExistingOwnerMarker(directory);
        Properties properties = deployment.readOwner(directory);
        properties.setProperty(STATE_KEY, INSTALLED);
        writePropertiesAtomically(marker != null ? marker : directory.resolve(OWNER_MARKER), properties);
    }

    private void writeRecord(Path path, Record record) throws IOException {
        Files.createDirectories(path.getParent());
        Properties properties = new Properties();
        properties.setProperty("serviceName", record.serviceName);
        properties.setProperty("upgradeId", record.upgradeId);
        properties.setProperty("clusterId", Integer.toString(record.clusterId));
        properties.setProperty("serviceInstanceId", Integer.toString(record.serviceInstanceId));
        properties.setProperty("currentInstallDir", record.currentInstallDir);
        properties.setProperty("targetInstallDir", record.targetInstallDir);
        properties.setProperty("stableLink", record.stableLink);
        properties.setProperty("nodeKind", record.nodeKind.name());
        properties.setProperty("sourceProgramVersion", record.sourceProgramVersion);
        properties.setProperty("targetPackageSha256", record.sha256);
        properties.setProperty("originalLinkTarget", record.originalLinkTarget);
        properties.setProperty("previousInstallDir", record.previousInstallDir);
        properties.setProperty("sourceFileKey", record.sourceFileKey);
        properties.setProperty("sourceWasRenamed", Boolean.toString(record.sourceWasRenamed));
        properties.setProperty("sourceExisted", Boolean.toString(record.sourceExisted));
        properties.setProperty("stableLinkExisted", Boolean.toString(record.stableLinkExisted));
        properties.setProperty("targetWasAbsent", Boolean.toString(record.targetWasAbsent));
        properties.setProperty("targetFileKey", record.targetFileKey == null ? "" : record.targetFileKey);
        properties.setProperty("phase", record.phase);
        properties.setProperty("nodeStateJson", record.nodeStateJson);
        writePropertiesAtomically(path, properties);
    }

    private Record readRecord(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("升级日志不能是符号链接");
        }
        Properties properties = new Properties();
        try (java.io.InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            properties.load(input);
        }
        Record record = new Record();
        String storedServiceName = properties.getProperty("serviceName");
        record.serviceName = storedServiceName == null || storedServiceName.isBlank()
                ? DEFAULT_SERVICE_NAME
                : storedServiceName.trim();
        record.upgradeId = requiredProperty(properties, "upgradeId");
        try {
            record.clusterId = Integer.parseInt(requiredProperty(properties, "clusterId"));
            record.serviceInstanceId = Integer.parseInt(requiredProperty(properties, "serviceInstanceId"));
        } catch (NumberFormatException e) {
            throw new IOException("升级日志数字字段无效", e);
        }
        record.currentInstallDir = requiredProperty(properties, "currentInstallDir");
        record.targetInstallDir = requiredProperty(properties, "targetInstallDir");
        record.stableLink = requiredProperty(properties, "stableLink");
        String storedNodeKind = properties.getProperty("nodeKind");
        if (storedNodeKind == null || storedNodeKind.isBlank()) {
            if (record.currentInstallDir.isBlank()) {
                throw new IOException("旧升级日志缺少 node kind 且没有旧程序目录，拒绝推断为新增节点");
            }
            record.nodeKind = ServiceNodeKind.EXISTING;
        } else if ("EXISTING".equals(storedNodeKind)) {
            record.nodeKind = ServiceNodeKind.EXISTING;
        } else if ("ADDED".equals(storedNodeKind)) {
            record.nodeKind = ServiceNodeKind.ADDED;
        } else {
            throw new IOException("升级日志 node kind 无效");
        }
        record.sourceProgramVersion = requiredProperty(properties, "sourceProgramVersion");
        record.sha256 = requiredProperty(properties, "targetPackageSha256");
        record.originalLinkTarget = requiredProperty(properties, "originalLinkTarget");
        record.previousInstallDir = requiredProperty(properties, "previousInstallDir");
        record.sourceFileKey = requiredProperty(properties, "sourceFileKey");
        record.sourceWasRenamed = Boolean.parseBoolean(requiredProperty(properties, "sourceWasRenamed"));
        record.sourceExisted = parseBoolean(properties, "sourceExisted", record.nodeKind == ServiceNodeKind.EXISTING);
        record.stableLinkExisted = parseBoolean(properties, "stableLinkExisted", record.nodeKind == ServiceNodeKind.EXISTING);
        record.targetWasAbsent = Boolean.parseBoolean(requiredProperty(properties, "targetWasAbsent"));
        record.targetFileKey = properties.getProperty("targetFileKey", "");
        record.phase = requiredProperty(properties, "phase");
        if (!COMPONENT.matcher(record.serviceName).matches()
                || !COMPONENT.matcher(record.upgradeId).matches()
                || !COMPONENT.matcher(record.targetInstallDir).matches()
                || !COMPONENT.matcher(record.stableLink).matches()
                || record.stableLink.equals(record.targetInstallDir)
                || !SemanticVersionUtils.isValid(record.sourceProgramVersion)
                || !Sha256Utils.isValidHex(record.sha256)
                || !isKnownPhase(record.phase) || !record.targetWasAbsent) {
            throw new IOException("升级日志路径或身份字段无效");
        }
        if (record.nodeKind == ServiceNodeKind.EXISTING) {
            if (!COMPONENT.matcher(record.currentInstallDir).matches()
                    || !COMPONENT.matcher(record.previousInstallDir).matches()
                    || record.currentInstallDir.equals(record.targetInstallDir)
                    || record.stableLink.equals(record.currentInstallDir)
                    || !record.sourceExisted || !record.stableLinkExisted || record.sourceFileKey.isBlank()
                    || record.originalLinkTarget.isBlank()
                    || !resolveLinkTarget(child(record.stableLink), Paths.get(record.originalLinkTarget))
                            .equals(child(record.currentInstallDir))
                    || !(record.previousInstallDir.equals(record.currentInstallDir)
                            || record.previousInstallDir.equals(record.currentInstallDir + "-" + record.sourceProgramVersion))) {
                throw new IOException("EXISTING 节点升级日志路径或原状字段无效");
            }
        } else if (!record.currentInstallDir.isEmpty() || !record.previousInstallDir.isEmpty()
                || !record.sourceFileKey.isEmpty() || !record.originalLinkTarget.isEmpty()
                || record.sourceExisted || record.stableLinkExisted || record.sourceWasRenamed) {
            throw new IOException("ADDED 节点升级日志必须记录原始空状态");
        }
        String persistedNodeState = properties.getProperty("nodeStateJson");
        String expectedNodeState = nodeStateJson(record);
        if (persistedNodeState == null || persistedNodeState.isBlank()) {
            record.nodeStateJson = expectedNodeState;
        } else if (!persistedNodeState.equals(expectedNodeState)) {
            throw new IOException("节点原状 JSON 与本地持久字段不一致");
        } else {
            record.nodeStateJson = persistedNodeState;
        }
        return record;
    }

    private static String normalizeServiceName(String raw) {
        return raw == null || raw.isBlank() ? DEFAULT_SERVICE_NAME : raw.trim();
    }

    private boolean parseBoolean(Properties properties, String key, boolean legacyDefault) throws IOException {
        String value = properties.getProperty(key);
        if (value == null) {
            return legacyDefault;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IOException("升级日志布尔字段无效：" + key);
    }

    private String requiredProperty(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key);
        if (value == null) {
            throw new IOException("升级日志字段缺失：" + key);
        }
        return value;
    }

    private static void writePropertiesAtomically(Path target, Properties properties) throws IOException {
        Path parent = target.getParent();
        Path temporary = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                properties.store(output, "Datasophon service node deployment state");
                ByteBuffer buffer = ByteBuffer.wrap(output.toByteArray());
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try {
                DsCommandExecutionJournal.forceDirectory(parent);
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 文件系统无法对目录做 fsync。
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void deleteContentsKeepingOwnerMarker(Path directory) throws IOException {
        Path marker = directory.resolve(OWNER_MARKER);
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!file.equals(marker)) {
                    Files.delete(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                if (!dir.equals(directory)) {
                    Files.delete(dir);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Files.deleteIfExists(marker);
        Files.delete(directory);
    }

    private String fileKey(Path path) throws IOException {
        Object fileKey = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        return fileKey == null ? "" : fileKey.toString();
    }

    private boolean isEmptyDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path) || Files.isSymbolicLink(path)) {
            return false;
        }
        try (java.util.stream.Stream<Path> children = Files.list(path)) {
            return children.findAny().isEmpty();
        }
    }

    private boolean isRestorePhase(String phase) {
        return "RESTORING".equals(phase) || "SOURCE_RESTORED".equals(phase) || "LINK_RESTORED".equals(phase)
                || "RESTORED".equals(phase);
    }

    private boolean isKnownPhase(String phase) {
        return "PLANNED".equals(phase) || "TARGET_DIRECTORY_CREATED".equals(phase) || "TARGET_RESERVED".equals(phase)
                || "SOURCE_PRESERVED".equals(phase) || "PREPARED".equals(phase) || "CONFLICTED".equals(phase)
                || isRestorePhase(phase);
    }

    private ServiceUpgradeReply reply(ServiceUpgradeResult result, String upgradeId, String sha256, String detail) {
        return ServiceUpgradeReply.newBuilder()
                .setResult(result)
                .setUpgradeId(upgradeId == null ? "" : upgradeId)
                .setTargetPackageSha256(sha256 == null ? "" : sha256)
                .setDetail(detail == null ? "" : detail)
                .build();
    }

    private ServiceUpgradeReply nodeReply(ServiceUpgradeResult result, String upgradeId, String sha256, String detail, Record record) {
        if (record.nodeStateJson == null || record.nodeStateJson.isBlank()) {
            throw new IllegalStateException("节点部署日志缺少持久化原状快照");
        }
        return ServiceUpgradeReply.newBuilder()
                .setResult(result)
                .setUpgradeId(upgradeId)
                .setTargetPackageSha256(sha256)
                .setDetail(detail)
                .setNodeKind(record.nodeKind)
                .setNodeStateJson(record.nodeStateJson)
                .build();
    }

    private String nodeStateJson(Record record) throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("nodeKind", record.nodeKind.name());
        state.put("currentInstallDir", record.currentInstallDir);
        state.put("targetInstallDir", record.targetInstallDir);
        state.put("stableLink", record.stableLink);
        state.put("sourceExisted", record.sourceExisted);
        state.put("stableLinkExisted", record.stableLinkExisted);
        state.put("originalLinkTarget", record.originalLinkTarget);
        state.put("targetWasAbsent", record.targetWasAbsent);
        return NODE_STATE_MAPPER.writeValueAsString(state);
    }

    private static final class RequestData {
        private final ServiceUpgradeOperation operation;
        private final String serviceName;
        private final String upgradeId;
        private final int clusterId;
        private final int serviceInstanceId;
        private final ServiceNodeKind nodeKind;
        private final String currentInstallDir;
        private final String targetInstallDir;
        private final String stableLink;
        private final String sourceProgramVersion;
        private final String sha256;

        private RequestData(ServiceUpgradeOperation operation, String serviceName, String upgradeId, int clusterId,
                            int serviceInstanceId, ServiceNodeKind nodeKind, String currentInstallDir,
                            String targetInstallDir, String stableLink, String sourceProgramVersion, String sha256) {
            this.operation = operation;
            this.serviceName = serviceName;
            this.upgradeId = upgradeId;
            this.clusterId = clusterId;
            this.serviceInstanceId = serviceInstanceId;
            this.nodeKind = nodeKind;
            this.currentInstallDir = currentInstallDir;
            this.targetInstallDir = targetInstallDir;
            this.stableLink = stableLink;
            this.sourceProgramVersion = sourceProgramVersion;
            this.sha256 = sha256;
        }
    }

    private static final class Record {
        private String serviceName;
        private String upgradeId;
        private int clusterId;
        private int serviceInstanceId;
        private String currentInstallDir;
        private String targetInstallDir;
        private String stableLink;
        private ServiceNodeKind nodeKind;
        private String sourceProgramVersion;
        private String sha256;
        private String originalLinkTarget;
        private String previousInstallDir;
        private String sourceFileKey;
        private boolean sourceWasRenamed;
        private boolean sourceExisted;
        private boolean stableLinkExisted;
        private boolean targetWasAbsent;
        private String targetFileKey = "";
        private String nodeStateJson;
        private String phase;
    }

    public static final class RejectedException extends Exception {
        private RejectedException(String message) {
            super(message);
        }
    }
}
