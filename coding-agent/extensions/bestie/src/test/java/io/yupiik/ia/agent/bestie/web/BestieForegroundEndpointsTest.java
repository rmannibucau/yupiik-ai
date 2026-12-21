/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieForegroundEndpointsTest {
    private static final String INPUT = """
        {"requestId":"human-request","prompt":"human prompt","send":true,"resume":null,
         "project":"project","workingDir":"/work","provider":"provider","model":"literal-model","remember":null}
        """;

    @TempDir
    Path home;

    private ArtifactTestSupport support;
    private JsonMapper mapper;

    @BeforeEach
    void setUp() {
        support = new ArtifactTestSupport(home);
        mapper = support.mapper();
    }

    @AfterEach
    void tearDown() {
        support.close();
    }

    @Test
    void dispatcherAndCapabilityBoundaryNeverActivateRuntimeForInspectionOrInvalidRequests() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var lookups = new AtomicInteger();
        final var chat = new BestieForegroundChat(new BestieForegroundReceipts(journal, mapper), () -> {
            lookups.incrementAndGet();
            throw new IllegalStateException("Optional runtime absent; secret must not escape");
        });
        try (final var credentials = new BestieAccessCapabilities(support.clock(), Set.of("manage"))) {
            final var issued = credentials.exchange(credentials.createPairing());
            final var token = "Bearer " + issued.accessCapability();
            final var adapter = BestieForegroundEndpoints.embedded(chat, credentials, mapper);
            final var security = new BestieWebSecurity(
                    credentials,
                    List.of(Endpoint.of(
                            request -> request.path().startsWith("/api/bestie/foreground/"), adapter::handle)),
                    mapper);
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), () -> 8181);
            assertStatus(dispatcher, "GET", "send", token, "", 405);
            assertStatus(dispatcher, "POST", "send", null, INPUT, 401);
            assertStatus(dispatcher, "POST", "receipt", token, INPUT, 200);
            assertStatus(
                    dispatcher,
                    "POST",
                    "receipt",
                    token,
                    INPUT.replace("\"remember\":null", "\"remember\":null,\"profile\":\"trusted-persona\""),
                    200);
            assertStatus(
                    dispatcher,
                    "POST",
                    "receipt",
                    token,
                    INPUT.replace("\"remember\":null", "\"remember\":null,\"profile\":{}"),
                    400);
            assertEquals(0, journal.snapshot().revision());
            assertStatus(dispatcher, "POST", "send", token, INPUT.replace("\"send\":true", "\"send\":false"), 400);
            assertStatus(dispatcher, "POST", "send", token, INPUT.replace("\"send\":true", "\"send\":\"true\""), 400);
            assertStatus(dispatcher, "POST", "send", token, INPUT + "{}", 400);
            assertStatus(dispatcher, "POST", "send", token, INPUT.replace(",\"remember\":null", ""), 400);
            assertStatus(dispatcher, "POST", "send", token, INPUT.replace("\"remember\":null", "\"extra\":null"), 400);
            assertStatus(dispatcher, "POST", "resume", token, INPUT, 400);
            assertStatus(
                    dispatcher,
                    "POST",
                    "send",
                    token,
                    INPUT.replace("\"model\":\"literal-model\"", "\"model\":{}"),
                    400);
            assertStatus(
                    dispatcher,
                    "POST",
                    "send",
                    token,
                    INPUT.replace("\"requestId\":\"human-request\"", "\"requestId\":\"../bad\""),
                    400);
            assertStatus(dispatcher, "POST", "send", token, " ".repeat(65537), 413);
            final var foreign = headers(token, INPUT.length());
            foreign.put("origin", "http://foreign.invalid");
            assertEquals(403, dispatch(dispatcher, request("POST", "send", "", foreign, immediate(INPUT))));
            foreign.put("origin", "http://127.0.0.1:8181");
            foreign.put("host", "127.0.0.1:9999");
            assertEquals(403, dispatch(dispatcher, request("POST", "send", "", foreign, immediate(INPUT))));
            assertEquals(
                    400,
                    dispatch(
                            dispatcher,
                            request("POST", "send", "token=secret", headers(token, INPUT.length()), immediate(INPUT))));
            assertEquals(0, lookups.get());
            assertEquals(0, journal.snapshot().revision());
            assertStatus(dispatcher, "POST", "send", token, INPUT, 200);
            support.clock().set(support.clock().millis() + 1000);
            final var refreshed = "Bearer "
                    + credentials.refresh("Bearer " + issued.refreshToken()).accessCapability();
            assertFalse(token.equals(refreshed));
            assertStatus(dispatcher, "POST", "send", refreshed, INPUT, 200);
            assertStatus(dispatcher, "POST", "receipt", refreshed, INPUT, 200);
            assertStatus(dispatcher, "POST", "send", refreshed, INPUT.replace("human prompt", "changed prompt"), 409);
            assertStatus(
                    dispatcher, "POST", "resume", token, INPUT.replace("\"resume\":null", "\"resume\":\"owned\""), 409);
            assertEquals(1, lookups.get(), "A failed setup/runtime lookup is not replayed");
            assertEquals(2, journal.snapshot().revision());
        }
    }

    @Test
    void delayedBodyMustReauthenticateAndActualBytesAreBounded() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var chat =
                new BestieForegroundChat(new BestieForegroundReceipts(journal, mapper), () -> fail("No activation"));
        try (final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"), statefulJwt())) {
            final var token = "Bearer " + credentials.pair(credentials.createPairing());
            final var endpoint = BestieForegroundEndpoints.embedded(chat, credentials, mapper);
            final var body = new ControlledBody();
            final var response = endpoint.handle(request("POST", "send", "", headers(token, INPUT.length()), body))
                    .toCompletableFuture();
            assertFalse(response.isDone());
            credentials.revoke(token);
            body.emit(INPUT.getBytes(UTF_8));
            body.complete();
            assertEquals(401, response.join().status());
            final var fresh = "Bearer " + credentials.pair(credentials.createPairing());
            final var oversized = new ControlledBody();
            final var bounded = endpoint.handle(request("POST", "send", "", headers(fresh, 1), oversized))
                    .toCompletableFuture();
            oversized.emit(new byte[65537]);
            assertEquals(400, bounded.join().status());
            assertTrue(oversized.cancelled);
            final var malformed = new ControlledBody();
            final var invalid = endpoint.handle(request("POST", "send", "", headers(fresh, 1), malformed))
                    .toCompletableFuture();
            malformed.emit(new byte[] {(byte) 0xff});
            malformed.complete();
            assertEquals(400, invalid.join().status());
            assertEquals(0, journal.snapshot().revision());
        }
    }

    @Test
    void feedbackEndpointsAreStrictAuthenticatedAndModelFree() {
        final var journal = new BestieJournal(home.resolve("feedback-state"));
        final var chat = new BestieForegroundChat(
                new BestieForegroundReceipts(journal, mapper), () -> fail("Feedback must not resolve the runtime"));
        final var poll = "{\"requestId\":\"human-request\"}";
        final var answer = "{\"requestId\":\"human-request\",\"challengeId\":\"challenge\",\"answer\":\"Confirm\"}";
        try (final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"), statefulJwt())) {
            final var token = "Bearer " + credentials.pair(credentials.createPairing());
            final var adapter = BestieForegroundEndpoints.embedded(chat, credentials, mapper);
            final var security = new BestieWebSecurity(
                    credentials,
                    List.of(Endpoint.of(
                            request -> request.path().startsWith("/api/bestie/foreground/"), adapter::handle)),
                    mapper);
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), () -> 8181);
            for (final var path : List.of("feedback", "feedback-answer")) {
                assertStatus(dispatcher, "GET", path, token, "", 405);
                assertStatus(dispatcher, "POST", path, null, poll, 401);
                assertStatus(dispatcher, "POST", path, token, "{}", 400);
                assertStatus(dispatcher, "POST", path, token, "{\"requestId\":null}", 400);
            }
            assertStatus(dispatcher, "POST", "feedback", token, poll, 200);
            assertStatus(dispatcher, "POST", "feedback-answer", token, answer, 409);
            assertStatus(dispatcher, "POST", "feedback-answer", token, answer.replace("Confirm", "Cancel"), 409);
            assertStatus(dispatcher, "POST", "feedback-answer", token, answer.replace("Confirm", "yes"), 400);
            assertStatus(dispatcher, "POST", "feedback", token, poll.replace("}", ",\"owner\":\"local-owner\"}"), 400);
            assertStatus(dispatcher, "POST", "feedback", token, poll + "{}", 400);
            assertStatus(dispatcher, "POST", "feedback", token, "{\"requestId\":{}}", 400);
            assertStatus(dispatcher, "POST", "feedback", token, "{\"requestId\":\" \"}", 400);
            assertStatus(dispatcher, "POST", "feedback", token, poll.replace("human-request", "a".repeat(129)), 400);
            final var foreign = headers(token, poll.length());
            foreign.put("origin", "http://foreign.invalid");
            assertEquals(403, dispatch(dispatcher, request("POST", "feedback", "", foreign, immediate(poll))));

            final var delayed = new ControlledBody();
            final var response = adapter.handle(
                            request("POST", "feedback-answer", "", headers(token, answer.length()), delayed))
                    .toCompletableFuture();
            credentials.revoke(token);
            delayed.emit(answer.getBytes(UTF_8));
            delayed.complete();
            assertEquals(401, response.join().status());
            assertEquals(0, journal.snapshot().revision(), "Polling/answering must not create durable turn claims");
        }
    }

    @Test
    void rejectsDuplicateMembersForBothEnvelopes() {
        final var journal = new BestieJournal(home.resolve("duplicates-state"));
        final var chat = new BestieForegroundChat(
                new BestieForegroundReceipts(journal, mapper),
                () -> fail("Invalid requests must not resolve the runtime"));
        try (final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"))) {
            final var token = "Bearer " + credentials.pair(credentials.createPairing());
            final var adapter = BestieForegroundEndpoints.embedded(chat, credentials, mapper);
            final var endpoint = Endpoint.of(request -> true, adapter::handle);
            assertStatus(
                    endpoint,
                    "POST",
                    "send",
                    token,
                    INPUT.replace("\"send\":true", "\"send\":true,\"send\":true"),
                    400);
            assertStatus(endpoint, "POST", "feedback", token, "{\"requestId\":\"a\",\"requestId\":\"b\"}", 400);
            assertEquals(0, journal.snapshot().revision());
        }
    }

    @Test
    void noninteractiveShellDeniesAllToolsAndKeepsOnlyTranscriptChannel() {
        final var shell = new BestieForegroundShell();
        shell.status("status");
        shell.error("secret error");
        shell.onReplay("old history");
        shell.transcript("assistant text");
        assertEquals(List.of("assistant text"), shell.assistantTexts());
        assertFalse(shell.confirm("approve?").toCompletableFuture().join());
        assertTrue(shell.readLine("input?").toCompletableFuture().join().isEmpty());
        assertTrue(shell.pick("pick", List.of("unsafe"))
                .toCompletableFuture()
                .join()
                .isEmpty());
        for (final var origin : ApprovalGate.Origin.values()) {
            assertEquals(
                    ApprovalGate.Result.DENY,
                    shell.approvalGate()
                            .approve(new ApprovalGate.Request(origin, "title", "detail", "tool", Map.of())));
        }
        assertEquals(Map.of(), shell.feedbackGate().ask(List.of()));
        assertThrows(IllegalStateException.class, () -> shell.transcript("x".repeat(1024 * 1024)));
        assertEquals(List.of("assistant text"), shell.assistantTexts());
    }

    private void assertStatus(
            final Endpoint endpoint,
            final String method,
            final String path,
            final String token,
            final String text,
            final int status) {
        assertEquals(
                status,
                dispatch(
                        endpoint,
                        request(method, path, "", headers(token, text.getBytes(UTF_8).length), immediate(text))));
    }

    private int dispatch(final Endpoint endpoint, final Request request) {
        return endpoint.handle(request).toCompletableFuture().join().status();
    }

    private Map<String, String> headers(final String token, final int length) {
        final var values = new HashMap<String, String>();
        values.put("host", "127.0.0.1:8181");
        values.put("origin", "http://127.0.0.1:8181");
        values.put("content-type", "application/json");
        values.put("content-length", Integer.toString(length));
        if (token != null) {
            values.put("authorization", token);
        }
        return values;
    }

    private Request request(
            final String method,
            final String path,
            final String query,
            final Map<String, String> headers,
            final Flow.Publisher<ByteBuffer> body) {
        return (Request) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Request.class},
                (proxy, invoked, args) -> switch (invoked.getName()) {
                    case "scheme" -> "http";
                    case "method" -> method;
                    case "path" -> "/api/bestie/foreground/" + path;
                    case "query" -> query;
                    case "parameters" -> query.isEmpty() ? Map.of() : Map.of("token", new String[] {"secret"});
                    case "header" -> headers.get(args[0]);
                    case "body" -> body;
                    default -> throw new UnsupportedOperationException(invoked.getName());
                });
    }

    private Flow.Publisher<ByteBuffer> immediate(final String text) {
        return subscriber -> {
            final var body = new ControlledBody();
            body.subscribe(subscriber);
            body.emit(text.getBytes(UTF_8));
            body.complete();
        };
    }

    private static final class ControlledBody implements Flow.Publisher<ByteBuffer> {
        private Flow.Subscriber<? super ByteBuffer> subscriber;
        private boolean cancelled;

        @Override
        public void subscribe(final Flow.Subscriber<? super ByteBuffer> subscriber) {
            this.subscriber = subscriber;
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(final long n) {}

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
        }

        private void emit(final byte[] bytes) {
            subscriber.onNext(ByteBuffer.wrap(bytes));
        }

        private void complete() {
            subscriber.onComplete();
        }
    }
}
