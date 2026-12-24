/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.builtin.MemoryWriteTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = MemoryEventsTest.Config.class)
class MemoryEventsTest {
    @TempDir
    static Path home;

    @Test
    void listenersSelectReadsBySession(@Fusion final CodingAgentConfiguration config) {
        final var root = home.resolve("read");
        final var local = new MemoryStore(config);
        local.append(false, List.of("ordinary project fact"), root);
        final var scope = "session";
        final var store = new MemoryStore(config, emitter(event -> {
            final var read = (MemoryReadEvent) event;
            if (!scope.equals(read.sessionId())) {
                return;
            }
            if (read.global()) {
                assertNull(read.workdir());
                read.respond("- managed global fact");
            } else {
                assertEquals(root, read.workdir());
                read.veto();
            }
        }));

        assertEquals("- managed global fact", store.readGlobal(scope));
        assertEquals("", store.readProject(root, scope));
        final var prompt = store.promptSection("", 1000, root, List.of(), scope);
        assertTrue(prompt.contains("managed global fact"));
        assertFalse(prompt.contains("ordinary project fact"));
        assertTrue(store.readProject(root, "other").contains("ordinary project fact"));
    }

    @Test
    void ordinaryToolDispatchesOnceAndDefersWritesUntilAfterListeners(@Fusion final CodingAgentConfiguration config) {
        final var root = home.resolve("tool");
        final var writes = new ArrayList<String>();
        final var store = new MemoryStore(config, emitter(event -> {
            if (event instanceof MemoryWriteEvent write) {
                assertNull(write.sessionId());
                assertEquals(root, write.workdir());
                assertFalse(write.global());
                writes.add("dispatch:" + write.fact());
                if (!"fallback".equals(write.fact())) {
                    write.handle(() -> {
                        writes.add("handled:" + write.fact());
                        return "stored externally";
                    });
                    if ("vetoed".equals(write.fact())) {
                        write.veto();
                    }
                }
                writes.add("done");
            }
        }));
        final var tool = new MemoryWriteTool(store);
        final var context = ToolContext.empty(root, new DisabledSandbox(root));
        assertEquals(
                "stored externally",
                tool.execute(Map.of("fact", "  handled  "), context).output());
        assertTrue(tool.execute(Map.of("fact", "vetoed"), context).success());
        assertFalse(Files.exists(store.projectMemoryFile(root)));
        assertTrue(tool.execute(Map.of("fact", "fallback"), context).success());
        assertTrue(store.readProject(root).contains("fallback"));
        assertEquals(
                List.of(
                        "dispatch:handled",
                        "done",
                        "handled:handled",
                        "dispatch:vetoed",
                        "done",
                        "dispatch:fallback",
                        "done"),
                writes);
    }

    @Test
    void readVetoWinsAndCompactionDoesNotUseReplacementContent(@Fusion final CodingAgentConfiguration config) {
        final var root = home.resolve("veto");
        final var local = new MemoryStore(config);
        local.append(false, List.of("ordinary project fact"), root);
        final var store = new MemoryStore(config, emitter(event -> {
            final var read = (MemoryReadEvent) event;
            read.veto();
            read.respond("listener fact");
        }));
        assertEquals("", store.readProject(root));
        assertEquals(
                "no project memory to compact", new MemoryCompactor(null, config, store, null, null).compactNow(root));
        assertTrue(local.readProject(root).contains("ordinary project fact"));
    }

    @Test
    void duplicateWritersDoNotRunBeforeResolution(@Fusion final CodingAgentConfiguration config) {
        final var root = home.resolve("write");
        final var store = new MemoryStore(config, emitter(event -> {
            if (event instanceof MemoryWriteEvent write && "duplicate".equals(write.sessionId())) {
                write.handle(() -> fail("first writer ran"));
                write.handle(() -> fail("second writer ran"));
            }
        }));
        assertThrows(IllegalStateException.class, () -> store.append(false, List.of("duplicate"), root, "duplicate"));
        assertFalse(Files.exists(store.projectMemoryFile(root)));
        store.append(false, List.of("fallback"), root, "unclaimed");
        assertTrue(store.readProject(root).contains("fallback"));
    }

    private static EventSender emitter(final Consumer<Object> events) {
        return new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                events.accept(event);
            }
        });
    }

    public static class Config extends ConfigurationTestModule {
        public Config() {
            super(Map.of("yca.storageHome", home.toString(), "yca.memory.enabled", "true"));
        }
    }
}
