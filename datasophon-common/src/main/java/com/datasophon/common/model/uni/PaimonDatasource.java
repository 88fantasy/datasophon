package com.datasophon.common.model.uni;

import java.io.Serializable;
import java.util.Map;

import lombok.Data;

@Data
public class PaimonDatasource implements Serializable {

    private String userName;

    private String port;

    private String password;

    private String host;

    private Map<String, Object> other;

    private String defaultFs;

    private String hadoopConfig;

    private int isKerberos;

    private String thriftUrls;

    private String warehouse;

    private String authentication;

    private String storageType;
}
