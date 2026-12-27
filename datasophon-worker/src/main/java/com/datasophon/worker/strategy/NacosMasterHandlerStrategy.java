package com.datasophon.worker.strategy;

import com.datasophon.common.Constants;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.utils.BCryptUtils;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.worker.handler.ServiceHandler;
import com.datasophon.worker.utils.FileUtils;
import com.datasophon.worker.utils.SqlUtils;

import java.io.File;
import java.io.FileInputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Properties;

public class NacosMasterHandlerStrategy extends AbstractHandlerStrategy implements ServiceRoleStrategy {

    public NacosMasterHandlerStrategy(String serviceName, String serviceRoleName) {
        super(serviceName, serviceRoleName);
    }

    @Override
    public ExecResult handler(ServiceRoleOperateCommand command) throws SQLException, ClassNotFoundException {
        ServiceHandler serviceHandler = new ServiceHandler(command.getServiceName(), command.getServiceRoleName());
        String workPath = PkgInstallPathUtils.getInstallHome(command);
        if (command.getCommandType().equals(CommandType.INSTALL_SERVICE)) {
            ExecResult execResult = new ExecResult();
            String applicationPath = workPath + Constants.SLASH + "conf/application.properties";
            String pwdApplicationPath = workPath + Constants.SLASH + "conf/user-mgmt.properties";
            String sqlPath = workPath + Constants.SLASH + "conf/mysql-schema.sql";
            logger.info("check if nacos database is ready");
            logger.info("applicationPath:{}, sqlPath:{}", applicationPath, sqlPath);
            File applicationFile = new File(applicationPath);
            File pwdApplicationFile = new File(pwdApplicationPath);
            boolean isPasswordFileExists = pwdApplicationFile.exists();
            logger.info("isApplicationFileExists:{}, isPasswordFileExists:{}", applicationFile.exists(), isPasswordFileExists);
            if (applicationFile.exists()) {
                try {
                    Properties properties = new Properties();
                    try (FileInputStream fis = new FileInputStream(applicationFile)) {
                        properties.load(fis);
                    }
                    initializeDatabase(properties, sqlPath);
                } catch (Exception e) {
                    logger.error(e.getMessage(), e);
                    execResult.setExecErrOut(e.getMessage());
                    return execResult;
                }
            } else {
                logger.error("application.properties not found in {}", workPath);
                execResult.setExecErrOut("application.properties not found");
                return execResult;
            }
        }
        return serviceHandler.start(command.getStartRunner(), command.getStatusRunner(),
                command, command.getRunAs(), command.isCheckStatus());
    }

    void initializeDatabase(Properties properties, String sqlPath) throws Exception {
        String url = properties.getProperty("db.url.0");
        String user = properties.getProperty("db.user.0");
        String password = properties.getProperty("db.password.0");
        try (Connection con = DriverManager.getConnection(url, user, password)) {
            if (SqlUtils.getTableList(con).contains("config_info")) {
                return;
            }
            // Preserve the previous hashpw input conversion, including an absent property.
            String identity = properties.getProperty("nacos.core.auth.server.identity.value");
            String encoded = BCryptUtils.hashpw(String.valueOf(identity));
            SqlUtils.executeBatch(con, FileUtils.loadFileSQL(sqlPath));
            try (PreparedStatement insert = con.prepareStatement("INSERT INTO users (username, password, enabled) VALUES (?, ?, 1)")) {
                insert.setString(1, "nacos");
                insert.setString(2, encoded);
                insert.executeUpdate();
            }
            try (PreparedStatement insert = con.prepareStatement("INSERT INTO roles (username, role) VALUES (?, ?)")) {
                insert.setString(1, "nacos");
                insert.setString(2, "ROLE_ADMIN");
                insert.executeUpdate();
            }
            logger.info("initialize nacos database success");
        }
    }
}
