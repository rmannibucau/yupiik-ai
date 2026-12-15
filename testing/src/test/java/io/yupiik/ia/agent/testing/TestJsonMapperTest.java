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
package io.yupiik.ia.agent.testing;

import static io.yupiik.ia.agent.testing.JsonFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import io.yupiik.fusion.json.JsonMapper;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

class TestJsonMapperTest {
    private static final String RUN = "testing.json.run";
    private static final Map<String, RunState> RUNS = new ConcurrentHashMap<>();

    @TempDir
    Path directory;

    @Test
    void selectionsCacheKeysAndContextLifetimesThroughJupiter() throws Exception {
        final var state = launch(ContextFixture.class, false, 5, 0);
        // Class/constructor + independent method, repeated-invocation and nested contexts.
        assertTrue(state.contexts.size() >= 6, state.contexts::toString);
    }

    @Test
    void parallelContextsNeverShareMappers() throws Exception {
        final var state = launch(ParallelFixture.class, true, 8, 0);
        assertEquals(8, state.contexts.size());
        assertEquals(8, state.owners.size());
        assertTrue(state.threads.size() >= 4, state.threads::toString);
    }

    @Test
    void failedTestsStillCloseTheirContextResources() throws Exception {
        launch(FailingFixture.class, false, 0, 1);
    }

    private RunState launch(final Class<?> fixture, final boolean parallel, final long successes, final long failures)
            throws Exception {
        final var state = new RunState();
        final var id = UUID.randomUUID().toString();
        RUNS.put(id, state);
        try (final var loader = TestJsonMappersTest.probeLoader(directory, state.probe)) {
            TestJsonMappersTest.withLoader(loader, () -> {
                final var request = LauncherDiscoveryRequestBuilder.request()
                        .selectors(selectClass(fixture))
                        .configurationParameter(RUN, id)
                        .configurationParameter("junit.jupiter.execution.parallel.enabled", Boolean.toString(parallel))
                        .configurationParameter("junit.jupiter.execution.parallel.config.strategy", "fixed")
                        .configurationParameter("junit.jupiter.execution.parallel.config.fixed.parallelism", "4")
                        .configurationParameter("junit.jupiter.execution.parallel.config.fixed.max-pool-size", "4")
                        .build();
                final var summary = new SummaryGeneratingListener();
                final var closedAtClassEnd = new AtomicInteger(-1);
                final var lifetimeErrors = new ConcurrentLinkedQueue<String>();
                try (final var session = LauncherFactory.openSession()) {
                    session.getLauncher().execute(request, summary, new TestExecutionListener() {
                        @Override
                        public void executionFinished(final TestIdentifier test, final TestExecutionResult result) {
                            if (test.isTest() && !parallel) {
                                final int expectedLive = fixture == ContextFixture.class ? 1 : 0;
                                final int live = state.probe.created.get() - state.probe.destroyed.get();
                                if (live != expectedLive) {
                                    lifetimeErrors.add(test.getUniqueId() + ": expected " + expectedLive
                                            + " live mapper(s), got " + live);
                                }
                            }
                            if (test.getSource().orElse(null) instanceof ClassSource source
                                    && source.getJavaClass() == fixture) {
                                closedAtClassEnd.set(state.probe.destroyed.get());
                            }
                        }
                    });
                    assertEquals(
                            successes,
                            summary.getSummary().getTestsSucceededCount(),
                            () -> summary.getSummary().getFailures().toString());
                    assertEquals(
                            failures,
                            summary.getSummary().getTotalFailureCount(),
                            () -> summary.getSummary().getFailures().toString());
                    // Checked while the launcher session/plan is still alive, not just after root cleanup.
                    assertTrue(state.probe.created.get() > 0);
                    assertEquals(state.probe.created.get(), closedAtClassEnd.get());
                    assertTrue(lifetimeErrors.isEmpty(), lifetimeErrors::toString);
                    assertEquals(state.probe.created.get(), state.probe.destroyed.get());
                    assertEquals(state.probe.codecsCreated.get(), state.probe.codecsDestroyed.get());
                    state.probe.destructions.values().forEach(count -> assertEquals(1, count.get()));
                }
            });
        } finally {
            RUNS.remove(id);
        }
        return state;
    }

    private static final class RunState {
        private final TestJsonMappersTest.ProbeState probe = new TestJsonMappersTest.ProbeState();
        private final Map<JsonMapper, String> owners = new ConcurrentHashMap<>();
        private final Set<String> contexts = ConcurrentHashMap.newKeySet();
        private final Set<String> threads = ConcurrentHashMap.newKeySet();
        private final CountDownLatch concurrent = new CountDownLatch(4);
    }

    public static class AuditedResolver extends TestJsonMapper {
        @Override
        public boolean supportsParameter(final ParameterContext parameter, final ExtensionContext context) {
            return parameter.getParameter().getType() == RunState.class || super.supportsParameter(parameter, context);
        }

        @Override
        public Object resolveParameter(final ParameterContext parameter, final ExtensionContext context) {
            final var state = RUNS.get(context.getConfigurationParameter(RUN).orElseThrow());
            if (parameter.getParameter().getType() == RunState.class) {
                return state;
            }
            final var mapper = (JsonMapper) super.resolveParameter(parameter, context);
            state.contexts.add(context.getUniqueId());
            final var previous = state.owners.putIfAbsent(mapper, context.getUniqueId());
            assertTrue(
                    previous == null || previous.equals(context.getUniqueId()),
                    "A mapper must not be borrowed from an ancestor or sibling context");
            state.threads.add(Thread.currentThread().getName());
            return mapper;
        }
    }

    @ExtendWith(AuditedResolver.class)
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    public static class ContextFixture {
        private final JsonMapper constructorMapper;

        public ContextFixture(final JsonMapper mapper) {
            constructorMapper = mapper;
        }

        @BeforeAll
        void sameSuppliedClassContext(final JsonMapper mapper) {
            assertSame(constructorMapper, mapper);
        }

        @Test
        void mixedSelections(
                final JsonMapper all,
                @JsonModels final JsonMapper explicitAll,
                @JsonModels(First.class) final JsonMapper first,
                @JsonModels({First.class, First.class}) final JsonMapper duplicate,
                @JsonModels({First.class, Second.class}) final JsonMapper pair,
                @JsonModels({Second.class, First.class, Second.class}) final JsonMapper reordered,
                @JsonModels(Second.class) final JsonMapper second) {
            assertNotSame(constructorMapper, all, "The class store must not leak into a child method store");
            assertSame(all, explicitAll);
            assertSame(first, duplicate);
            assertSame(pair, reordered);
            assertNotSame(first, second);
            assertNotSame(first, pair);
            assertNotSame(all, pair);
            assertEquals(new First("ok"), first.fromString(First.class, "{\"value\":\"ok\"}"));
            assertThrows(RuntimeException.class, () -> first.fromString(Second.class, "{}"));
            assertThrows(RuntimeException.class, () -> second.fromString(First.class, "{}"));
            assertThrows(RuntimeException.class, () -> pair.fromString(Composite.class, "{}"));
            assertEquals(new Second(7), pair.fromString(Second.class, "{\"value\":7}"));
            assertEquals(new Composite(null), all.fromString(Composite.class, "{}"));
        }

        @RepeatedTest(2)
        void repeatedInvocation(final JsonMapper mapper) {
            assertNotSame(constructorMapper, mapper);
        }

        @Test
        void siblingMethod(final JsonMapper mapper) {
            assertNotSame(constructorMapper, mapper);
        }

        @Nested
        class Child {
            @Test
            void nestedContext(final JsonMapper mapper) {
                assertNotSame(constructorMapper, mapper);
            }
        }
    }

    @ExtendWith(AuditedResolver.class)
    public static class ParallelFixture {
        @RepeatedTest(8)
        @Execution(ExecutionMode.CONCURRENT)
        void concurrent(
                @JsonModels({First.class, Second.class}) final JsonMapper mapper,
                @JsonModels({Second.class, First.class, First.class}) final JsonMapper reordered,
                final RunState state)
                throws InterruptedException {
            assertSame(mapper, reordered);
            state.concurrent.countDown();
            assertTrue(state.concurrent.await(10, TimeUnit.SECONDS), "At least four invocations must overlap");
            assertEquals(new First("parallel"), mapper.fromString(First.class, "{\"value\":\"parallel\"}"));
        }
    }

    @ExtendWith(AuditedResolver.class)
    public static class FailingFixture {
        @Test
        void failsAfterResolution(final JsonMapper mapper) {
            assertNotNull(mapper);
            fail("intentional fixture failure");
        }
    }
}
