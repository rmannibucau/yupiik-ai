/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.shell.links.LocalFileLink;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SystemFileOpenerTest {
    @TempDir
    Path workdir;

    @ParameterizedTest
    @CsvSource({"Linux,xdg-open", "Mac OS X,open", "Darwin,open", "Windows 11,explorer.exe"})
    void launchesOneAbsoluteArgumentWithoutShell(final String os, final String launcher) throws Exception {
        final var path = Files.createFile(workdir.resolve("-a file & $(not-a-command).txt"));
        final var checks = new ArrayList<String>();
        final var process = new FakeProcess();
        final var opener = new SystemFileOpener(os, builder -> {
            assertEquals(List.of(launcher, path.toString()), builder.command());
            assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectOutput());
            assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectError());
            assertEquals(List.of("checkActive", "requireRead:" + path, "checkActive"), checks);
            return process;
        });
        opener.open(new LocalFileLink(path.getFileName().toString(), 3, 5), workdir, sandbox(checks, false, false));
        assertTrue(process.stdinClosed);
        assertTrue(process.stdoutClosed);
        assertTrue(process.stderrClosed);
        assertFalse(process.killed);
        assertEquals(1, process.waits);
    }

    @Test
    void readDenialPrecedesEvenMissingFileProbeOrLaunch() {
        final var checks = new ArrayList<String>();
        final var opener = new SystemFileOpener("Linux", builder -> fail("must not launch"));
        final var missing = workdir.resolve("missing.txt");
        assertThrows(
                SecurityException.class,
                () -> opener.open(new LocalFileLink("missing.txt", null, null), workdir, sandbox(checks, true, false)));
        assertEquals(List.of("checkActive", "requireRead:" + missing), checks);
    }

    @Test
    void revokedSessionDoesNotEvenRequestRead() {
        final var checks = new ArrayList<String>();
        final var opener = new SystemFileOpener("Linux", builder -> fail("must not launch"));
        assertThrows(
                SecurityException.class,
                () -> opener.open(new LocalFileLink("missing.txt", null, null), workdir, sandbox(checks, false, true)));
        assertEquals(List.of("checkActive"), checks);
    }

    @Test
    void missingAndDirectoryTargetsFailWithoutLaunch() {
        final var opener = new SystemFileOpener("Linux", builder -> fail("must not launch"));
        for (final var target : List.of("missing.txt", ".")) {
            assertThrows(
                    IOException.class,
                    () -> opener.open(
                            new LocalFileLink(target, null, null), workdir, sandbox(new ArrayList<>(), false, false)));
        }
    }

    @Test
    void nonzeroExitIsReportedAndStreamsClosed() throws Exception {
        final var process = new FakeProcess();
        process.exit = 7;
        final var failure = assertThrows(IOException.class, () -> open(process));
        assertTrue(failure.getMessage().contains("7"));
        assertTrue(process.stdinClosed && process.stdoutClosed && process.stderrClosed);
    }

    @Test
    void longRunningDesktopApplicationSurvivesBoundedWait() throws Exception {
        final var process = new FakeProcess();
        process.timeout = true;
        open(process);
        assertFalse(process.killed);
        assertTrue(process.isAlive());
        assertEquals(1, process.waits);
        assertTrue(process.stdinClosed && process.stdoutClosed && process.stderrClosed);
    }

    @Test
    void interruptionDoesNotKillTheUsersDesktopApplication() throws Exception {
        final var process = new FakeProcess();
        process.interrupt = true;
        assertThrows(InterruptedException.class, () -> open(process));
        assertFalse(process.killed);
        assertTrue(process.isAlive());
        assertEquals(1, process.waits);
        assertTrue(process.stdinClosed && process.stdoutClosed && process.stderrClosed);
    }

    @Test
    void startupFailureIsNotSwallowed() throws Exception {
        Files.createFile(workdir.resolve("target.txt"));
        final var opener = new SystemFileOpener("Linux", builder -> {
            throw new IOException("no desktop");
        });
        final var failure = assertThrows(
                IOException.class,
                () -> opener.open(
                        new LocalFileLink("target.txt", null, null),
                        workdir,
                        sandbox(new ArrayList<>(), false, false)));
        assertEquals("no desktop", failure.getMessage());
    }

    private void open(final FakeProcess process) throws Exception {
        Files.createFile(workdir.resolve("target.txt"));
        new SystemFileOpener("Linux", builder -> process)
                .open(new LocalFileLink("target.txt", null, null), workdir, sandbox(new ArrayList<>(), false, false));
    }

    private Sandbox sandbox(final List<String> checks, final boolean denyRead, final boolean revoked) {
        return (Sandbox) Proxy.newProxyInstance(
                Sandbox.class.getClassLoader(), new Class<?>[] {Sandbox.class}, (proxy, method, args) -> {
                    if (method.getName().equals("checkActive")) {
                        checks.add("checkActive");
                        if (revoked) {
                            throw new SecurityException("revoked");
                        }
                    } else if (method.getName().equals("requireRead")) {
                        checks.add("requireRead:" + args[0]);
                        if (denyRead) {
                            throw new SecurityException("denied");
                        }
                    } else {
                        fail("Unexpected sandbox call: " + method.getName());
                    }
                    return null;
                });
    }

    private static final class FakeProcess extends Process {
        private boolean stdinClosed;
        private boolean stdoutClosed;
        private boolean stderrClosed;
        private boolean killed;
        private boolean timeout;
        private boolean interrupt;
        private boolean alive = true;
        private int exit;
        private int waits;

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream() {
                @Override
                public void close() {
                    stdinClosed = true;
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]) {
                @Override
                public void close() {
                    stdoutClosed = true;
                }
            };
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]) {
                @Override
                public void close() {
                    stderrClosed = true;
                }
            };
        }

        @Override
        public int waitFor() {
            fail("Unbounded wait");
            return exit;
        }

        @Override
        public boolean waitFor(final long timeoutValue, final TimeUnit unit) throws InterruptedException {
            assertTrue(timeoutValue > 0 && unit.toSeconds(timeoutValue) <= 10);
            waits++;
            if (interrupt && waits == 1) {
                throw new InterruptedException();
            }
            if (timeout && !killed) {
                return false;
            }
            alive = false;
            return true;
        }

        @Override
        public int exitValue() {
            return exit;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void destroy() {
            killed = true;
        }

        @Override
        public Process destroyForcibly() {
            killed = true;
            return this;
        }
    }
}
