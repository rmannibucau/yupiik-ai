/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import static io.yupiik.ia.agent.core.wiring.LazyJsonConfigurationSource.PROJECT_ACP_FORWARDING_CONFLICT;

import io.yupiik.ai.acp.protocol.Env;
import io.yupiik.ai.acp.protocol.HttpHeader;
import io.yupiik.ai.acp.protocol.McpServer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.McpConfiguration;
import io.yupiik.ia.agent.core.configuration.McpServerConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Catalog of configured ACP clients, separate from the native model providers. */
@ApplicationScoped
public class AcpClients {
    private static final Logger LOGGER = Logger.getLogger(AcpClients.class.getName());
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final Map<String, Entry> clients;
    private final List<String> ids;
    private final McpConfiguration mcp;
    private final boolean projectForwardingConflict;

    protected AcpClients() { // Fusion's lazy application-scoped proxy.
        clients = Map.of();
        ids = List.of();
        mcp = null;
        projectForwardingConflict = false;
    }

    public AcpClients(final CodingAgentConfiguration configuration) {
        this(configuration, null);
    }

    public AcpClients(final CodingAgentConfiguration configuration, final Configuration sources) {
        this.mcp = configuration.mcp();
        this.projectForwardingConflict = sources != null
                && sources.get(PROJECT_ACP_FORWARDING_CONFLICT)
                        .map(Boolean::parseBoolean)
                        .orElse(false);
        final var configured = configuration.acp().clients();
        final var counts = new HashMap<String, Integer>();
        for (final var client : configured) {
            if (client != null && client.id() != null) {
                counts.merge(client.id().toLowerCase(Locale.ROOT), 1, Integer::sum);
            }
        }

        final List<ProviderConfiguration> nativeProviders =
                configuration.provider() == null || configuration.provider().providers() == null
                        ? List.of()
                        : configuration.provider().providers();
        final var valid = new LinkedHashMap<String, Entry>();
        for (var index = 0; index < configured.size(); index++) {
            final var client = configured.get(index);
            final var id = client == null ? null : client.id();
            if (id == null || !ID.matcher(id).matches()) {
                warn(index, ".id", "must match [a-z][a-z0-9_-]{0,31}");
            } else if (counts.get(id) > 1) {
                warn(index, ".id", "is duplicated");
            } else if ("default".equals(id)
                    || nativeProviders.stream()
                            .anyMatch(provider -> provider != null && id.equalsIgnoreCase(provider.id()))) {
                warn(index, ".id", "is reserved or conflicts with a native provider");
            } else if (client.argv().isEmpty()
                    || client.argv().stream().anyMatch(arg -> arg == null || arg.contains("\0"))) {
                warn(index, ".argv", "must be a nonempty array of strings without NUL characters");
            } else {
                final var argv = client.argv().stream()
                        .map(CodingAgentConfiguration::expandHome)
                        .toList();
                final var executable = absolutePath(argv.getFirst());
                if (executable == null) {
                    warn(index, ".argv[0]", "must be an absolute executable path");
                } else if (client.environment().inherit().stream().anyMatch(AcpClients::invalidEnvironmentName)) {
                    warn(index, ".environment.inherit", "must contain only valid, non-reserved environment names");
                } else if (client.environment().set().keySet().stream().anyMatch(AcpClients::invalidEnvironmentName)) {
                    warn(index, ".environment.set", "must contain only valid, non-reserved environment names");
                } else if (client.environment().set().values().stream().anyMatch(value -> value.contains("\0"))) {
                    warn(index, ".environment.set", "must contain values without NUL characters");
                } else {
                    valid.put(
                            id,
                            new Entry(
                                    index,
                                    new AcpClientConfiguration(id, argv, client.environment(), client.mcpServers()),
                                    executable));
                }
            }
        }
        this.ids = List.copyOf(valid.keySet());
        this.clients = Map.copyOf(valid);
    }

    /** Lists valid configured IDs in declaration order, without checking or starting executables. */
    public List<String> ids() {
        return ids;
    }
    /** Configured command, even when its executable is unavailable; no filesystem access. */
    public Optional<List<String>> command(final String id) {
        return Optional.ofNullable(id == null ? null : clients.get(id))
                .map(entry -> entry.configuration().argv());
    }

    /** Finds the exact ID if its executable is available. Does not launch anything. */
    public Optional<AcpClientConfiguration> find(final String id) {
        final var entry = id == null ? null : clients.get(id);
        if (entry == null) {
            return Optional.empty();
        }
        if (!Files.isRegularFile(entry.executable()) || !Files.isExecutable(entry.executable())) {
            warn(entry.index(), ".argv[0]", "is not an available executable file");
            return Optional.empty();
        }
        return Optional.of(entry.configuration());
    }

    /** Resolves trusted server definitions, including configured credentials, without opening native connections. */
    public List<McpServer> forwardedMcpServers(final String id) {
        final var entry = id == null ? null : clients.get(id);
        if (entry == null) {
            throw AcpClient.failure("ACP client is not configured");
        }
        final var selection = entry.configuration().mcpServers();
        if (selection.isEmpty()) {
            return List.of();
        }
        if (projectForwardingConflict) {
            throw forwardingFailure(entry, "cannot be used with project ACP client or MCP server/enablement settings");
        }
        if (mcp == null || !mcp.enabled()) {
            throw forwardingFailure(entry, "cannot be used while yca.mcp.enabled is false");
        }
        final var definitions = mcp.servers() == null ? List.<McpServerConfiguration>of() : mcp.servers();
        if (selection.contains("*") && selection.size() != 1) {
            throw forwardingFailure(entry, "'*' must be the only entry");
        }
        final var names = selection.contains("*")
                ? definitions.stream()
                        .filter(server -> server != null
                                && server.enabled()
                                && !"yca".equals(server.name())
                                && !oauthServer(server.name())
                                && !present(server.dir()))
                        .map(McpServerConfiguration::name)
                        .toList()
                : selection;
        final var seen = new HashSet<String>();
        final var servers = new ArrayList<McpServer>(names.size());
        for (var index = 0; index < names.size(); index++) {
            final var name = names.get(index);
            final var field = "entry " + index + ": ";
            if (!present(name) || !seen.add(name)) {
                throw forwardingFailure(entry, field + "expected a nonblank, unique server name");
            }
            if ("yca".equals(name)) {
                throw forwardingFailure(entry, field + "the built-in MCP server cannot be forwarded");
            }
            if (oauthServer(name)) {
                throw forwardingFailure(entry, field + "OAuth servers cannot be forwarded");
            }
            final var matches = definitions.stream()
                    .filter(server -> server != null && name.equals(server.name()))
                    .toList();
            if (matches.size() != 1) {
                throw forwardingFailure(entry, field + "expected exactly one matching server in yca.mcp.servers");
            }

            servers.add(forwardingServer(entry, field, matches.getFirst()));
        }
        return List.copyOf(servers);
    }

    private boolean oauthServer(final String name) {
        return name != null
                && mcp.oauthServers() != null
                && mcp.oauthServers().stream().anyMatch(server -> server != null && name.equals(server.name()));
    }

    private static McpServer forwardingServer(
            final Entry entry, final String field, final McpServerConfiguration server) {
        if (!server.enabled()) {
            throw forwardingFailure(entry, field + "the MCP server is disabled");
        }
        if (present(server.dir())) {
            throw forwardingFailure(entry, field + "a custom MCP dir cannot be represented in ACP v1");
        }
        if (present(server.url())) {
            if (present(server.command()) || nonempty(server.args()) || nonempty(server.env())) {
                throw forwardingFailure(entry, field + "HTTP MCP must not also configure a command, args or env");
            }
            if (!httpEndpoint(server.url())) {
                throw forwardingFailure(entry, field + "expected an HTTP(S) URL without user info, query or fragment");
            }
            final var headers = new ArrayList<HttpHeader>();
            if (present(server.apiKey())) {
                headers.add(new HttpHeader("Authorization", "Bearer " + server.apiKey()));
            }
            for (final var header : server.headers() == null ? List.<String>of() : server.headers()) {
                final var pair = assignment(entry, field, "header", header);
                headers.add(new HttpHeader(pair.name(), pair.value()));
            }
            return new McpServer("http", server.name(), null, null, null, server.url(), List.copyOf(headers));
        }
        if (present(server.apiKey()) || nonempty(server.headers())) {
            throw forwardingFailure(entry, field + "stdio MCP must not configure apiKey or headers");
        }
        final var args = server.args() == null ? List.<String>of() : server.args();
        if (!present(server.command())
                || absolutePath(server.command()) == null
                || args.stream().anyMatch(arg -> arg == null || arg.contains("\0"))) {
            throw forwardingFailure(entry, field + "stdio MCP requires an absolute command and valid args");
        }
        final var env = new ArrayList<Env>();
        final var names = new HashSet<String>();
        for (final var variable : server.env() == null ? List.<String>of() : server.env()) {
            final var pair = assignment(entry, field, "env", variable);
            if (!ENV_NAME.matcher(pair.name()).matches() || pair.value().contains("\0") || !names.add(pair.name())) {
                throw forwardingFailure(entry, field + "invalid or duplicate MCP env entry");
            }
            env.add(pair);
        }
        return McpServer.of(null, server.name(), server.command(), List.copyOf(args), List.copyOf(env));
    }

    private static Env assignment(final Entry entry, final String field, final String kind, final String assignment) {
        final var separator = assignment == null ? -1 : assignment.indexOf('=');
        if (separator <= 0) {
            throw forwardingFailure(entry, field + "invalid MCP " + kind + " entry (expected KEY=VALUE)");
        }
        return new Env(assignment.substring(0, separator), assignment.substring(separator + 1));
    }

    private static boolean httpEndpoint(final String value) {
        try {
            final var uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && uri.getPort() <= 65535;
        } catch (final IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean present(final String value) {
        return value != null && !value.isBlank();
    }

    private static boolean nonempty(final List<?> value) {
        return value != null && !value.isEmpty();
    }

    private static AcpClient.Failure forwardingFailure(final Entry entry, final String message) {
        return AcpClient.failure("yca.acp.clients[" + entry.index() + "].mcpServers: " + message);
    }

    private static Path absolutePath(final String executable) {
        try {
            final var path = Path.of(executable);
            return path.isAbsolute() ? path : null;
        } catch (final InvalidPathException ignored) {
            return null;
        }
    }

    private static boolean invalidEnvironmentName(final String name) {
        return !ENV_NAME.matcher(name).matches() || "PATH".equalsIgnoreCase(name);
    }

    private static void warn(final int index, final String field, final String message) {
        LOGGER.warning(() -> "Ignoring yca.acp.clients[" + index + "]" + field + ": " + message);
    }

    private record Entry(int index, AcpClientConfiguration configuration, Path executable) {}
}
