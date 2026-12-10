/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import io.yupiik.ia.agent.bestie.qualification.TerminalDisclosureOracle.ScreenWitness;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Java 25/glibc Linux x86_64 only. Opt-in cancellation seam, not a vault qualification or sandbox.
 * Raw output and synthetic input stay in memory, including on failure. Never print native exceptions.
 * Parent owns original processes; this driver owns only PTY descriptors, capture and oracle.
 * Protocol stdout contains one bounded request then EOF; stderr is fixed sanitized status only.
 */
public final class SecretsPtyDriver {
    private static final String ADMISSION = "--parent-reviewed-serialized-after-browser";
    private static final String STARTUP_READY = "ready - no prompt sent";
    private static final String SECRETS_READY = "Enter opens Refresh observation";
    private static final String CANCEL_READY = "type a prompt, Enter to send";
    private static final Pattern ANSI =
            Pattern.compile("\u001b\\[[0-?]*[ -/]*[@-~]|\u001b\\][^\u0007]*(?:\u0007|\u001b\\\\)");
    private static final long STAGE_NANOS = Duration.ofSeconds(12).toNanos();
    private static final int CAPTURE_LIMIT = 8 * 1024 * 1024;
    private long deadline;
    private long cleanupDeadline;
    private final byte[] raw = new byte[CAPTURE_LIMIT];
    private final byte[] dummy = new byte[48];
    private final Map<String, Boolean> checks = new LinkedHashMap<>();
    private final ReentrantLock cleanupLock = new ReentrantLock();
    private ParentCommands commands;
    private String journey;
    private boolean retained;
    private LinuxPty pty;
    private TerminalDisclosureOracle oracle;
    private boolean cleaned;
    private boolean interrupted;
    private int length;
    private String stage = "admission";
    private AwaitedTarget awaitedTarget = AwaitedTarget.NONE;

    // Immutable, sanitized failed-await observation before cleanup.
    private FailedAwait failedAwait;

    private enum AwaitOracle {
        UNAVAILABLE,
        CLEAN,
        UNKNOWN,
        DISCLOSED
    }

    private record FailedAwait(
            AwaitedTarget target,
            int watermark,
            int captured,
            int received,
            boolean watermarkValid,
            boolean literalPresent,
            boolean ready,
            AwaitOracle oracle) {
        private String properties() {
            return "failed_await=true\n"
                    + "failed_await_target=" + target.name() + "\n"
                    + "failed_await_watermark=" + watermark + "\n"
                    + "failed_await_captured_bytes=" + captured + "\n"
                    + "failed_await_received_bytes=" + received + "\n"
                    + "failed_await_watermark_valid=" + watermarkValid + "\n"
                    + "failed_await_literal_present=" + literalPresent + "\n"
                    + "failed_await_ready=" + ready + "\n"
                    + "failed_await_oracle=" + oracle.name() + "\n";
        }
    }

    private void freezeFailedAwait(final int start) {
        try {
            if (failedAwait != null) {
                return;
            }
            final var valid = start >= 0 && start <= length && length <= raw.length;
            final var literal =
                    switch (awaitedTarget) {
                        case STARTUP_READY -> STARTUP_READY;
                        case SECRETS_READY -> SECRETS_READY;
                        case SAVE_TOKEN -> "Replace value for TOKEN";
                        case ENTRY_ENTRY3 -> "entry entry3";
                        case HIDDEN_INPUT -> "Hidden input";
                        case CANCEL_READY -> CANCEL_READY;
                        case NONE -> null;
                    };
            final var present = valid && literal != null && visible(start).contains(literal);
            final var ready = valid
                    && (fixedJourney(journey) && awaitedTarget == AwaitedTarget.SECRETS_READY
                            ? length > start && oracle.shows(ScreenWitness.SECRETS)
                            : awaitedTarget == AwaitedTarget.CANCEL_READY
                                    ? fixedJourney(journey)
                                            ? cancellationScreenReady(start)
                                            : cancellationReady(raw, length, start)
                                    : present);
            final var verdict = oracle == null
                    ? AwaitOracle.UNAVAILABLE
                    : switch (oracle.result()) {
                        case CLEAN -> AwaitOracle.CLEAN;
                        case UNKNOWN -> AwaitOracle.UNKNOWN;
                        case DISCLOSED -> AwaitOracle.DISCLOSED;
                    };
            failedAwait = new FailedAwait(
                    awaitedTarget,
                    Math.clamp(start, 0, CAPTURE_LIMIT),
                    Math.clamp(length, 0, CAPTURE_LIMIT),
                    valid ? length - start : 0,
                    valid,
                    present,
                    ready,
                    verdict);
        } catch (final Throwable ignored) {
            // Supplementary observation must not replace the original failure or skip cleanup.
        }
    }

    private enum AwaitedTarget {
        NONE,
        STARTUP_READY,
        SECRETS_READY,
        SAVE_TOKEN,
        ENTRY_ENTRY3,
        HIDDEN_INPUT,
        CANCEL_READY
    }

    private SecretsPtyDriver() {}

    public static void main(final String[] args) {
        final var driver = new SecretsPtyDriver();
        final var exit = driver.execute(args);
        System.err.println(exit == 0 ? "Secrets PTY cancel-only: passed" : "Secrets PTY cancel-only: failed");
        System.exit(exit);
    }

    private int execute(final String[] args) {
        final var directory = new Path[1];
        final var hook = new Thread(this::cleanup, "secrets-pty-owned-cleanup");
        return executeActions(
                () -> {
                    require(args.length == 4 && ADMISSION.equals(args[0]));
                    journey = args[2];
                    require(fixedJourney(journey) || "RESIZE_CANCEL".equals(journey));
                    cleanupDeadline = Long.parseLong(args[3]);
                    deadline = cleanupDeadline - TimeUnit.SECONDS.toNanos(10);
                    require(!slaveReleaseAttempted && System.nanoTime() < deadline);
                    require("Linux".equals(System.getProperty("os.name"))
                            && "amd64".equals(System.getProperty("os.arch"))
                            && Runtime.version().feature() == 25);
                    LinuxPty.privateUmask();
                    final var runtime =
                            Path.of(System.getenv("XDG_RUNTIME_DIR")).toRealPath();
                    final var candidate = Path.of(args[1]).toAbsolutePath().normalize();
                    require(!Files.isSymbolicLink(candidate)
                            && Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS));
                    final var selected = candidate.toRealPath();
                    require(runtime.equals(selected.getParent()));
                    require(Files.getOwner(runtime).equals(Files.getOwner(selected)));
                    require(Files.getPosixFilePermissions(selected)
                            .equals(PosixFilePermissions.fromString("rwx------")));
                    try (final var entries = Files.list(selected)) {
                        // The JUnit launcher may already have opened its fixed, sanitized status log here.
                        require(entries.allMatch(
                                path -> path.getFileName().toString().equals("driver-status.log")));
                    }
                    Files.writeString(
                            selected.resolve("attempt-consumed"),
                            "Secrets PTY hidden-input cancel-only\n",
                            StandardOpenOption.CREATE_NEW);
                    directory[0] = selected;
                    Runtime.getRuntime().addShutdownHook(hook);
                    stage = "openpty";
                    pty = new LinuxPty();
                    final var baseline = pty.attributes();
                    resize(36, 140);
                    // Choose synthetic input in memory before capturing any child output.
                    syntheticInput();
                    oracle = new TerminalDisclosureOracle(dummy, 140, 36, raw.length);
                    stage = "startup";
                    requestLaunch();
                    awaitText(STARTUP_READY, 0);
                    stage = "open-secrets";
                    var start = length;
                    if (fixedJourney(journey)) {
                        require(oracle.hasKnownScreen() && !oracle.shows(ScreenWitness.SECRETS));
                    }
                    send("/manage secrets\r");
                    // readLine(prompt) does not paint its prompt in the shared fullscreen engine.
                    // Wait for the management pane's actual rendered navigation footer instead.
                    awaitText(SECRETS_READY, start);
                    stage = "select-save";
                    start = length;
                    send("\r");
                    awaitText("Replace value for TOKEN", start);
                    stage = "revision-consent";
                    start = length;
                    send("\r");
                    awaitText("entry entry3", start);
                    start = length;
                    send("\u001b[B");
                    readFor(150);
                    send("\r");
                    stage = "hidden-input";
                    awaitText("Hidden input", start);
                    final var current = pty.attributes();
                    final var flags = localTermiosFlags(current);
                    check("hidden_echo_off", (flags & (8 | 64)) == 0); // ECHO | ECHONL
                    check("hidden_noncanonical", (flags & 2) == 0); // ICANON
                    check("alternate_screen_entered", contains("\u001b[?1049h", 0) || contains("\u001b[?1047h", 0));
                    send(dummy);
                    readFor(300);
                    send("\u007f");
                    final var replacement = new byte[] {dummy[dummy.length - 1]};
                    try {
                        send(replacement);
                    } finally {
                        Arrays.fill(replacement, (byte) 0);
                    }
                    readFor(200);
                    if (!fixedJourney(journey)) {
                        resize(20, 84);
                        readFor(300);
                        start = length;
                        resize(36, 140);
                        readFor(300);
                        // Resize journey retains its unsupported/UNKNOWN oracle regression.
                        awaitText("Hidden input", start);
                    }
                    stage = "cancel-and-quit";
                    // Cancellation returns to the composer, not the removed management pane.
                    start = length;
                    if (fixedJourney(journey)) {
                        require(oracle.shows(ScreenWitness.HIDDEN));
                    }
                    send("\u001b");
                    awaitCancellationReady(start);
                    check("post_cancel_composer_witness", true);
                    send("/quit\r");
                    final var exitDeadline = Math.min(deadline, System.nanoTime() + STAGE_NANOS);
                    while (!commands.exited() && System.nanoTime() < exitDeadline) {
                        readFor(50);
                    }
                    require(commands.exited());
                    commands.awaitEof(deadline);
                    commands.validate();
                    readFor(200);
                    check("child_exit_zero", commands.exit == 0);
                    check("termios_exactly_restored", Arrays.equals(baseline, pty.attributes()));
                    check(
                            "one_read_no_mutation_no_runtime",
                            Files.readString(directory[0].resolve("fixture-status.json"))
                                    .equals("{\"reads\":1,\"mutations\":0,\"runtimeLookups\":0}"));
                    stage = "independent-post-exit-echo";
                    start = length;
                    send("PTY_RESTORED_ECHO_PROBE\r");
                    readFor(300);
                    check("post_exit_kernel_echo", contains("PTY_RESTORED_ECHO_PROBE", start));
                    require(commands.exit == 0 && commands.retained && commands.eof && !commands.reader.isAlive());
                    require(checks.getOrDefault("termios_exactly_restored", false)
                            && checks.getOrDefault("post_exit_kernel_echo", false));
                    stage = "final-oracle-drain";
                    finishStream(pty::releaseSlave, pty::readClassified, System::nanoTime);
                    // Includes every captured byte, including queued output after our slave release.
                    // Unsupported resize remains UNKNOWN, never a text-witness pass.
                    check("stream_complete", streamComplete);
                    check("terminal_oracle_clean", captureClean());
                },
                passed -> {
                    try {
                        Runtime.getRuntime().removeShutdownHook(hook);
                    } catch (final IllegalStateException ignored) {
                        passed = false;
                    }
                    passed &= streamComplete
                            && captureClean()
                            && checks.getOrDefault("driver_pty_fds_closed", false)
                            && checks.getOrDefault("parent_protocol_reader_closed", false);
                    if (directory[0] != null) {
                        publishDiagnostics(directory[0].resolve("diagnostics.properties"));
                        try {
                            Files.writeString(
                                    directory[0].resolve("result.json"), result(passed), StandardOpenOption.CREATE_NEW);
                        } catch (final Exception failure) {
                            passed = false;
                        }
                    }
                    return passed;
                });
    }

    @FunctionalInterface
    private interface DriverAction {
        void run() throws Throwable;
    }

    @FunctionalInterface
    private interface EvidenceAction {
        boolean write(boolean passed);
    }

    private int executeActions(final DriverAction action, final EvidenceAction evidence) {
        boolean passed = false;
        try {
            action.run();
            passed = true;
        } catch (final Throwable failure) {
            // Fixed stage only: no exception text, stack trace, terminal bytes or synthetic input.
            interrupted |= failure instanceof InterruptedException;
        } finally {
            interrupted |= Thread.interrupted();
            try {
                cleanup();
                passed = evidence.write(passed);
            } finally {
                try {
                    closeCapture();
                } finally {
                    if (interrupted || commands != null && commands.interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        return passed ? 0 : 1;
    }

    private boolean streamComplete;
    private boolean ordinaryReadFailed;
    private boolean slaveReleaseAttempted;
    private boolean slaveReleased;

    private enum ReadKind {
        DATA,
        TIMEOUT,
        AGAIN,
        INTERRUPTED,
        EIO,
        ZERO,
        FATAL
    }

    private record ReadResult(ReadKind kind, int count) {}

    // Actual ordinary-read adapter decision, outside LinuxPty for non-native controls.
    private int ordinaryReadCount(final ReadResult result) {
        return switch (result.kind()) {
            case DATA -> result.count();
            case TIMEOUT, AGAIN, INTERRUPTED, ZERO -> 0; // Preserve ordinary pending/zero compatibility.
            case EIO -> {
                ordinaryReadFailed = true;
                throw new IllegalStateException("PTY seam check failed");
            }
            case FATAL -> throw new IllegalStateException("PTY seam check failed");
        };
    }

    @FunctionalInterface
    private interface StreamRead {
        ReadResult read(byte[] target, int offset, long until) throws Throwable;
    }

    @FunctionalInterface
    private interface SlaveRelease {
        boolean release() throws Throwable;
    }

    // Used by the actual final drain and scripted non-native tests, not a second algorithm.
    private void finishStream(final SlaveRelease release, final StreamRead read, final LongSupplier clock)
            throws Throwable {
        require(!slaveReleaseAttempted && !streamComplete);
        require(commands != null
                && commands.retained
                && commands.exited
                && commands.exit == 0
                && commands.eof
                && !commands.reader.isAlive());
        commands.validate();
        require(checks.getOrDefault("termios_exactly_restored", false)
                && checks.getOrDefault("post_exit_kernel_echo", false));
        require(!Thread.currentThread().isInterrupted() && clock.getAsLong() < deadline);
        slaveReleaseAttempted = true;
        slaveReleased = release.release();
        require(slaveReleased);
        while (!streamComplete) {
            require(!Thread.currentThread().isInterrupted() && clock.getAsLong() < deadline);
            commands.validate();
            // Reaching the cap cannot be proved complete without an uncaptured read: reject.
            require(length < raw.length);
            final var result = read.read(raw, length, deadline);
            require(!Thread.currentThread().isInterrupted() && clock.getAsLong() < deadline);
            switch (result.kind()) {
                case DATA -> {
                    require(result.count() > 0 && result.count() <= raw.length - length);
                    captureRead(result.count()); // Feed synchronously before another native read.
                    require(length < raw.length);
                }
                case EIO -> {
                    require(!ordinaryReadFailed
                            && slaveReleased
                            && commands.retained
                            && commands.exited
                            && commands.exit == 0
                            && commands.eof
                            && !commands.reader.isAlive());
                    streamComplete = true;
                }
                case TIMEOUT, AGAIN, INTERRUPTED -> {
                    /* Pending, never quiet-time completion. */
                }
                case ZERO, FATAL -> require(false);
            }
        }
    }

    private static int localTermiosFlags(final byte[] attributes) {
        return MemorySegment.ofArray(attributes).get(ValueLayout.JAVA_INT_UNALIGNED, 12);
    }

    // A poll can return readiness as its read slice expires. Do not start a read or fail the enclosing wait.
    private static boolean hasReadBudget(final long until, final LongSupplier clock) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        return clock.getAsLong() < until;
    }

    private static boolean fixedJourney(final String selected) {
        return "FIXED_CANCEL".equals(selected);
    }

    private void requestLaunch() throws Exception {
        commands = new ParentCommands(System.in);
        commands.start();
        System.out.print("REQUEST_LAUNCH " + pty.slavePath + " " + journey + "\n");
        System.out.flush();
        require(!System.out.checkError());
        System.out.close(); // Exactly one frame; no status or PID publication on stdout.
        final var until = Math.min(deadline, System.nanoTime() + STAGE_NANOS);
        while (!commands.retained && System.nanoTime() < until) {
            commands.validate();
            require(!commands.eof);
            TimeUnit.MILLISECONDS.sleep(10);
        }
        commands.validate();
        retained = commands.retained;
        check("parent_retained_before_input", retained);
    }

    // Fixed ASCII commands, bounded memory and a single owned reader. No native initialization.
    private static final class ParentCommands {
        private static final Pattern EXIT = Pattern.compile("CHILD_EXITED (0|[1-9][0-9]{0,2})");
        private boolean interrupted;
        private final InputStream input;
        private final Thread reader;
        private volatile boolean retained;
        private volatile boolean exited;
        private volatile boolean eof;
        private volatile boolean invalid;
        private int exit;

        private ParentCommands(final InputStream input) {
            this.input = input;
            reader = new Thread(this::read, "secrets-pty-parent-commands");
            reader.setDaemon(true);
        }

        private void start() {
            reader.start();
        }

        private void read() {
            final var frame = new StringBuilder(32);
            try {
                int next;
                int bytes = 0;
                while ((next = input.read()) != -1) {
                    require(++bytes <= 64 && next >= 10 && next <= 126 && next != 13);
                    if (next == 10) {
                        accept(frame.toString());
                        frame.setLength(0);
                    } else {
                        require(frame.length() < 32);
                        frame.append((char) next);
                    }
                }
                require(frame.isEmpty() && retained && exited);
            } catch (final Exception failure) {
                invalid = true;
            } finally {
                eof = true;
            }
        }

        private void accept(final String frame) {
            require(!eof && !invalid);
            if ("CHILD_RETAINED".equals(frame)) {
                require(!retained && !exited);
                retained = true;
            } else {
                require(retained && !exited && EXIT.matcher(frame).matches());
                exit = Integer.parseInt(frame.substring(13));
                require(exit <= 255);
                exited = true;
            }
        }

        private void validate() {
            require(!invalid);
        }

        private boolean exited() {
            validate();
            return exited;
        }

        private void awaitEof(final long until) throws InterruptedException {
            while (!eof && System.nanoTime() < until) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            require(eof);
            final var remaining = until - System.nanoTime();
            if (remaining > 0) {
                TimeUnit.NANOSECONDS.timedJoin(reader, remaining);
            }
            require(!reader.isAlive());
            validate();
        }

        private boolean close(final long until) {
            interrupted |= Thread.interrupted();
            // System.in is borrowed. Closing it while a read holds the stream lock can block
            // forever. Never close it here. A daemon can survive only as UNCONFIRMED evidence.
            reader.interrupt();
            while (reader.isAlive() && System.nanoTime() < until) {
                try {
                    TimeUnit.NANOSECONDS.timedJoin(
                            reader,
                            Math.min(TimeUnit.MILLISECONDS.toNanos(10), Math.max(1, until - System.nanoTime())));
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
            interrupted |= Thread.interrupted();
            return !reader.isAlive();
        }
    }

    private void syntheticInput() {
        final var random = new byte[24];
        new SecureRandom().nextBytes(random);
        final var hex = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < random.length; i++) {
            dummy[i * 2] = hex[(random[i] & 0xff) >>> 4];
            dummy[i * 2 + 1] = hex[random[i] & 15];
        }
        Arrays.fill(random, (byte) 0);
    }

    private void resize(final int rows, final int columns) throws Throwable {
        require(!slaveReleaseAttempted && System.nanoTime() < deadline);
        pty.resize(rows, columns); // TIOCSWINSZ sends SIGWINCH to the slave's foreground process group.
        captureResize(rows, columns);
    }

    private void captureResize(final int rows, final int columns) {
        if (oracle != null) {
            oracle.resize(columns, rows);
        }
    }

    private void send(final String value) throws Throwable {
        final var bytes = value.getBytes(StandardCharsets.US_ASCII);
        try {
            send(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private void send(final byte[] bytes) throws Throwable {
        require(retained && !slaveReleaseAttempted);
        commands.validate();
        pty.send(bytes, deadline);
    }

    private void awaitText(final String text, final int start) throws Throwable {
        awaitedTarget = switch (text) {
            case STARTUP_READY -> AwaitedTarget.STARTUP_READY;
            case SECRETS_READY -> AwaitedTarget.SECRETS_READY;
            case "Replace value for TOKEN" -> AwaitedTarget.SAVE_TOKEN;
            case "entry entry3" -> AwaitedTarget.ENTRY_ENTRY3;
            case "Hidden input" -> AwaitedTarget.HIDDEN_INPUT;
            default -> AwaitedTarget.NONE;
        };
        try {
            final var until = Math.min(deadline, System.nanoTime() + STAGE_NANOS);
            while (System.nanoTime() < until) {
                if (fixedJourney(journey) && awaitedTarget == AwaitedTarget.SECRETS_READY
                        ? length > start && oracle.shows(ScreenWitness.SECRETS)
                        : visible(start).contains(text)) {
                    return;
                }
                require(!commands.exited());
                readFor(50);
            }
            require(false);
        } catch (final Throwable failure) {
            freezeFailedAwait(start);
            throw failure;
        }
    }

    private String visible(final int start) {
        return ANSI.matcher(new String(raw, start, length - start, StandardCharsets.ISO_8859_1))
                .replaceAll("");
    }

    private void awaitCancellationReady(final int start) throws Throwable {
        awaitedTarget = AwaitedTarget.CANCEL_READY;
        try {
            final var until = Math.min(deadline, System.nanoTime() + STAGE_NANOS);
            while (System.nanoTime() < until) {
                if (fixedJourney(journey) ? cancellationScreenReady(start) : cancellationReady(raw, length, start)) {
                    return;
                }
                require(!commands.exited());
                readFor(50);
            }
            require(false); // Do not type /quit into an unacknowledged interaction.
        } catch (final Throwable failure) {
            freezeFailedAwait(start);
            throw failure;
        }
    }

    private boolean cancellationScreenReady(final int start) {
        return length > start && oracle.shows(ScreenWitness.COMPOSER) && !oracle.shows(ScreenWitness.HIDDEN);
    }

    private static boolean cancellationReady(final byte[] output, final int size, final int start) {
        require(start >= 0 && start <= size && size <= output.length);
        // The entire composer must have been emitted after the cancellation watermark, including
        // its first byte. ANSI stripping is a bounded text witness, not a terminal emulator.
        final var fresh = ANSI.matcher(new String(output, start, size - start, StandardCharsets.ISO_8859_1))
                .replaceAll("");
        // A captured hidden repaint is not a cancellation acknowledgement, even if it also
        // paints the underlying composer. Ambiguous captures fail closed, not a fallback delay.
        return fresh.contains(CANCEL_READY) && !fresh.contains("Hidden input");
    }

    private boolean contains(final String value, final int start) {
        return new String(raw, start, length - start, StandardCharsets.ISO_8859_1).contains(value);
    }

    // Whole-capture text presence is not screen reconstruction or exception attribution.
    // No captured substring, exception object, arbitrary key or target string reaches output.
    private static String diagnostics(final String normalized, final AwaitedTarget target, final int count) {
        return "captured_bytes=" + Math.clamp(count, 0, CAPTURE_LIMIT) + "\n"
                + "awaited_none=" + (target == AwaitedTarget.NONE) + "\n"
                + "awaited_startup_ready=" + (target == AwaitedTarget.STARTUP_READY) + "\n"
                + "awaited_secrets_ready=" + (target == AwaitedTarget.SECRETS_READY) + "\n"
                + "awaited_save_token=" + (target == AwaitedTarget.SAVE_TOKEN) + "\n"
                + "awaited_entry_entry3=" + (target == AwaitedTarget.ENTRY_ENTRY3) + "\n"
                + "awaited_hidden_input=" + (target == AwaitedTarget.HIDDEN_INPUT) + "\n"
                + "awaited_cancel_ready=" + (target == AwaitedTarget.CANCEL_READY) + "\n"
                + "startup_ready=" + normalized.contains(STARTUP_READY) + "\n"
                + "secrets_ready_exact=" + normalized.contains(SECRETS_READY) + "\n"
                + "enter_opens=" + normalized.contains("Enter opens") + "\n"
                + "refresh_observation=" + normalized.contains("Refresh observation") + "\n"
                + "save_token=" + normalized.contains("Replace value for TOKEN") + "\n"
                + "entry_entry3=" + normalized.contains("entry entry3") + "\n"
                + "hidden_input=" + normalized.contains("Hidden input") + "\n"
                + "manage_secrets_literal=" + normalized.contains("/manage secrets") + "\n"
                + "illegal_state_exception=" + normalized.contains("IllegalStateException") + "\n"
                + "io_exception=" + normalized.contains("IOException") + "\n"
                + "illegal_argument_exception=" + normalized.contains("IllegalArgumentException") + "\n"
                + "unsatisfied_link_error=" + normalized.contains("UnsatisfiedLinkError") + "\n";
    }

    private boolean publishDiagnostics(final Path output) {
        try {
            // Reuse visible() normalization; retain only the fixed-key projection, never the screen.
            final var safe = diagnostics(visible(0), awaitedTarget, length)
                    + (failedAwait == null ? "failed_await=false\n" : failedAwait.properties());
            try (final var channel = Files.newByteChannel(
                    output,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                final var bytes = ByteBuffer.wrap(safe.getBytes(StandardCharsets.US_ASCII));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
            }
            return true;
        } catch (final Throwable ignored) {
            // Supplementary evidence cannot replace failure, change qualification or skip wiping.
            return false;
        }
    }

    private void captureRead(final int count) {
        require(oracle != null);
        if (count < 0 || count > raw.length - length) {
            oracle.accept(null); // Missing/invalid capture cannot qualify.
            require(false);
        }
        final var chunk = Arrays.copyOfRange(raw, length, length + count);
        try {
            oracle.accept(chunk);
            length += count;
        } finally {
            Arrays.fill(chunk, (byte) 0);
        }
    }

    private void closeCapture() {
        Arrays.fill(raw, (byte) 0);
        Arrays.fill(dummy, (byte) 0);
        if (oracle != null) {
            oracle.close();
        }
    }

    private boolean captureClean() {
        return oracle != null && oracle.result() == TerminalDisclosureOracle.Result.CLEAN;
    }

    private void readFor(final long millis) throws Throwable {
        require(!slaveReleaseAttempted && System.nanoTime() < deadline);
        final var until = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis));
        do {
            commands.validate();
            final var count = ordinaryReadCount(pty.readClassified(raw, length, until));
            captureRead(count);
        } while (System.nanoTime() < until);
    }

    private void check(final String name, final boolean value) {
        checks.put(name, value);
        require(value);
    }

    private static void require(final boolean value) {
        if (!value) {
            throw new IllegalStateException("PTY seam check failed");
        }
    }

    private void cleanup() {
        cleanupLock.lock();
        try {
            if (cleaned) {
                return;
            }
            cleaned = true;
            interrupted |= Thread.interrupted();
            try {
                checks.put("parent_protocol_reader_closed", commands == null || commands.close(cleanupDeadline));
            } finally {
                checks.put("driver_pty_fds_closed", pty != null && pty.closeOwned());
                interrupted |= Thread.interrupted();
            }
        } finally {
            cleanupLock.unlock();
        }
    }

    private String oracleClassification() {
        if (oracle == null) {
            return "UNKNOWN";
        }
        return switch (oracle.result()) {
            case CLEAN -> "CLEAN";
            case UNKNOWN -> "UNKNOWN";
            default -> "FAILURE";
        };
    }

    private String result(final boolean passed) {
        final var qualified = passed && streamComplete && captureClean();
        final var json = new StringBuilder("{\"status\":\"")
                .append(qualified ? "passed" : "failed")
                .append("\",\"scope\":\"fullscreen-secrets-hidden-input-cancel-only\",")
                .append("\"containment\":\"not-attested\",\"orderedOutputEof\":\"")
                .append(streamComplete ? "observed-eio-after-owned-slave-release" : "unqualified")
                .append("\",\"streamComplete\":")
                .append(streamComplete)
                .append(",\"captureClean\":")
                .append(captureClean())
                .append(",\"journey\":\"")
                .append(journey)
                .append("\",\"oracleClassification\":\"")
                .append(oracleClassification())
                .append("\",\"stage\":\"")
                .append(stage)
                .append("\",\"raw_output_bytes\":")
                .append(length)
                .append(",\"checks\":{");
        boolean comma = false;
        for (final var entry : checks.entrySet()) {
            if (comma) {
                json.append(',');
            }
            comma = true;
            json.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        return json.append("}}\n").toString();
    }

    /** Fixed glibc ABI: int=4, long/size_t/ssize_t/pointer=8; termios=60, winsize=8, pollfd=8. */
    @SuppressWarnings("restricted") // Explicit, platform-gated native ABI; JVM requires --enable-native-access.
    private static final class LinuxPty {
        private static final Linker LINKER = Linker.nativeLinker();
        private static final MethodHandle OPENPTY = function(
                "openpty",
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS);
        private static final MethodHandle POLL = function(
                "poll", ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT);
        private static final MethodHandle READ = function(
                "read", ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
        private static final MethodHandle WRITE = function(
                "write", ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
        private static final MethodHandle TCGETATTR =
                function("tcgetattr", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
        // ioctl's third argument is variadic: the descriptor must mark it for the native ABI.
        private static final MethodHandle IOCTL = LINKER.downcallHandle(
                LINKER.defaultLookup().find("ioctl").orElseThrow(),
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
                Linker.Option.firstVariadicArg(2));
        private static final MethodHandle CLOSE = function("close", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
        private static final MethodHandle ERRNO = function("__errno_location", ValueLayout.ADDRESS);
        private static final MethodHandle UMASK = function("umask", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
        private final Arena arena = Arena.ofShared();
        private final MemorySegment buffer = arena.allocate(65536);
        private final MemorySegment pollfd = arena.allocate(8, 4);
        private final MemorySegment termios = arena.allocate(60, 4);
        private final MemorySegment winsize = arena.allocate(8, 2);
        private int master = -1;
        private int slave = -1;
        private Path slavePath;

        private LinuxPty() throws Throwable {
            try {
                require(ValueLayout.ADDRESS.byteSize() == 8 && ValueLayout.JAVA_LONG.byteSize() == 8);
                final var masterOut = arena.allocate(ValueLayout.JAVA_INT);
                final var slaveOut = arena.allocate(ValueLayout.JAVA_INT);
                final var name = arena.allocate(128);
                require(integer(OPENPTY, masterOut, slaveOut, name, MemorySegment.NULL, MemorySegment.NULL) == 0);
                master = masterOut.get(ValueLayout.JAVA_INT, 0);
                slave = slaveOut.get(ValueLayout.JAVA_INT, 0);
                final var path = name.getString(0);
                require(path.startsWith("/dev/pts/"));
                slavePath = Path.of(path);
                require(integer(IOCTL, master, 0x5451L, MemorySegment.NULL) == 0); // FIOCLEX
                require(integer(IOCTL, slave, 0x5451L, MemorySegment.NULL) == 0);
                final var on = arena.allocateFrom(ValueLayout.JAVA_INT, 1);
                require(integer(IOCTL, master, 0x5421L, on) == 0); // FIONBIO prevents read/write deadline escapes.
            } catch (final Throwable failure) {
                closeOwned();
                throw failure;
            }
        }

        private static MethodHandle function(
                final String name, final MemoryLayout result, final MemoryLayout... arguments) {
            return LINKER.downcallHandle(
                    LINKER.defaultLookup().find(name).orElseThrow(), FunctionDescriptor.of(result, arguments));
        }

        private static int integer(final MethodHandle function, final Object... args) throws Throwable {
            return (int) function.invokeWithArguments(args);
        }

        private static void privateUmask() throws Throwable {
            integer(UMASK, 077);
        }

        private static int errno() throws Throwable {
            return ((MemorySegment) ERRNO.invokeExact()).reinterpret(4).get(ValueLayout.JAVA_INT, 0);
        }

        private byte[] attributes() throws Throwable {
            termios.fill((byte) 0);
            require(integer(TCGETATTR, slave, termios) == 0);
            // glibc's struct has padding at 49..51. Zero it before comparing all semantic fields.
            termios.asSlice(49, 3).fill((byte) 0);
            return termios.toArray(ValueLayout.JAVA_BYTE);
        }

        private void resize(final int rows, final int columns) throws Throwable {
            winsize.fill((byte) 0);
            winsize.set(ValueLayout.JAVA_SHORT, 0, (short) rows);
            winsize.set(ValueLayout.JAVA_SHORT, 2, (short) columns);
            require(integer(IOCTL, slave, 0x5414L, winsize) == 0); // TIOCSWINSZ
        }

        private boolean ready(final short events, final long until) throws Throwable {
            while (System.nanoTime() < until) {
                pollfd.set(ValueLayout.JAVA_INT, 0, master);
                pollfd.set(ValueLayout.JAVA_SHORT, 4, events);
                pollfd.set(ValueLayout.JAVA_SHORT, 6, (short) 0);
                final var timeout =
                        (int) Math.min(50, Math.max(1, TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())));
                final var result = integer(POLL, pollfd, 1L, timeout);
                if (result > 0) {
                    final var revents = pollfd.get(ValueLayout.JAVA_SHORT, 6);
                    require((revents & 32) == 0); // POLLNVAL
                    return (revents & (events | 8 | 16)) != 0; // include ERR/HUP, read handles EOF/EIO.
                }
                if (result < 0) {
                    require(errno() == 4); // EINTR
                }
            }
            return false;
        }

        private boolean releaseAttempted;
        private boolean releaseSucceeded;

        private boolean releaseSlave() throws Throwable {
            require(!releaseAttempted && slave >= 0);
            releaseAttempted = true;
            final var owned = slave;
            slave = -1; // Consume ownership even when close fails: never retry a Linux close.
            releaseSucceeded = integer(CLOSE, owned) == 0;
            return releaseSucceeded;
        }

        private ReadResult readClassified(final byte[] target, final int offset, final long until) throws Throwable {
            require(master >= 0 && offset >= 0 && offset < target.length);
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            pollfd.set(ValueLayout.JAVA_INT, 0, master);
            pollfd.set(ValueLayout.JAVA_SHORT, 4, (short) 1);
            pollfd.set(ValueLayout.JAVA_SHORT, 6, (short) 0);
            final var remaining = until - System.nanoTime();
            if (remaining <= 0) {
                return new ReadResult(ReadKind.TIMEOUT, 0);
            }
            final var timeout = (int) Math.min(50, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
            final var polled = integer(POLL, pollfd, 1L, timeout);
            if (polled < 0) {
                final var error = errno(); // Immediate same-thread capture before any other native operation.
                return new ReadResult(error == 4 ? ReadKind.INTERRUPTED : ReadKind.FATAL, 0);
            }
            if (polled == 0) {
                return new ReadResult(ReadKind.TIMEOUT, 0);
            }
            final var events = pollfd.get(ValueLayout.JAVA_SHORT, 6);
            if ((events & 32) != 0) { // POLLNVAL is fatal, not EOF.
                return new ReadResult(ReadKind.FATAL, 0);
            }
            if ((events & (1 | 8 | 16)) == 0) {
                return new ReadResult(ReadKind.FATAL, 0);
            }
            // HUP/ERR authorize a read; neither establishes completion.
            final var bound = Math.min(buffer.byteSize(), target.length - offset);
            if (!hasReadBudget(until, System::nanoTime)) {
                return new ReadResult(ReadKind.TIMEOUT, 0);
            }
            final var count = (long) READ.invokeExact(master, buffer, bound);
            if (count < 0) {
                final var error = errno();
                return new ReadResult(
                        switch (error) {
                            case 4 -> ReadKind.INTERRUPTED;
                            case 11 -> ReadKind.AGAIN;
                            case 5 -> ReadKind.EIO;
                            default -> ReadKind.FATAL;
                        },
                        0);
            }
            if (count == 0) {
                return new ReadResult(ReadKind.ZERO, 0);
            }
            require(count <= bound);
            try {
                MemorySegment.copy(buffer, ValueLayout.JAVA_BYTE, 0, target, offset, (int) count);
                return new ReadResult(ReadKind.DATA, (int) count);
            } finally {
                buffer.fill((byte) 0);
            }
        }

        private void send(final byte[] bytes, final long until) throws Throwable {
            require(bytes.length <= buffer.byteSize());
            MemorySegment.copy(bytes, 0, buffer, ValueLayout.JAVA_BYTE, 0, bytes.length);
            int offset = 0;
            try {
                while (offset < bytes.length) {
                    require(ready((short) 4, until)); // POLLOUT
                    final var chunk = buffer.asSlice(offset, bytes.length - offset);
                    final var count = (long) WRITE.invokeExact(master, chunk, chunk.byteSize());
                    if (count < 0) {
                        final var error = errno();
                        require(error == 4 || error == 11);
                    } else {
                        require(count > 0);
                        offset += (int) count;
                    }
                }
            } finally {
                buffer.fill((byte) 0);
            }
        }

        private boolean closeOwned() {
            boolean closed = !releaseAttempted || releaseSucceeded;
            for (final var fd : new int[] {master, slave}) {
                if (fd >= 0) {
                    try {
                        // Never retry close after EINTR on Linux: the fd may already have been reused.
                        closed &= integer(CLOSE, fd) == 0;
                    } catch (final Throwable failure) {
                        closed = false;
                    }
                }
            }
            master = -1;
            slave = -1;
            try {
                buffer.fill((byte) 0);
                arena.close();
            } catch (final RuntimeException failure) {
                closed = false;
            }
            return closed;
        }
    }
}
