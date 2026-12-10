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

/**
 * A provider protocol violation that must not be automatically retried by the transport.
 * Request owners may explicitly recover from {@link LlmEmptyToolCallsException}, or correct a
 * demonstrable outgoing mismatch after {@link LlmToolCallPairingException} before resending.
 */
public class LlmProtocolException extends RuntimeException {
    /**
     * @param safeMessage diagnostic safe to display to the user; must not contain raw provider
     *     payloads, credentials, or other sensitive request or response data.
     */
    public LlmProtocolException(final String safeMessage) {
        super(safeMessage);
    }
}
