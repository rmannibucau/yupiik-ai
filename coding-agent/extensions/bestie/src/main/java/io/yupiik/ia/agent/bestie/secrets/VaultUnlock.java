/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Trusted replaceable backend. Returned buffers transfer ownership to the vault and are wiped there. */
@FunctionalInterface
public interface VaultUnlock {
    CompletionStage<char[]> acquire(Policy policy, Purpose purpose);

    record Policy(boolean interactive) {}

    enum Purpose {
        UNLOCK,
        PERSIST
    }

    /** Hidden input only; implementations must not capture or retain submitted passwords. Null means cancel. */
    @FunctionalInterface
    interface HiddenInput {
        CompletionStage<char[]> request(Purpose purpose);
    }

    static VaultUnlock interactive(final HiddenInput input) {
        Objects.requireNonNull(input);
        return (policy, purpose) -> {
            if (!policy.interactive()) {
                return CompletableFuture.failedFuture(new SecurityException("Interactive unlocking is disabled"));
            }
            return input.request(purpose);
        };
    }
}
