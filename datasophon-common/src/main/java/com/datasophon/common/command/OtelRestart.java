package com.datasophon.common.command;

import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.Sha256Utils;

import java.io.Serializable;
import java.util.List;

/** Frozen ordinary restart. The STOP logical ID links configuration and launch to the original process. */
public record OtelRestart(int serviceInstanceId, String hostname, String hostCommandId, String planDigest,
                          boolean configure, String stopId) implements Serializable {
    public static boolean runner(ServiceRoleRunner runner, String action) {
        return runner != null && "control.sh".equals(runner.getProgram()) && List.of(action).equals(runner.getArgs());
    }

    public boolean valid() {
        return serviceInstanceId > 0 && hostname != null && !hostname.isBlank() && hostCommandId != null && !hostCommandId.isBlank()
                && Sha256Utils.isValidHex(planDigest);
    }

    public OtelRestart afterStop(String id) {
        return new OtelRestart(serviceInstanceId, hostname, hostCommandId, planDigest, configure, id);
    }
}
