package com.datasophon.common.model.uni;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

import lombok.Data;

@Data
public class DorisDatasource implements Serializable {

    private String userName;

    private String port;

    private String webPort;

    private String password;

    private String host;

    private Map<String, Object> other;

    private List<String> beHostPorts;

    private int isKerberos;

    private String hivePrincipal;
}
