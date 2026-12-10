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
 * A Completions stream announced tool calls but supplied no tool-call payload.
 * Any delivered text or reasoning is provisional, not a successful response.
 * Partial tool calls and unknown or mixed protocol output are not covered by this exception.
 * The request owner may retry within its existing budget; the transport must not retry implicitly.
 */
public final class LlmEmptyToolCallsException extends LlmProtocolException {
    public LlmEmptyToolCallsException() {
        super("OpenAI Completions stream ended with finish_reason=tool_calls without tool-call deltas");
    }
}
