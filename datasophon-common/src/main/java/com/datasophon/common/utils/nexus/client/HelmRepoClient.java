package com.datasophon.common.utils.nexus.client;

import com.datasophon.common.utils.nexus.vo.Component;
import com.datasophon.common.utils.nexus.vo.ExecResult;

import java.io.File;
import java.io.IOException;
import java.net.http.HttpRequest.BodyPublishers;
import java.util.List;

import cn.hutool.core.util.VersionUtil;

/**
 * @author zhanghuangbin
 */
public class HelmRepoClient extends CommonNexusClient {

    private final String repo;

    public HelmRepoClient(String repo) {
        this.repo = repo;
    }

    public ExecResult uploadChartToHelmRepo(File file) throws IOException {
        String url = String.format("%s/repository/%s/%s", uri.getUri(), repo, file.getName());
        return upload(authenticated(url, TRANSFER_TIMEOUT_MS)
                .header("Content-Type", "application/octet-stream")
                .PUT(BodyPublishers.ofFile(file.toPath())).build());
    }

    public Component getNewestComponent(String folder) throws IOException {
        List<Component> components = listMatchedItem(repo, folder);
        if (components.isEmpty()) {
            return null;
        }

        Component component = components.get(0);
        for (Component comp : components) {
            if (VersionUtil.isGreaterThan(comp.getVersion(), component.getVersion())) {
                component = comp;
            }
        }
        return component;
    }

}
