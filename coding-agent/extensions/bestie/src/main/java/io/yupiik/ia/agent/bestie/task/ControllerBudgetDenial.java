/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

/** Controller-owned reasons for declining continuation or admission to another invocation. */
public enum ControllerBudgetDenial {
    BUDGET_EXHAUSTED(
            "budget-exhausted",
            "budget-exhausted",
            "Budget limit reached; the exact controller cause was not recorded."),
    EXPIRED("expired", "expired", "The controller found that the run or its requested continuation had expired."),
    INVOCATION_LIMIT("invocation-limit-exhausted", "budget-exhausted", "No invocation slots remain for this run."),
    REQUEST_LIMIT("request-limit-exhausted", "budget-exhausted", "No provider request slots remain for this run."),
    TOKEN_LIMIT(
            "token-limit-exhausted", "budget-exhausted", "The run reached its cumulative input or output token limit."),
    OBSERVED_TOKEN_TARGET(
            "observed-token-target-reached",
            "budget-exhausted",
            "Recorded usage reached the run's cumulative input or output token target."),
    CONTINUATION_DISABLED("continuation-disabled", "budget-exhausted", "Continuation was disabled for this run."),
    CONTINUATION_UNAVAILABLE(
            "continuation-budget-unavailable",
            "budget-exhausted",
            "The controller had no usable invocation budget for a continuation."),
    LIFETIME_EXPIRED("run-lifetime-expired", "expired", "The run reached its admitted lifetime deadline."),
    NEXT_EVALUATION_EXPIRED(
            "next-evaluation-after-lifetime",
            "expired",
            "The requested next evaluation is at or after the run's lifetime deadline."),
    MINIMUM_DELAY_EXPIRED(
            "minimum-delay-after-lifetime",
            "expired",
            "The minimum continuation delay leaves no time before the run's lifetime deadline.");

    private final String code;
    private final String legacyCode;
    private final String detail;

    ControllerBudgetDenial(final String code, final String legacyCode, final String detail) {
        this.code = code;
        this.legacyCode = legacyCode;
        this.detail = detail;
    }

    public String code() {
        return code;
    }

    public String legacyCode() {
        return legacyCode;
    }

    public String detail() {
        return detail;
    }

    /** Decode only the controller's retained run reason, never a worker-authored outcome reason. */
    public static ControllerBudgetDenial fromCode(final String code) {
        if (code != null) {
            for (final var denial : values()) {
                if (denial.code.equals(code)) {
                    return denial;
                }
            }
        }
        return null;
    }
}
