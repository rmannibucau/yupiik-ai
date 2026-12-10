/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.documentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.handlebars.helper.HelperContext;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.fusion.json.mapper.DelegatingMapper;
import io.yupiik.ia.agent.core.cli.PromptHandlebarsHelper;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DocumentationLifecycleTest {
    private static final ThreadLocal<Probe> CURRENT = new ThreadLocal<>();

    @Test
    void closesDefaultScopedReferenceLookupsOnSuccessAndWriteFailure(@TempDir final Path root) throws Exception {
        final var probe = new Probe();
        withModule(root, probe, () -> {
            new CodingAgentDocumentationGenerator(root, Map.of("output", "ok")).run();
            assertEquals(1, probe.toolsClosed);
            assertEquals(1, probe.helpersClosed);
            assertTrue(Files.readString(root.resolve("ok/prompt-helpers.adoc")).contains("lifecycleHelper"));
            Files.writeString(root.resolve("blocked"), "not a directory");
            assertThrows(
                    UncheckedIOException.class,
                    () -> new CodingAgentDocumentationGenerator(root, Map.of("output", "blocked")).run());
            assertEquals(2, probe.toolsClosed, "A failed write must still release the tool lookup");
            assertEquals(1, probe.helpersClosed, "Helpers were not looked up after the failed tools write");
            probe.failHelper = true;
            assertThrows(
                    IllegalStateException.class,
                    () -> new CodingAgentDocumentationGenerator(root, Map.of("output", "helper-failure")).run());
            assertEquals(3, probe.toolsClosed);
            assertEquals(2, probe.helpersClosed, "A failing helper must still release its lookup");
        });
    }

    @Test
    void prettyWrapperBorrowsMapperOnSuccessAndFailure(@TempDir final Path root) throws Exception {
        final var probe = new Probe();
        withModule(root, probe, () -> {
            final var options = Map.of("output", "schema.json", "partialOutput", "copy.json");
            new ConfigurationJsonSchemaGenerator(root, options).run();
            assertEquals(1, probe.mappersClosed, "Only the lookup, not the pretty wrapper, owns the mapper");
            Files.writeString(root.resolve("blocked"), "not a directory");
            assertThrows(
                    UncheckedIOException.class,
                    () -> new ConfigurationJsonSchemaGenerator(
                                    root, Map.of("output", "blocked/schema.json", "partialOutput", "copy.json"))
                            .run());
            assertEquals(2, probe.mappersClosed);
        });
    }

    private void withModule(final Path root, final Probe probe, final CheckedAction action) throws Exception {
        final var service = root.resolve("module-service");
        Files.writeString(service, LifecycleModule.class.getName());
        final var schemas = root.resolve("schemas.json");
        Files.writeString(schemas, "{\"schemas\":{\"lifecycle.Root\":{\"type\":\"object\",\"properties\":{}}}}");
        final var documentation = root.resolve("documentation.json");
        Files.writeString(documentation, "{\"classes\":{\"lifecycle.Root\":[]},\"roots\":[\"lifecycle.Root\"]}");
        final var thread = Thread.currentThread();
        final var previous = thread.getContextClassLoader();
        // Only this build callback sees these beans; no global test module or configuration state.
        final var loader = new ClassLoader(previous) {
            @Override
            public Enumeration<URL> getResources(final String name) throws IOException {
                if (name.equals("META-INF/services/" + FusionModule.class.getName())) {
                    return Collections.enumeration(List.of(service.toUri().toURL()));
                }
                if (name.equals("META-INF/fusion/json/schemas.json")) {
                    return Collections.enumeration(List.of(schemas.toUri().toURL()));
                }
                if (name.equals("META-INF/fusion/configuration/documentation.json")) {
                    return Collections.enumeration(List.of(documentation.toUri().toURL()));
                }
                return super.getResources(name);
            }
        };
        CURRENT.set(probe);
        thread.setContextClassLoader(loader);
        try {
            action.run();
        } finally {
            thread.setContextClassLoader(previous);
            CURRENT.remove();
        }
    }

    private interface CheckedAction {
        void run() throws Exception;
    }

    private static class Probe {
        private boolean failHelper;
        private int toolsClosed;
        private int helpersClosed;
        private int mappersClosed;
    }

    public static class LifecycleModule implements FusionModule {
        @Override
        public Stream<FusionBean<?>> beans() {
            final var probe = CURRENT.get();
            return Stream.of(
                    new FusionBean<EmbeddedTool>() {
                        @Override
                        public Type type() {
                            return EmbeddedTool.class;
                        }

                        @Override
                        public EmbeddedTool create(
                                final RuntimeContainer container, final List<Instance<?>> dependents) {
                            return new EmbeddedTool() {
                                @Override
                                public String name() {
                                    return "lifecycleTool";
                                }

                                @Override
                                public String description(final Path workdir) {
                                    return "Lifecycle probe";
                                }

                                @Override
                                public ToolCategory category() {
                                    return ToolCategory.values()[0];
                                }

                                @Override
                                public Map<String, Object> schema() {
                                    return Map.of("type", "object");
                                }

                                @Override
                                public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                                    throw new UnsupportedOperationException();
                                }
                            };
                        }

                        @Override
                        public void destroy(final RuntimeContainer container, final EmbeddedTool instance) {
                            probe.toolsClosed++;
                        }
                    },
                    new FusionBean<PromptHandlebarsHelper>() {
                        @Override
                        public Type type() {
                            return PromptHandlebarsHelper.class;
                        }

                        @Override
                        public PromptHandlebarsHelper create(
                                final RuntimeContainer container, final List<Instance<?>> dependents) {
                            return new PromptHandlebarsHelper() {
                                @Override
                                public String name() {
                                    return "lifecycleHelper";
                                }

                                @Override
                                public String description() {
                                    if (probe.failHelper) {
                                        throw new IllegalStateException("Cannot describe helper");
                                    }
                                    return "Lifecycle probe";
                                }

                                @Override
                                public Object apply(final HelperContext context) {
                                    return "probe";
                                }
                            };
                        }

                        @Override
                        public void destroy(final RuntimeContainer container, final PromptHandlebarsHelper instance) {
                            probe.helpersClosed++;
                        }
                    },
                    new FusionBean<JsonMapper>() {
                        @Override
                        public Type type() {
                            return JsonMapper.class;
                        }

                        @Override
                        public JsonMapper create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                            return new DelegatingMapper(new JsonMapperImpl(List.of(), key -> Optional.empty())) {
                                @Override
                                public void close() {
                                    probe.mappersClosed++;
                                    super.close();
                                }
                            };
                        }

                        @Override
                        public void destroy(final RuntimeContainer container, final JsonMapper instance) {
                            instance.close();
                        }
                    });
        }
    }
}
