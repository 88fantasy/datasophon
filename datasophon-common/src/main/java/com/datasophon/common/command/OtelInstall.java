package com.datasophon.common.command;

import com.datasophon.common.enums.HookType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.HookConfig;
import com.datasophon.common.utils.Sha256Utils;

import java.io.Serializable;
import java.util.List;

/** The only ordinary installation for which a package and its post-install output can be verified. */
public record OtelInstall(int serviceInstanceId, String hostname, String version, String configurationDigest) implements Serializable {
    public static final String SERVICE = "OTELCOLLECTOR";
    public static final String ROLE = "OtelCollector";
    public static final String VERSION = "0.157.0";
    public static final String PACKAGE = "otelcol-contrib_0.157.0_linux_amd64.tar.gz";
    public static final String DIRECTORY = "otelcol-contrib_0.157.0";
    public static final String LINK = "otelcollector";

    public static boolean matches(ServiceRoleResource role) {
        return SERVICE.equals(role.getServiceName()) && ROLE.equals(role.getServiceRoleName())
                && PACKAGE.equals(role.getPackageName()) && DIRECTORY.equals(role.getDecompressPackageName());
    }

    public static boolean hasControlHook(List<HookConfig> hooks) {
        if (hooks == null || hooks.size() != 1) {
            return false;
        }
        HookConfig hook = hooks.getFirst();
        return hook.getType() == HookType.POST_INSTALL && "download".equals(hook.getAction())
                && (hook.getCondition() == null || hook.getCondition().isBlank()) && hook.getParams() != null
                && "script/control.sh".equals(hook.getParams().get("from")) && "control.sh".equals(hook.getParams().get("to"))
                && hook.getParams().get("md5") instanceof String md5 && md5.matches("[0-9a-fA-F]{32}");
    }

    public boolean accepts(InstallServiceRoleCommand command) {
        return matches(command) && VERSION.equals(version) && serviceInstanceId > 0 && hostname != null && !hostname.isBlank()
                && command.getServiceRoleType() == ServiceRoleType.WORKER && Boolean.TRUE.equals(command.getCreateDecompressDir())
                && command.getClusterId() != null && command.getClusterId() > 0 && command.getHostCommandId() != null
                && !command.getHostCommandId().isBlank() && command.getDsCommandIdentity() == null && command.getUpgradeId() == null
                && Sha256Utils.isValidHex(configurationDigest) && Sha256Utils.isValidHex(command.getExpectedPackageSha256())
                && hasControlHook(command.getHooks());
    }
}
