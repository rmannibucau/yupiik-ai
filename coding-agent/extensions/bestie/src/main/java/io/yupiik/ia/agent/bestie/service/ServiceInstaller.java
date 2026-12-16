/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.bootstrap.BestieInvocationPolicy;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.core.configuration.ConfigurationDirectory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Explicit Linux systemd USER unit generation API. Pure rendering: does not install/overwrite units,
 * run systemctl/sudo, enable lingering, start a coordinator, register a hook, or dispatch learning.
 * Parent command owns consent, owned-manifest replacement/backups and any later activation/readiness
 * checks. Do not conflate generated, installed, enabled, active and controller-ready.
 */
@DefaultScoped
public final class ServiceInstaller {
    public Bundle generate(final Request request) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            throw new JournalException("unsupported-platform", "Only Linux systemd user units are supported");
        }
        final var home = absolute(request.bestieHome());
        final var base = absolute(request.baseConfiguration());
        final var baseDirectory = Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS);
        if (!Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)
                || (!baseDirectory && !Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS))) {
            throw new JournalException(
                    "not-ready", "Bestie home and inherited configuration must exist before service generation");
        }
        if (!Files.isRegularFile(home.resolve("configuration.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new JournalException("not-ready", "Bestie overlay must exist before service generation");
        }
        if (baseDirectory) {
            checkBaseDirectory(home, base);
        }
        final var argv = new ArrayList<String>();
        if (request.nativeExecutable() != null) {
            if (request.javaExecutable() != null || request.fatJar() != null) {
                throw new JournalException("invalid-definition", "Select native or Java launcher, not both");
            }
            final var executable = executable(request.nativeExecutable());
            argv.add(executable.toString());
        } else {
            argv.add(executable(request.javaExecutable()).toString());
            final var jar = absolute(request.fatJar());
            if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
                throw new JournalException("not-ready", "Bestie Fusion fat JAR does not exist");
            }
            argv.add("-Dyca.bestie.home=" + home);
            argv.add("-Dyca.configuration.json=" + base);
            argv.add("-Djdk.httpclient.disableRetryConnect=true");
            argv.add("-Djdk.httpclient.enableAllMethodRetry=false");
            argv.add("-Dfusion.launcher.useHook=true");
            argv.add("-jar");
            argv.add(jar.toString());
        }
        final var environment = request.nativeExecutable() == null
                ? ""
                : "Environment="
                        + quote("YCA_BESTIE_HOME=" + home, false) + " "
                        + quote("YCA_CONFIGURATION_JSON=" + base, false) + " "
                        + quote("FUSION_LAUNCHER_USEHOOK=true", false) + "\n";
        final var credential = encryptedCredential(request.encryptedCredential());
        final var files = new LinkedHashMap<String, String>();
        final var prefix = "# Bestie-generated v1; user service; generation is not installation or activation.\n";
        // JVM and native-image signal handlers can both exit with 128 + SIGTERM.
        // This is manager status only, never task/resource-drain evidence.
        final var successExitStatus = "SuccessExitStatus=143\n";
        files.put(
                "bestie.service",
                prefix + "[Unit]\nDescription=Bestie controller\nStartLimitIntervalSec=300\nStartLimitBurst=3\n\n"
                        + "[Service]\nType=simple\nUMask=0077\nWorkingDirectory=" + workingDirectory(home)
                        + "\n" + successExitStatus + environment + credential + "ExecStart=" + command(argv, "serve")
                        + "\nRestart=on-failure\nRestartSec=30s\nTimeoutStopSec=60s\nKillMode=control-group\n"
                        + "NoNewPrivileges=true\n\n[Install]\nWantedBy=default.target\n");
        if (request.learningIntervalSeconds() != null) {
            if (request.learningIntervalSeconds() < 60 || request.learningIntervalSeconds() > 86400) {
                throw new JournalException(
                        "invalid-definition", "Learning timer interval must be between 60 and 86400 seconds");
            }
            files.put(
                    "bestie-learn.service",
                    prefix + "[Unit]\nDescription=Bestie bounded learning batch\n\n[Service]\n"
                            + "Type=oneshot\nUMask=0077\nWorkingDirectory=" + workingDirectory(home) + "\n"
                            + environment + credential
                            + "ExecStart=" + command(argv, "learn")
                            + "\nTimeoutStartSec=10min\nNoNewPrivileges=true\n");
            files.put(
                    "bestie-learn.timer",
                    prefix + "[Unit]\nDescription=Bestie bounded learning timer\n\n[Timer]\n"
                            + "OnBootSec=5min\nOnUnitInactiveSec=" + request.learningIntervalSeconds()
                            + "s\nUnit=bestie-learn.service\nPersistent=false\n\n[Install]\nWantedBy=timers.target\n");
        }
        return new Bundle(
                files,
                List.of(
                        "Not installed, enabled, active or ready.",
                        "Use only the Linux user manager; never sudo or implicit lingering.",
                        "The coordinator owns automation scheduling; the optional timer invokes bounded learning only.",
                        "Validate generated units with systemd-analyze verify before explicit installation.",
                        "Unit hardening is defense in depth, not a qualified task sandbox.",
                        "A running user manager/login session is required; logout persistence is owner-managed."));
    }

    private void checkBaseDirectory(final Path home, final Path base) {
        if (base.equals(home)) {
            throw new JournalException("invalid-definition", "Bestie overlay cannot be a base configuration fragment");
        }
        try {
            checkBasePermissions(base);
            // Use the same selection as runtime. No symlink targets or nested files become service input.
            for (final var fragment : ConfigurationDirectory.files(base)) {
                if (!Files.isRegularFile(absolute(fragment), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isReadable(fragment)) {
                    throw new JournalException("not-ready", "Inherited configuration fragments must be readable files");
                }
                checkBasePermissions(fragment);
            }
        } catch (final IOException | UncheckedIOException | UnsupportedOperationException failure) {
            throw new JournalException("not-ready", "Cannot verify inherited configuration directory or fragments");
        }
    }

    private void checkBasePermissions(final Path path) throws IOException {
        final var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new JournalException(
                    "invalid-definition",
                    "Inherited configuration directory and fragments must not be group- or world-writable");
        }
    }

    private String command(final List<String> prefix, final String command) {
        return Stream.concat(
                        Stream.concat(prefix.stream(), Stream.of("bestie", command)),
                        BestieInvocationPolicy.unattendedArguments().stream())
                .map(value -> quote(value, true))
                .collect(Collectors.joining(" "));
    }

    private String encryptedCredential(final Path value) {
        if (value == null) {
            return "";
        }
        final var path = absolute(value);
        try {
            if (!ServiceAdmissionGate.privatePath(path, false).isRegularFile() || !Files.isReadable(path)) {
                throw new IOException("Not a readable regular file");
            }
        } catch (final IOException failure) {
            throw new JournalException(
                    "not-ready", "Encrypted vault credential must be an existing private owner file");
        }
        final var source = path.toString();
        // This directive takes a literal ID:path, not a quoted word. Trailing spaces are
        // stripped by the unit parser, and a final backslash can continue the line.
        if (source.endsWith(" ") || source.endsWith("\\")) {
            throw new JournalException(
                    "invalid-definition", "Encrypted vault credential path cannot end in a space or backslash");
        }
        // Only systemd decrypts/authenticates the owner-supplied blob. Never read or embed its contents.
        // The fixed %d is a trusted systemd specifier, unlike percent signs in owner-supplied paths.
        return "LoadCredentialEncrypted=" + "bestie-vault:" + source.replace("%", "%%") + "\n"
                + "Environment=\"YCA_BESTIE_VAULT_CREDENTIALFILE=%d/bestie-vault\"\n";
    }

    private String workingDirectory(final Path home) {
        // Unlike ExecStart/Environment, WorkingDirectory is not a quoted word list.
        // Escape specifiers only. The final separator also protects a significant trailing
        // space or backslash from unit-file trimming or line continuation.
        return home.toString().replace("%", "%%") + "/";
    }

    private String quote(final String value, final boolean exec) {
        if (value == null || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new JournalException("invalid-definition", "Unit arguments cannot contain control characters");
        }
        // systemd (not shell) escaping: % specifiers in all settings and $ expansion in ExecStart.
        return "\""
                + value.replace("\\", "\\\\")
                        .replace("\"", "\\\"")
                        .replace("%", "%%")
                        .replace("$", exec ? "$$" : "$") + "\"";
    }

    private Path executable(final Path value) {
        final var path = absolute(value);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(path)) {
            throw new JournalException("not-ready", "Service launcher must be an existing executable regular file");
        }
        return path;
    }

    private Path absolute(final Path path) {
        if (path == null || !path.isAbsolute() || !path.equals(path.normalize())) {
            throw new JournalException("invalid-definition", "Service paths must be absolute and normalized");
        }
        for (var current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new JournalException("invalid-definition", "Service paths must not contain symlinks");
            }
        }
        if (path.toString().codePoints().anyMatch(Character::isISOControl)) {
            throw new JournalException("invalid-definition", "Service paths cannot contain control characters");
        }
        return path;
    }

    /** Paths come from an explicit owner command, never a model-selected installation destination. */
    public record Request(
            Path bestieHome,
            Path baseConfiguration,
            Path nativeExecutable,
            Path javaExecutable,
            Path fatJar,
            Long learningIntervalSeconds,
            Path encryptedCredential) {}

    @JsonModel
    public record Bundle(Map<String, String> files, List<String> warnings) {
        public Bundle {
            files = Map.copyOf(files);
            warnings = List.copyOf(warnings);
        }
    }
}
