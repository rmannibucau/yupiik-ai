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
package io.yupiik.ia.agent.web;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.jsonrpc.JsonRpcEndpoint;
import io.yupiik.fusion.jsonrpc.JsonRpcHandler;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.mcp.McpManager;
import io.yupiik.ia.agent.core.util.OpenBrowser;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@code yca web} command: starts the Tomcat-free HTTP server (the JRE adapter)
 * serving the JSON-RPC API, the SSE stream and the bundled React UI, then opens
 * the default browser. Blocks until shut down.
 */
@DefaultScoped
@Command(
        name = "web",
        description =
                "Start the web UI and JSON-RPC/SSE server on the configured host and port. All modes accept --sandbox true|false (yca.sandbox.enabled); sandbox policy is independent of tool permissions.")
public class WebCommand implements Runnable, AutoCloseable {
    private final WebConf conf;
    private final SseBroker broker;
    private final WebSessionManager sessionManager;
    private final WebRestoreSessions restoreSessions;
    private final JsonRpcHandler jsonRpc;
    private final JsonMapper mapper;
    private final ScheduledExecutorService scheduler;
    private final Optional<WebServerCustomization> customization;

    private volatile JreHttpServer server;
    private ScheduledFuture<?> ping;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();

    private final McpManager mcpManager;
    private final Stdout stdout;

    public WebCommand(
            final WebConf conf,
            final SseBroker broker,
            final WebSessionManager sessionManager,
            final WebRestoreSessions restoreSessions,
            final JsonRpcHandler jsonRpc,
            final JsonMapper mapper,
            final ScheduledExecutorService scheduler,
            final McpManager mcpManager,
            final WebServerCustomization.Selection customization,
            final Stdout stdout) {
        this.stdout = stdout;
        this.customization = customization.customization();
        this.mcpManager = mcpManager;
        this.conf = conf;
        this.broker = broker;
        this.sessionManager = sessionManager;
        this.restoreSessions = restoreSessions;
        this.jsonRpc = jsonRpc;
        this.mapper = mapper;
        this.scheduler = scheduler;
    }

    @Override
    public void run() {
        Thread hook = null;
        try {
            final JreHttpServer http;
            lifecycle.lock();
            try {
                if (closed.get() || server != null) {
                    throw new IllegalStateException("Web command is already started or closed");
                }
                customization.ifPresent(it -> it.validate(conf));
                sessionManager.sandboxOverride(conf.sandbox());
                final var bindHost = bindHost(conf.host());
                sessionManager.loopbackBind(bindHost.loopback());
                mcpManager.start();
                // publish the sessions the user asked to restore OOTB; the frontend reads them (sessions.restore)
                // on boot and opens a tab for each, so `yca web --session a --session b` restores those tabs.
                restoreSessions.sessions(conf.session());
                final var endpoints = new ArrayList<Endpoint>(List.of(
                        new JsonRpcEndpoint(jsonRpc, mapper, "/api/rpc", true),
                        new SseExchangeHandler(
                                broker,
                                sessionManager::snapshotFor,
                                conf.windowBlocks(),
                                sessionManager::subscribeWithSnapshot),
                        new StaticAssetsExchangeHandler(conf.host())));
                customization.ifPresent(it -> endpoints.addAll(it.endpoints()));
                // when access logging is enabled the logger becomes the single dispatcher in front of the
                // real endpoints: it replicates the JRE matching and logs one CLF line per request
                final var dispatcher =
                        new WebEndpointDispatcher(endpoints, conf.host(), customization, () -> server.port());
                final List<Endpoint> served = conf.accessLogEnabled()
                        ? List.of(new JreAccessLogger(
                                List.of(dispatcher),
                                customization
                                        .map(WebServerCustomization::includeQueryInAccessLog)
                                        .orElse(true)))
                        : List.of(dispatcher);
                http = new JreHttpServer(
                        new JreHttpServerConfiguration(bindHost.host(), conf.port(), conf.virtualThreads()), served);
                this.server = http;
                http.start();

                startPing();
                if (conf.openBrowser()) {
                    openBrowser("http://" + conf.host() + ":" + http.port() + "/");
                }
                stdout.stream().println("web UI listening on http://" + conf.host() + ":" + http.port() + "/");
                // The web command must unblock its own await() on shutdown. CliAwaiter creates the command
                // instance via its own try-with-resources Instance (not a container-managed bean), so the
                // container closure triggered by fusion.launcher.useHook does not reach this instance: only
                // this hook (which calls close(), idempotent) stops the server and lets run() return.
                hook = new Thread(this::close, "yca-web-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
            } finally {
                lifecycle.unlock();
            }
            try {
                http.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } catch (final RuntimeException | Error failure) {
            try {
                close();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        } finally {
            if (hook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (final IllegalStateException ignored) {
                    // JVM already shutting down
                }
            }
            close();
        }
    }

    static BindHost bindHost(final String host) {
        if (host != null && !host.isBlank()) {
            try {
                final var address = java.net.InetAddress.getByName(host);
                if (address.isLoopbackAddress()) {
                    // Pin the checked address so a second hostname resolution cannot change the bind.
                    return new BindHost(address.getHostAddress(), true);
                }
            } catch (final java.net.UnknownHostException ignored) {
                // Let the server report bind errors; ACP is disabled unless the bind is known loopback.
            }
        }
        return new BindHost(host, false);
    }

    record BindHost(String host, boolean loopback) {}

    private void startPing() {
        ping = scheduler.scheduleAtFixedRate(
                () -> broker.broadcastAll(SseBroker.pingFrame()), 15, 15, TimeUnit.SECONDS);
    }

    private static void openBrowser(final String url) {
        OpenBrowser.open(url);
    }

    @Override
    @Destroy
    public void close() {
        final JreHttpServer http;
        final ScheduledFuture<?> heartbeat;
        lifecycle.lock();
        try {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            http = server;
            heartbeat = ping;
            ping = null;
        } finally {
            lifecycle.unlock();
        }
        try {
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
        } finally {
            try {
                // release every SSE exchange FIRST: JreHttpServer.close() -> stop(grace) waits briefly
                // for in-flight requests; a parked SSE subscriber is completed here so a graceful SSE
                // stream is closed cleanly, and any truly-stuck exchange is aborted by the same bounded
                // grace instead of hanging the shutdown hook on Ctrl+C.
                broker.close();
            } finally {
                try {
                    if (http != null) {
                        http.close(); // unblocks await() and frees the port
                    }
                } finally {
                    sessionManager.close();
                }
            }
        }
    }

    @RootConfiguration("-")
    public record WebConf(
            @Property(defaultValue = "\"127.0.0.1\"", documentation = "Host the web server binds to.")
            String host,

            @Property(defaultValue = "6060", documentation = "Port the web server binds to.")
            int port,

            @Property(defaultValue = "true", documentation = "Open the default browser on start.")
            boolean openBrowser,

            @Property(
                    defaultValue = "true",
                    documentation =
                            "Use a virtual-thread-per-task executor (the default); when false a plain cached pool is used.")
            boolean virtualThreads,

            @Property(
                    defaultValue = "false",
                    documentation = "Enable Common Log Format access logging: each request is logged at INFO on the "
                            + "io.yupiik.ia.agent.web.JreAccessLogger logger (one line per request).")
            boolean accessLogEnabled,

            @Property(
                    documentation =
                            "Session id(s) to restore out-of-the-box on boot: a tab is opened for each. "
                                    + "Repeat the option (--session a --session b) or use the comma form. Unknown ids are ignored.")
            List<String> session,

            @Property(
                    defaultValue = "1024",
                    documentation =
                            "How many transcript blocks (assistant/user/tool cards) are always materialized from the"
                                    + " tail of a session before 'Load earlier' pagination kicks in. Larger values render"
                                    + " a longer scroll-back without paginating but cost more DOM nodes on load and during"
                                    + " live streaming; 1024 is a good balance for large screens. The live SSE event buffer"
                                    + " (TAIL_LIMIT) is a separate, independent cap.")
            int windowBlocks,

            @Property(
                    defaultValue = "null",
                    documentation = "Override sandbox enablement for web sessions; defaults to yca.sandbox.enabled. "
                            + "Sandbox policy is independent of tool permissions.")
            Boolean sandbox) {
        public WebConf(
                final String host,
                final int port,
                final boolean openBrowser,
                final boolean virtualThreads,
                final boolean accessLogEnabled,
                final List<String> session,
                final int windowBlocks) {
            this(host, port, openBrowser, virtualThreads, accessLogEnabled, session, windowBlocks, null);
        }
    }
}
