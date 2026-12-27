package com.datasophon.common.model.uni;

import java.io.Serializable;
import java.util.Map;

import lombok.Data;

@Data
public class MysqlDatasource implements Serializable {

    private String userName;

    private String port;

    private String password;

    private String host;

    private Map<String, Object> other;

    private int isKerberos;
}
