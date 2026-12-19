/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ChatRoutesTest {
    private static final String GOOGLE = "https://generativelanguage.googleapis.com";

    @ParameterizedTest
    @CsvSource({
        "'', /v1/interactions",
        "/, /v1/interactions",
        "/v1, /v1/interactions",
        "/v1beta/, /v1beta/interactions",
        "/v1beta/interactions/, /v1beta/interactions",
        "/v1beta/openai, /v1beta/interactions",
        "/v1beta/?alt=%2F, /v1beta/interactions?alt=%2F"
    })
    void selectsInteractionsOnGoogle(final String basePath, final String endpointPath) {
        final var url = GOOGLE + basePath;
        assertEquals(ApiFlavor.GOOGLE_INTERACTION, ChatRoutes.detectFlavor(url));
        assertEquals(ApiFlavor.GOOGLE_INTERACTION, ChatRoutes.taskFlavor(null, url));
        assertEquals(GOOGLE + endpointPath, ChatRoutes.chatEndpoint(url, ApiFlavor.AUTO));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://generativelanguage.googleapis.com.example.invalid/v1/interactions",
                "https://proxy.generativelanguage.googleapis.com/v1beta/interactions",
                "https://generativelanguage.googleapis.com@example.invalid/v1beta/openai",
                "https://example.invalid/generativelanguage.googleapis.com/v1beta/openai",
                "https://example.invalid/v1beta?host=generativelanguage.googleapis.com"
            })
    void doesNotInferGoogleFromHostLookalikes(final String url) {
        assertNull(ChatRoutes.detectFlavor(url));
        assertFalse(ChatRoutes.isGoogleOpenAICompletions(url));
    }

    @Test
    void keepsGoogleCompatibilityEndpointOnCompletions() {
        final var endpoint = "https://GenerativeLanguage.GoogleApis.com/v1beta/openai/chat/completions";
        final var url = endpoint + "/?alt=json";
        assertEquals(ApiFlavor.COMPLETIONS, ChatRoutes.detectFlavor(url));
        assertEquals(endpoint + "?alt=json", ChatRoutes.chatEndpoint(url, ApiFlavor.AUTO));
        assertTrue(ChatRoutes.isGoogleOpenAICompletions(url));
        assertFalse(ChatRoutes.isGoogleOpenAICompletions(GOOGLE + "/v1beta/interactions"));
        assertFalse(ChatRoutes.isGoogleOpenAICompletions("https://example.invalid/v1beta/openai/chat/completions"));
    }

    @Test
    void honorsExplicitFlavors() {
        final var base = GOOGLE + "/v1beta/openai";
        assertTrue(ChatRoutes.isGoogleOpenAICompletions(base));
        assertEquals(ApiFlavor.COMPLETIONS, ChatRoutes.taskFlavor(ApiFlavor.COMPLETIONS, base));
        assertEquals(base + "/chat/completions", ChatRoutes.chatEndpoint(base, ApiFlavor.COMPLETIONS));
        final var compatibilityEndpoint = base + "/chat/completions";
        assertEquals(
                ApiFlavor.GOOGLE_INTERACTION,
                ChatRoutes.taskFlavor(ApiFlavor.GOOGLE_INTERACTION, compatibilityEndpoint));
        assertEquals(
                GOOGLE + "/v1beta/interactions",
                ChatRoutes.chatEndpoint(compatibilityEndpoint, ApiFlavor.GOOGLE_INTERACTION));
        assertEquals(ApiFlavor.RESPONSES, ChatRoutes.taskFlavor(ApiFlavor.RESPONSES, GOOGLE + "/v1"));
        assertEquals(GOOGLE + "/v1/responses", ChatRoutes.chatEndpoint(GOOGLE + "/v1", ApiFlavor.RESPONSES));

        final var proxy = "https://example.invalid/api/v1beta";
        assertEquals(ApiFlavor.GOOGLE_INTERACTION, ChatRoutes.taskFlavor(ApiFlavor.GOOGLE_INTERACTION, proxy));
        assertEquals(proxy + "/interactions", ChatRoutes.chatEndpoint(proxy, ApiFlavor.GOOGLE_INTERACTION));
    }

    @Test
    void rejectsInteractionsOnTheOpenAiOnlyUnixTransport() {
        assertThrows(IllegalArgumentException.class, () -> UnixProviderProtocol.endpoint(ApiFlavor.GOOGLE_INTERACTION));
    }
}
