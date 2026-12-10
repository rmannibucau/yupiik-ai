/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.llm.client;

import java.util.Locale;

/**
 * A Responses validation rejection of a function-call output whose call is missing.
 * This is not transport-retryable: a request owner must demonstrate and correct an outgoing
 * input mismatch before resending. The exception deliberately excludes the raw provider payload.
 */
public final class LlmToolCallPairingException extends LlmProtocolException {
    public LlmToolCallPairingException() {
        super("Provider rejected a function-call output because its matching function call was missing");
    }

    /**
     * Recognizes the specific inverse-pairing signature, not arbitrary validation errors.
     * Callers must also verify that the source is a request validation rejection.
     *
     * @param message provider error message or body, inspected only on failure.
     * @return whether the error identifies an output without a matching call.
     */
    public static boolean isMissingCall(final String message) {
        return message != null
                && message.toLowerCase(Locale.ROOT).contains("no tool call found for function call output");
    }
}
