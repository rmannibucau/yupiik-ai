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

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class AcpTransportFixture implements AutoCloseable {
    private final Path trace;
    private final JsonMapper mapper;
    private final CodingAgentConfiguration configuration;
    private final AcpClients catalog;
    private final AcpProcessRegistry.Deadlines deadlines;
    final Path launch;
    AcpProcessRegistry registry;

    AcpTransportFixture(
            final JsonMapper mapper,
            final Path root,
            final String scenario,
            final AcpProcessRegistry.Deadlines deadlines)
            throws Exception {
        this(mapper, root, scenario, deadlines, new SandboxEnvironmentConfiguration(List.of(), Map.of()));
    }

    AcpTransportFixture(
            final JsonMapper mapper,
            final Path root,
            final String scenario,
            final AcpProcessRegistry.Deadlines deadlines,
            final SandboxEnvironmentConfiguration environment)
            throws Exception {
        this(mapper, root, scenario, deadlines, environment, List.of(), Map.of());
    }

    AcpTransportFixture(
            final JsonMapper mapper,
            final Path root,
            final String scenario,
            final AcpProcessRegistry.Deadlines deadlines,
            final SandboxEnvironmentConfiguration environment,
            final List<String> forwarded,
            final Map<String, ?> mcp)
            throws Exception {
        this.mapper = mapper;
        this.deadlines = deadlines;
        launch = Files.createDirectory(root.resolve("launch"));
        trace = root.resolve("trace.jsonl").toAbsolutePath();
        final var args = List.of(
                ScriptedAcpPeer.javaExecutable(),
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ScriptedAcpPeer.class.getName(),
                trace.toString(),
                scenario);
        configuration = mapper.fromString(
                CodingAgentConfiguration.class,
                mapper.toString(Map.of(
                        "acp",
                                Map.of(
                                        "clients",
                                        List.of(new AcpClientConfiguration("peer", args, environment, forwarded))),
                        "mcp", mcp,
                        "storageHome", root.resolve("storage").toString())));
        catalog = new AcpClients(configuration);
        registry = new AcpProcessRegistry(catalog, mapper, launch, deadlines);
    }

    AcpTransportFixture(final JsonMapper mapper, final Path root, final String scenario) throws Exception {
        this(mapper, root, scenario, new AcpProcessRegistry.Deadlines(5_000, 500, 60_000));
    }

    AcpClientConfiguration client() {
        return catalog.find("peer").orElseThrow();
    }

    SessionStore store() {
        return new FileSessionStore(configuration, mapper, Clock.systemUTC());
    }

    CodingAgentConfiguration configuration() {
        return configuration;
    }

    void restart() {
        registry.close();
        registry = new AcpProcessRegistry(catalog, mapper, launch, deadlines);
    }

    List<Map<String, Object>> frames() {
        try {
            if (!Files.exists(trace)) {
                return List.of();
            }
            final var content = Files.readString(trace);
            final var end = content.lastIndexOf('\n');
            return end < 0
                    ? List.of()
                    : content.substring(0, end)
                            .lines()
                            .map(line -> AcpWire.object(mapper.fromString(Object.class, line)))
                            .toList();
        } catch (final java.io.IOException error) {
            throw new IllegalStateException(error);
        }
    }

    List<Map<String, Object>> frames(final String key, final Object value) {
        return frames().stream().filter(frame -> value.equals(frame.get(key))).toList();
    }

    static void await(final BooleanSupplier predicate) throws Exception {
        final var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!predicate.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertTrue(predicate.getAsBoolean(), "condition did not become true before deadline");
    }

    @Override
    public void close() {
        registry.close();
    }
}
