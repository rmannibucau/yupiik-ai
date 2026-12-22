/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolDiagnosticException;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.maven.knowledge.process.ProcessService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@ExtendWith(TestJsonMapper.class)
@Timeout(5)
class CustomToolExecutorTest {
    private static final String PRIVATE = "PRIVATE_executor_input_output_argv_environment";
    private static final SandboxEnvironmentConfiguration EMPTY =
            new SandboxEnvironmentConfiguration(List.of(), Map.of());

    @TempDir
    Path root;

    @BeforeEach
    void requireShell() {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
    }

    @Test
    void simpleJsonDefaultsAndFailureStatus(final JsonMapper mapper) {
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        for (final var stdout :
                List.of("{}", "{\"success\":null}", "{\"success\":true}", "{\"error\":\"" + PRIVATE + "\"}")) {
            final var result = executor.execute(output(stdout, 4096), Map.of(), context());
            assertTrue(result.success());
            assertEquals(ToolResult.Status.OK, result.status());
            assertEquals("", result.output());
            assertEquals(List.of(), result.fileMutations());
            assertTrue(result.customCompleted());
        }
        final var failed = executor.execute(
                output("{\"success\":false,\"error\":\"failed\",\"result\":\"details\"}", 4096), Map.of(), context());
        assertFalse(failed.success());
        assertEquals(ToolResult.Status.ERROR, failed.status());
        assertFalse(failed.customCompleted());
        assertEquals(List.of(), failed.fileMutations());
        assertEquals("failed\ndetails", failed.output());
    }

    @Test
    void rendersTextErrorsAndData(final JsonMapper mapper) {
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        final var cases = Map.ofEntries(
                Map.entry("{\"result\":\"done\",\"error\":\"" + PRIVATE + "\"}", "done"),
                Map.entry("{\"result\":null,\"data\":null}", ""),
                Map.entry("{\"success\":false}", ""),
                Map.entry("{\"success\":false,\"error\":\"failed\"}", "failed"),
                Map.entry("{\"success\":false,\"error\":\"\",\"result\":\"details\"}", "details"),
                Map.entry("{\"success\":false,\"error\":null,\"result\":\"details\"}", "details"),
                Map.entry("{\"success\":false,\"error\":\"failed\",\"result\":\"\"}", "failed"),
                Map.entry("{\"data\":\"text\\nraw\"}", "```json\ntext\nraw\n```"),
                Map.entry("{\"data\":\"\"}", "```json\n\n```"),
                Map.entry("{\"data\":42}", "```json\n42\n```"),
                Map.entry("{\"data\":true}", "```json\ntrue\n```"),
                Map.entry("{\"data\":false}", "```json\nfalse\n```"),
                Map.entry(
                        "{\"result\":\"done\",\"data\":{\"items\":[true,null]}}",
                        "done\n\n```json\n{\"items\":[true,null]}\n```"),
                Map.entry(
                        "{\"data\":[1,\"two\",false,null]}",
                        "```json\n" + mapper.toString(mapper.fromString(Object.class, "[1,\"two\",false,null]"))
                                + "\n```"),
                Map.entry(
                        "{\"success\":false,\"error\":\"failed\",\"result\":\"details\",\"data\":{}}",
                        "failed\ndetails\n\n```json\n{}\n```"));
        cases.forEach((json, expected) -> assertEquals(
                expected,
                executor.execute(output(json, 4096), Map.of(), context()).output(),
                json));
    }

    @ParameterizedTest
    @MethodSource("invalidResponses")
    void malformedResponsesFailClosedWithFixedDiagnostic(final String stdout, final JsonMapper mapper) {
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        final var failure =
                assertFailure("INVALID_OUTPUT", () -> executor.execute(output(stdout, 4096), Map.of(), context()));
        assertEquals(
                "INVALID_OUTPUT: stdout must contain exactly one valid UTF-8 simple-json object", failure.getMessage());
    }

    private static Stream<String> invalidResponses() {
        final var legacy = "{\"version\":1,\"result\":{\"status\":\"OK\",\"output\":\"" + PRIVATE
                + "\"},\"effects\":{\"status\":\"COMPLETED\"}}";
        return Stream.concat(
                invalidJson(),
                Stream.of(
                        "null",
                        "[]",
                        "true",
                        "42",
                        "\"" + PRIVATE + "\"",
                        "{\"success\":\"false\"}",
                        "{\"success\":0}",
                        "{\"success\":[]}",
                        "{\"success\":{}}",
                        "{\"error\":42}",
                        "{\"error\":false}",
                        "{\"error\":[]}",
                        "{\"error\":{}}",
                        "{\"result\":42}",
                        "{\"result\":false}",
                        "{\"result\":[]}",
                        "{\"result\":{}}",
                        "{\"result\":{\"status\":\"OK\",\"output\":\"" + PRIVATE + "\"}}",
                        legacy,
                        legacy + " {}",
                        legacy + " " + PRIVATE));
    }

    @Test
    void nonzeroExitCannotForwardEvenValidTypedResponse(final JsonMapper mapper) {
        final var stdout = "{\"success\":true,\"result\":\"" + PRIVATE + "\"}";
        final var config = configuration(
                List.of("-c", "printf '%s' \"$1\"; printf '%s' \"$1\" >&2; exit 7", "probe", stdout),
                null,
                EMPTY,
                60,
                4096,
                4096);
        assertFailure(
                "EXIT_NONZERO",
                () -> new CustomToolExecutor(mapper, new ProcessService()).execute(config, Map.of(), context()));
    }

    @Test
    void deadlineAndCancellationAfterTypedDecodingCannotAttestSuccess(final JsonMapper mapper) {
        final var stdout = "{\"success\":true,\"result\":\"done\"}";
        final var config = output(stdout, 4096);
        final var clock = new AtomicLong();
        final var parsed = new AtomicBoolean();
        final var service = new ProcessService();
        final var executor =
                new CustomToolExecutor(
                        afterParsing(mapper, () -> {
                            parsed.set(true);
                            clock.set(TimeUnit.SECONDS.toNanos(61));
                        }),
                        service) {
                    @Override
                    protected long nanoTime() {
                        return clock.get();
                    }
                };
        assertFailure("TIMEOUT", () -> executor.execute(config, Map.of(), context()));
        assertTrue(parsed.get());
        assertEquals(0, service.trackedCount());
        for (final var perCall : List.of(false, true)) {
            final var cancelled = new AtomicBoolean();
            final var cancelling = new CustomToolExecutor(afterParsing(mapper, () -> cancelled.set(true)), service);
            final var ctx = context(perCall ? () -> false : cancelled::get, perCall ? cancelled::get : () -> false);
            assertFailure("CANCELLED", () -> cancelling.execute(config, Map.of(), ctx));
            assertTrue(cancelled.get());
            assertEquals(0, service.trackedCount());
        }
    }

    @Test
    void renderedOutputMustAlsoFitByteLimit(final JsonMapper mapper) {
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        for (final var data : List.of("[]", "{}", "[\"\\u0000\"]", "[\"\u00e9\"]")) {
            final var stdout = "{\"data\":" + data + "}";
            final var rendered = "```json\n" + mapper.toString(mapper.fromString(Object.class, data)) + "\n```";
            final var limit = rendered.getBytes(StandardCharsets.UTF_8).length;
            assertTrue(stdout.getBytes(StandardCharsets.UTF_8).length < limit);
            assertEquals(
                    rendered,
                    executor.execute(output(stdout, limit), Map.of(), context()).output());
            assertFailure("OUTPUT_LIMIT", () -> executor.execute(output(stdout, limit - 1), Map.of(), context()));
        }
    }

    @Test
    void renderingFailureDoesNotExposeContentOrCause(final JsonMapper mapper) {
        final var service = new ProcessService();
        final var executor = new CustomToolExecutor(
                afterMapping(mapper, "toString", () -> {
                    throw new IllegalArgumentException(PRIVATE);
                }),
                service);
        assertFailure(
                "INVALID_OUTPUT",
                () -> executor.execute(
                        output("{\"data\":{\"private\":\"" + PRIVATE + "\"}}", 4096), Map.of(), context()));
        assertEquals(0, service.trackedCount());
    }

    @Test
    void deadlineAndCancellationDuringRenderingCannotReturnSuccess(final JsonMapper mapper) {
        final var config = output("{\"result\":\"done\",\"data\":{}}", 4096);
        final var clock = new AtomicLong();
        final var rendered = new AtomicBoolean();
        final var service = new ProcessService();
        final var executor =
                new CustomToolExecutor(
                        afterMapping(mapper, "toString", () -> {
                            rendered.set(true);
                            clock.set(TimeUnit.SECONDS.toNanos(61));
                        }),
                        service) {
                    @Override
                    protected long nanoTime() {
                        return clock.get();
                    }
                };
        assertFailure("TIMEOUT", () -> executor.execute(config, Map.of(), context()));
        assertTrue(rendered.get());
        assertEquals(0, service.trackedCount());
        for (final var perCall : List.of(false, true)) {
            final var cancelled = new AtomicBoolean();
            final var cancelling =
                    new CustomToolExecutor(afterMapping(mapper, "toString", () -> cancelled.set(true)), service);
            final var ctx = context(perCall ? () -> false : cancelled::get, perCall ? cancelled::get : () -> false);
            assertFailure("CANCELLED", () -> cancelling.execute(config, Map.of(), ctx));
            assertTrue(cancelled.get());
            assertEquals(0, service.trackedCount());
        }
    }

    @Test
    void inputIsJsonInReservedEnvironmentNotStdin(final JsonMapper mapper) {
        final var service = new ProcessService();
        final var executor = new CustomToolExecutor(mapper, service);
        final var config = shell("if read ignored; then exit 9; fi; printf '%s' \"$CUSTOM_TOOL_INPUT\"", 4096, 4096);
        final var args =
                Map.<String, Object>of("result", PRIVATE + " $(exit 7) ${HOME} * ;", "data", Map.of("number", 42));
        final var result = executor.execute(config, args, context());
        assertTrue(result.success());
        assertEquals(
                args.get("result") + "\n\n```json\n"
                        + mapper.toString(mapper.fromString(Object.class, "{\"number\":42}")) + "\n```",
                result.output());
        assertEquals(0, service.trackedCount());
    }

    @Test
    void literalArgvIsNotInterpolated(final JsonMapper mapper) {
        final var sentinel = root.resolve("must-not-be-created");
        final var literal = "$(touch " + sentinel + ") ${HOME} * ;";
        final var config = output(mapper.toString(Map.of("result", literal)), 4096);
        final var result = new CustomToolExecutor(mapper, new ProcessService()).execute(config, Map.of(), context());
        assertEquals(literal, result.output());
        assertFalse(Files.exists(sentinel));
    }

    @Test
    void emptyEnvironmentDoesNotImplicitlyInheritHome(final JsonMapper mapper) {
        final var result = new CustomToolExecutor(mapper, new ProcessService())
                .execute(
                        shell(
                                "if [ \"${HOME+x}\" = x ]; then printf '{\"result\":\"true\"}'; else printf '{\"result\":\"false\"}'; fi",
                                4096,
                                4096),
                        Map.of(),
                        context());
        assertEquals("false", result.output());
    }

    @Test
    void exactAmbientInheritanceAndLiteralOverrides(final JsonMapper mapper) {
        final var home = System.getenv("HOME");
        Assumptions.assumeTrue(home != null);
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        final var inherited = configuration(
                List.of(
                        "-c",
                        "if [ \"$HOME\" = \"$1\" ]; then printf '{\"result\":\"true\"}'; else printf '{\"result\":\"false\"}'; fi",
                        "probe",
                        home),
                null,
                new SandboxEnvironmentConfiguration(List.of("HOME", "home", "CUSTOM_TOOL_MISSING_72ac"), Map.of()),
                60,
                4096,
                4096);
        assertEquals("true", executor.execute(inherited, Map.of(), context()).output());
        final var literal = "${HOME} $(exit 7)";
        final var overridden = configuration(
                List.of("-c", "printf '%s' \"$HOME\""),
                null,
                new SandboxEnvironmentConfiguration(
                        List.of("HOME"), Map.of("HOME", mapper.toString(Map.of("result", literal)))),
                60,
                4096,
                4096);
        assertEquals(literal, executor.execute(overridden, Map.of(), context()).output());
    }

    @Test
    void configuredDirectoryWinsAndDefaultIsSessionRoot(final JsonMapper mapper) throws IOException {
        final var configured = Files.createDirectory(root.resolve("configured"));
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        final var argv = List.of("-c", "printf '{\"result\":\"%s\"}' \"$PWD\"");
        assertEquals(
                root.toRealPath().toString(),
                executor.execute(configuration(argv, null, EMPTY, 60, 4096, 4096), Map.of(), context())
                        .output());
        assertEquals(
                configured.toRealPath().toString(),
                executor.execute(configuration(argv, configured.toString(), EMPTY, 60, 4096, 4096), Map.of(), context())
                        .output());
    }

    @Test
    void homeRelativePathsAreExpanded(final JsonMapper mapper) {
        final var home =
                Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        final var relativeBinary = "~/" + home.relativize(Path.of("/bin/sh"));
        final var config = new CustomToolConfiguration(
                "probe",
                "Test executable",
                "{}",
                relativeBinary,
                List.of("-c", "printf '{\"result\":\"%s\"}' \"$PWD\""),
                "~/",
                EMPTY,
                true,
                false,
                60,
                4096,
                4096);
        final var output = new CustomToolExecutor(mapper, new ProcessService()).execute(config, Map.of(), context());
        assertEquals(home.toString(), output.output());
    }

    @Test
    void symlinkParentSegmentsKeepFilesystemSemantics(final JsonMapper mapper) throws IOException {
        final var target = Files.createDirectories(root.resolve("physical/child"));
        final var link = Files.createSymbolicLink(root.resolve("link"), target);
        final var binary = target.getParent().resolve("probe");
        Files.writeString(binary, "#!/bin/sh\nprintf '{\"result\":\"%s\"}' \"$PWD\"\n");
        assertTrue(binary.toFile().setExecutable(true));
        final var config = new CustomToolConfiguration(
                "probe",
                "Test executable",
                "{}",
                link + "/../probe",
                List.of(),
                link + "/..",
                EMPTY,
                true,
                false,
                60,
                4096,
                4096);
        final var result = new CustomToolExecutor(mapper, new ProcessService()).execute(config, Map.of(), context());
        assertEquals(target.getParent().toRealPath().toString(), result.output());
    }

    @Test
    void inputLimitCountsUtf8BytesAndDoesNotLaunch(final JsonMapper mapper) {
        final var service = new ObservedProcesses();
        final var executor = new CustomToolExecutor(mapper, service);
        final var args = Map.<String, Object>of("result", "\u00e9\ud83d\ude00");
        final var size = mapper.toBytes(args).length;
        assertEquals(
                args.get("result"),
                executor.execute(shell("printf '%s' \"$CUSTOM_TOOL_INPUT\"", size, 4096), args, context())
                        .output());
        assertEquals(1, service.starts);
        assertFailure(
                "INPUT_LIMIT",
                () -> executor.execute(shell("printf '%s' \"$CUSTOM_TOOL_INPUT\"", size - 1, 4096), args, context()));
        assertEquals(1, service.starts, "oversized input must be rejected before starting a process");
        assertEquals(0, service.trackedCount());
    }

    @Test
    void stdoutAndStderrShareTheByteBudget(final JsonMapper mapper) {
        final var service = new ProcessService();
        final var executor = new CustomToolExecutor(mapper, service);
        assertEquals(
                "",
                executor.execute(shell("printf '{}'; printf 12 >&2", 4096, 4), Map.of(), context())
                        .output());
        assertFailure(
                "OUTPUT_LIMIT",
                () -> executor.execute(shell("printf '{}'; printf 123 >&2", 4096, 4), Map.of(), context()));
        assertFailure("OUTPUT_LIMIT", () -> executor.execute(output("\"\u00e9\"", 3), Map.of(), context()));
        assertEquals(0, service.trackedCount());
    }

    @Test
    void drainsBothPipesConcurrently(final JsonMapper mapper) {
        final var service = new ProcessService();
        final var result = new CustomToolExecutor(mapper, service)
                .execute(
                        shell(
                                "printf '{\"result\":\"'; i=0; while [ $i -lt 4000 ]; do printf aaaaaaaaaaaaaaaa; "
                                        + "printf bbbbbbbbbbbbbbbb >&2; i=$((i+1)); done; printf '\"}'",
                                4096,
                                200000),
                        Map.of(),
                        context());
        assertEquals("a".repeat(64000), result.output());
        assertEquals(0, service.trackedCount());
    }

    @ParameterizedTest
    @MethodSource("validJson")
    void acceptsOneCompleteObjectWithPolymorphicData(final String value, final JsonMapper mapper) {
        final var result = new CustomToolExecutor(mapper, new ProcessService())
                .execute(output(" \r\n{\"data\":" + value + "}\t ", 4096), Map.of(), context());
        assertTrue(result.success());
        final var data = mapper.fromString(Object.class, value);
        final var expected = data == null
                ? ""
                : "```json\n"
                        + (data instanceof String || data instanceof Number || data instanceof Boolean
                                ? String.valueOf(data)
                                : mapper.toString(data))
                        + "\n```";
        assertEquals(expected, result.output());
    }

    private static Stream<String> validJson() {
        return Stream.of(
                "{}",
                "[]",
                "null",
                "true",
                "false",
                "0",
                "-0",
                "1.25e+2",
                "-10E-2",
                "\"text\\u0041\\n\\t\\b\\r\\f\\/\\\\\\\"\"",
                " \r\n[1,{},[true,false,null],\"\u00e9\"]\t ",
                "{\"a\":1,\"b\":{\"c\":[2,3]}}");
    }

    @ParameterizedTest
    @MethodSource("invalidJson")
    void rejectsMalformedJsonAndTrailingData(final String value, final JsonMapper mapper) {
        assertFailure(
                "INVALID_OUTPUT",
                () -> new CustomToolExecutor(mapper, new ProcessService())
                        .execute(output(value, 4096), Map.of(), context()));
    }

    private static Stream<String> invalidJson() {
        return Stream.of(
                "",
                " ",
                "{} {}",
                "{} " + PRIVATE,
                "null true",
                "truefalse",
                "[1,]",
                "{\"a\":1,}",
                "{a:1}",
                "{\"a\" 1}",
                "[1 2]",
                "[",
                "{",
                "\"unfinished",
                "\"raw\nnewline\"",
                "\"\\x20\"",
                "\"\\u00xz\"",
                "\"\\u00\"",
                "01",
                "-01",
                "+1",
                "1.",
                ".1",
                "1e",
                "1e+",
                "--1",
                "NaN",
                "Infinity",
                "undefined",
                "/*comment*/{}",
                "\ufeff{}",
                "{}\u000b",
                "[true,,false]",
                "{\"a\":}");
    }

    @Test
    void rejectsMalformedUtf8(final JsonMapper mapper) {
        assertFailure(
                "INVALID_OUTPUT",
                () -> new CustomToolExecutor(mapper, new ProcessService())
                        .execute(shell("printf '\\377'", 4096, 4096), Map.of(), context()));
    }

    @Test
    void nonzeroExitIsUsefulSafeAndNeverRetried(final JsonMapper mapper) throws IOException {
        final var attempts = root.resolve("attempts");
        final var config = configuration(
                List.of(
                        "-c",
                        "printf x >> \"$1\"; printf '%s' \"$2\"; printf '%s' \"$2\" >&2; exit 7",
                        "probe",
                        attempts.toString(),
                        PRIVATE),
                null,
                new SandboxEnvironmentConfiguration(List.of(), Map.of("CUSTOM_PRIVATE", PRIVATE)),
                60,
                4096,
                4096);
        final var failure = assertFailure(
                "EXIT_NONZERO",
                () -> new CustomToolExecutor(mapper, new ProcessService())
                        .execute(config, Map.of("private", PRIVATE), context()));
        assertEquals("EXIT_NONZERO: process exited with status 7", failure.getMessage());
        assertEquals("x", Files.readString(attempts));
    }

    @Test
    void snapSignatureIsOnlyAHintForANonzeroExitAndNeverExposesStderr(final JsonMapper mapper) {
        final var executor = new CustomToolExecutor(mapper, new ProcessService());
        final var stderr =
                "printf '%s\\n' 'cannot set privileged capabilities: Operation not permitted' '" + PRIVATE + "' >&2; ";
        final var failure = assertFailure(
                "SNAP_CONFINEMENT", () -> executor.execute(shell(stderr + "exit 27", 4096, 4096), Map.of(), context()));
        assertEquals("SNAP_CONFINEMENT: process exited with status 27", failure.getMessage());
        assertTrue(executor.execute(shell(stderr + "printf '{}'", 4096, 4096), Map.of(), context())
                .success());
        assertFailure("OUTPUT_LIMIT", () -> executor.execute(shell(stderr + "exit 27", 4096, 64), Map.of(), context()));
    }

    @Test
    void startFailureHasNoPathArgvEnvironmentOrCause(final JsonMapper mapper) {
        final var config = new CustomToolConfiguration(
                "probe",
                "Test executable",
                "{}",
                root.resolve(PRIVATE).toString(),
                List.of(PRIVATE),
                null,
                new SandboxEnvironmentConfiguration(List.of(), Map.of("SECRET", PRIVATE)),
                true,
                false,
                60,
                4096,
                4096);
        assertFailure(
                "INVOCATION_FAILED",
                () -> new CustomToolExecutor(mapper, new ProcessService())
                        .execute(config, Map.of("secret", PRIVATE), context()));
    }

    @Test
    void cancellationBeforeLaunchUsesEitherProbe(final JsonMapper mapper) {
        final var service = new ObservedProcesses();
        final var executor = new CustomToolExecutor(mapper, service);
        assertFailure(
                "CANCELLED", () -> executor.execute(output("{}", 4096), Map.of(), context(() -> true, () -> false)));
        assertFailure(
                "CANCELLED", () -> executor.execute(output("{}", 4096), Map.of(), context(() -> false, () -> true)));
        assertEquals(0, service.starts);
    }

    @Test
    void deadlineCrossedDuringMapperParsingCannotReturnSuccess(final JsonMapper mapper) {
        final var clock = new AtomicLong();
        final var parsing = new AtomicBoolean();
        final var controlledMapper = afterParsing(mapper, () -> {
            parsing.set(true);
            clock.set(TimeUnit.SECONDS.toNanos(61));
        });
        final var service = new ProcessService();
        final var executor = new CustomToolExecutor(controlledMapper, service) {
            @Override
            protected long nanoTime() {
                return clock.get();
            }
        };
        assertFailure("TIMEOUT", () -> executor.execute(output("{}", 4096), Map.of(), context()));
        assertTrue(parsing.get(), "the deadline must cross in parsing, not while waiting for the process");
        assertEquals(0, service.trackedCount());
    }

    @ParameterizedTest
    @MethodSource("cancellationKinds")
    void cancellationDuringMapperParsingCannotReturnSuccess(final boolean perCall, final JsonMapper mapper) {
        final var cancelled = new AtomicBoolean();
        final var executor =
                new CustomToolExecutor(afterParsing(mapper, () -> cancelled.set(true)), new ProcessService());
        final var ctx = context(perCall ? () -> false : cancelled::get, perCall ? cancelled::get : () -> false);
        assertFailure("CANCELLED", () -> executor.execute(output("{}", 4096), Map.of(), ctx));
        assertTrue(cancelled.get());
    }

    @Test
    void strictValidationCooperatesWithinLongStringsNumbersAndWhitespace() {
        for (final var document :
                List.of("\"" + "a".repeat(8192) + "\"", "1".repeat(8192), " ".repeat(8192) + "true")) {
            final var clock = new AtomicLong();
            final var failure = assertThrows(
                    IllegalStateException.class,
                    () -> StrictJsonDocument.validate(document, () -> {
                        if (clock.addAndGet(TimeUnit.SECONDS.toNanos(1)) >= TimeUnit.SECONDS.toNanos(3)) {
                            throw new IllegalStateException("controlled deadline");
                        }
                    }));
            assertEquals("controlled deadline", failure.getMessage());
            assertEquals(TimeUnit.SECONDS.toNanos(3), clock.get());
        }
    }

    private JsonMapper afterParsing(final JsonMapper delegate, final Runnable parsed) {
        return afterMapping(delegate, "fromString", parsed);
    }

    private JsonMapper afterMapping(final JsonMapper delegate, final String operation, final Runnable completed) {
        return (JsonMapper) Proxy.newProxyInstance(
                JsonMapper.class.getClassLoader(), new Class<?>[] {JsonMapper.class}, (proxy, method, args) -> {
                    try {
                        final var result = method.invoke(delegate, args);
                        if (operation.equals(method.getName())) {
                            completed.run();
                        }
                        return result;
                    } catch (final InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                });
    }

    @Test
    void timeoutKillsProcessTreeWithoutWaitingForRealDeadline(final JsonMapper mapper) throws IOException {
        final var ready = root.resolve("timeout-child.pid");
        final var service = new ObservedProcesses();
        final var executor = new CustomToolExecutor(mapper, service) {
            @Override
            protected long nanoTime() {
                // The process announces its child before the controlled clock crosses the one-second deadline.
                return ready(ready) ? TimeUnit.SECONDS.toNanos(2) : 0;
            }
        };
        assertFailure("TIMEOUT", () -> executor.execute(tree(ready, 1, 4096), Map.of(), context()));
        assertTreeStopped(service, ready);
    }

    @ParameterizedTest
    @MethodSource("cancellationKinds")
    void runningCancellationKillsProcessTree(final boolean perCall, final JsonMapper mapper) throws IOException {
        final var ready = root.resolve("cancel-child.pid");
        final var service = new ObservedProcesses();
        final BooleanSupplier cancellation = () -> ready(ready);
        final var ctx = context(perCall ? () -> false : cancellation, perCall ? cancellation : () -> false);
        assertFailure(
                "CANCELLED",
                () -> new CustomToolExecutor(mapper, service).execute(tree(ready, 60, 4096), Map.of(), ctx));
        assertTreeStopped(service, ready);
    }

    @ParameterizedTest
    @MethodSource("cleanupFailures")
    void unsampledReparentedPipeHolderCannotBlockLocalCleanup(final String code, final JsonMapper mapper)
            throws IOException {
        final var ready = root.resolve("unsampled-child.pid");
        final var release = root.resolve("release-leader");
        final var service = new ObservedProcesses();
        final var clock = new AtomicLong();
        final var executor = new CustomToolExecutor(mapper, service) {
            @Override
            protected long nanoTime() {
                return clock.get();
            }
        };
        final var config = configuration(
                List.of(
                        "-c",
                        // Fill more than a pipe buffer before announcing readiness, so the readers must be draining.
                        "i=0; while [ $i -lt 8192 ]; do printf aaaaaaaaaaaaaaaa >&2; i=$((i+1)); done; "
                                + "/bin/sleep 60 & child=$!; printf '%s' \"$child\" > \"$1\"; "
                                + "while [ ! -f \"$2\" ]; do :; done",
                        "probe",
                        ready.toString(),
                        release.toString()),
                null,
                EMPTY,
                1,
                4096,
                262144);
        final var ctx = context(
                () -> {
                    if (service.process == null) {
                        return false;
                    }
                    // Hold the first invocation poll until the leader has exited: its child is never sampled.
                    while (!ready(ready) && !Thread.currentThread().isInterrupted()) {
                        Thread.onSpinWait();
                    }
                    try {
                        Files.writeString(release, "go");
                        assertTrue(
                                service.process.waitFor(1, TimeUnit.SECONDS),
                                "fixture leader must exit before cancellation");
                    } catch (final IOException failed) {
                        throw new UncheckedIOException(failed);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    clock.set(TimeUnit.SECONDS.toNanos(2));
                    return "CANCELLED".equals(code);
                },
                () -> false);
        try {
            assertTimeoutPreemptively(
                    Duration.ofSeconds(2), () -> assertFailure(code, () -> executor.execute(config, Map.of(), ctx)));
            assertEquals(0, service.trackedCount());
            assertTrue(
                    running(Long.parseLong(Files.readString(ready))),
                    "the unsampled pipe holder must still be alive when the invocation returns");
        } finally {
            // The test, not the executor, owns this deliberately escaped descendant, even on regression failure.
            if (service.process != null) {
                service.process.descendants().forEach(ProcessHandle::destroyForcibly);
                service.process.destroyForcibly();
            }
            if (ready(ready)) {
                final var child = Long.parseLong(Files.readString(ready));
                ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (running(child) && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertFalse(running(child), "fixture must clean up its escaped pipe holder");
            }
        }
    }

    private static Stream<String> cleanupFailures() {
        return Stream.of("TIMEOUT", "CANCELLED");
    }

    @Test
    @Timeout(15)
    void failedLeaderDoesNotWaitForAnObservedPipeHolder(final JsonMapper mapper) throws IOException {
        final var ready = root.resolve("failed-child.pid");
        final var release = root.resolve("release-failed-leader");
        final var service = new ObservedProcesses();
        final var observed = new AtomicBoolean();
        final var ctx = context(
                () -> {
                    // Give the executor one full poll with the child still in the tree.
                    if (ready(ready) && observed.getAndSet(true)) {
                        try {
                            Files.writeString(release, "go");
                        } catch (final IOException failed) {
                            throw new UncheckedIOException(failed);
                        }
                    }
                    return false;
                },
                () -> false);
        final var config = configuration(
                List.of(
                        "-c",
                        "/bin/sleep 60 & child=$!; printf '%s' \"$child\" > \"$1\"; "
                                + "while [ ! -f \"$2\" ]; do :; done; exit 7",
                        "probe",
                        ready.toString(),
                        release.toString()),
                null,
                EMPTY,
                60,
                4096,
                4096);
        try {
            final var executor = new CustomToolExecutor(mapper, service);
            final var failure = assertFailure("EXIT_NONZERO", () -> executor.execute(config, Map.of(), ctx));
            assertEquals("EXIT_NONZERO: process exited with status 7", failure.getMessage());
            assertTreeStopped(service, ready);
        } finally {
            if (ready(ready)) {
                ProcessHandle.of(Long.parseLong(Files.readString(ready))).ifPresent(ProcessHandle::destroyForcibly);
            }
            if (service.process != null && service.process.isAlive()) {
                service.process.toHandle().destroyForcibly();
            }
        }
    }

    private static Stream<Boolean> cancellationKinds() {
        return Stream.of(false, true);
    }

    @Test
    void outputOverflowKillsProcessTree(final JsonMapper mapper) throws IOException {
        final var ready = root.resolve("overflow-child.pid");
        final var service = new ObservedProcesses();
        final var config = configuration(
                List.of(
                        "-c",
                        "/bin/sleep 60 & child=$!; printf '%s' \"$child\" > \"$1\"; " + "while :; do printf '" + PRIVATE
                                + "'; done",
                        "probe",
                        ready.toString()),
                null,
                EMPTY,
                60,
                4096,
                16);
        assertFailure(
                "OUTPUT_LIMIT", () -> new CustomToolExecutor(mapper, service).execute(config, Map.of(), context()));
        assertTreeStopped(service, ready);
    }

    @Test
    void interruptedCallerRemainsInterrupted(final JsonMapper mapper) {
        Thread.currentThread().interrupt();
        try {
            assertFailure(
                    "CANCELLED",
                    () -> new CustomToolExecutor(mapper, new ProcessService())
                            .execute(output("{}", 4096), Map.of(), context()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void runningInterruptionKillsProcessTreeAndPreservesFlag(final JsonMapper mapper) throws IOException {
        final var ready = root.resolve("interrupt-child.pid");
        final var service = new ObservedProcesses();
        final var ctx = context(
                () -> {
                    if (ready(ready)) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                },
                () -> false);
        try {
            assertFailure(
                    "CANCELLED",
                    () -> new CustomToolExecutor(mapper, service).execute(tree(ready, 60, 4096), Map.of(), ctx));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTreeStopped(service, ready);
    }

    private CustomToolConfiguration tree(final Path ready, final int timeout, final int limit) {
        return configuration(
                List.of(
                        "-c",
                        "/bin/sleep 60 & child=$!; printf '%s' \"$child\" > \"$1\"; wait",
                        "probe",
                        ready.toString()),
                null,
                EMPTY,
                timeout,
                4096,
                limit);
    }

    private boolean ready(final Path file) {
        try {
            return Files.exists(file) && Files.size(file) > 0;
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private void assertTreeStopped(final ObservedProcesses service, final Path ready) throws IOException {
        assertEquals(1, service.starts);
        assertFalse(service.process.isAlive());
        assertEquals(0, service.trackedCount());
        final var child = Long.parseLong(Files.readString(ready));
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        // OS integration reap bound only, not a production timeout or a real sleep.
        while (running(child) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertFalse(running(child), "owned child must not continue running");
    }

    private boolean running(final long pid) throws IOException {
        if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
            return false;
        }
        final var status = Path.of("/proc", Long.toString(pid), "status");
        if (Files.exists(status)) {
            try {
                // A dying process can expose a dead state or an empty proc snapshot between
                // zombie observation and reaping. Neither is evidence of a running pipe holder.
                return Files.readAllLines(status).stream()
                        .anyMatch(line -> line.startsWith("State:")
                                && !line.contains("Z (zombie)")
                                && !line.contains("X (dead)")
                                && !line.contains("x (dead)"));
            } catch (final IOException reaped) {
                // Linux can report ESRCH as well as ENOENT when /proc disappears during a read.
                if (!Files.exists(status)
                        || ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
                    return false;
                }
                throw reaped;
            }
        }
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent();
    }

    private ToolDiagnosticException assertFailure(final String code, final Runnable invocation) {
        final var failure = assertThrows(ToolDiagnosticException.class, invocation::run);
        assertTrue(failure.getMessage().startsWith(code + ": "), failure.getMessage());
        assertEquals(failure.getMessage(), failure.detail());
        assertFalse(failure.toString().contains(PRIVATE));
        assertFalse(failure.detail().contains(PRIVATE));
        assertFalse(failure.getMessage().contains(root.toString()));
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(0, failure.getStackTrace().length);
        return failure;
    }

    private CustomToolConfiguration output(final String output, final int limit) {
        return configuration(List.of("-c", "printf '%s' \"$1\"", "probe", output), null, EMPTY, 60, 4096, limit);
    }

    private CustomToolConfiguration shell(final String script, final int input, final int output) {
        return configuration(List.of("-c", script), null, EMPTY, 60, input, output);
    }

    private CustomToolConfiguration configuration(
            final List<String> args,
            final String directory,
            final SandboxEnvironmentConfiguration environment,
            final int timeout,
            final int input,
            final int output) {
        return new CustomToolConfiguration(
                "probe",
                "Test executable",
                "{}",
                "/bin/sh",
                args,
                directory,
                environment,
                true,
                false,
                timeout,
                input,
                output);
    }

    private ToolContext context() {
        return context(() -> false, () -> false);
    }

    private ToolContext context(final BooleanSupplier cancelled, final BooleanSupplier callCancelled) {
        return new ToolContext(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                cancelled,
                null,
                callCancelled,
                root,
                new DisabledSandbox(root));
    }

    private static class ObservedProcesses extends ProcessService {
        private int starts;
        private volatile Process process;

        @Override
        public Process track(final Process process) {
            starts++;
            this.process = process;
            return super.track(process);
        }
    }
}
