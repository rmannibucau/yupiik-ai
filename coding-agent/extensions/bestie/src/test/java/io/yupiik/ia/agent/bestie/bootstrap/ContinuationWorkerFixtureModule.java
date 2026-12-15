/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.coordinator.WorkerFixtureModule;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** Model-free completion fixture, using the ordinary authenticated worker command/control lifecycle. */
public final class ContinuationWorkerFixtureModule implements FusionModule {
    private final WorkerFixtureModule entry = new WorkerFixtureModule();

    @Override
    public Stream<FusionBean<?>> beans() {
        return entry.beans()
                .map(bean -> bean.type() == WorkerRuntime.class
                        ? new ProvidedInstanceBean<>(
                                DefaultScoped.class, WorkerRuntime.class, () -> (spec, checkpoints, control) -> {
                                    if (!spec.task().prompt().equals("PRIVATE-PINNED-PROMPT")) {
                                        throw new IllegalStateException("Admitted prompt changed");
                                    }
                                    final var request = control.reserveRequest(100, 20);
                                    control.settleRequest(request, 10, 5);
                                    WorkerFixtureModule.resourcesClosed(control);
                                    if (checkpoints.isEmpty()) {
                                        return new WorkerProtocol.Completion(
                                                new TaskOutcome(
                                                        TaskOutcome.Status.WAITING,
                                                        "Waiting",
                                                        List.of(),
                                                        List.of(),
                                                        "checkpoint",
                                                        "not-yet",
                                                        Instant.parse(spec.admittedAt())
                                                                .plusSeconds(120)
                                                                .toString()),
                                                Map.of("checkpoint", "PRIVATE-CHECKPOINT"),
                                                true,
                                                true);
                                    }
                                    if (!"PRIVATE-CHECKPOINT".equals(checkpoints.get("checkpoint"))) {
                                        throw new IllegalStateException("Admitted checkpoint changed");
                                    }
                                    return new WorkerProtocol.Completion(
                                            new TaskOutcome(
                                                    TaskOutcome.Status.COMPLETED,
                                                    "Completed",
                                                    List.of(),
                                                    List.of(),
                                                    null,
                                                    null,
                                                    null),
                                            Map.of(),
                                            true,
                                            true);
                                })
                        : bean);
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
        return entry.beanFilter();
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
        return entry.listenerFilter();
    }
}
