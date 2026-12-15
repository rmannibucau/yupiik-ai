/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.ia.agent.core.configuration.SandboxUnixSocketBridgeConfiguration;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Ephemeral trusted IPC capability, never owner/task JSON or child-session authority. */
public final class TaskGitCapability {
    public enum Authority {
        UNQUALIFIED,
        READ_ONLY_GIT_MEDIATION,
        MEDIATED_GIT_PUBLICATION
    }

    private final Authority authority;
    private final String session;
    private final SandboxUnixSocketBridgeConfiguration bridge;
    private final Map<String, String> environment;

    public TaskGitCapability(
            final String session,
            final Map<String, String> repositories,
            final String username,
            final String password,
            final Path socket,
            final int port,
            final Authority authority) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.session = Objects.requireNonNull(session);
        if (session.isBlank()
                || repositories.isEmpty()
                || repositories.size() > 32
                || username == null
                || !username.matches("[A-Za-z0-9_-]{1,128}")
                || password == null
                || !password.matches("[A-Za-z0-9_-]{40,128}")
                || !socket.isAbsolute()
                || !socket.normalize().equals(socket)
                || !socket.getFileName().toString().equals("bridge")
                || !socket.getParent().getFileName().toString().startsWith("git-")
                || port < 1024
                || port > 65535
                || port == 3128) {
            throw new SecurityException("Invalid private Git capability");
        }
        bridge = new SandboxUnixSocketBridgeConfiguration(socket.toString(), port);
        final var env = new HashMap<String, String>();
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        final var config = new ArrayList<Map.Entry<String, String>>();
        config.add(Map.entry("credential.helper", ""));
        config.add(Map.entry("http.followRedirects", "false"));
        final var basic =
                Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        for (final var repository : repositories.values()) {
            final var uri = URI.create(repository);
            if (!"http".equals(uri.getScheme())
                    || !"127.0.0.1".equals(uri.getHost())
                    || uri.getPort() != port
                    || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || !uri.getPath().matches("/git/" + username + "/[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.git")) {
                throw new SecurityException("Invalid private Git repository");
            }
            config.add(Map.entry("http." + repository + ".proxy", ""));
            config.add(Map.entry("http." + repository + ".extraHeader", "Authorization: Basic " + basic));
        }
        env.put("GIT_CONFIG_COUNT", Integer.toString(config.size()));
        for (int index = 0; index < config.size(); index++) {
            env.put("GIT_CONFIG_KEY_" + index, config.get(index).getKey());
            env.put("GIT_CONFIG_VALUE_" + index, config.get(index).getValue());
        }
        environment = Map.copyOf(env);
    }

    public String session() {
        return session;
    }

    public Authority authority() {
        return authority;
    }

    public SandboxUnixSocketBridgeConfiguration bridge() {
        return bridge;
    }

    public Map<String, String> environment() {
        return environment;
    }

    @Override
    public String toString() {
        return "TaskGitCapability[private]";
    }
}
