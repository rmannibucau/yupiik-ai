package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deterministic memory-only PRIVATE successor controls; never invoke main or LinuxPty. */
public final class SecretsPtyFailedAwaitDiagnosticsTest {
    private static final String FOOTER = "Enter opens Refresh observation";
    private static final String BASELINE = "\033[?1049;1047;47;1000;1002;1003;1006;2004l\033[?25h\033[2J\033[H";
    private static final Set<String> FROZEN_KEYS = Set.of(
            "failed_await",
            "failed_await_target",
            "failed_await_watermark",
            "failed_await_captured_bytes",
            "failed_await_received_bytes",
            "failed_await_watermark_valid",
            "failed_await_literal_present",
            "failed_await_ready",
            "failed_await_oracle");

    @Test
    public void missingLiteralIsIndependentOfCleanOracle() throws Exception {
        try (final var f = new Fixture()) {
            f.feed(BASELINE);
            final var start = f.length();
            f.feed("ordinary UI");
            f.fail(FOOTER, start);
            final var p = f.snapshot();
            assertEquals("CLEAN", p.getProperty("failed_await_oracle"));
            assertEquals("false", p.getProperty("failed_await_literal_present"));
            assertEquals("false", p.getProperty("failed_await_ready"));
            assertEquals("SECRETS_READY", p.getProperty("failed_await_target"));
            assertEquals(Integer.toString(start), p.getProperty("failed_await_watermark"));
            assertEquals("11", p.getProperty("failed_await_received_bytes"));
            assertEquals(Integer.toString(start + 11), p.getProperty("failed_await_captured_bytes"));
            assertEquals(TerminalDisclosureOracle.Result.CLEAN, f.oracle.result());
        }
    }

    @Test
    public void literalPresenceDoesNotRepairUnknown() throws Exception {
        try (final var f = new Fixture()) {
            f.feed(BASELINE + "\t" + FOOTER);
            f.fail(FOOTER, 0);
            assertEquals("true", f.snapshot().getProperty("failed_await_literal_present"));
            assertEquals("UNKNOWN", f.snapshot().getProperty("failed_await_oracle"));
            assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, f.oracle.result());
        }
    }

    @Test
    public void oldFooterAndSplitWatermarkAreNotFresh() throws Exception {
        for (final var prefix : new String[] {FOOTER, "Enter opens "}) {
            try (final var f = new Fixture()) {
                f.feed(BASELINE + prefix);
                final var start = f.length();
                f.feed("Refresh observation");
                f.fail(FOOTER, start);
                assertEquals("false", f.snapshot().getProperty("failed_await_literal_present"));
                assertEquals("19", f.snapshot().getProperty("failed_await_received_bytes"));
            }
        }
    }

    @Test
    public void firstFailureRemainsFrozenAcrossLaterCaptureCloseAndAwait(@TempDir final Path directory)
            throws Exception {
        try (final var f = new Fixture()) {
            f.feed(BASELINE);
            f.fail(FOOTER, f.length());
            final var original = f.snapshot();
            f.feed("\t" + FOOTER);
            f.fail("Replace value for TOKEN", 0);
            f.call("closeCapture", new Class<?>[0]);
            assertEquals(original, f.snapshot());
            final var output = directory.resolve("frozen.properties");
            assertEquals(true, f.call("publishDiagnostics", new Class<?>[] {Path.class}, output));
            final var published = new Properties();
            try (final var reader = Files.newBufferedReader(output)) {
                published.load(reader);
            }
            for (final var key : FROZEN_KEYS) {
                assertEquals(original.getProperty(key), published.getProperty(key));
            }
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(output));
            assertEquals(false, f.call("publishDiagnostics", new Class<?>[] {Path.class}, output));
        }
    }

    @Test
    public void cancellationLiteralIsNotCancellationReadiness() throws Exception {
        try (final var f = new Fixture()) {
            f.feed(BASELINE + "Hidden input type a prompt, Enter to send");
            f.failedCall("awaitCancellationReady", new Class<?>[] {int.class}, 0);
            assertEquals("CANCEL_READY", f.snapshot().getProperty("failed_await_target"));
            assertEquals("true", f.snapshot().getProperty("failed_await_literal_present"));
            assertEquals("false", f.snapshot().getProperty("failed_await_ready"));
        }
    }

    @Test
    public void arbitraryTargetAndTextCannotEscapeFixedSchema() throws Exception {
        try (final var f = new Fixture()) {
            f.feed("private-argument\nfailed_await_oracle=CLEAN\n/private/path\033]0;title\007");
            f.fail("private-target", 0);
            final var p = f.snapshot();
            assertEquals(FROZEN_KEYS, p.stringPropertyNames());
            assertEquals("NONE", p.getProperty("failed_await_target"));
            for (final var key : Set.of(
                    "failed_await",
                    "failed_await_watermark_valid",
                    "failed_await_literal_present",
                    "failed_await_ready")) {
                assertTrue(Set.of("true", "false").contains(p.getProperty(key)));
            }
            for (final var key :
                    Set.of("failed_await_watermark", "failed_await_captured_bytes", "failed_await_received_bytes")) {
                final var count = Integer.parseInt(p.getProperty(key));
                assertTrue(count >= 0 && count <= 8 * 1024 * 1024);
            }
            assertEquals("UNKNOWN", p.getProperty("failed_await_oracle"));
            assertFalse(p.toString().contains("private"));
        }
    }

    @Test
    public void invalidWatermarksAreExplicitAndBounded() throws Exception {
        for (final var start : new int[] {Integer.MIN_VALUE, -1, 1, Integer.MAX_VALUE}) {
            try (final var f = new Fixture()) {
                f.fail(FOOTER, start);
                assertEquals("false", f.snapshot().getProperty("failed_await_watermark_valid"));
                assertEquals("0", f.snapshot().getProperty("failed_await_received_bytes"));
                assertEquals(
                        Integer.toString(Math.clamp(start, 0, 8 * 1024 * 1024)),
                        f.snapshot().getProperty("failed_await_watermark"));
            }
        }
    }

    @Test
    public void absentOracleAndDisclosureRemainDistinct() throws Exception {
        try (final var f = new Fixture()) {
            f.set("oracle", null);
            f.fail(FOOTER, 0);
            assertEquals("UNAVAILABLE", f.snapshot().getProperty("failed_await_oracle"));
        }
        try (final var f = new Fixture()) {
            f.feed(BASELINE + "Q7a8");
            f.fail(FOOTER, 0);
            assertEquals("DISCLOSED", f.snapshot().getProperty("failed_await_oracle"));
            assertEquals(TerminalDisclosureOracle.Result.DISCLOSED, f.oracle.result());
        }
    }

    @Test
    public void everyAwaitTargetUsesFixedEnumAndExpiredFailure() throws Exception {
        for (final var pair : Map.of(
                        "ready - no prompt sent",
                        "STARTUP_READY",
                        FOOTER,
                        "SECRETS_READY",
                        "Replace value for TOKEN",
                        "SAVE_TOKEN",
                        "entry entry3",
                        "ENTRY_ENTRY3",
                        "Hidden input",
                        "HIDDEN_INPUT")
                .entrySet()) {
            try (final var f = new Fixture()) {
                f.fail(pair.getKey(), 0);
                assertEquals(pair.getValue(), f.snapshot().getProperty("failed_await_target"));
            }
        }
    }

    @Test
    public void successfulLiteralAwaitDoesNotFreezeOrConsultOracle() throws Exception {
        try (final var f = new Fixture()) {
            f.feed(BASELINE + "\t" + FOOTER);
            f.set("deadline", Long.MAX_VALUE);
            f.call("awaitText", new Class<?>[] {String.class, int.class}, FOOTER, 0);
            assertNull(f.field("failedAwait"));
            assertEquals(TerminalDisclosureOracle.Result.UNKNOWN, f.oracle.result());
        }
    }

    @Test
    public void observationFailureRetainsNoPartialSnapshotAndDoesNotReplaceAwaitFailure() throws Exception {
        for (final var method : new String[] {"awaitText", "awaitCancellationReady"}) {
            try (final var f = new Fixture()) {
                f.feed(BASELINE);
                assertEquals(TerminalDisclosureOracle.Result.CLEAN, f.oracle.result());
                // Test-only corruption of this fixture's final instance reference, restored below.
                // CLEAN result() reaches finalModesRestored(), where null modes deterministically fails.
                final var modesField = TerminalDisclosureOracle.class.getDeclaredField("modes");
                modesField.setAccessible(true);
                final var modes = modesField.get(f.oracle);
                final var types = "awaitText".equals(method)
                        ? new Class<?>[] {String.class, int.class}
                        : new Class<?>[] {int.class};
                final var args = "awaitText".equals(method) ? new Object[] {FOOTER, 0} : new Object[] {0};
                try {
                    modesField.set(f.oracle, null);
                    final var observationFailure = assertThrows(NullPointerException.class, f.oracle::result);
                    assertEquals("finalModesRestored", observationFailure.getStackTrace()[0].getMethodName());
                    final var wrapper =
                            assertThrows(InvocationTargetException.class, () -> f.call(method, types, args));
                    final var propagated = assertInstanceOf(IllegalStateException.class, wrapper.getCause());
                    assertEquals("PTY seam check failed", propagated.getMessage());
                    assertEquals(SecretsPtyDriver.class.getName(), propagated.getStackTrace()[0].getClassName());
                    assertEquals("require", propagated.getStackTrace()[0].getMethodName());
                    assertEquals(method, propagated.getStackTrace()[1].getMethodName());
                    // Origin is observable here, but is NOT an independent exception-identity assertion.
                    assertNull(f.field("failedAwait"));
                } finally {
                    modesField.set(f.oracle, modes);
                }
                assertSame(modes, modesField.get(f.oracle));
                assertEquals(TerminalDisclosureOracle.Result.CLEAN, f.oracle.result());
                assertNull(f.field("failedAwait"));
                // A failed observation did not poison later normal freezing on the same fixture.
                f.failedCall(method, types, args);
                assertEquals("CLEAN", f.snapshot().getProperty("failed_await_oracle"));
                assertEquals(
                        "awaitText".equals(method) ? "SECRETS_READY" : "CANCEL_READY",
                        f.snapshot().getProperty("failed_await_target"));
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Object driver;
        private final TerminalDisclosureOracle oracle = new TerminalDisclosureOracle(
                "Q7a8c9D0e1F2".getBytes(StandardCharsets.US_ASCII), 140, 36, 8 * 1024 * 1024);

        private Fixture() throws Exception {
            final var constructor = SecretsPtyDriver.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            driver = constructor.newInstance();
            set("oracle", oracle);
            // Fixed expired deadline: no polling, reads, sleeps, commands or LinuxPty initialization.
            set("deadline", Long.MIN_VALUE);
        }

        private Object field(final String name) throws Exception {
            final var field = SecretsPtyDriver.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(driver);
        }

        private void set(final String name, final Object value) throws Exception {
            final var field = SecretsPtyDriver.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(driver, value);
        }

        private Object call(final String name, final Class<?>[] types, final Object... args)
                throws ReflectiveOperationException {
            final var method = SecretsPtyDriver.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(driver, args);
        }

        private int length() throws Exception {
            return (int) field("length");
        }

        private void feed(final String text) throws Exception {
            final var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
            System.arraycopy(bytes, 0, (byte[]) field("raw"), length(), bytes.length);
            call("captureRead", new Class<?>[] {int.class}, bytes.length);
        }

        private void fail(final String text, final int start) {
            failedCall("awaitText", new Class<?>[] {String.class, int.class}, text, start);
        }

        private void failedCall(final String name, final Class<?>[] types, final Object... args) {
            final var failure = assertThrows(InvocationTargetException.class, () -> call(name, types, args));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals("PTY seam check failed", failure.getCause().getMessage());
        }

        private Properties snapshot() throws Exception {
            final var frozen = field("failedAwait");
            assertNotNull(frozen);
            final var method = frozen.getClass().getDeclaredMethod("properties");
            method.setAccessible(true);
            final var result = new Properties();
            try (final var reader = new java.io.StringReader((String) method.invoke(frozen))) {
                result.load(reader);
            }
            return result;
        }

        @Override
        public void close() throws ReflectiveOperationException {
            call("closeCapture", new Class<?>[0]);
            oracle.close();
        }
    }
}
