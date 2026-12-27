package com.datasophon.common.k8s.spec.docker;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonAlias;

import lombok.Data;

@Data
public class DockerManifestEntry {
    @JsonAlias("Config")
    private String config;
    @JsonAlias("RepoTags")
    private List<String> repoTags;
    @JsonAlias("Layers")
    private List<String> layers;
}