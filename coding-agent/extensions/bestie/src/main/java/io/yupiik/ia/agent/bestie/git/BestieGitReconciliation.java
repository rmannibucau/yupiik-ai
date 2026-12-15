/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Publication observation only; never a resource, cancellation, effect or process-drain receipt. */
@JsonModel
public record BestieGitReconciliation(
        int version, BestieGitPublicationLedger.Publication publication, boolean alreadyConfirmed) {}
