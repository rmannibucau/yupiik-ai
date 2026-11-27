package io.yupiik.ai.mcp.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.lifecycle.Stop;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.fusion.json.mapper.DelegatingMapper;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapperTest.Contexts.class)
class TestJsonMapperTest {
    private static final ThreadLocal<Probe> CURRENT = new ThreadLocal<>();

    @Test
    void releasesLookupAndContainerIncludingFailedCreationAndDestruction(
            @TempDir final Path root, final ExtensionContext context) throws Exception {
        final var service = root.resolve("module-service");
        Files.writeString(service, LifecycleModule.class.getName());
        final var thread = Thread.currentThread();
        final var previous = thread.getContextClassLoader();
        final var probe = new Probe();
        final var store = context.getStore(ExtensionContext.Namespace.create(TestJsonMapper.class));
        final var extension = new TestJsonMapper();
        thread.setContextClassLoader(new ClassLoader(previous) {
            @Override
            public Enumeration<URL> getResources(final String name) throws IOException {
                if (name.equals("META-INF/services/" + FusionModule.class.getName())) {
                    return Collections.enumeration(List.of(service.toUri().toURL()));
                }
                return super.getResources(name);
            }
        });
        CURRENT.set(probe);
        try {
            probe.failCreation = true;
            assertThrows(IllegalStateException.class, () -> extension.resolveParameter(null, context));
            assertEquals(1, probe.containersClosed, "Failed lookup must release the started container");
            probe.failCreation = false;
            final var mapper = (JsonMapper) extension.resolveParameter(null, context);
            assertEquals(1, mapper.fromString(Integer.class, "1"));
            store.remove("mapper", AutoCloseable.class).close();
            assertEquals(1, probe.mappersClosed, "Container closure alone does not release a default-scoped lookup");
            assertEquals(2, probe.containersClosed);
            extension.resolveParameter(null, context);
            probe.failDestruction = true;
            assertThrows(
                    IllegalStateException.class,
                    () -> store.remove("mapper", AutoCloseable.class).close());
            assertEquals(2, probe.mappersClosed);
            assertEquals(3, probe.containersClosed, "A mapper destroy failure must not skip container closure");
        } finally {
            thread.setContextClassLoader(previous);
            CURRENT.remove();
        }
    }

    private static class Probe {
        private boolean failCreation;
        private boolean failDestruction;
        private int mappersClosed;
        private int containersClosed;
    }

    public static class LifecycleModule implements FusionModule {
        @Override
        public Stream<FusionBean<?>> beans() {
            final var probe = CURRENT.get();
            return Stream.of(new FusionBean<JsonMapper>() {
                @Override
                public Type type() {
                    return JsonMapper.class;
                }

                @Override
                public JsonMapper create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                    if (probe.failCreation) {
                        throw new IllegalStateException("Cannot create mapper");
                    }
                    return new DelegatingMapper(new JsonMapperImpl(List.of(), key -> Optional.empty())) {
                        @Override
                        public void close() {
                            probe.mappersClosed++;
                            super.close();
                            if (probe.failDestruction) {
                                throw new IllegalStateException("Cannot destroy mapper");
                            }
                        }
                    };
                }

                @Override
                public void destroy(final RuntimeContainer container, final JsonMapper instance) {
                    instance.close();
                }
            });
        }

        @Override
        public Stream<FusionListener<?>> listeners() {
            final var probe = CURRENT.get();
            return Stream.of(new FusionListener<Stop>() {
                @Override
                public Type eventType() {
                    return Stop.class;
                }

                @Override
                public void onEvent(final RuntimeContainer container, final Stop event) {
                    probe.containersClosed++;
                }
            });
        }
    }

    public static class Contexts implements ParameterResolver {
        @Override
        public boolean supportsParameter(final ParameterContext parameter, final ExtensionContext context) {
            return parameter.getParameter().getType() == ExtensionContext.class;
        }

        @Override
        public Object resolveParameter(final ParameterContext parameter, final ExtensionContext context) {
            return context;
        }
    }
}
