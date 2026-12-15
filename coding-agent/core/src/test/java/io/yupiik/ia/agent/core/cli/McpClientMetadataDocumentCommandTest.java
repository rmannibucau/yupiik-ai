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
package io.yupiik.ia.agent.core.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ai.mcp.client.McpOAuth;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class McpClientMetadataDocumentCommandTest {
    private static final String DOCUMENT = "https://clients.example.com/yca.json";
    private static final String CALLBACK = "http://127.0.0.1:53682/callback";

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final Stdout stdout = new Stdout(new PrintStream(output, true, StandardCharsets.UTF_8));

    @Test
    void printsOnlyTheLibraryDocument(final JsonMapper mapper) {
        final var second = "http://localhost:53683/callback";
        final var name = "Example \"YCA\" client";
        new McpClientMetadataDocumentCommand(
                        new McpClientMetadataDocumentCommand.Options(DOCUMENT, name, CALLBACK + ", " + second),
                        mapper,
                        stdout)
                .run();

        assertEquals(
                McpOAuth.clientMetadataDocument(
                        URI.create(DOCUMENT), name, List.of(URI.create(CALLBACK), URI.create(second))),
                mapper.fromString(Map.class, output.toString(StandardCharsets.UTF_8)));
    }

    @Test
    void invalidDocumentDoesNotPrintAnything(final JsonMapper mapper) {
        final var command = new McpClientMetadataDocumentCommand(
                new McpClientMetadataDocumentCommand.Options("http://clients.example.com/yca.json", "YCA", CALLBACK),
                mapper,
                stdout);
        assertThrows(IllegalArgumentException.class, command::run);
        assertEquals(0, output.size());
    }
}
