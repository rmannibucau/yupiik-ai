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

import io.yupiik.fusion.json.JsonMapper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Connection-local framing and request broker. No UI callbacks run on its workers. */
final class AcpWire {
    private static final int MAX_FRAME = 8 * 1024 * 1024;
    private final Process process;
    private final JsonMapper json;
    private final ScheduledExecutorService timer;
    private final Consumer<Envelope> inbound;
    private final Runnable disconnected;
    private final Lock lock = new ReentrantLock();
    private final Map<Long, CompletableFuture<Map<String, Object>>> pending = new HashMap<>();
    private final ArrayBlockingQueue<Map<String, Object>> outgoing = new ArrayBlockingQueue<>(256);
    private volatile boolean open = true;
    private long sequence;
    private Thread writer;

    AcpWire(
            final Process process,
            final JsonMapper json,
            final ScheduledExecutorService timer,
            final Consumer<Envelope> inbound,
            final Runnable disconnected) {
        this.process = process;
        this.json = json;
        this.timer = timer;
        this.inbound = inbound;
        this.disconnected = disconnected;
    }

    void start() {
        writer = Thread.ofVirtual().name("acp-writer").unstarted(this::writeLoop);
        writer.start();
        Thread.ofVirtual().name("acp-reader").start(this::readLoop);
        Thread.ofVirtual().name("acp-stderr").start(() -> {
            try (var stderr = process.getErrorStream()) {
                stderr.transferTo(OutputStream.nullOutputStream());
            } catch (final IOException ignored) {
                // stderr is never surfaced or retained.
            }
        });
    }

    boolean isOpen() {
        return open;
    }

    Call request(final String method, final Object params) {
        lock.lock();
        try {
            final long id = ++sequence;
            final var result = new CompletableFuture<Map<String, Object>>();
            if (!open) {
                result.completeExceptionally(AcpClient.failure("ACP connection is closed"));
            } else {
                pending.put(id, result);
                send(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            }
            return new Call(id, result);
        } finally {
            lock.unlock();
        }
    }

    void abandon(final Call call, final RuntimeException failure) {
        final boolean removed;
        lock.lock();
        try {
            removed = pending.remove(call.id(), call.result());
        } finally {
            lock.unlock();
        }
        if (removed) {
            call.result().completeExceptionally(failure);
        }
    }

    void notify(final String method, final Object params) {
        send(Map.of("jsonrpc", "2.0", "method", method, "params", params));
    }

    void reply(final Object id, final Object result) {
        send(Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    void error(final Object id, final int code, final String message) {
        send(Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", message)));
    }

    private void send(final Map<String, Object> message) {
        if (open && !outgoing.offer(message)) {
            // Never run teardown inline under a session lock.
            timer.execute(() -> fail("ACP outbound queue exceeded its limit"));
        }
    }

    private void writeLoop() {
        try (var out = process.getOutputStream()) {
            while (open) {
                final var frame = json.toString(outgoing.take()).getBytes(StandardCharsets.UTF_8);
                if (frame.length > MAX_FRAME) {
                    fail("ACP outbound frame exceeds 8 MiB");
                    return;
                }
                out.write(frame);
                out.write('\n');
                out.flush();
            }
        } catch (final InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (final IOException | RuntimeException ignored) {
            fail("ACP write failed");
        }
    }

    private void readLoop() {
        try (var in = new BufferedInputStream(process.getInputStream())) {
            while (open) {
                final var frame = new ByteArrayOutputStream();
                int next;
                while ((next = in.read()) != '\n' && next != -1) {
                    if (frame.size() == MAX_FRAME) {
                        fail("ACP inbound frame exceeds 8 MiB");
                        return;
                    }
                    frame.write(next);
                }
                if (next == -1) {
                    fail(frame.size() == 0 ? "ACP peer disconnected" : "ACP peer sent a truncated frame");
                    return;
                }
                final var text = StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(frame.toByteArray()))
                        .toString();
                receive(json.fromString(Object.class, text), frame.size());
            }
        } catch (final IOException | RuntimeException | StackOverflowError ignored) {
            fail("ACP received a malformed frame or could not read from the peer");
        }
    }

    private void receive(final Object value, final int size) {
        final var message = object(value);
        require("2.0".equals(message.get("jsonrpc")));
        final var id = message.get("id");
        require(id == null || id instanceof String || id instanceof Number && integer(id) != null);
        if (message.containsKey("method")) {
            require(!message.containsKey("result") && !message.containsKey("error"));
            require(!message.containsKey("id") || id != null);
            require(message.get("method") instanceof String method && !method.isBlank());
            inbound.accept(new Envelope(
                    id,
                    (String) message.get("method"),
                    message.containsKey("params") ? object(message.get("params")) : Map.of(),
                    size));
            return;
        }
        require(message.containsKey("id")
                && !message.containsKey("params")
                && message.containsKey("result") != message.containsKey("error"));
        final Integer code;
        final Map<String, Object> error;
        if (message.containsKey("error")) {
            error = object(message.get("error"));
            final var number = integer(error.get("code"));
            require(number != null
                    && number >= Integer.MIN_VALUE
                    && number <= Integer.MAX_VALUE
                    && error.get("message") instanceof String);
            code = number.intValue();
        } else {
            code = null;
            error = Map.of();
        }
        // A successful void operation such as session/close can also use JSON null.
        final var result = message.get("result") == null ? Map.<String, Object>of() : object(message.get("result"));
        final var key = integer(id);
        final CompletableFuture<Map<String, Object>> call;
        lock.lock();
        try {
            call = key == null ? null : pending.remove(key);
        } finally {
            lock.unlock();
        }
        if (call != null) {
            if (code == null) {
                call.complete(result);
            } else {
                call.completeExceptionally(
                        new AcpClient.RpcFailure(code, (String) error.get("message"), error.get("data")));
            }
        }
    }

    void fail(final String reason) {
        final ArrayList<CompletableFuture<Map<String, Object>>> calls;
        lock.lock();
        try {
            if (!open) {
                return;
            }
            open = false;
            calls = new ArrayList<>(pending.values());
            pending.clear();
            outgoing.clear();
        } finally {
            lock.unlock();
        }
        writer.interrupt();
        final var failure = AcpClient.failure(reason);
        calls.forEach(call -> call.completeExceptionally(failure));
        disconnected.run();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(final Object value) {
        require(value instanceof Map<?, ?>);
        return (Map<String, Object>) value;
    }

    static Long integer(final Object value) {
        try {
            return value instanceof Number number ? new BigDecimal(number.toString()).longValueExact() : null;
        } catch (final ArithmeticException ignored) {
            return null;
        }
    }

    private static void require(final boolean condition) {
        if (!condition) {
            throw new IllegalArgumentException("Malformed ACP envelope");
        }
    }

    record Envelope(Object id, String method, Map<String, Object> params, int size) {}

    record Call(long id, CompletableFuture<Map<String, Object>> result) {
        void deadline(final long millis, final ScheduledExecutorService timer, final AcpWire wire) {
            final var timeout = timer.schedule(
                    () -> wire.abandon(this, new AcpClient.DeadlineExceeded()), millis, TimeUnit.MILLISECONDS);
            result.whenComplete((ok, error) -> timeout.cancel(false));
        }
    }
}
