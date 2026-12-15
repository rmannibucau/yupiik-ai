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
package io.yupiik.ia.agent.core.cli.prompt;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class DefaultPromptImplTest {
    @Test
    void hiddenInputNeverFallsBackToBorrowedStreams() throws Exception {
        final var in = new ByteArrayInputStream("not-a-password\n".getBytes(StandardCharsets.UTF_8));
        final var bytes = new ByteArrayOutputStream();
        final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        final var prompt = new DefaultPromptImpl(in, stream);
        assertFalse(prompt.hiddenInputAvailable());
        assertThrows(IOException.class, () -> prompt.readHidden("Password: "));
        assertEquals("", bytes.toString(StandardCharsets.UTF_8));
        assertEquals(Optional.of("not-a-password"), prompt.readLine(""));
        stream.print("still-open");
        assertEquals("still-open", bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void optionalHiddenSupportIsFailClosed() {
        final Prompt prompt = ignored -> {
            throw new AssertionError("plaintext input must not be used");
        };
        assertFalse(prompt.hiddenInputAvailable());
        assertThrows(IOException.class, () -> prompt.readHidden("Password: "));
    }

    @Test
    void injectedDefaultNeedsOnlyTheExplicitOutputStream() {
        final var bytes = new ByteArrayOutputStream();
        try (final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            final var stdout = new Stdout(stream);
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Stdout.class, () -> stdout))
                            .register(new FusionModule() {
                                @Override
                                public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                    return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                            || bean.type() == DefaultPromptImpl.class;
                                }

                                @Override
                                public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                    return (runtime, listener) -> false;
                                }
                            })
                            .start();
                    final var prompt = container.lookup(DefaultPromptImpl.class);
                    final var injected = container.lookup(Stdout.class)) {
                assertSame(stream, injected.instance().stream());
                assertDoesNotThrow(() -> prompt.instance().queuing());
            }
            stream.print("still-open");
            assertEquals("still-open", bytes.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void readsLinesAndEchoesThePrompt() throws Exception {
        final var in = new ByteArrayInputStream("hello\nworld\n".getBytes(StandardCharsets.UTF_8));
        final var out = new ByteArrayOutputStream();
        final var prompt = new DefaultPromptImpl(in, new PrintStream(out, true, StandardCharsets.UTF_8));

        assertEquals(Optional.of("hello"), prompt.readLine("> "));
        assertEquals(Optional.of("world"), prompt.readLine("> "));
        assertEquals(Optional.empty(), prompt.readLine("> "));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("> "));
        assertFalse(prompt.editing());
    }

    @Test
    void queuingModeBuffersTypeAheadAndDrainsInOrder() throws Exception {
        final var in = new ByteArrayInputStream("a\nb\n".getBytes(StandardCharsets.UTF_8));
        final var prompt = new DefaultPromptImpl(
                in, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), true);

        assertTrue(prompt.queuing());
        assertEquals(Optional.of("a"), prompt.readLine("> "));
        assertEquals(Optional.of("b"), prompt.readLine("> "));
        assertEquals(Optional.empty(), prompt.pollQueue());
    }

    @Test
    void queuingRoutesInteractionReadsAheadOfQueuedTurns() throws Exception {
        final var router = new DefaultPromptImpl.QueueRouter();
        final var interaction = router.armInteraction();
        router.dispatch("approve");
        assertEquals(
                Optional.of("approve"), interaction.get(5, TimeUnit.SECONDS), "the interaction lane must win the line");
        router.dispatch("next");
        assertEquals(Optional.of("next"), router.awaitTurn(), "a later line still reaches the turn read");
        assertEquals(Optional.empty(), router.pollTurn());
    }
}
