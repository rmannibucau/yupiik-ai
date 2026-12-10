/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.cli.internal.CliCommand;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.BestieModule;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.service.ServiceInstaller;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Actual generated CLI parsing with passive, explicitly selected beans only. */
@EnabledOnOs(OS.LINUX)
class BestieServiceEncryptedCredentialCliTest {
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void generateAndInstallPreviewThreadShortAndQualifiedOptionsWithoutManagerAccess(@TempDir final Path directory)
            throws Exception {
        final var home = Files.createDirectory(directory.resolve("home"));
        final var overlay = Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("base.json"), "{}");
        final var launcher =
                Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
        final var credential = Files.createFile(
                directory.resolve("encrypted-vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(credential, "opaque encrypted fixture; never decrypted");
        final var calls = new AtomicInteger();
        final var units = directory.resolve("units");
        final var lifecycle = new ServiceLifecycle(
                units,
                home,
                new ServiceInstaller(),
                argv -> {
                    calls.incrementAndGet();
                    throw new AssertionError("Preview must not access the manager");
                },
                ignored -> {
                    throw new AssertionError("Preview must not drain");
                },
                () -> {
                    throw new AssertionError("Preview must not probe readiness");
                });
        for (final var command : List.of("generate", "install")) {
            for (final var qualified : List.of(false, true)) {
                final var prefix = qualified ? "--bestie-service-" + command + "-" : "--";
                final var args = new ArrayList<>(List.of(
                        "bestie",
                        "service",
                        command,
                        prefix + "native-executable",
                        launcher.toString(),
                        prefix + "vault-credential-encrypted",
                        credential.toString()));
                if (command.equals("install")) {
                    args.addAll(
                            List.of(prefix + "home", home.toString(), prefix + "base-configuration", base.toString()));
                }
                final var source = new ArgsConfigSource(args);
                final Configuration configuration = key -> Optional.ofNullable(source.get(key));
                final var output = new ByteArrayOutputStream();
                try (final var stream = new PrintStream(output);
                        final var container = ConfiguringContainer.of()
                                .disableAutoDiscovery(true)
                                .register(passiveModule())
                                .register(new JsonModule())
                                .register(new ProvidedInstanceBean<>(
                                        DefaultScoped.class, ServiceInstaller.class, ServiceInstaller::new))
                                .register(new ProvidedInstanceBean<>(
                                        DefaultScoped.class, ServiceLifecycle.class, () -> lifecycle))
                                .register(new ProvidedInstanceBean<>(
                                        DefaultScoped.class,
                                        BestieProductProfile.class,
                                        () -> new BestieProductProfile(directory, base, home, overlay)))
                                .register(new ProvidedInstanceBean<>(
                                        DefaultScoped.class, Stdout.class, () -> new Stdout(stream)))
                                .start();
                        final var commands = container.lookups(CliCommand.class)) {
                    new CliAwaiter(new Args(args), configuration, (List) commands.instance()).await();
                }
                final var rendered = output.toString();
                assertTrue(rendered.contains("LoadCredentialEncrypted="), rendered);
                assertTrue(rendered.contains("bestie-vault:" + credential), rendered);
                assertTrue(rendered.contains("YCA_BESTIE_VAULT_CREDENTIALFILE=%d/bestie-vault"), rendered);
                assertFalse(rendered.contains("opaque encrypted fixture"), rendered);
                assertFalse(Files.exists(units));
            }
        }
        assertEquals(0, calls.get());
    }

    private FusionModule passiveModule() {
        return new FusionModule() {
            @Override
            public Stream<FusionBean<?>> beans() {
                return new BestieModule().beans().filter(bean -> {
                    if (!(bean.type() instanceof ParameterizedType parameterized)) {
                        return false;
                    }
                    if (parameterized.getRawType() == JsonCodec.class) {
                        return parameterized.getActualTypeArguments()[0] == ServiceInstaller.Bundle.class;
                    }
                    return parameterized.getRawType() == CliCommand.class
                            && List.of(BestieServiceGenerateCommand.class, BestieServiceInstallCommand.class)
                                    .contains(parameterized.getActualTypeArguments()[0]);
                });
            }
        };
    }
}
