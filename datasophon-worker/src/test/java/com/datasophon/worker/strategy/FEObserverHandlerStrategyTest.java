package com.datasophon.worker.strategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;

import java.util.Map;

import org.junit.jupiter.api.Test;

class FEObserverHandlerStrategyTest {

    @Test
    void rendersRoutingFieldsWithoutCommandVariables() {
        var command = new ServiceRoleOperateCommand();
        command.setServiceName("DORIS");
        command.setServiceRoleName("FE");
        command.setCommandType(CommandType.INSTALL_SERVICE);
        command.setVariables(Map.of("example", "excluded"));
        var summary = FEObserverHandlerStrategy.commandSummary(command);
        assertEquals("DORIS", summary.path("serviceName").asText());
        assertEquals("FE", summary.path("serviceRoleName").asText());
        assertEquals("INSTALL_SERVICE", summary.path("commandType").asText());
        assertFalse(summary.toString().contains("excluded"));
    }
}
