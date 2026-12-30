/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SubagentDeliveryBusTest {
    @Test
    void independentInstancesDoNotShareSessionChannels() {
        try (final var first = new SubagentDeliveryBus();
                final var second = new SubagentDeliveryBus()) {
            final var delivery = new SubagentDeliveryBus.Delivery("child", "worker", "done", true, false);
            first.open("parent");
            second.deliver("parent", delivery, true);
            assertTrue(second.drain("parent").isEmpty(), "the other bus must not see the active channel");
            first.deliver("parent", delivery, true);
            second.close("parent");
            assertEquals(List.of(delivery), first.drain("parent"));
            second.deliver("root", delivery);
            assertTrue(first.drain("root").isEmpty());
            assertEquals(List.of(delivery), second.drain("root"));
        }
    }

    @Test
    void shutdownDropsQueuesAndRejectsLateCompletions() {
        final var bus = new SubagentDeliveryBus();
        final var delivery = new SubagentDeliveryBus.Delivery("child", "worker", "done", true, false);
        bus.open("nested");
        bus.deliver("nested", delivery, true);
        bus.deliver("root", delivery);
        bus.close();
        bus.close();
        assertTrue(bus.drain("nested").isEmpty());
        assertTrue(bus.drain("root").isEmpty());
        bus.open("nested");
        bus.deliver("nested", delivery, true);
        bus.deliver("root", delivery);
        assertTrue(bus.drain("nested").isEmpty());
        assertTrue(bus.drain("root").isEmpty());
    }

    @Test
    void containersOwnIndependentBusesAndShutdown() {
        try (final var second = container();
                final var secondLookup = second.lookup(SubagentDeliveryBus.class);
                final var secondRegistry = second.lookup(SubagentRegistry.class)) {
            final var secondBus = secondLookup.instance();
            final var rootDelivery = completedDelivery(secondRegistry.instance(), "root");
            final var nestedDelivery = completedDelivery(secondRegistry.instance(), "nested");
            secondBus.open("nested");
            secondBus.deliver("root", rootDelivery);
            try (final var first = container();
                    final var firstLookup = first.lookup(SubagentDeliveryBus.class);
                    final var sameLookup = first.lookup(SubagentDeliveryBus.class);
                    final var firstRegistry = first.lookup(SubagentRegistry.class)) {
                final var firstBus = firstLookup.instance();
                final var firstDelivery = completedDelivery(firstRegistry.instance(), "root");
                assertNotSame(firstBus, secondBus);
                firstBus.deliver("root", firstDelivery);
                assertEquals(
                        List.of(firstDelivery),
                        sameLookup.instance().drain("root"),
                        "lookups in one container must use the same queue state");
                firstBus.deliver("nested", nestedDelivery, true);
                assertTrue(firstBus.drain("nested").isEmpty());
                firstBus.open("nested");
                firstBus.deliver("nested", completedDelivery(firstRegistry.instance(), "nested"), true);
            }
            assertEquals(
                    List.of(rootDelivery),
                    secondBus.drain("root"),
                    "closing one container must not destroy the other's pending deliveries");
            secondBus.deliver("nested", nestedDelivery, true);
            assertEquals(List.of(nestedDelivery), secondBus.drain("nested"));
            try (final var fresh = container();
                    final var freshLookup = fresh.lookup(SubagentDeliveryBus.class)) {
                assertTrue(freshLookup.instance().drain("nested").isEmpty());
                assertTrue(freshLookup.instance().drain("root").isEmpty());
            }
        }
    }

    private SubagentDeliveryBus.Delivery completedDelivery(final SubagentRegistry registry, final String parent) {
        final var state = registry.start(parent, "task").orElseThrow();
        registry.complete(state.id(), SubagentRegistry.SubagentResult.success("done", null, List.of()));
        return new SubagentDeliveryBus.Delivery(state.id(), state.name(), state.result(), null, null);
    }

    private RuntimeContainer container() {
        return ConfiguringContainer.of()
                .register(new ConfigurationTestModule(Map.of("yca.subagents.enabled", "true")) {
                    @Override
                    public Stream<FusionBean<?>> beans() {
                        return Stream.concat(
                                super.beans(),
                                Stream.of(new ProvidedInstanceBean<>(
                                        DefaultScoped.class,
                                        SpeakerLabels.class,
                                        () -> new SpeakerLabels(List.of(), null, null))));
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (container, bean) -> bean.type() == SubagentDeliveryBus.class
                                || bean.type() == SubagentRegistry.class
                                || bean.type() == CodingAgentConfiguration.class
                                || bean.type() == ProviderManager.class
                                || bean.type() instanceof Class<?> type
                                        && (JsonMapper.class.isAssignableFrom(type)
                                                || Configuration.class.isAssignableFrom(type))
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (container, listener) -> false;
                    }
                })
                .start();
    }

    @Test
    void nestedDeliveriesGoOnlyToTheirLiveImmediateParent() {
        final var bus = new SubagentDeliveryBus();
        final var root = UUID.randomUUID().toString();
        final var parent = root + "-child";
        final var delivery = new SubagentDeliveryBus.Delivery("grandchild", "worker", "done", true, false);
        bus.open(parent);
        try {
            bus.deliver(parent, delivery, true);
            bus.deliver(parent, delivery, true);
            assertTrue(bus.drain(root).isEmpty());
            assertEquals(List.of(delivery), bus.drain(parent));
            assertTrue(bus.drain(parent).isEmpty());
            bus.deliver(parent, delivery, true);
            assertTrue(bus.drain(parent).isEmpty(), "the same invocation stays deduplicated across drains");
            final var next = new SubagentDeliveryBus.Delivery(
                    "grandchild",
                    "worker",
                    SubagentRegistry.SubagentResult.success("next outcome", "", List.of())
                            .withInvocation(2, false),
                    null,
                    null);
            bus.deliver(parent, next, true);
            assertEquals(List.of(next), bus.drain(parent), "a live parent must receive the next invocation");
            bus.deliver(parent, delivery, true);
            bus.deliver(parent, next, true);
            assertTrue(bus.drain(parent).isEmpty(), "stale pushes cannot replace an observed newer invocation");
        } finally {
            bus.close(parent);
        }
        bus.deliver(parent, delivery, true);
        assertTrue(bus.drain(parent).isEmpty(), "late completion must not recreate a dead parent's queue");
        bus.deliver(root, delivery);
        assertEquals(List.of(delivery), bus.drain(root), "root deliveries still survive between turns");
    }

    @Test
    void proxyWaitsForTheRegistryCompletionVersion() throws InterruptedException {
        final var waits = new AtomicInteger();
        try (final var registry = new SubagentRegistry(null, null) {
                    @Override
                    public long completionVersion() {
                        return 42L;
                    }

                    @Override
                    public void awaitCompletion(final long version, final boolean checkCancellation) {
                        assertEquals(42L, version);
                        assertTrue(checkCancellation);
                        waits.incrementAndGet();
                    }
                };
                final var bus = new SubagentDeliveryBus(registry)) {
            final var proxy = new SubagentDeliveryBus$FusionSubclass(() -> bus);
            proxy.awaitCompletion(proxy.completionVersion());
            assertEquals(1, waits.get());
        }
    }

    @Test
    void drainRecoversRegistryCompletionBeforeItsPushAndFencesResume() {
        try (final var registry = new SubagentRegistry(null, null) {
                    @Override
                    public boolean enabled() {
                        return true;
                    }
                };
                final var bus = new SubagentDeliveryBus(registry)) {
            final var state = registry.start("parent", "implement", "worker").orElseThrow();
            final var resumed = new AtomicInteger();
            registry.retain(state.id(), state.invocation(), resumed::incrementAndGet, () -> {});
            assertTrue(bus.hasActive("parent"));
            assertFalse(bus.hasActive("other-parent"));
            registry.complete(
                    state.id(),
                    state.invocation(),
                    SubagentRegistry.SubagentResult.budgetExhausted(
                            "implemented the parser",
                            "private transcript",
                            List.of("src/Parser.java"),
                            "window exhausted"));
            assertFalse(bus.hasActive("parent"));
            assertTrue(bus.drain("other-parent").isEmpty());

            final var recovered = bus.drain("parent");
            assertEquals(1, recovered.size(), "registry completion must be visible even before the runner pushes it");
            final var delivery = recovered.getFirst();
            assertEquals(state.id(), delivery.subagentId());
            assertEquals(1, delivery.invocation());
            assertTrue(delivery.result().budgetExhausted());
            assertTrue(delivery.result().resumable());
            assertTrue(delivery.message().contains("state=\"budget_exhausted\""));
            assertTrue(delivery.message().contains("src/Parser.java"));
            assertFalse(delivery.message().contains("private transcript"));
            bus.deliver("parent", delivery);
            assertTrue(bus.drain("parent").isEmpty(), "a delayed push must not redeliver the recovered outcome");
            assertFalse(bus.resume("other-parent", delivery));
            assertTrue(bus.resume("parent", delivery));
            assertTrue(bus.resume("parent", delivery), "an already admitted invocation is not resumed twice");
            assertEquals(1, resumed.get());
            assertEquals(2, state.invocation());
            assertTrue(bus.hasActive("parent"));

            registry.complete(
                    state.id(),
                    state.invocation(),
                    SubagentRegistry.SubagentResult.success("verified parser", "", List.of("src/Parser.java")));
            final var next = bus.drain("parent");
            assertEquals(1, next.size());
            assertEquals(2, next.getFirst().invocation());
            assertEquals("verified parser", next.getFirst().summary());
            bus.deliver("parent", delivery);
            assertTrue(bus.drain("parent").isEmpty());
            assertFalse(bus.hasActive("parent"));
        }
    }

    @Test
    void standaloneResumeUsesCapabilitiesOnlyForBudgetExhaustion() {
        try (final var bus = new SubagentDeliveryBus()) {
            final var calls = new AtomicInteger();
            final var partial = SubagentRegistry.SubagentResult.budgetExhausted("partial", "cap");
            assertTrue(bus.resume(
                    "parent",
                    new SubagentDeliveryBus.Delivery(
                            "child",
                            "worker",
                            partial,
                            () -> {
                                calls.incrementAndGet();
                                return true;
                            },
                            () -> false)));
            assertEquals(1, calls.get());
            assertTrue(
                    bus.resume(
                            "parent",
                            new SubagentDeliveryBus.Delivery("child", "worker", partial, () -> false, () -> true)),
                    "concurrent admission is accepted");
            assertFalse(bus.resume(
                    "parent", new SubagentDeliveryBus.Delivery("child", "worker", partial, () -> false, () -> false)));
            assertFalse(bus.resume(
                    "parent",
                    new SubagentDeliveryBus.Delivery(
                            "child",
                            "worker",
                            SubagentRegistry.SubagentResult.success("done", "", List.of()),
                            () -> {
                                calls.incrementAndGet();
                                return true;
                            },
                            () -> true)));
            assertEquals(1, calls.get(), "completed work cannot invoke a continuation capability");
        }
    }
}
