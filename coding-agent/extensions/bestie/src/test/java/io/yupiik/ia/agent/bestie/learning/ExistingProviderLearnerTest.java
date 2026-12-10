/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ExistingProviderLearnerTest {
    @Test
    void mandatoryTaskTransportDoesNotQualifyTokenizerFramingOrBilling() throws Exception {
        assertTrue(probe("-Djdk.httpclient.disableRetryConnect=true", "-Djdk.httpclient.enableAllMethodRetry=false")
                .contains("tokenizer/framing"));
    }

    @Test
    void startupFlagsAndNativeMarkerDoNotReplaceExactRouteQualification() throws Exception {
        assertTrue(probe().contains("tokenizer/framing"));
        assertTrue(probe("-Djdk.httpclient.disableRetryConnect=true").contains("tokenizer/framing"));
        assertTrue(probe("-Djdk.httpclient.enableAllMethodRetry=false").contains("tokenizer/framing"));
        assertTrue(probe("-Djdk.httpclient.disableRetryConnect=false", "-Djdk.httpclient.enableAllMethodRetry=false")
                .contains("tokenizer/framing"));
        assertTrue(probe(
                        "-Djdk.httpclient.disableRetryConnect=false",
                        "-Djdk.httpclient.enableAllMethodRetry=true",
                        "-Dorg.graalvm.nativeimage.imagecode=runtime")
                .contains("tokenizer/framing"));
        assertTrue(probe(
                        "-Djdk.httpclient.disableRetryConnect=true",
                        "-Djdk.httpclient.enableAllMethodRetry=false",
                        "-Dorg.graalvm.nativeimage.imagecode=runtime")
                .contains("tokenizer/framing"));
        // A synthetic native marker exercises only the dispatch guard, not an actual native binary.
        assertTrue(probe("-Dorg.graalvm.nativeimage.imagecode=runtime").contains("tokenizer/framing"));
    }

    @Test
    void mapperWithoutIndependentRouteQualificationCannotCreateClientOrReserve() throws Exception {
        assertNull(ExistingProviderLearner.transportRejectionReason());
        final var reservations = new AtomicInteger();
        try (final var client = new DeniedClient();
                final var mapper = (JsonMapper) Proxy.newProxyInstance(
                        JsonMapper.class.getClassLoader(), new Class<?>[] {JsonMapper.class}, (proxy, method, args) -> {
                            if (method.getName().equals("close")) {
                                return null;
                            }
                            return fail("Unqualified route must not use the mapper");
                        })) {
            final var destination = new KnowledgePolicy.Destination("synthetic", "route");
            final var adapter = new ExistingProviderLearner(
                    client,
                    new ChatSettings("unqualified", "literal", null, null),
                    destination,
                    mapper,
                    null,
                    Clock.systemUTC());
            final var request = new BestieLearningService.Request(
                    "instructions", "evidence", "context", null, List.of(), destination, 1, null, null, 0);
            final var rejected = assertThrows(
                    IllegalStateException.class, () -> adapter.extract(request, () -> reservations.incrementAndGet()));
            assertEquals(ExistingProviderLearner.dispatchRejectionReason(), rejected.getMessage());
            assertTrue(rejected.getMessage().contains("tokenizer/framing"));
            assertEquals(0, reservations.get());
            assertFalse(client.closed, "Borrowed client belongs to its caller");
        }
    }

    @Test
    void noRequestShapeCanReachSharedClientHelpersOrLoopbackWithoutQualification() throws Exception {
        try (final var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                final var client = new DeniedClient()) {
            listener.setSoTimeout(100);
            final var destination = new KnowledgePolicy.Destination(
                    "loopback", "http://localhost:" + listener.getLocalPort() + "/v1/chat/completions");
            // Unknown API/options/header/tuning/model routes must not be evaluated at all.
            for (final var model : List.of("literal", "$fallback/model", "{{exec dangerous}}")) {
                final var adapter = new ExistingProviderLearner(
                        client,
                        new ChatSettings("unqualified", model, null, null),
                        destination,
                        null,
                        null,
                        Clock.systemUTC());
                for (final var output : List.of(-1, 0, 1, 4096, Integer.MAX_VALUE)) {
                    for (final var content : List.of("", "\"\\\n", "x".repeat(100000))) {
                        final var request = new BestieLearningService.Request(
                                content, content, content, null, List.of(), destination, output, null, null, 0);
                        assertThrows(
                                IllegalStateException.class,
                                () -> adapter.extract(request, () -> fail("Unqualified request must not reserve")));
                        assertFalse(client.closed, "Borrowed client belongs to its caller");
                    }
                }
            }
            assertThrows(SocketTimeoutException.class, listener::accept);
        }
    }

    private String probe(final String... options) throws Exception {
        final var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(StartupProbe.class.getName());
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        // Parent launcher variables must not silently furnish the proof being tested.
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    public static final class StartupProbe {
        public static void main(final String[] args) {
            assertNull(ExistingProviderLearner.transportRejectionReason());
            try (final var client = new DeniedClient()) {
                final var destination = new KnowledgePolicy.Destination("synthetic", "route");
                final var adapter = new ExistingProviderLearner(
                        client,
                        new ChatSettings("unqualified", "literal", null, null),
                        destination,
                        null,
                        null,
                        Clock.systemUTC());
                final var request = new BestieLearningService.Request(
                        "instructions", "evidence", "context", null, List.of(), destination, 1, null, null, 0);
                assertTrue(assertThrows(
                                IllegalStateException.class,
                                () -> adapter.extract(request, () -> fail("No reservation without qualification")))
                        .getMessage()
                        .contains("tokenizer/framing"));
            }
            System.out.println(ExistingProviderLearner.dispatchRejectionReason());
        }
    }

    private static final class DeniedClient extends ChatClient {
        private boolean closed;

        @Override
        public ChatClient forTask(final TaskDispatchBudget budget) {
            throw new AssertionError("No task client or dispatch without qualification");
        }

        @Override
        public ProviderConfiguration provider(final ChatSettings settings) {
            throw new AssertionError("No provider lookup, executable headers/options or helper evaluation allowed");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
