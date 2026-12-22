/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.Approval;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.Selection;
import io.yupiik.ia.agent.bestie.coordinator.OwnerOrphanRecovery;
import io.yupiik.ia.agent.bestie.service.LegacyOrphanLinuxProof;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Set;
import java.util.function.BiPredicate;

/** Standalone JVM entry point. Does not construct a controller, worker, lifecycle service or provider. */
public final class BestieLegacyOrphanCommand {
    private static final String HELP = "Usage: BestieLegacyOrphanCommand --home <absolute-home>"
            + " [--action inspect|witness|apply --service-generation <id> --run <id> --run-generation <n>"
            + " --attempt <id> --handoff-sequence <n>]"
            + " [--fence-revision <n> --journal-revision <n> --handoff-digest <digest>"
            + " --accept " + LegacyOrphanAbandonment.ACCEPTANCE
            + " --attest-host " + LegacyOrphanAbandonment.HOST_ATTESTATION + "]\n"
            + "       BestieLegacyOrphanCommand --home <absolute-home> --action owner-check|owner-apply"
            + " --run <id> --run-generation <n> [--token <token> --accept " + OwnerOrphanRecovery.ACCEPTANCE + "]\n"
            + "Owner apply attests that you independently verified the worker, tools, all descendants (including escaped ones),"
            + " and resources were cleaned up on the original physical host and home. If no earlier boot was recorded,"
            + " the check cannot establish historical boot continuity. Exit 3 means outcome unknown: inspect the run and audit; do not replay.";
    private static final Set<String> EXACT =
            Set.of("--service-generation", "--run", "--run-generation", "--attempt", "--handoff-sequence");
    private static final Set<String> APPROVAL =
            Set.of("--fence-revision", "--journal-revision", "--handoff-digest", "--accept", "--attest-host");

    private BestieLegacyOrphanCommand() {}

    public static void main(final String... arguments) {
        if (arguments.length == 1 && "--help".equals(arguments[0])) {
            System.out.println(HELP);
            return;
        }
        try {
            final var exit = run(arguments);
            if (exit != 0) {
                System.exit(exit);
            }
        } catch (final IOException | RuntimeException failure) {
            System.err.println("Legacy orphan operation refused: " + failure.getMessage());
            System.exit(2);
        }
    }

    private static int run(final String[] arguments) throws IOException {
        final var options = new HashMap<String, String>();
        if (arguments.length % 2 != 0) {
            throw new IllegalArgumentException(HELP);
        }
        for (var index = 0; index < arguments.length; index += 2) {
            if (options.putIfAbsent(arguments[index], arguments[index + 1]) != null) {
                throw new IllegalArgumentException("Duplicate option");
            }
        }
        final var home = Path.of(options.getOrDefault("--home", ""));
        if (!home.isAbsolute() || !home.equals(home.normalize())) {
            throw new IllegalArgumentException("An absolute normalized --home is required");
        }
        options.remove("--home");
        final var name = options.containsKey("--action") ? options.remove("--action") : "inspect";
        if ("owner-check".equals(name) || "owner-apply".equals(name)) {
            final var applying = "owner-apply".equals(name);
            if (!options.keySet()
                    .equals(
                            applying
                                    ? Set.of("--run", "--run-generation", "--token", "--accept")
                                    : Set.of("--run", "--run-generation"))) {
                throw new IllegalArgumentException(HELP);
            }
            final var run = options.get("--run");
            final var generation = number(options.get("--run-generation"));
            final var result = applying
                    ? OwnerOrphanRecovery.apply(home, run, generation, options.get("--token"), options.get("--accept"))
                    : OwnerOrphanRecovery.check(home, run, generation);
            if ("blocked".equals(result.get("status"))) {
                throw new IOException(result.get("reason").toString());
            }
            if ("unknown".equals(result.get("status"))) {
                System.err.println(result);
                return 3;
            }
            System.out.println(result);
            return 0;
        }
        final var action = Action.valueOf(name);
        final var discovery = action == Action.inspect && options.isEmpty();
        if (!discovery
                && (!options.keySet().containsAll(EXACT)
                        || (action == Action.apply && !options.keySet().containsAll(APPROVAL))
                        || options.size() != EXACT.size() + (action == Action.apply ? APPROVAL.size() : 0))) {
            throw new IllegalArgumentException(HELP);
        }
        try (final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) -> bean.type() instanceof ParameterizedType type
                                                && type.getRawType() == JsonCodec.class
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == Emitter.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var json = container.lookup(JsonMapper.class)) {
            final var mapper = json.instance();
            final var journal = new BestieJournal(home.resolve("state/journal"));
            final var service = new LegacyOrphanAbandonment(
                    journal,
                    new ServiceAdmissionGate(home, journal, mapper),
                    mapper,
                    Clock.systemUTC(),
                    new LegacyOrphanLinuxProof()::observe);
            if (discovery) {
                System.out.println(service.discover());
                return 0;
            }
            final var selection = new Selection(
                    options.get("--service-generation"),
                    options.get("--run"),
                    number(options.get("--run-generation")),
                    options.get("--attempt"),
                    number(options.get("--handoff-sequence")));
            final var result =
                    switch (action) {
                        case inspect -> service.execute(selection, null);
                        case witness -> service.witness(selection);
                        case apply ->
                            service.execute(
                                    selection,
                                    new Approval(
                                            number(options.get("--fence-revision")),
                                            number(options.get("--journal-revision")),
                                            options.get("--handoff-digest"),
                                            options.get("--accept"),
                                            options.get("--attest-host")));
                    };
            System.out.println(result);
        }
        return 0;
    }

    private static long number(final String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Positive decimal revision/generation/sequence required");
        }
        return Long.parseLong(value);
    }

    private enum Action {
        inspect,
        witness,
        apply
    }
}
