/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ai.mcp.client;

import io.yupiik.ai.sse.SseLineParser.Event;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.mcp.model.ResultType;
import io.yupiik.fusion.mcp.protocol.MCPProtocol;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Streamable HTTP MCP, consuming SSE incrementally rather than buffering until EOF. */
public class HttpMcpClient extends RemoteMcpClient {
    private static final String DISCOVER = "server/discover";
    private static final long DISCOVERY_ID = 0; // Separate from the normal request sequence (which starts at 1).

    public HttpMcpClient(
            final String name,
            final String url,
            final String apiKey,
            final List<String> headers,
            final long timeoutSeconds,
            final JsonMapper mapper,
            final ExtendedHttpClient client) {
        super(name, url, apiKey, headers, timeoutSeconds, mapper, client);
    }

    /** OAuth must use a redirect-disabled transport with no credential-logging listeners. */
    public HttpMcpClient(
            final String name,
            final String url,
            final String apiKey,
            final List<String> headers,
            final long timeoutSeconds,
            final JsonMapper mapper,
            final ExtendedHttpClient client,
            final McpOAuth oauth) {
        super(name, url, apiKey, headers, timeoutSeconds, mapper, client, oauth);
    }

    @Override
    protected URI postUri() {
        return uri;
    }

    @Override
    protected boolean discoverStateless(final Operation op) throws IOException, InterruptedException {
        final var version = MCPProtocol.STATELESS_VERSIONS.getFirst();
        final Object advertisement;
        try {
            advertisement = exchange(op, message(DISCOVERY_ID, DISCOVER, Map.of()), DISCOVERY_ID, false, version);
        } catch (final McpHttpException failure) {
            // Older endpoints reject either the version header (400) or the discovery method (404).
            if (failure.statusCode() == 400 || failure.statusCode() == 404) {
                return false;
            }
            throw failure;
        } catch (final RpcException failure) {
            if (failure.code == -32601 || failure.code == MCPProtocol.UNSUPPORTED_PROTOCOL_VERSION) {
                return false;
            }
            throw failure;
        }
        if (!(advertisement instanceof Map<?, ?> result)
                || !ResultType.complete.equals(result.get("resultType"))
                || !(result.get("supportedVersions") instanceof List<?> supported)
                || !supported.contains(version)) {
            throw new IOException("MCP " + name + ": invalid stateless discovery result");
        }
        op.check();
        sessionId = null;
        protocolVersion = version;
        return true;
    }

    @Override
    protected Object exchange(
            final Operation op, final Map<String, Object> message, final Long id, final boolean initialize)
            throws IOException, InterruptedException {
        return exchange(op, message, id, initialize, isStateless() ? protocolVersion : null);
    }

    private Object exchange(
            final Operation op,
            final Map<String, Object> message,
            final Long id,
            final boolean initialize,
            final String statelessVersion)
            throws IOException, InterruptedException {
        final var method = (String) message.get("method");
        final var builder = builder(uri, op, statelessVersion).header("content-type", "application/json");
        if (statelessVersion != null) {
            statelessRequest(builder, message, method, statelessVersion);
        }
        final var response = send(
                op,
                builder.POST(HttpRequest.BodyPublishers.ofByteArray(mapper.toBytes(message)))
                        .build(),
                DISCOVER.equals(method)
                        || initialize
                        || "tools/list".equals(method)
                        || "notifications/initialized".equals(method));
        try {
            if (initialize && statelessVersion == null) {
                op.check();
                final var session = response.headers().firstValue("mcp-session-id");
                if (session.isPresent()) {
                    final var value = session.orElseThrow();
                    if (value.isEmpty() || value.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
                        throw new IOException("MCP " + name + ": invalid session ID");
                    }
                    sessionId = value;
                }
            }
            if (id == null) {
                return null;
            }
            final var contentType = response.headers()
                    .firstValue("content-type")
                    .orElse("")
                    .split(";", 2)[0]
                    .strip()
                    .toLowerCase(Locale.ROOT);
            if ("text/event-stream".equals(contentType)) {
                final var reader = new McpSseReader(response.body(), MAX_RESPONSE_SIZE);
                Event event;
                while ((event = reader.next()) != null) {
                    op.check();
                    if (!"message".equals(event.type())) {
                        continue;
                    }
                    final var incoming = decode(event.data());
                    if (!(statelessVersion != null ? statelessNotification(incoming) : serverMessage(op, incoming))) {
                        // This POST stream belongs to this request, not to other concurrent POSTs.
                        if (sameId(incoming.get("id"), id)) {
                            return result(incoming, id);
                        }
                        throw new IOException("MCP " + name + ": unexpected JSON-RPC response ID");
                    }
                }
                throw new IOException("MCP " + name + ": SSE stream ended before response");
            }
            if (!"application/json".equals(contentType)) {
                throw new IOException("MCP " + name + ": expected JSON or SSE response");
            }
            final var body = response.body().readNBytes(MAX_RESPONSE_SIZE + 1);
            if (body.length > MAX_RESPONSE_SIZE) {
                throw new IOException("MCP " + name + ": JSON response exceeds maximum size");
            }
            return result(decode(new String(body, StandardCharsets.UTF_8)), id);
        } finally {
            op.release(response.body());
        }
    }

    private void statelessRequest(
            final HttpRequest.Builder builder,
            final Map<String, Object> message,
            final String method,
            final String version)
            throws IOException {
        final var params = new LinkedHashMap<>();
        if (message.get("params") instanceof Map<?, ?> supplied) {
            params.putAll(supplied);
        }
        final var meta = new LinkedHashMap<>();
        final var suppliedMeta = params.get("_meta");
        if (suppliedMeta instanceof Map<?, ?> entries) {
            meta.putAll(entries);
        } else if (params.containsKey("_meta")) {
            throw new IOException("MCP " + name + ": expected object for request _meta");
        }
        meta.put(MCPProtocol.PROTOCOL_VERSION_META, version);
        meta.put(MCPProtocol.CLIENT_INFO_META, CLIENT_INFO);
        meta.put(MCPProtocol.CLIENT_CAPABILITIES_META, Map.of());
        params.put("_meta", meta);
        message.put("params", params);
        final var route =
                switch (method) {
                    case "tools/call", "prompts/get" -> params.get("name");
                    case "resources/read" -> params.get("uri");
                    case "tasks/get", "tasks/update", "tasks/cancel" -> params.get("taskId");
                    default -> null;
                };
        builder.setHeader(MCPProtocol.METHOD_HEADER, method);
        if (route instanceof String value && !value.isBlank()) {
            builder.setHeader(MCPProtocol.NAME_HEADER, value);
        }
    }

    private boolean statelessNotification(final Map<?, ?> incoming) throws IOException {
        if (!incoming.containsKey("method")) {
            return false;
        }
        if (incoming.containsKey("id")) {
            throw new IOException("MCP " + name + ": unexpected server request on stateless response stream");
        }
        return true;
    }

    @Override
    protected void terminate(final Operation op) throws IOException, InterruptedException {
        final var response = send(op, builder(uri, op).DELETE().build());
        op.release(response.body());
    }
}
