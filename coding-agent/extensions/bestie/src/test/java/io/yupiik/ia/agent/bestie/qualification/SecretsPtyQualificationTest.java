/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.buffer.DiffResult;
import dev.tamboui.layout.Position;
import dev.tamboui.layout.Rect;
import dev.tamboui.layout.Size;
import dev.tamboui.terminal.Backend;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import io.yupiik.ia.agent.bestie.cli.BestieTuiCommand;
import io.yupiik.ia.agent.bestie.cli.BestieTuiFrontend;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieTuiContribution;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.shell.ShellRegistry;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.shell.ThinkTagSplitter;
import io.yupiik.ia.agent.core.shell.slash.SlashRegistry;
import io.yupiik.ia.agent.core.wiring.AutoLogConfigurer;
import io.yupiik.ia.agent.tui.KeyBindingPreset;
import io.yupiik.ia.agent.tui.TabManager;
import io.yupiik.ia.agent.tui.ToolOutputFormat;
import io.yupiik.ia.agent.tui.TuiCommand;
import io.yupiik.ia.agent.tui.TuiConfiguration;
import io.yupiik.ia.agent.tui.TuiRunnerFactory;
import io.yupiik.ia.agent.tui.TuiSlashCommands;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jline.utils.InfoCmp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

/** Opt-in real Linux PTY cancellation seam, NOT full Secrets/vault qualification. */
@EnabledIfSystemProperty(named = "bestie.pty.serialized", matches = "true")
@EnabledIfSystemProperty(named = "bestie.pty.parentReviewed", matches = "true")
public class SecretsPtyQualificationTest {
    @Test
    void realFullscreenSecretsHiddenCancellation() throws Exception {
        runJourney("RESIZE_CANCEL"); // Unsupported resize stays UNKNOWN, never qualified.
    }

    @Test
    void fixedTerminalSecretsHiddenCancellation() throws Exception {
        runJourney("FIXED_CANCEL");
    }

    private static void runJourney(final String journey) throws Exception {
        final var owner = new Ownership(System.nanoTime() + TimeUnit.SECONDS.toNanos(90));
        final var runtime = Path.of(System.getenv("XDG_RUNTIME_DIR")).toRealPath();
        final var directory = Files.createTempDirectory(
                runtime,
                "bestie-pty-run-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var classpath = System.getProperty("bestie.pty.classpath");
        assertTrue(classpath != null && !classpath.isBlank(), "Explicit classpath required");
        for (final var entry : classpath.split(":")) {
            assertTrue(Path.of(entry).isAbsolute() && Files.exists(Path.of(entry)), "Invalid classpath entry");
        }
        // Coordinator owns launch AND cleanup. No future, callback or worker may launch after cleanup.
        try {
            final var builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp",
                    classpath,
                    SecretsPtyDriver.class.getName(),
                    "--parent-reviewed-serialized-after-browser",
                    directory.toString(),
                    journey,
                    Long.toString(owner.deadline));
            privateEnvironment(builder, directory, runtime);
            builder.redirectError(directory.resolve("driver-status.log").toFile());
            owner.startDriver(builder::start);
            owner.protocol = new LaunchRequest(owner.driver.getInputStream());
            owner.protocol.start();
            while (!owner.protocol.done) {
                owner.requireDriver();
                owner.pause();
            }
            final var slave = validateRequest(owner.protocol.frame(), journey);
            owner.requireDriver();
            final var fixture = fixtureBuilder(slave, directory, runtime, classpath);
            owner.launchFixture(fixture::start, owner.driver.getOutputStream());
            while (owner.fixture.isAlive()) {
                owner.requireDriver();
                owner.pause();
            }
            owner.sendExit();
            while (owner.driver.isAlive()) {
                owner.pause();
            }
            assertEquals(0, owner.driver.exitValue(), "PTY seam failed; sanitized result in " + directory);
            assertTrue(Files.readString(directory.resolve("result.json")).contains("\"status\":\"passed\""));
        } catch (final InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw failure;
        } finally {
            owner.publish(directory.resolve("parent-ownership.json"));
            assertTrue(owner.closed(), "Original-process closure unconfirmed: " + directory);
        }
    }

    private static void privateEnvironment(final ProcessBuilder builder, final Path directory, final Path runtime) {
        builder.directory(directory.toFile());
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "TERM",
                        "xterm-256color",
                        "LANG",
                        "C.UTF-8",
                        "LC_ALL",
                        "C.UTF-8",
                        "PATH",
                        "/usr/bin:/bin",
                        "HOME",
                        directory.toString(),
                        "TMPDIR",
                        directory.toString(),
                        "XDG_RUNTIME_DIR",
                        runtime.toString(),
                        "XDG_CONFIG_HOME",
                        directory.resolve("config").toString(),
                        "XDG_CACHE_HOME",
                        directory.resolve("cache").toString(),
                        "XDG_DATA_HOME",
                        directory.resolve("data").toString()));
    }

    private static final String SLAVE_EXEC = "slave=$1; shift; exec < \"$slave\" > \"$slave\" 2>&1; exec \"$@\"";

    private static ProcessBuilder fixtureBuilder(
            final Path slave, final Path directory, final Path runtime, final String classpath) {
        // Only the child opens the slave, after setsid creates its session. Parent-side JDK
        // redirects could acquire it as the parent's controlling terminal before setsid runs.
        // On the normal Linux setsid exec/no-fork path the retained Process is the fixture.
        // This is NOT a containment guarantee: transient/double-fork descendants can evade sampling.
        final var builder = new ProcessBuilder(
                "/usr/bin/setsid",
                "/bin/sh",
                "-c",
                SLAVE_EXEC,
                "bestie-slave-exec",
                slave.toString(),
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + directory,
                "-Djava.io.tmpdir=" + directory,
                "-cp",
                classpath,
                SecretsPtyQualificationTest.class.getName(),
                directory.toString());
        privateEnvironment(builder, directory, runtime);
        return builder;
    }

    private static final Pattern REQUEST =
            Pattern.compile("REQUEST_LAUNCH (/dev/pts/(?:0|[1-9][0-9]{0,9})) (FIXED_CANCEL|RESIZE_CANCEL)\\n");

    private static Path parseRequest(final String frame, final String journey) {
        final var match = REQUEST.matcher(frame);
        require(match.matches() && match.group(2).equals(journey));
        return Path.of(match.group(1));
    }

    private static Path validateRequest(final String frame, final String journey) throws IOException {
        final var slave = parseRequest(frame, journey);
        final var dev = Path.of("/dev");
        final var pts = Path.of("/dev/pts");
        require(!Files.isSymbolicLink(dev) && !Files.isSymbolicLink(pts) && !Files.isSymbolicLink(slave));
        require(pts.equals(pts.toRealPath()) && slave.equals(slave.toRealPath()));
        require((int) Files.getAttribute(pts, "unix:uid", LinkOption.NOFOLLOW_LINKS) == 0);
        require(Files.getFileStore(pts).type().equals("devpts")
                && Files.getFileStore(slave).equals(Files.getFileStore(pts)));
        final var mode = (int) Files.getAttribute(slave, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        require((mode & 0170000) == 0020000); // Character device, not a regular file or link.
        return slave;
    }

    private static void require(final boolean value) {
        if (!value) {
            throw new IllegalStateException("PTY ownership control failed");
        }
    }

    /** Exactly one ASCII request AND EOF before launch; bounded bytes and one joined reader. */
    private static final class LaunchRequest {
        private final InputStream input;
        private final Thread reader;
        private volatile boolean done;
        private volatile boolean invalid;
        private String value;

        private LaunchRequest(final InputStream input) {
            this.input = input;
            reader = new Thread(this::read, "secrets-pty-launch-request");
            reader.setDaemon(true);
        }

        private void start() {
            reader.start();
        }

        private void read() {
            final var bytes = new byte[128];
            int count = 0;
            try {
                int next;
                while ((next = input.read()) != -1) {
                    require(count < bytes.length && (next == 10 || next >= 32 && next <= 126));
                    bytes[count++] = (byte) next;
                }
                value = new String(bytes, 0, count, StandardCharsets.US_ASCII);
            } catch (final Exception failure) {
                invalid = true;
            } finally {
                Arrays.fill(bytes, (byte) 0);
                done = true;
            }
        }

        private String frame() {
            require(done && !invalid);
            return value;
        }
    }

    private static final class Ownership {
        private final Thread coordinator = Thread.currentThread();
        private final long deadline;
        private final LongSupplier nanoTime;
        private final long workDeadline;
        private final Set<ProcessHandle> descendants = new LinkedHashSet<>();
        private Process driver;
        private Process fixture;
        private LaunchRequest protocol;
        private boolean driverAttempted;
        private boolean launchAttempted;
        private boolean retained;
        private boolean exited;
        private boolean cleaned;
        private boolean handlesKnown = true;
        private boolean readerClosed = true;
        private boolean stopped;
        private boolean interrupted;

        private Ownership(final long deadline) {
            this(deadline, System::nanoTime);
        }

        private Ownership(final long deadline, final LongSupplier nanoTime) {
            this.deadline = deadline;
            this.nanoTime = nanoTime;
            workDeadline = deadline - TimeUnit.SECONDS.toNanos(10);
        }

        private void checkOwner() throws InterruptedException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Coordinator interrupted");
            }
            require(Thread.currentThread() == coordinator && !cleaned && nanoTime.getAsLong() < workDeadline);
        }

        private void startDriver(final Callable<Process> launch) throws Exception {
            checkOwner();
            require(!driverAttempted);
            driverAttempted = true;
            driver = launch.call();
            require(driver != null);
        }

        private void requireDriver() throws InterruptedException {
            checkOwner();
            require(driver != null && driver.isAlive());
        }

        private void launchFixture(final Callable<Process> launch, final OutputStream ack) throws Exception {
            requireDriver();
            require(protocol != null
                    && protocol.done
                    && !protocol.invalid
                    && REQUEST.matcher(protocol.frame()).matches());
            require(!launchAttempted);
            launchAttempted = true;
            fixture = launch.call(); // Retain original BEFORE ACK, publication or any liveness observation.
            require(fixture != null);
            requireDriver(); // Driver death during start leaves the actual child retained for finally.
            ack.write("CHILD_RETAINED\n".getBytes(StandardCharsets.US_ASCII));
            ack.flush();
            retained = true;
        }

        private void sendExit() throws IOException, InterruptedException {
            requireDriver();
            require(retained && fixture != null && !fixture.isAlive() && !exited);
            final var output = driver.getOutputStream();
            output.write(("CHILD_EXITED " + fixture.exitValue() + "\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            exited = true;
            output.close();
        }

        private void sample() {
            for (final var process : new Process[] {driver, fixture}) {
                if (process != null) {
                    try (final var handles = process.descendants()) {
                        handles.forEach(descendants::add);
                    } catch (final RuntimeException failure) {
                        handlesKnown = false; // Missing original-handle observation is UNKNOWN, no PID fallback.
                    }
                }
            }
        }

        private void pause() throws InterruptedException {
            checkOwner();
            sample();
            TimeUnit.NANOSECONDS.sleep(
                    Math.min(TimeUnit.MILLISECONDS.toNanos(10), workDeadline - nanoTime.getAsLong()));
        }

        private boolean alive() {
            boolean any = observedAlive(driver) | observedAlive(fixture);
            for (final var handle : descendants) {
                try {
                    any |= handle.isAlive();
                } catch (final RuntimeException failure) {
                    handlesKnown = false;
                    any = true;
                }
            }
            return any;
        }

        private boolean observedAlive(final Process process) {
            try {
                return process != null && process.isAlive();
            } catch (final RuntimeException failure) {
                handlesKnown = false;
                return true;
            }
        }

        private void signal(final boolean force) {
            for (final var process : new Process[] {fixture, driver}) {
                if (process != null) {
                    try {
                        if (force || observedAlive(process)) {
                            if (force) {
                                process.destroyForcibly();
                            } else {
                                process.destroy();
                            }
                        }
                    } catch (final RuntimeException failure) {
                        handlesKnown = false;
                    }
                }
            }
            for (final var handle : descendants) {
                try {
                    if (force || handle.isAlive()) {
                        if (force) {
                            handle.destroyForcibly();
                        } else {
                            handle.destroy();
                        }
                    }
                } catch (final RuntimeException failure) {
                    handlesKnown = false;
                }
            }
        }

        private boolean waitCleanup(final long until) {
            boolean interrupted = Thread.interrupted();
            while (alive() && nanoTime.getAsLong() < until) {
                try {
                    TimeUnit.NANOSECONDS.sleep(
                            Math.min(TimeUnit.MILLISECONDS.toNanos(10), Math.max(1, until - nanoTime.getAsLong())));
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
            return interrupted;
        }

        private void cleanup() {
            require(Thread.currentThread() == coordinator);
            if (cleaned) {
                return;
            }
            interrupted |= Thread.interrupted();
            cleaned = true; // No launch can return after cleanup: both operations run on this thread.
            try {
                sample();
                signal(false);
                interrupted |= waitCleanup(Math.min(deadline, nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(2)));
                signal(true);
                interrupted |= waitCleanup(deadline);
                stopped = !alive();
                if (protocol != null) {
                    interrupted |= Thread.interrupted();
                    protocol.reader.interrupt();
                    while (protocol.reader.isAlive() && nanoTime.getAsLong() < deadline) {
                        try {
                            TimeUnit.NANOSECONDS.timedJoin(
                                    protocol.reader,
                                    Math.max(
                                            1,
                                            Math.min(
                                                    TimeUnit.MILLISECONDS.toNanos(10),
                                                    deadline - nanoTime.getAsLong())));
                        } catch (final InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                    readerClosed = !protocol.reader.isAlive();
                    if (readerClosed) {
                        closeStream(() -> protocol.input);
                    }
                }
                for (final var process : new Process[] {fixture, driver}) {
                    if (process != null && !observedAlive(process)) {
                        closeStream(process::getOutputStream);
                        // Never contend with a blocked protocol reader for its stream lock.
                        if (process != driver || readerClosed) {
                            closeStream(process::getInputStream);
                        }
                        closeStream(process::getErrorStream);
                    }
                }
            } finally {
                interrupted |= Thread.interrupted();
            }
        }

        private void closeStream(final Supplier<Closeable> stream) {
            try {
                stream.get().close();
            } catch (final IOException | RuntimeException failure) {
                handlesKnown = false;
            } finally {
                interrupted |= Thread.interrupted();
            }
        }

        private void publish(final Path evidence) throws IOException {
            try {
                cleanup();
                Files.writeString(evidence, record(), StandardOpenOption.CREATE_NEW);
            } finally {
                restoreInterrupt();
            }
        }

        private void restoreInterrupt() {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private boolean closed() {
            return cleaned
                    && stopped
                    && readerClosed
                    && handlesKnown
                    && (!driverAttempted || driver != null)
                    && (!launchAttempted || fixture != null);
        }

        private String record() {
            final var child = !launchAttempted
                    ? "not-launched"
                    : fixture == null ? "unknown" : observedAlive(fixture) ? "unconfirmed" : "stopped";
            final var driverStatus = driver == null
                    ? (driverAttempted ? "unknown" : "not-launched")
                    : observedAlive(driver) ? "unconfirmed" : "stopped";
            return "{\"version\":2,\"driverStatus\":\"" + driverStatus + "\",\"childStatus\":\"" + child
                    + "\",\"childRetained\":" + (fixture != null)
                    + ",\"originalProcessesStopped\":" + stopped + ",\"readerJoined\":" + readerClosed
                    + ",\"handleSampling\":\"" + (handlesKnown ? "observed" : "unknown")
                    + "\",\"containment\":\"not-attested\",\"orderedOutputEof\":\"unqualified\"}\n";
        }
    }

    /** Cleanup-only controls; selecting this class does not admit or construct a PTY. */
    @EnabledOnOs(OS.LINUX)
    public static class CleanupTest {
        @Test
        void fixtureBuilderKeepsSlaveAndJavaArgumentsOutOfScript(@TempDir final Path directory) {
            final var slave = directory.resolve("slave ' $x ; marker");
            final var classpath = "classpath ' $x ; marker";
            final var builder = fixtureBuilder(slave, directory, directory, classpath);
            assertEquals(ProcessBuilder.Redirect.PIPE, builder.redirectInput());
            assertEquals(ProcessBuilder.Redirect.PIPE, builder.redirectOutput());
            assertEquals(ProcessBuilder.Redirect.PIPE, builder.redirectError());
            assertFalse(builder.redirectErrorStream());
            assertEquals(
                    List.of(
                            "/usr/bin/setsid",
                            "/bin/sh",
                            "-c",
                            "slave=$1; shift; exec < \"$slave\" > \"$slave\" 2>&1; exec \"$@\"",
                            "bestie-slave-exec",
                            slave.toString(),
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "--enable-native-access=ALL-UNNAMED",
                            "-Duser.home=" + directory,
                            "-Djava.io.tmpdir=" + directory,
                            "-cp",
                            classpath,
                            SecretsPtyQualificationTest.class.getName(),
                            directory.toString()),
                    builder.command());
            assertEquals(directory.toFile(), builder.directory());
        }

        @Test
        void childOnlyRedirectExecutesPositionalsWithRegularFile(@TempDir final Path directory) throws Exception {
            final var file = directory.resolve("slave ' $x ; marker");
            Files.writeString(file, "regular file, not a PTY");
            final var payload = "literal ' \" $HOME $(exit 91); *";
            final var builder = fixtureBuilder(file, directory, directory, "unused");
            // Exercise the actual launch prefix and redirect script, never the application argv.
            builder.command().subList(6, builder.command().size()).clear();
            builder.command()
                    .addAll(List.of(
                            "/bin/sh",
                            "-c",
                            "printf '%s\\n' \"$$\" \"$1\"; printf '%s\\n' \"$1\" >&2",
                            "probe",
                            payload));
            final var child = builder.start();
            try {
                assertTrue(child.waitFor(3, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
                assertEquals(List.of(Long.toString(child.pid()), payload, payload), Files.readAllLines(file));
                assertEquals(-1, child.getInputStream().read());
                assertEquals(-1, child.getErrorStream().read());
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                }
                assertTrue(child.waitFor(3, TimeUnit.SECONDS));
                child.getOutputStream().close();
                child.getInputStream().close();
                child.getErrorStream().close();
            }
        }

        @Test
        void driverThrownInterruptRestoredAfterEvidence() throws Exception {
            driverFinalizationRegression(true, false);
        }

        @Test
        void driverThrownInterruptRestoredAfterPublicationFailure() throws Exception {
            driverFinalizationRegression(true, true);
        }

        @Test
        void driverGenericFailurePreservesExistingInterrupt() throws Exception {
            driverFinalizationRegression(false, false);
        }

        @Test
        void driverGenericFailureRestoresAfterPublicationFailure() throws Exception {
            driverFinalizationRegression(false, true);
        }

        private static void driverFinalizationRegression(
                final boolean directInterrupt, final boolean publicationFailure) throws Exception {
            final var constructor = SecretsPtyDriver.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            final var driver = constructor.newInstance();
            final var actionType = Class.forName(SecretsPtyDriver.class.getName() + "$DriverAction");
            final var evidenceType = Class.forName(SecretsPtyDriver.class.getName() + "$EvidenceAction");
            final var remembered = SecretsPtyDriver.class.getDeclaredField("interrupted");
            remembered.setAccessible(true);
            final var cleaned = SecretsPtyDriver.class.getDeclaredField("cleaned");
            cleaned.setAccessible(true);
            final var raw = SecretsPtyDriver.class.getDeclaredField("raw");
            raw.setAccessible(true);
            final var bytes = (byte[]) raw.get(driver);
            bytes[0] = 42;
            final var writes = new AtomicInteger();
            final var action = Proxy.newProxyInstance(
                    actionType.getClassLoader(), new Class<?>[] {actionType}, (proxy, method, args) -> {
                        assertFalse(cleaned.getBoolean(driver));
                        Thread.currentThread().interrupt();
                        if (directInterrupt) {
                            assertTrue(Thread.interrupted()); // Interruptible wait clears the flag before throwing.
                            throw new InterruptedException("synthetic cleared interrupt");
                        }
                        throw new IllegalStateException("synthetic generic failure");
                    });
            final var evidence = Proxy.newProxyInstance(
                    evidenceType.getClassLoader(), new Class<?>[] {evidenceType}, (proxy, method, args) -> {
                        writes.incrementAndGet();
                        assertTrue(cleaned.getBoolean(driver));
                        assertTrue(remembered.getBoolean(driver), "Thrown interrupt must survive before cleanup");
                        assertFalse(Thread.currentThread().isInterrupted(), "Evidence precedes restoration");
                        assertEquals(Boolean.FALSE, args[0]);
                        assertEquals(42, bytes[0], "Capture survives through evidence");
                        if (publicationFailure) {
                            throw new IllegalStateException("synthetic publication failure");
                        }
                        return false;
                    });
            final var execute = SecretsPtyDriver.class.getDeclaredMethod("executeActions", actionType, evidenceType);
            execute.setAccessible(true);
            assertFalse(Thread.currentThread().isInterrupted());
            try {
                if (publicationFailure) {
                    final var failure = assertThrows(
                            InvocationTargetException.class, () -> execute.invoke(driver, action, evidence));
                    assertTrue(failure.getCause() instanceof IllegalStateException);
                    assertEquals(
                            "synthetic publication failure", failure.getCause().getMessage());
                } else {
                    assertEquals(1, execute.invoke(driver, action, evidence));
                }
                assertEquals(1, writes.get());
                assertEquals(0, bytes[0], "Capture erased before restoration returns");
                assertTrue(Thread.currentThread().isInterrupted(), "Restore after evidence even on failure");
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void launchReturnsAckThrowsStillCleansOriginal(@TempDir final Path directory) throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            try {
                assertThrows(
                        IOException.class,
                        () -> owner.launchFixture(() -> launchResistantChild(directory), new OutputStream() {
                            @Override
                            public void write(final int value) throws IOException {
                                throw new IOException("synthetic ack failure");
                            }
                        }));
                assertTrue(owner.fixture != null && owner.fixture.isAlive(), "Actual start retained before failed ACK");
            } finally {
                owner.cleanup();
                if (owner.fixture != null) {
                    reap(owner.fixture);
                }
            }
            assertTrue(owner.closed());
            assertTrue(owner.record().contains("\"childStatus\":\"stopped\""));
        }

        @Test
        void driverDeathBeforeLaunchProvesNoChild() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(false, () -> {});
            final var calls = new AtomicInteger();
            assertThrows(
                    IllegalStateException.class,
                    () -> owner.launchFixture(
                            () -> {
                                calls.incrementAndGet();
                                return null;
                            },
                            OutputStream.nullOutputStream()));
            owner.cleanup();
            assertEquals(0, calls.get());
            assertTrue(owner.closed());
            assertTrue(owner.record().contains("\"childStatus\":\"not-launched\""));
        }

        @Test
        void driverDeathDuringStartStillRetainsOriginal(@TempDir final Path directory) throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            try {
                assertThrows(
                        IllegalStateException.class,
                        () -> owner.launchFixture(
                                () -> {
                                    final var child = launchResistantChild(directory);
                                    owner.driver.destroy();
                                    return child;
                                },
                                OutputStream.nullOutputStream()));
                assertTrue(owner.fixture != null && owner.fixture.isAlive());
            } finally {
                owner.cleanup();
                if (owner.fixture != null) {
                    reap(owner.fixture);
                }
            }
            assertTrue(owner.closed());
        }

        @Test
        void duplicateAndAfterCleanupLaunchBlocked() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            final var calls = new AtomicInteger();
            final Callable<Process> launch = () -> {
                calls.incrementAndGet();
                return new DriverStub(false, () -> {});
            };
            owner.launchFixture(launch, OutputStream.nullOutputStream());
            assertThrows(
                    IllegalStateException.class, () -> owner.launchFixture(launch, OutputStream.nullOutputStream()));
            owner.cleanup();
            assertThrows(
                    IllegalStateException.class, () -> owner.launchFixture(launch, OutputStream.nullOutputStream()));
            assertThrows(IllegalStateException.class, () -> owner.startDriver(launch));
            assertEquals(1, calls.get());
            owner.cleanup();
            assertTrue(owner.closed());
        }

        @Test
        void missingOriginalIsUnknownNotNotLaunched() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            assertThrows(
                    IllegalStateException.class,
                    () -> owner.launchFixture(() -> null, OutputStream.nullOutputStream()));
            owner.cleanup();
            assertFalse(owner.closed());
            assertTrue(owner.record().contains("\"childStatus\":\"unknown\""));
        }

        @Test
        void parentInterruptStillForcesAndRecords(@TempDir final Path directory) throws Exception {
            final var child = launchResistantChild(directory);
            final var owner = owner();
            final var owned = new InterruptingProcess(child);
            owner.fixture = owned;
            owner.launchAttempted = true;
            try {
                owner.cleanup();
                assertFalse(Thread.currentThread().isInterrupted(), "Evidence must precede restoration");
                owner.publish(directory.resolve("interrupted-record.json"));
                assertTrue(Thread.interrupted(), "Restore interruption after evidence");
                assertEquals(owner.record(), Files.readString(directory.resolve("interrupted-record.json")));
                assertTrue(owned.forced);
                assertFalse(child.isAlive());
                assertTrue(owner.closed());
                assertTrue(owner.record().contains("\"childStatus\":\"stopped\""));
            } finally {
                reap(child);
            }
        }

        @Test
        void sampledHandlesForceAndFailClosedOnResistance() {
            for (final var resists : List.of(false, true)) {
                final var owner = new Ownership(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60));
                final var handle = new InterruptingHandle(resists);
                owner.descendants.add(handle);
                owner.cleanup();
                assertFalse(Thread.currentThread().isInterrupted());
                owner.restoreInterrupt();
                assertTrue(Thread.interrupted());
                assertTrue(handle.forced);
                assertEquals(!resists, owner.closed());
                assertEquals(resists, handle.isAlive());
            }
        }

        @Test
        void absoluteDeadlineClipsAndReservesCleanup() {
            final var now = System.nanoTime();
            final var owner = new Ownership(now + TimeUnit.SECONDS.toNanos(10));
            assertEquals(now, owner.workDeadline);
            final var calls = new AtomicInteger();
            assertThrows(
                    IllegalStateException.class,
                    () -> owner.startDriver(() -> {
                        calls.incrementAndGet();
                        return null;
                    }));
            assertEquals(0, calls.get());
            owner.cleanup();
            assertTrue(owner.closed());
        }

        @Test
        void cleanupCannotRaceStartOnAnotherThread() throws Exception {
            final var owner = owner();
            final var rejected = new AtomicBoolean();
            final var thread = new Thread(() -> {
                try {
                    owner.startDriver(() -> {
                        throw new AssertionError("Must not launch");
                    });
                } catch (final Exception expected) {
                    rejected.set(true);
                }
            });
            thread.start();
            thread.join(1000);
            assertFalse(thread.isAlive());
            assertTrue(rejected.get());
            owner.cleanup();
        }

        @Test
        void launchProtocolIsBoundedExactAndRejectsLateOrRepeatedFrames() throws Exception {
            final var good = "REQUEST_LAUNCH /dev/pts/123 FIXED_CANCEL\n";
            assertEquals(Path.of("/dev/pts/123"), parseRequest(good, "FIXED_CANCEL"));
            for (final var bad : List.of(
                    good + good,
                    good + "late\n",
                    good.replace("123", "../123"),
                    good.replace("123", "01"),
                    good.replace("123", "-1"),
                    good.replace("/dev/pts", "/tmp"),
                    good.replace("FIXED_CANCEL", "RESIZE_CANCEL"),
                    good.stripTrailing(),
                    "")) {
                final var reader = request(bad);
                assertThrows(IllegalStateException.class, () -> parseRequest(reader.frame(), "FIXED_CANCEL"));
            }
            for (final var bad : List.of("x".repeat(129), good + "\u0000")) {
                final var reader = request(bad);
                assertThrows(IllegalStateException.class, reader::frame);
            }
            assertEquals(good, request(good).frame());
        }

        @Test
        void driverCommandOrderDuplicateLateAndEofFailClosed() throws Exception {
            for (final var bad : List.of(
                    "",
                    "CHILD_EXITED 0\n",
                    "CHILD_RETAINED\n",
                    "CHILD_RETAINED\nCHILD_RETAINED\n",
                    "CHILD_RETAINED\nCHILD_EXITED 0\nCHILD_EXITED 0\n",
                    "CHILD_RETAINED\nCHILD_EXITED 0\nlate\n",
                    "CHILD_RETAINED\nCHILD_EXITED 256\n",
                    "CHILD_RETAINED\nCHILD_EXITED -1\n",
                    "x".repeat(65))) {
                final var commands = commands(bad);
                assertThrows(InvocationTargetException.class, () -> commandCall(commands, "validate"));
            }
            final var good = commands("CHILD_RETAINED\nCHILD_EXITED 0\n");
            commandCall(good, "validate");
            assertEquals(Boolean.TRUE, commandCall(good, "exited"));
        }

        @Test
        void lowLevelSendIsGatedBeforePtyAccess() throws Exception {
            final var constructor = SecretsPtyDriver.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            final var driver = constructor.newInstance();
            for (final var type : List.of(String.class, byte[].class)) {
                final var send = SecretsPtyDriver.class.getDeclaredMethod("send", type);
                send.setAccessible(true);
                final Object value = type == String.class ? "no input" : new byte[] {1};
                final var error = assertThrows(InvocationTargetException.class, () -> send.invoke(driver, value));
                assertTrue(error.getCause() instanceof IllegalStateException, "No PTY dereference before retention");
            }
        }

        @Test
        void fixedJourneyDoesNotInventResizeSupport() throws Exception {
            final var method = SecretsPtyDriver.class.getDeclaredMethod("fixedJourney", String.class);
            method.setAccessible(true);
            assertEquals(Boolean.TRUE, method.invoke(null, "FIXED_CANCEL"));
            assertEquals(Boolean.FALSE, method.invoke(null, "RESIZE_CANCEL"));
            final var sentinel = "test-fixed-sentinel".getBytes(StandardCharsets.US_ASCII);
            try (final var oracle = new TerminalDisclosureOracle(sentinel, 140, 36, 1024)) {
                oracle.accept(
                        (OracleIntegrationTest.BASELINE + "safe bounded text").getBytes(StandardCharsets.US_ASCII));
                assertEquals(TerminalDisclosureOracle.Result.CLEAN, oracle.result());
                oracle.resize(84, 20);
                assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, oracle.result());
            }
        }

        @Test
        void noFixtureBeforeCompleteDriverRequest() throws Exception {
            for (final var frame : List.of("", "REQUEST_LAUNCH /dev/pts/123 FIXED_CANCEL\nextra\n")) {
                final var owner = owner();
                owner.driver = new DriverStub(true, () -> {});
                owner.protocol = new LaunchRequest(new ByteArrayInputStream(frame.getBytes(StandardCharsets.US_ASCII)));
                final var calls = new AtomicInteger();
                assertThrows(
                        IllegalStateException.class,
                        () -> owner.launchFixture(
                                () -> {
                                    calls.incrementAndGet();
                                    throw new AssertionError("No start before request EOF");
                                },
                                OutputStream.nullOutputStream()));
                owner.protocol.read();
                assertThrows(
                        IllegalStateException.class,
                        () -> owner.launchFixture(
                                () -> {
                                    calls.incrementAndGet();
                                    return null;
                                },
                                OutputStream.nullOutputStream()));
                owner.cleanup();
                assertEquals(0, calls.get());
                assertTrue(owner.closed());
            }
        }

        @Test
        void actualImmediateExitRetainedBeforeAcknowledgement() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            final var ack = new ByteArrayOutputStream();
            try {
                owner.launchFixture(
                        () -> {
                            final var builder = new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-XX:ActiveProcessorCount=8",
                                    "-cp",
                                    System.getProperty("java.class.path"),
                                    CleanupTest.class.getName(),
                                    "exit");
                            builder.environment().clear();
                            final var original = builder.start();
                            owner.fixture = original; // Test finally can reap even if the bounded assertion fails.
                            assertTrue(original.waitFor(3, TimeUnit.SECONDS));
                            return original;
                        },
                        ack);
                assertFalse(owner.fixture.isAlive());
                assertEquals("CHILD_RETAINED\n", ack.toString(StandardCharsets.US_ASCII));
                owner.sendExit();
            } finally {
                owner.cleanup();
                if (owner.fixture != null) {
                    reap(owner.fixture);
                }
            }
            assertTrue(owner.closed());
        }

        @Test
        void launchThrowsMissingOriginalStaysUnknown() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            assertThrows(
                    IOException.class,
                    () -> owner.launchFixture(
                            () -> {
                                throw new IOException("synthetic start failure");
                            },
                            OutputStream.nullOutputStream()));
            owner.cleanup();
            assertFalse(owner.closed());
            assertTrue(owner.record().contains("\"childStatus\":\"unknown\""));
        }

        @Test
        void interruptionInsideStartRetainsBeforeRejecting() throws Exception {
            final var owner = owner();
            owner.driver = new DriverStub(true, () -> {});
            final var child = new DriverStub(false, () -> {});
            // Interrupt in start exercises the real post-start boundary without timing a sleep.
            assertThrows(
                    InterruptedException.class,
                    () -> owner.launchFixture(
                            () -> {
                                Thread.currentThread().interrupt();
                                return child;
                            },
                            OutputStream.nullOutputStream()));
            assertTrue(owner.fixture == child);
            owner.cleanup();
            assertFalse(Thread.currentThread().isInterrupted());
            owner.restoreInterrupt();
            assertTrue(Thread.interrupted());
            assertTrue(owner.closed());
        }

        @Test
        void blockedRequestReaderIsDaemonAndNeverClaimedJoined(@TempDir final Path directory) throws Exception {
            final var input = new BlockedInput();
            final var owner = new Ownership(System.nanoTime()); // Already expired: no new join budget.
            owner.protocol = new LaunchRequest(input);
            owner.protocol.start();
            assertTrue(input.entered.await(1, TimeUnit.SECONDS));
            try {
                Thread.currentThread().interrupt();
                owner.publish(directory.resolve("blocked-record.json"));
                assertTrue(Thread.interrupted());
                assertFalse(owner.readerClosed);
                assertFalse(owner.closed());
                assertTrue(owner.protocol.reader.isDaemon());
                assertFalse(input.closeCalled);
                assertTrue(Files.readString(directory.resolve("blocked-record.json"))
                        .contains("\"readerJoined\":false"));
            } finally {
                input.release.countDown();
                owner.protocol.reader.join(1000);
            }
            assertFalse(owner.protocol.reader.isAlive(), "Confirmed join only after controlled release");
        }

        @Test
        void blockedCommandReaderDoesNotCloseBorrowedInputOrExtendDeadline() throws Exception {
            final var type = Class.forName(SecretsPtyDriver.class.getName() + "$ParentCommands");
            final var constructor = type.getDeclaredConstructor(InputStream.class);
            constructor.setAccessible(true);
            final var input = new BlockedInput();
            final var commands = constructor.newInstance(input);
            commandCall(commands, "start");
            assertTrue(input.entered.await(1, TimeUnit.SECONDS));
            final var field = type.getDeclaredField("reader");
            field.setAccessible(true);
            final var reader = (Thread) field.get(commands);
            final var close = type.getDeclaredMethod("close", long.class);
            close.setAccessible(true);
            try {
                assertEquals(Boolean.FALSE, close.invoke(commands, System.nanoTime()));
                assertTrue(reader.isDaemon());
                assertTrue(reader.isAlive());
                assertFalse(input.closeCalled);
            } finally {
                input.release.countDown();
                reader.join(1000);
            }
            assertFalse(reader.isAlive());
            assertEquals(Boolean.TRUE, close.invoke(commands, System.nanoTime()));
            assertFalse(input.closeCalled);
        }

        @Test
        void joinedRequestReaderClosesInputAndRecordsTrue() throws Exception {
            final var owner = owner();
            owner.protocol = request("REQUEST_LAUNCH /dev/pts/123 FIXED_CANCEL\n");
            owner.cleanup();
            assertTrue(owner.closed());
            assertTrue(owner.record().contains("\"readerJoined\":true"));
        }

        @Test
        void independentStreamCleanupSurvivesFirstFailure() {
            final var calls = new AtomicInteger();
            final var owner = owner();
            owner.driver = new DriverStub(false, () -> {}) {
                @Override
                public OutputStream getOutputStream() {
                    calls.incrementAndGet();
                    throw new IllegalStateException("synthetic stream getter failure");
                }

                @Override
                public InputStream getInputStream() {
                    calls.incrementAndGet();
                    return InputStream.nullInputStream();
                }

                @Override
                public InputStream getErrorStream() {
                    calls.incrementAndGet();
                    return InputStream.nullInputStream();
                }
            };
            owner.cleanup();
            assertEquals(3, calls.get());
            assertFalse(owner.closed());
        }

        @Test
        void deadlineCrossedInsideStartRetainsAndStillForces() throws Exception {
            final var clock = new AtomicLong();
            final var owner = new Ownership(TimeUnit.SECONDS.toNanos(90), clock::get);
            final var prepared = owner();
            owner.protocol = prepared.protocol;
            owner.driver = new DriverStub(true, () -> {});
            final var child = new DriverStub(true, () -> {});
            assertThrows(
                    IllegalStateException.class,
                    () -> owner.launchFixture(
                            () -> {
                                clock.set(TimeUnit.SECONDS.toNanos(80));
                                return child;
                            },
                            OutputStream.nullOutputStream()));
            assertTrue(owner.fixture == child);
            clock.set(TimeUnit.SECONDS.toNanos(90));
            owner.cleanup();
            assertFalse(child.isAlive());
            assertTrue(owner.closed());
        }

        @Test
        void missingDriverOriginalIsUnconfirmed() {
            final var owner = owner();
            assertThrows(IllegalStateException.class, () -> owner.startDriver(() -> null));
            owner.cleanup();
            assertFalse(owner.closed());
            assertTrue(owner.record().contains("\"driverStatus\":\"unknown\""));
        }

        @Test
        void publicationFailureStillRestoresInterrupt(@TempDir final Path directory) throws Exception {
            final var owner = owner();
            final var existing = directory.resolve("exists");
            Files.writeString(existing, "unchanged");
            Thread.currentThread().interrupt();
            try {
                assertThrows(FileAlreadyExistsException.class, () -> owner.publish(existing));
                assertTrue(Thread.interrupted());
                assertEquals("unchanged", Files.readString(existing));
            } finally {
                Thread.interrupted();
            }
        }

        private static final class BlockedInput extends InputStream {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch release = new CountDownLatch(1);
            private volatile boolean closeCalled;

            @Override
            public int read() {
                entered.countDown();
                boolean waiting = true;
                while (waiting) {
                    try {
                        release.await();
                        waiting = false;
                    } catch (final InterruptedException ignored) {
                        // Models a real stream that does not unblock on Thread.interrupt().
                    }
                }
                return -1;
            }

            @Override
            public void close() {
                closeCalled = true;
                throw new IllegalStateException("Blocked reader must not be synchronously closed");
            }
        }

        private static Ownership owner() {
            final var owner = new Ownership(System.nanoTime() + TimeUnit.SECONDS.toNanos(90));
            owner.protocol = new LaunchRequest(new ByteArrayInputStream(
                    "REQUEST_LAUNCH /dev/pts/123 FIXED_CANCEL\n".getBytes(StandardCharsets.US_ASCII)));
            owner.protocol.read();
            return owner;
        }

        private static LaunchRequest request(final String frame) throws InterruptedException {
            final var request = new LaunchRequest(new ByteArrayInputStream(frame.getBytes(StandardCharsets.US_ASCII)));
            request.start();
            request.reader.join(1000);
            assertFalse(request.reader.isAlive());
            return request;
        }

        private static Object commands(final String frame) throws Exception {
            final var type = Class.forName(SecretsPtyDriver.class.getName() + "$ParentCommands");
            final var constructor = type.getDeclaredConstructor(InputStream.class);
            constructor.setAccessible(true);
            final var commands =
                    constructor.newInstance(new ByteArrayInputStream(frame.getBytes(StandardCharsets.US_ASCII)));
            commandCall(commands, "start");
            final var reader = type.getDeclaredField("reader");
            reader.setAccessible(true);
            final var thread = (Thread) reader.get(commands);
            thread.join(1000);
            assertFalse(thread.isAlive());
            return commands;
        }

        private static Object commandCall(final Object commands, final String name)
                throws ReflectiveOperationException {
            final var method = commands.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            return method.invoke(commands);
        }

        // Harmless child: no terminal, application bootstrap, credentials or provider wiring.
        public static void main(final String[] args) throws Exception {
            if (args.length == 1 && "exit".equals(args[0])) {
                return;
            }
            Runtime.getRuntime()
                    .addShutdownHook(new Thread(
                            () -> {
                                try {
                                    new CountDownLatch(1).await();
                                } catch (final InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                }
                            },
                            "cleanup-control-term-resistant"));
            Files.writeString(Path.of(args[0]), "ready", StandardOpenOption.CREATE_NEW);
            new CountDownLatch(1).await();
        }

        private static Process launchResistantChild(final Path directory) throws Exception {
            final var ready = directory.resolve("child-ready");
            final var builder = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:ActiveProcessorCount=8",
                            "-cp",
                            System.getProperty("java.class.path"),
                            CleanupTest.class.getName(),
                            ready.toString())
                    .redirectInput(
                            ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            final var process = builder.start();
            boolean admitted = false;
            try {
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < deadline) {
                    TimeUnit.MILLISECONDS.sleep(10);
                }
                assertTrue(Files.exists(ready) && process.isAlive(), "Harmless child readiness deadline");
                admitted = true;
                return process;
            } finally {
                if (!admitted) {
                    reap(process);
                }
            }
        }

        private static void reap(final Process process) throws Exception {
            boolean interrupted = Thread.interrupted();
            try {
                process.destroyForcibly();
                final var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (process.isAlive() && System.nanoTime() < until) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(10);
                    } catch (final InterruptedException ignored) {
                        interrupted = true;
                    }
                }
                assertFalse(process.isAlive(), "Reap original harmless process");
                assertTrue(process.waitFor(0, TimeUnit.SECONDS));
            } finally {
                try {
                    process.getOutputStream().close();
                    process.getInputStream().close();
                    process.getErrorStream().close();
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        private static final class InterruptingProcess extends Process {
            private final Process original;
            private boolean forced;

            private InterruptingProcess(final Process original) {
                this.original = original;
            }

            @Override
            public OutputStream getOutputStream() {
                return original.getOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return original.getInputStream();
            }

            @Override
            public InputStream getErrorStream() {
                return original.getErrorStream();
            }

            @Override
            public int waitFor() throws InterruptedException {
                return original.waitFor();
            }

            @Override
            public int exitValue() {
                return original.exitValue();
            }

            @Override
            public boolean isAlive() {
                return original.isAlive();
            }

            @Override
            public ProcessHandle toHandle() {
                return original.toHandle();
            }

            @Override
            public Stream<ProcessHandle> descendants() {
                return original.descendants();
            }

            @Override
            public void destroy() {
                original.destroy();
                // Synchronous injection guarantees the next TERM-grace sleep observes interruption.
                Thread.currentThread().interrupt();
            }

            @Override
            public Process destroyForcibly() {
                forced = true;
                original.destroyForcibly();
                Thread.currentThread().interrupt();
                return this;
            }
        }

        // Synthetic force resistance tests failure recording, not an actual unkillable OS process.
        private static final class InterruptingHandle implements ProcessHandle {
            private final boolean resistsForce;
            private boolean alive = true;
            private boolean forced;

            private InterruptingHandle(final boolean resistsForce) {
                this.resistsForce = resistsForce;
            }

            @Override
            public long pid() {
                return -1;
            }

            @Override
            public Optional<ProcessHandle> parent() {
                return Optional.empty();
            }

            @Override
            public Stream<ProcessHandle> children() {
                return Stream.empty();
            }

            @Override
            public Stream<ProcessHandle> descendants() {
                return Stream.empty();
            }

            @Override
            public Info info() {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<ProcessHandle> onExit() {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean supportsNormalTermination() {
                return true;
            }

            @Override
            public boolean isAlive() {
                return alive;
            }

            @Override
            public int compareTo(final ProcessHandle other) {
                return Long.compare(pid(), other.pid());
            }

            @Override
            public boolean destroy() {
                Thread.currentThread().interrupt();
                return true;
            }

            @Override
            public boolean destroyForcibly() {
                forced = true;
                alive = resistsForce;
                Thread.currentThread().interrupt();
                return true;
            }
        }

        private static class DriverStub extends Process {
            private boolean alive;
            private final Runnable onDestroy;

            private DriverStub(final boolean alive, final Runnable onDestroy) {
                this.alive = alive;
                this.onDestroy = onDestroy;
            }

            @Override
            public OutputStream getOutputStream() {
                return OutputStream.nullOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public boolean isAlive() {
                return alive;
            }

            @Override
            public long pid() {
                return ProcessHandle.current().pid();
            }

            @Override
            public ProcessHandle toHandle() {
                final var handle = new InterruptingHandle(false);
                handle.alive = alive;
                return handle;
            }

            @Override
            public void destroy() {
                alive = false;
                onDestroy.run();
            }
        }
    }

    /** Child entry point: only the parent supplies its controlling terminal. Never bootstrap Bestie. */
    public static void main(final String[] args) throws Exception {
        if (args.length != 1
                || System.console() == null
                || !Files.isRegularFile(Path.of(args[0]).resolve("attempt-consumed"))) {
            throw new IllegalStateException("An isolated real controlling PTY is required");
        }
        installPinnedTerminfo();
        System.out.print("\033[4l\033[?6l\033[?7l\033[?47l\033[?1047l\033[?1049l\033[?2026l\033[2J\033[H");
        System.out.flush();
        if (System.out.checkError()) {
            throw new IOException("Fixture baseline publication failed");
        }
        runFixture(Path.of(args[0]), new TuiRunnerFactory());
    }

    private static void installPinnedTerminfo() throws IOException {
        PinnedTerminfo.install(
                System.getenv("TERM"),
                System.getProperty("org.jline.terminal.type"),
                PinnedTerminfo.RESOURCE,
                PinnedTerminfo.SHA256);
    }

    private static final class PinnedTerminfo {
        private static final String TYPE = "xterm-256color";
        private static final String RESOURCE = "/org/jline/utils/xterm-256color.caps";
        private static final String SHA256 = "6be23eda64f1285277a3ad22605196dc76fd7b267d5d998f7e717278eaf2fe4f";

        private static void install(
                final String term, final String override, final String resourceName, final String expectedDigest)
                throws IOException {
            if (!TYPE.equals(term) || (override != null && !TYPE.equals(override))) {
                throw new IOException("Pinned terminfo requires explicit xterm-256color type");
            }
            // Resolve through the actual ROOT InfoCmp class, never host terminfo or a default supplier.
            try (final var resource = InfoCmp.class.getResourceAsStream(resourceName)) {
                if (resource == null) {
                    throw new IOException("Pinned terminfo resource absent");
                }
                final var bytes = resource.readAllBytes();
                try {
                    final var caps = StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString();
                    final var digest = HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                    if (!expectedDigest.equals(digest)) {
                        throw new IOException("Pinned terminfo resource digest mismatch");
                    }
                    InfoCmp.setLoadedInfoCmp(TYPE, caps);
                    if (!caps.equals(InfoCmp.getLoadedInfoCmp(TYPE))) {
                        throw new IOException("Pinned terminfo installation mismatch");
                    }
                } catch (final NoSuchAlgorithmException impossible) {
                    throw new IOException("SHA-256 unavailable", impossible);
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
        }
    }

    private static void runFixture(final Path directory, final TuiRunnerFactory factory) throws Exception {
        final var reads = new AtomicInteger();
        final var mutations = new AtomicInteger();
        final var runtimeLookups = new AtomicInteger();
        final var owner = new BestieManagement.Owner("pty-fixture-owner");
        try (final var support = new ArtifactTestSupport(directory.resolve("fixture"));
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // Same literal-fixture approach as BestieTuiCommandTest; no ConfigurationLoader/bootstrap.
            final var configuration = support.mapper()
                    .fromString(
                            CodingAgentConfiguration.class,
                            support.mapper()
                                    .toString(Map.of(
                                            "storageHome",
                                            directory.resolve("storage").toString(),
                                            "workingDir",
                                            directory.toString(),
                                            "home",
                                            directory.toString(),
                                            "mode",
                                            "BUILD",
                                            "provider",
                                            Map.of("providers", List.of()),
                                            "memory",
                                            Map.of("mode", "AUTO"),
                                            "skills",
                                            Map.of("enabled", false, "roots", List.of()),
                                            "agents",
                                            List.of())));
            final var management = new BestieManagement(Map.of("secrets", new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner selected, final String target) {
                    if (!owner.equals(selected)) {
                        throw new SecurityException("Unexpected owner");
                    }
                    reads.incrementAndGet();
                    return completedFuture(new BestieManagement.View(
                            "secrets",
                            "catalog7",
                            "available",
                            "PTY cancellation fixture",
                            List.of(new BestieManagement.Row(
                                    "TOKEN",
                                    "entry3",
                                    "TOKEN",
                                    Map.of("preview", "********"),
                                    List.of(BestieManagement.Action.SAVE))),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner selected, final BestieManagement.Command command) {
                    mutations.incrementAndGet();
                    // Do not stringify commands: their input can contain confidential material.
                    throw new SecurityException("Cancellation fixture forbids all mutations");
                }
            }));
            final var contribution =
                    new BestieTuiContribution(management, () -> owner, executor, support.mapper(), (delay, action) -> {
                        throw new AssertionError("No poll expected in cancellation seam");
                    });
            final var ui = new TuiConfiguration(
                    null, "#9d7cd8", "#fab283", "#7fd88f", "#f5a742", "#e06c75", "#b896d8", "#eeeeee", "#808080", -1.0,
                    0.22, 0.14, 0.85, "#484848", "#606060", "#141414", "auto", "auto", 4000L, 3500L, true, "ascii",
                    "auto", "auto", List.of(), null, null, false, 3, 10, "", 0.8, "#ff5555", null, null);
            final var tabs = new TabManager();
            final var slash = new TuiSlashCommands(tabs, Optional.empty());
            // The PTY entry supplies the unmodified production factory (real backend/raw mode/
            // alternate screen/decoder); navigation controls substitute only the in-memory factory.
            final var screen = new TuiCommand(
                    new TuiCommand.TuiConf("", "", KeyBindingPreset.STANDARD, false, false, "dark", List.of(), null),
                    ui,
                    configuration,
                    new ShellRegistry(null),
                    null,
                    null,
                    null,
                    null,
                    null,
                    new SpeakerLabels(configuration, null),
                    new AutoLogConfigurer(configuration),
                    null,
                    executor,
                    null,
                    null,
                    null,
                    null,
                    new ThinkTagSplitter(),
                    factory,
                    slash,
                    new SlashRegistry(List.of(slash)),
                    Clock.systemUTC(),
                    null,
                    new ToolOutputFormat(support.mapper()),
                    null,
                    tabs,
                    null,
                    null,
                    null,
                    support.mapper(),
                    null,
                    null);
            new BestieTuiFrontend(
                            () -> {
                                runtimeLookups.incrementAndGet();
                                throw new AssertionError("Foreground runtime must remain lazy");
                            },
                            Optional::empty,
                            screen,
                            contribution)
                    .run(new BestieTuiCommand.Conf(null, null, directory.toString(), null, null, null));
        }
        // Intentionally no secret values, command serialization or application transcript.
        Files.writeString(
                directory.resolve("fixture-status.json"),
                "{\"reads\":" + reads.get() + ",\"mutations\":" + mutations.get() + ",\"runtimeLookups\":"
                        + runtimeLookups.get() + "}",
                StandardOpenOption.CREATE_NEW);
        if (reads.get() != 1 || mutations.get() != 0 || runtimeLookups.get() != 0) {
            throw new AssertionError("Cancellation seam invariant failed");
        }
    }

    /** Same fixture/session/menu as the PTY child, with no terminal or credential input. */
    @ResourceLock("io.yupiik-jul-handler")
    @Execution(ExecutionMode.SAME_THREAD)
    public static class NavigationTest {
        @TempDir
        private Path directory;

        @Test
        void manageUsesRenderedPaneNotIgnoredReadLinePrompt() throws Exception {
            navigate("/manage secrets");
        }

        @Test
        void managementAliasUsesSameRoute() throws Exception {
            navigate("/management secrets");
        }

        private void navigate(final String command) throws Exception {
            final var terminal = new NavigationTerminal();
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var running = executor.submit(() -> {
                    runFixture(directory, terminal);
                    return null;
                });
                try {
                    terminal.await(driverText("STARTUP_READY"));
                    terminal.type(command);
                    terminal.await(driverText("SECRETS_READY"));
                    assertTrue(terminal.frame.text().contains("Secrets"));
                    assertTrue(terminal.frame.text().contains("PTY cancellation fixture"));
                    // This is the exact former driver wait. readLine ignores its prompt here.
                    assertFalse(terminal.frame.text().contains("Enter opens actions/navigation"));
                    terminal.key(KeyCode.ENTER);
                    terminal.await("Replace value for TOKEN");
                    // Fullscreen SAVE opens the native form directly, not the legacy confirmation picker.
                    terminal.key(KeyCode.ENTER);
                    final var form = "Secrets / Replace value";
                    terminal.await(form);
                    assertTrue(terminal.frame.text().contains("Name: TOKEN"));
                    assertTrue(terminal.frame.text().contains("Catalog: catalog7"));
                    assertTrue(terminal.frame.text().contains("Entry: entry3"));
                    assertTrue(terminal.frame.text().contains("> Value: [hidden]"));
                    assertFalse(
                            terminal.frame.text().contains(driverText("SECRETS_READY")),
                            "Management acknowledgement must not be visible behind the hidden modal");
                    // No synthetic credential or sentinel is generated, typed or retained.
                    final var cancelFrame = terminal.frame.sequence();
                    terminal.key(KeyCode.ESCAPE);
                    terminal.await(driverText("SECRETS_READY"), form, cancelFrame);
                    // Form cancellation returns to the cached observation; close it to reach the composer.
                    final var observationFrame = terminal.frame.sequence();
                    terminal.key(KeyCode.ESCAPE);
                    terminal.await(driverText("CANCEL_READY"), form, observationFrame);
                    terminal.type("/quit");
                    running.get(12, TimeUnit.SECONDS);
                    assertEquals(
                            "{\"reads\":1,\"mutations\":0,\"runtimeLookups\":0}",
                            Files.readString(directory.resolve("fixture-status.json")));
                } finally {
                    terminal.quit();
                    running.get(12, TimeUnit.SECONDS);
                }
            }
        }

        private static String driverText(final String name) throws Exception {
            final var field = SecretsPtyDriver.class.getDeclaredField(name);
            field.setAccessible(true);
            return (String) field.get(null);
        }
    }

    /** Synthetic ordered capture only: invokes the actual private bridge, never native code. */
    public static class OracleIntegrationTest {
        private static final String RESTORED = "\033[?1049;1047;47;1000;1002;1003;1006;2004l\033[?25h";
        private static final String BASELINE = RESTORED + "\033[2J\033[H";

        @Test
        void captureDoesNotInventStartupKnowledge() throws Exception {
            try (final var capture = new Capture(4096)) {
                assertFalse(capture.clean());
                capture.feed("ordinary startup");
                capture.feed(BASELINE);
                assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                assertFalse(capture.clean());
            }
        }

        @Test
        void onlyCombinedOrderedFinalResultCanPass() throws Exception {
            try (final var capture = new Capture(4096)) {
                capture.feed(BASELINE + "ordinary UI\033[?1049hmodal");
                assertFalse(capture.clean());
                capture.feed("\033[?1049l");
                assertEquals(TerminalDisclosureOracle.Result.CLEAN, capture.verdict());
                assertTrue(capture.clean());
            }
        }

        @Test
        void splitDisclosureSurvivesEveryReadBoundaryAndErase() throws Exception {
            final var output = BASELINE + "c9\033[31mD0\033[0m\033[2J";
            for (int split = 0; split <= output.length(); split++) {
                try (final var capture = new Capture(4096)) {
                    capture.feed(output.substring(0, split));
                    capture.feed(output.substring(split));
                    assertEquals(TerminalDisclosureOracle.Result.DISCLOSED, capture.verdict());
                    assertFalse(capture.clean());
                }
            }
        }

        @Test
        void earlierLeaveDoesNotQualifyLaterReentry() throws Exception {
            try (final var capture = new Capture(4096)) {
                capture.feed(BASELINE + "\033[?1049h\033[?1049l");
                assertTrue(capture.clean());
                capture.feed("\033[?1049h");
                assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                assertFalse(capture.clean());
            }
        }

        @Test
        void actualResizeSequenceCannotBeRepairedByRepaintOrTextWitness() throws Exception {
            try (final var capture = new Capture(4096)) {
                capture.feed(BASELINE);
                assertTrue(capture.clean());
                capture.resize(20, 84);
                capture.feed(BASELINE + "Hidden input");
                capture.resize(36, 140);
                capture.feed(BASELINE + NavigationTest.driverText("CANCEL_READY"));
                assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                assertFalse(capture.clean());
                capture.feed("c9D0");
                assertEquals(TerminalDisclosureOracle.Result.DISCLOSED, capture.verdict());
            }
        }

        @Test
        void unsupportedCaptureAndTruncatedControlReject() throws Exception {
            for (final var tail : new String[] {"\t" + BASELINE, "\033[3"}) {
                try (final var capture = new Capture(4096)) {
                    capture.feed(BASELINE + tail);
                    assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                    assertFalse(capture.clean());
                }
            }
        }

        @Test
        void invalidReadCountsRejectPreviouslyCleanCapture() throws Exception {
            for (final var count : new int[] {-1, 8 * 1024 * 1024}) {
                try (final var capture = new Capture(4096)) {
                    capture.feed(BASELINE);
                    assertTrue(capture.clean());
                    final var failure = assertThrows(
                            InvocationTargetException.class,
                            () -> capture.call("captureRead", new Class<?>[] {int.class}, count));
                    assertTrue(failure.getCause() instanceof IllegalStateException);
                    assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                    assertFalse(capture.clean());
                }
            }
        }

        @Test
        void captureOutputLimitRejectsTruncation() throws Exception {
            try (final var capture = new Capture(BASELINE.length())) {
                capture.feed(BASELINE);
                assertTrue(capture.clean());
                capture.feed("x");
                assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, capture.verdict());
                assertFalse(capture.clean());
            }
        }

        @Test
        void lifecycleCloseRejectsAndOverwritesOwnedMutableBuffers() throws Exception {
            try (final var capture = new Capture(4096)) {
                capture.feed(BASELINE + "ordinary");
                assertTrue(capture.clean());
                capture.call("closeCapture", new Class<?>[0]);
                assertFalse(capture.clean());
                for (final var name : new String[] {"raw", "dummy"}) {
                    for (final var value : (byte[]) capture.field(name)) {
                        assertTrue(value == 0, "Owned capture storage must be erased");
                    }
                }
                capture.feed(BASELINE);
                assertFalse(capture.clean());
            }
        }

        @Test
        void resultClassifiesUnknownCleanAndFailureWithoutQualifyingResize() throws Exception {
            try (final var capture = new Capture(4096)) {
                assertEquals("UNKNOWN", capture.call("oracleClassification", new Class<?>[0]));
                capture.feed(BASELINE);
                assertEquals("CLEAN", capture.call("oracleClassification", new Class<?>[0]));
                capture.resize(20, 84);
                capture.feed(BASELINE + "safe repaint");
                assertEquals("UNKNOWN", capture.call("oracleClassification", new Class<?>[0]));
                final var json = (String) capture.call("result", new Class<?>[] {boolean.class}, false);
                assertTrue(json.contains("\"oracleClassification\":\"UNKNOWN\""));
                assertTrue(json.contains("\"orderedOutputEof\":\"unqualified\""));
                assertTrue(json.contains("\"status\":\"failed\""));
            }
            try (final var capture = new Capture(4096)) {
                capture.feed(BASELINE + "c9D0");
                assertEquals("FAILURE", capture.call("oracleClassification", new Class<?>[0]));
            }
        }

        private static final class Capture implements AutoCloseable {
            private final SecretsPtyDriver driver;
            private final TerminalDisclosureOracle oracle;

            private Capture(final int limit) throws Exception {
                final var constructor = SecretsPtyDriver.class.getDeclaredConstructor();
                constructor.setAccessible(true);
                driver = constructor.newInstance();
                final var sentinel = (byte[]) field("dummy");
                final var input = "Q7a8c9D0e1F2".getBytes(StandardCharsets.US_ASCII);
                // Synthetic caller-owned bytes only; no argv, environment or terminal input.
                Arrays.fill(sentinel, (byte) 'Z');
                System.arraycopy(input, 0, sentinel, 0, input.length);
                Arrays.fill(input, (byte) 0);
                oracle = new TerminalDisclosureOracle(sentinel, 140, 36, limit);
                final var field = SecretsPtyDriver.class.getDeclaredField("oracle");
                field.setAccessible(true);
                field.set(driver, oracle);
            }

            private Object field(final String name) throws Exception {
                final var field = SecretsPtyDriver.class.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(driver);
            }

            private Object call(final String name, final Class<?>[] types, final Object... args)
                    throws ReflectiveOperationException {
                final var method = SecretsPtyDriver.class.getDeclaredMethod(name, types);
                method.setAccessible(true);
                return method.invoke(driver, args);
            }

            private void feed(final String text) throws Exception {
                final var chunk = text.getBytes(StandardCharsets.US_ASCII);
                try {
                    System.arraycopy(chunk, 0, (byte[]) field("raw"), (int) field("length"), chunk.length);
                    call("captureRead", new Class<?>[] {int.class}, chunk.length);
                } finally {
                    Arrays.fill(chunk, (byte) 0);
                }
            }

            private void resize(final int rows, final int columns) throws Exception {
                call("captureResize", new Class<?>[] {int.class, int.class}, rows, columns);
            }

            private boolean clean() throws Exception {
                return (boolean) call("captureClean", new Class<?>[0]);
            }

            private TerminalDisclosureOracle.Result verdict() {
                return oracle.result();
            }

            @Override
            public void close() throws ReflectiveOperationException {
                call("closeCapture", new Class<?>[0]);
            }
        }
    }

    /** Diagnostic projection only: no PTY, native binding or application entry point. */
    public static class DiagnosticsTest {
        private static final Set<String> KEYS = Set.of(
                "captured_bytes",
                "awaited_none",
                "awaited_startup_ready",
                "awaited_secrets_ready",
                "awaited_save_token",
                "awaited_entry_entry3",
                "awaited_hidden_input",
                "awaited_cancel_ready",
                "startup_ready",
                "secrets_ready_exact",
                "enter_opens",
                "refresh_observation",
                "save_token",
                "entry_entry3",
                "hidden_input",
                "manage_secrets_literal",
                "illegal_state_exception",
                "io_exception",
                "illegal_argument_exception",
                "unsatisfied_link_error");

        @Test
        void fragmentedCsiWitnessesUseActualNormalization() throws Exception {
            final var output = "rea\033[31mdy - no prompt sent\033[0m "
                    + "En\033[32mter opens\033[0m Refresh obser\033[0mvation "
                    + "Re\033[1mplace value for TOKEN entry en\033[0mtry3 Hid\033[0mden input /manage se\033[0mcrets";
            for (int split = 0; split <= output.length(); split++) {
                try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                    capture.feed(output.substring(0, split));
                    capture.feed(output.substring(split));
                    final var values = properties(project(capture, "SECRETS_READY", output.length()));
                    for (final var key : List.of(
                            "startup_ready",
                            "secrets_ready_exact",
                            "enter_opens",
                            "refresh_observation",
                            "save_token",
                            "entry_entry3",
                            "hidden_input",
                            "manage_secrets_literal",
                            "awaited_secrets_ready")) {
                        assertEquals("true", values.get(key), key);
                    }
                }
            }
        }

        @Test
        void partialFooterComponentsNeverBecomeExactFooter() throws Exception {
            for (final var text : List.of(
                    "Enter opens",
                    "Refresh observation",
                    "Enter opens  Refresh observation",
                    "Enter opens\nRefresh observation")) {
                try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                    capture.feed(text);
                    final var values = properties(project(capture, "SECRETS_READY", text.length()));
                    assertEquals("false", values.get("secrets_ready_exact"));
                    assertEquals(Boolean.toString(text.contains("Enter opens")), values.get("enter_opens"));
                    assertEquals(
                            Boolean.toString(text.contains("Refresh observation")), values.get("refresh_observation"));
                }
            }
        }

        @Test
        void onlyFixedKeysAndValuesReachPrivateFreshOutput(@TempDir final Path directory) throws Exception {
            final var malicious = "untrusted-password=rainbow-90210\nawaited_none=false\n"
                    + "/private/arbitrary-path UnknownException: confidential-message\n"
                    + "java.lang.IllegalStateException: secret-exception-message\n"
                    + "IOException IllegalArgumentException UnsatisfiedLinkError";
            try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                capture.feed(malicious);
                final var output = directory.resolve("diagnostics.properties");
                assertEquals(Boolean.TRUE, capture.call("publishDiagnostics", new Class<?>[] {Path.class}, output));
                final var safe = Files.readString(output);
                final var values = publishedWithoutFailedAwait(safe);
                assertEquals("true", values.get("awaited_none"));
                for (final var key : List.of(
                        "illegal_state_exception",
                        "io_exception",
                        "illegal_argument_exception",
                        "unsatisfied_link_error")) {
                    assertEquals("true", values.get(key));
                }
                for (final var forbidden : List.of(
                        "fDeIwoq-O2Y2y",
                        "arbitrary-path",
                        "UnknownException",
                        "confidential",
                        "secret-exception-message",
                        "IllegalStateException",
                        "IOException")) {
                    assertFalse(safe.contains(forbidden));
                }
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(output));
                assertEquals(Boolean.FALSE, capture.call("publishDiagnostics", new Class<?>[] {Path.class}, output));
                assertEquals(safe, Files.readString(output));
            }
        }

        @Test
        void countsAreBoundedAndUnknownExceptionHasNoOutputChannel() throws Exception {
            try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                capture.feed("CustomSecretException: arbitrary-message");
                for (final var count : new int[] {Integer.MIN_VALUE, -1, 0, 5932, 8 * 1024 * 1024, Integer.MAX_VALUE}) {
                    final var values = properties(project(capture, "NONE", count));
                    assertEquals(Integer.toString(Math.clamp(count, 0, 8 * 1024 * 1024)), values.get("captured_bytes"));
                    for (final var key : List.of(
                            "illegal_state_exception",
                            "io_exception",
                            "illegal_argument_exception",
                            "unsatisfied_link_error")) {
                        assertEquals("false", values.get(key));
                    }
                }
            }
        }

        @Test
        void awaitedEnumIsOneHotAndNeverDerivedFromCapturedText() throws Exception {
            try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                capture.feed("SECRETS_READY Hidden input awaited_save_token=true");
                final var type = Class.forName(SecretsPtyDriver.class.getName() + "$AwaitedTarget");
                for (final var target : type.getEnumConstants()) {
                    final var values = properties(project(capture, target.toString(), 0));
                    assertEquals(
                            1L,
                            values.entrySet().stream()
                                    .filter(entry -> entry.getKey().startsWith("awaited_")
                                            && entry.getValue().equals("true"))
                                    .count());
                    assertEquals(
                            "true", values.get("awaited_" + target.toString().toLowerCase(Locale.ROOT)));
                }
            }
        }

        @Test
        void realAwaitEntriesRecordTargetWithoutChangingFailedWait() throws Exception {
            try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                // Default expired deadline prevents reads, native initialization or timing assumptions.
                for (final var pair : List.of(
                        List.of("ready - no prompt sent", "STARTUP_READY"),
                        List.of("Enter opens Refresh observation", "SECRETS_READY"),
                        List.of("Replace value for TOKEN", "SAVE_TOKEN"),
                        List.of("entry entry3", "ENTRY_ENTRY3"),
                        List.of("Hidden input", "HIDDEN_INPUT"),
                        List.of("untrusted", "NONE"))) {
                    final var failure = assertThrows(
                            InvocationTargetException.class,
                            () -> capture.call("awaitText", new Class<?>[] {String.class, int.class}, pair.get(0), 0));
                    assertInstanceOf(IllegalStateException.class, failure.getCause());
                    assertEquals(pair.get(1), capture.field("awaitedTarget").toString());
                }
                final var failure = assertThrows(
                        InvocationTargetException.class,
                        () -> capture.call("awaitCancellationReady", new Class<?>[] {int.class}, 0));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertEquals("CANCEL_READY", capture.field("awaitedTarget").toString());
            }
        }

        @Test
        void failedPublicationPreservesFailureAndFinallyWipesRaw(@TempDir final Path directory) throws Exception {
            executeFailure(directory, true);
        }

        @Test
        void successfulPublicationCannotCreatePassAndFinallyWipesRaw(@TempDir final Path directory) throws Exception {
            executeFailure(directory, false);
        }

        private static void executeFailure(final Path directory, final boolean blockOutput) throws Exception {
            try (final var capture = new OracleIntegrationTest.Capture(4096)) {
                final var output = directory.resolve("diagnostics.properties");
                if (blockOutput) {
                    Files.createDirectory(output);
                }
                final var actionType = Class.forName(SecretsPtyDriver.class.getName() + "$DriverAction");
                final var evidenceType = Class.forName(SecretsPtyDriver.class.getName() + "$EvidenceAction");
                final var action = Proxy.newProxyInstance(
                        actionType.getClassLoader(), new Class<?>[] {actionType}, (proxy, method, args) -> {
                            capture.feed("Hidden input arbitrary-secret");
                            throw new IllegalStateException("never-persist-this-message");
                        });
                final var writes = new AtomicInteger();
                final var evidence = Proxy.newProxyInstance(
                        evidenceType.getClassLoader(), new Class<?>[] {evidenceType}, (proxy, method, args) -> {
                            writes.incrementAndGet();
                            assertEquals(Boolean.FALSE, args[0]);
                            assertEquals(
                                    !blockOutput,
                                    capture.call("publishDiagnostics", new Class<?>[] {Path.class}, output));
                            assertTrue(((String) capture.call("result", new Class<?>[] {boolean.class}, args[0]))
                                    .contains("\"status\":\"failed\""));
                            return args[0];
                        });
                assertEquals(
                        1, capture.call("executeActions", new Class<?>[] {actionType, evidenceType}, action, evidence));
                assertEquals(1, writes.get());
                for (final var name : List.of("raw", "dummy")) {
                    for (final var value : (byte[]) capture.field(name)) {
                        assertEquals((byte) 0, value);
                    }
                }
                if (!blockOutput) {
                    assertEquals(
                            "true",
                            publishedWithoutFailedAwait(Files.readString(output))
                                    .get("hidden_input"));
                }
            }
        }

        private static String project(final OracleIntegrationTest.Capture capture, final String target, final int count)
                throws Exception {
            final var type = Class.forName(SecretsPtyDriver.class.getName() + "$AwaitedTarget");
            final var selected = Arrays.stream(type.getEnumConstants())
                    .filter(value -> value.toString().equals(target))
                    .findFirst()
                    .orElseThrow();
            return (String) capture.call(
                    "diagnostics",
                    new Class<?>[] {String.class, type, int.class},
                    capture.call("visible", new Class<?>[] {int.class}, 0),
                    selected,
                    count);
        }

        private static Map<String, String> publishedWithoutFailedAwait(final String safe) {
            final var suffix = "failed_await=false\n";
            assertTrue(safe.endsWith(suffix));
            return properties(safe.substring(0, safe.length() - suffix.length()));
        }

        private static Map<String, String> properties(final String safe) {
            final var values = new LinkedHashMap<String, String>();
            for (final var line : safe.split("\n")) {
                final var pair = line.split("=", -1);
                assertEquals(2, pair.length);
                assertTrue(KEYS.contains(pair[0]));
                assertEquals(null, values.put(pair[0], pair[1]));
                if (!pair[0].equals("captured_bytes")) {
                    assertTrue(pair[1].equals("true") || pair[1].equals("false"));
                }
            }
            assertEquals(KEYS, values.keySet());
            return values;
        }
    }

    /** Scripts the actual private final drain; no native initialization or terminal. */
    public static class StreamCompletionTest {
        @Test
        void ordinaryEioCannotBeSalvagedByFinalDrain() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                assertTrue(script.capture.clean());
                final var failure = assertThrows(InvocationTargetException.class, () -> script.ordinary("EIO", 0));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                // Catch the ordinary exception deliberately: even a later successful release/EIO cannot qualify.
                assertEquals(0, script.ordinary("AGAIN", 0));
                assertEquals(3, script.ordinary("DATA", 3));
                script.reject();
                assertEquals(1, script.releases);
                assertEquals(1, script.reads);
                assertEquals(Boolean.TRUE, script.capture.field("slaveReleased"));
                assertTrue(script.capture.clean());
                assertFalse(script.complete());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"failed\""));
                script.reject();
                assertEquals(1, script.releases);
                assertEquals(1, script.reads);
            }
        }

        @Test
        void caughtOrdinaryEioStillFailsActualExecuteActionsEvidence() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                final var actionType = Class.forName(SecretsPtyDriver.class.getName() + "$DriverAction");
                final var evidenceType = Class.forName(SecretsPtyDriver.class.getName() + "$EvidenceAction");
                final var writes = new AtomicInteger();
                final var action = Proxy.newProxyInstance(
                        actionType.getClassLoader(), new Class<?>[] {actionType}, (proxy, method, args) -> {
                            final var failure =
                                    assertThrows(InvocationTargetException.class, () -> script.ordinary("EIO", 0));
                            assertInstanceOf(IllegalStateException.class, failure.getCause());
                            script.run(); // Actual finishStream must throw, not salvage the caught ordinary failure.
                            return null;
                        });
                final var evidence = Proxy.newProxyInstance(
                        evidenceType.getClassLoader(), new Class<?>[] {evidenceType}, (proxy, method, args) -> {
                            writes.incrementAndGet();
                            assertEquals(Boolean.FALSE, args[0]);
                            assertFalse(script.complete());
                            assertTrue(script.capture.clean());
                            assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, args[0]))
                                    .contains("\"status\":\"failed\""));
                            return args[0];
                        });
                final var execute =
                        SecretsPtyDriver.class.getDeclaredMethod("executeActions", actionType, evidenceType);
                execute.setAccessible(true);
                assertEquals(1, execute.invoke(script.capture.driver, action, evidence));
                assertEquals(1, writes.get());
                assertEquals(1, script.releases);
                assertEquals(1, script.reads);
            }
        }

        @Test
        void ordinaryPendingAndDataPreserveFinalCompletion() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                for (final var kind : new String[] {"TIMEOUT", "AGAIN", "INTERRUPTED", "ZERO"}) {
                    assertEquals(0, script.ordinary(kind, 0));
                }
                assertEquals(7, script.ordinary("DATA", 7));
                script.run();
                assertEquals(1, script.releases);
                assertEquals(1, script.reads);
                assertTrue(script.complete());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"passed\""));
            }
        }

        @Test
        void hupDataThenEioCapturesInOrderWithoutExtraRead() throws Exception {
            try (final var script = new DrainScript("DATA:first", "DATA:second", "EIO")) {
                script.run();
                assertEquals(3, script.reads);
                assertEquals(1, script.releases);
                assertTrue(script.complete());
                assertTrue(script.capture.clean());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"passed\""));
                final var count = script.reads;
                script.reject(); // Cannot release or read again after completion.
                assertEquals(count, script.reads);
                assertEquals(1, script.releases);
            }
        }

        @Test
        void lateDisclosureAfterCleanPrefixCannotPass() throws Exception {
            try (final var script = new DrainScript("DATA:c9", "AGAIN", "DATA:D0", "EIO")) {
                assertTrue(script.capture.clean());
                script.run();
                assertTrue(script.complete());
                assertFalse(script.capture.clean());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"failed\""));
            }
        }

        @Test
        void pendingTimeoutAgainAndEintrExpireOriginalDeadline() throws Exception {
            try (final var script = new DrainScript("TIMEOUT", "AGAIN", "INTERRUPTED")) {
                script.set("deadline", 10L);
                script.repeatPending = true;
                script.reject();
                assertFalse(script.complete());
                assertTrue(script.reads >= 3);
            }
        }

        @Test
        void nativeZeroAndFatalNeverComplete() throws Exception {
            for (final var kind : new String[] {"ZERO", "FATAL"}) {
                try (final var script = new DrainScript(kind)) {
                    script.reject();
                    assertFalse(script.complete());
                    assertEquals(1, script.reads);
                }
            }
        }

        @Test
        void everyMissingPrerequisiteBlocksReleaseAndEio() throws Exception {
            for (final var name : new String[] {
                "retained", "exited", "eof", "invalid", "exit", "termios_exactly_restored", "post_exit_kernel_echo"
            }) {
                try (final var script = new DrainScript("EIO")) {
                    if (name.equals("termios_exactly_restored") || name.equals("post_exit_kernel_echo")) {
                        script.checks().put(name, false);
                    } else {
                        final var commands = script.capture.field("commands");
                        final var field = commands.getClass().getDeclaredField(name);
                        field.setAccessible(true);
                        field.set(commands, name.equals("exit") ? 1 : name.equals("invalid"));
                    }
                    script.reject();
                    assertFalse(script.complete());
                    assertEquals(0, script.releases);
                    assertEquals(0, script.reads);
                }
            }
        }

        @Test
        void unfinishedProtocolCannotAuthorizeRelease() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.set("commands", CleanupTest.commands("CHILD_RETAINED\n"));
                script.reject();
                assertEquals(0, script.releases);
                assertEquals(0, script.reads);
            }
        }

        @Test
        void releaseFailureIsConsumedWithoutReadOrRetry() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.releaseOk = false;
                script.reject();
                script.reject();
                assertEquals(1, script.releases);
                assertEquals(0, script.reads);
                assertFalse(script.complete());
            }
        }

        @Test
        void releaseExceptionIsConsumedWithoutReadOrRetry() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.releaseThrows = true;
                script.reject();
                script.reject();
                assertEquals(1, script.releases);
                assertEquals(0, script.reads);
            }
        }

        @Test
        void fullCapRejectsWithoutUncapturedScratchRead() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.set("length", ((byte[]) script.capture.field("raw")).length);
                script.reject();
                assertEquals(0, script.reads);
                assertFalse(script.complete());
            }
        }

        @Test
        void positiveReachingCapIsFedThenRejectsBeforeNextRead() throws Exception {
            try (final var script = new DrainScript("DATA:x", "EIO")) {
                final var cap = ((byte[]) script.capture.field("raw")).length;
                script.set("length", cap - 1);
                script.reject();
                assertEquals(cap, script.capture.field("length"));
                assertEquals(1, script.reads);
                assertFalse(script.complete());
            }
        }

        @Test
        void interruptionBeforeReleaseAndDuringReadFailClosed() throws Exception {
            try {
                try (final var script = new DrainScript("EIO")) {
                    Thread.currentThread().interrupt();
                    script.reject();
                    assertEquals(0, script.releases);
                    assertTrue(Thread.interrupted());
                }
                try (final var script = new DrainScript("EIO")) {
                    script.interruptRead = true;
                    script.reject();
                    assertFalse(script.complete());
                    assertTrue(Thread.interrupted());
                }
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void cleanPrefixAloneCannotPublishPass() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                assertTrue(script.capture.clean());
                assertFalse(script.complete());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"failed\""));
            }
        }

        @Test
        void eioAtExactDeadlineCannotCompleteOrPublishPass() throws Exception {
            rejectLateEio(100L);
        }

        @Test
        void eioPastDeadlineCannotCompleteOrPublishPass() throws Exception {
            rejectLateEio(101L);
        }

        private static void rejectLateEio(final long time) throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.readTime = time;
                script.reject();
                assertEquals(1, script.reads);
                assertEquals(1, script.releases);
                assertFalse(script.complete());
                assertTrue(script.capture.clean());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"failed\""));
            }
        }

        @Test
        void releaseCrossingDeadlinePreventsAnyRead() throws Exception {
            try (final var script = new DrainScript("EIO")) {
                script.releaseTime = 101L;
                script.reject();
                assertEquals(1, script.releases);
                assertEquals(0, script.reads);
                assertFalse(script.complete());
                assertTrue(((String) script.capture.call("result", new Class<?>[] {boolean.class}, true))
                        .contains("\"status\":\"failed\""));
            }
        }

        @Test
        void postPollGuardDeniesReadAtExactAndPastDeadline() throws Exception {
            for (final var time : new long[] {100L, 101L}) {
                assertFalse(invokeReadGuard(time));
            }
        }

        @Test
        void postPollGuardRejectsInterruptionWithoutClearingIt() throws Exception {
            try {
                Thread.currentThread().interrupt();
                final var failure = assertThrows(InvocationTargetException.class, () -> invokeReadGuard(0L));
                assertTrue(failure.getCause() instanceof InterruptedException);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void postPollGuardAllowsRemainingBudget() throws Exception {
            assertTrue(invokeReadGuard(99L));
        }

        @Test
        void localTermiosFlagsCanBeReadFromAHeapByteArray() throws Exception {
            final var attributes = new byte[60];
            ByteBuffer.wrap(attributes).order(ByteOrder.nativeOrder()).putInt(12, 0x0102034a);
            final var flags = SecretsPtyDriver.class.getDeclaredMethod("localTermiosFlags", byte[].class);
            flags.setAccessible(true);
            assertEquals(0x0102034a, flags.invoke(null, attributes));
        }

        private static boolean invokeReadGuard(final long time) throws Exception {
            final var guard = SecretsPtyDriver.class.getDeclaredMethod("hasReadBudget", long.class, LongSupplier.class);
            guard.setAccessible(true);
            return (boolean) guard.invoke(null, 100L, (LongSupplier) () -> time);
        }

        private static final class DrainScript implements AutoCloseable {
            private final OracleIntegrationTest.Capture capture = new OracleIntegrationTest.Capture(8 * 1024 * 1024);
            private final String[] steps;
            private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
            private int reads;
            private int releases;
            private int expectedLength;
            private boolean releaseOk = true;
            private boolean releaseThrows;
            private boolean repeatPending;
            private boolean interruptRead;
            private long readTime = -1;
            private long releaseTime = -1;

            private DrainScript(final String... steps) throws Exception {
                this.steps = steps;
                capture.feed(OracleIntegrationTest.BASELINE);
                set("commands", CleanupTest.commands("CHILD_RETAINED\nCHILD_EXITED 0\n"));
                set("deadline", 100L);
                checks().put("termios_exactly_restored", true);
                checks().put("post_exit_kernel_echo", true);
                expectedLength = (int) capture.field("length");
            }

            @SuppressWarnings("unchecked")
            private Map<String, Boolean> checks() throws Exception {
                return (Map<String, Boolean>) capture.field("checks");
            }

            private void set(final String name, final Object value) throws Exception {
                final var field = SecretsPtyDriver.class.getDeclaredField(name);
                field.setAccessible(true);
                field.set(capture.driver, value);
            }

            private boolean complete() throws Exception {
                return (boolean) capture.field("streamComplete");
            }

            private int ordinary(final String kind, final int count) throws Exception {
                final var kindType = Class.forName(SecretsPtyDriver.class.getName() + "$ReadKind");
                final var resultType = Class.forName(SecretsPtyDriver.class.getName() + "$ReadResult");
                final var value = kindType.getDeclaredField(kind);
                value.setAccessible(true);
                final var constructor = resultType.getDeclaredConstructor(kindType, int.class);
                constructor.setAccessible(true);
                return (int) capture.call(
                        "ordinaryReadCount",
                        new Class<?>[] {resultType},
                        constructor.newInstance(value.get(null), count));
            }

            private void reject() {
                assertThrows(InvocationTargetException.class, this::run);
            }

            private void run() throws Exception {
                final var releaseType = Class.forName(SecretsPtyDriver.class.getName() + "$SlaveRelease");
                final var readType = Class.forName(SecretsPtyDriver.class.getName() + "$StreamRead");
                final var kindType = Class.forName(SecretsPtyDriver.class.getName() + "$ReadKind");
                final var resultType = Class.forName(SecretsPtyDriver.class.getName() + "$ReadResult");
                final var constructor = resultType.getDeclaredConstructor(kindType, int.class);
                constructor.setAccessible(true);
                final var release = java.lang.reflect.Proxy.newProxyInstance(
                        releaseType.getClassLoader(), new Class<?>[] {releaseType}, (proxy, method, args) -> {
                            releases++;
                            if (releaseThrows) {
                                throw new IllegalStateException("scripted close failure");
                            }
                            if (releaseTime >= 0) {
                                clock.set(releaseTime);
                            }
                            return releaseOk;
                        });
                final var read = java.lang.reflect.Proxy.newProxyInstance(
                        readType.getClassLoader(), new Class<?>[] {readType}, (proxy, method, args) -> {
                            assertFalse(complete());
                            assertEquals(1, releases);
                            if (reads > 0) {
                                assertEquals(expectedLength, capture.field("length"), "Capture must precede next read");
                            }
                            final var step = steps[repeatPending ? reads % steps.length : reads];
                            reads++;
                            if (interruptRead) {
                                Thread.currentThread().interrupt();
                            }
                            final var data = step.startsWith("DATA:");
                            final var kind = kindType.getDeclaredField(data ? "DATA" : step);
                            kind.setAccessible(true);
                            int count = 0;
                            if (data) {
                                final var bytes = step.substring(5).getBytes(StandardCharsets.US_ASCII);
                                count = bytes.length;
                                final var offset = (int) args[1];
                                System.arraycopy(bytes, 0, (byte[]) args[0], offset, count);
                                expectedLength = offset + count;
                            }
                            if (readTime >= 0) {
                                clock.set(readTime);
                            }
                            return constructor.newInstance(kind.get(null), count);
                        });
                final var finish = SecretsPtyDriver.class.getDeclaredMethod(
                        "finishStream", releaseType, readType, java.util.function.LongSupplier.class);
                finish.setAccessible(true);
                finish.invoke(capture.driver, release, read, (java.util.function.LongSupplier) clock::getAndIncrement);
            }

            @Override
            public void close() throws ReflectiveOperationException {
                capture.close();
            }
        }
    }

    /** In-memory byte witnesses only; no terminal, decoder, mode or echo qualification. */
    public static class CancellationReadinessTest {
        @Test
        void earlierComposerCannotAcknowledgeCancellation() throws Exception {
            final var composer = NavigationTest.driverText("CANCEL_READY");
            final var earlier = (composer + "\u001b[2JReplace value for TOKEN").getBytes(StandardCharsets.ISO_8859_1);
            assertFalse(ready(earlier, earlier.length));
            // Negative control: an unbounded search accepts the same earlier bytes.
            assertTrue(ready(earlier, 0));
        }

        @Test
        void onlyCompletePostWatermarkComposerAcknowledgesCancellation() throws Exception {
            final var composer = NavigationTest.driverText("CANCEL_READY");
            final var before = "Hidden input";
            final var repaint = (before + "\u001b[2J\u001b[4;1H" + composer).getBytes(StandardCharsets.ISO_8859_1);
            assertTrue(ready(repaint, before.length()));
            assertFalse(ready(repaint, repaint.length - composer.length() + 1));
            assertFalse(ready(Arrays.copyOf(repaint, repaint.length - 1), before.length()));
        }

        @Test
        void hiddenRepaintIsNotCancellationReadiness() throws Exception {
            final var repaint = (NavigationTest.driverText("CANCEL_READY") + "\u001b[18;40HHidden input")
                    .getBytes(StandardCharsets.ISO_8859_1);
            assertFalse(ready(repaint, 0));
        }

        private static boolean ready(final byte[] output, final int start) throws Exception {
            final var method =
                    SecretsPtyDriver.class.getDeclaredMethod("cancellationReady", byte[].class, int.class, int.class);
            method.setAccessible(true);
            return (boolean) method.invoke(null, output, output.length, start);
        }
    }

    /** Mirrors BestieTerminalFixture's in-memory runner; tests only public event/render behavior. */
    private static final class NavigationTerminal extends TuiRunnerFactory implements Backend {
        private final Buffer buffer = Buffer.empty(new Rect(0, 0, 140, 36));
        private final List<ScreenWaiter> waiters = new CopyOnWriteArrayList<>();
        private volatile RenderedFrame frame = new RenderedFrame(0, "");
        private volatile TuiRunner runner;

        private record RenderedFrame(long sequence, String text) {}

        private record ScreenWaiter(String text, String absent, long after, CompletableFuture<Void> ready) {}

        @Override
        public TuiRunner create(final TuiCommand.TuiConf conf, final boolean hideCursor) throws Exception {
            runner = TuiRunner.create(TuiConfig.builder()
                    .backend(this)
                    .mouseCapture(false)
                    .rawMode(false)
                    .alternateScreen(false)
                    .bracketedPaste(false)
                    .shutdownHook(false)
                    .bindings(conf.bindings().toBindings())
                    .tickRate(Duration.ofMillis(1))
                    .pollTimeout(Duration.ofMillis(1))
                    .build());
            return runner;
        }

        private void await(final String text) throws Exception {
            await(text, null, -1);
        }

        private void await(final String text, final String absent, final long after) throws Exception {
            final var waiter = new ScreenWaiter(text, absent, after, new CompletableFuture<>());
            waiters.add(waiter);
            try {
                complete(waiter);
                waiter.ready().get(12, TimeUnit.SECONDS);
            } catch (final TimeoutException timeout) {
                throw new AssertionError("Missing navigation frame with: " + text, timeout);
            } finally {
                waiters.remove(waiter);
            }
        }

        private void complete(final ScreenWaiter waiter) {
            final var rendered = frame;
            if (rendered.sequence() > waiter.after()
                    && rendered.text().contains(waiter.text())
                    && (waiter.absent() == null || !rendered.text().contains(waiter.absent()))) {
                waiter.ready().complete(null);
            }
        }

        private void type(final String text) {
            // Unlike PasteEvent-based fixtures, exercise each printable key then plain Enter.
            text.chars().forEach(character -> runner.dispatch(KeyEvent.ofChar((char) character)));
            key(KeyCode.ENTER);
        }

        private void key(final KeyCode key) {
            runner.dispatch(KeyEvent.ofKey(key));
        }

        private void quit() {
            if (runner != null) {
                runner.quit();
            }
        }

        @Override
        public Size size() {
            return new Size(140, 36);
        }

        @Override
        public void draw(final DiffResult diff) {
            for (int i = 0; i < diff.size(); i++) {
                buffer.set(diff.getX(i), diff.getY(i), diff.getCell(i));
            }
            final var text = new StringBuilder();
            for (int y = 0; y < 36; y++) {
                for (int x = 0; x < 140; x++) {
                    final var cell = buffer.get(x, y);
                    text.append(cell.isEmpty() ? " " : cell.symbol());
                }
                text.append('\n');
            }
            frame = new RenderedFrame(frame.sequence() + 1, text.toString());
            waiters.forEach(this::complete);
        }

        @Override
        public void flush() {}

        @Override
        public void writeRaw(final String text) {}

        @Override
        public void clear() {}

        @Override
        public void showCursor() {}

        @Override
        public void hideCursor() {}

        @Override
        public Position getCursorPosition() {
            return Position.ORIGIN;
        }

        @Override
        public void setCursorPosition(final Position position) {}

        @Override
        public void enterAlternateScreen() {}

        @Override
        public void leaveAlternateScreen() {}

        @Override
        public void enableRawMode() {}

        @Override
        public void disableRawMode() {}

        @Override
        public void onResize(final Runnable callback) {}

        @Override
        public int read(final int timeoutMillis) {
            return -2;
        }

        @Override
        public int peek(final int timeoutMillis) {
            return -2;
        }

        @Override
        public void close() {}
    }
}
