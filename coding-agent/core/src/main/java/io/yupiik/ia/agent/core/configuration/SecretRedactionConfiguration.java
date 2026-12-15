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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/**
 * Secret redaction: detects local secrets (env files, known secret files, {@code $prefix$body}
 * credential shapes, Maven encrypted values) and replaces them with format-preserving fakes before
 * they go over the LLM wire, restoring only what it emitted on the way back.
 */
@JsonModel
public record SecretRedactionConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.SecretRedactionMode.REDACT",
                documentation =
                        "What to do with detected secrets in outbound model requests. `redact` (default) substitutes placeholders that "
                                + "resemble the original format; `fail` rejects the request; `passthrough` sends the original values and can "
                                + "disclose secrets to the provider. YCA restores only placeholders it previously sent when they appear in "
                                + "replies.")
        SecretRedactionMode mode,

        @Property(
                defaultValue = "java.util.List.of(\".env\", \".env.local\", \".env.production\")",
                documentation =
                        "Files to scan once at startup for secret values in `KEY=VALUE` entries. Paths are relative to the project or "
                                + "working directory; defaults are `.env`, `.env.local`, and `.env.production`. YCA then matches recorded values "
                                + "without rereading the files.")
        List<String> envFiles,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Exact values to treat as secrets in addition to those detected from files, environment variables, or patterns. "
                                + "Defaults to none.")
        List<String> knownValues,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Additional credential prefixes to recognize, such as `mycorp_`. Values must meet `minValueLength`. Defaults to "
                                + "none.")
        List<String> prefixes,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Additional regular expressions to detect secrets in messages. The entire match is treated as the secret. "
                                + "Defaults to none.")
        List<String> patterns,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Regular expressions for content that should not be redacted. Defaults to none. Use narrowly scoped patterns "
                                + "for known fake test values so real credentials remain protected.")
        List<String> exclude,

        @Property(
                defaultValue = "8",
                documentation =
                        "Minimum characters in a value found by a pattern or scan before treating it as a secret. Defaults to 8. "
                                + "Shorter matches are ignored.")
        int minValueLength,

        @Property(
                defaultValue = "false",
                documentation =
                        "Detect long, random-looking values near names that suggest a secret. Off by default because it can mistake "
                                + "ordinary text for credentials.")
        boolean entropy,

        @Property(
                defaultValue = "true",
                documentation =
                        "Recognize common credential formats in text even if the value was not found in a local scan. On by default. "
                                + "Examples include service tokens, private keys in PEM format, connection URLs, JSON Web Tokens, and secret "
                                + "assignments.")
        boolean detectShapes,

        @Property(
                documentation =
                        "Maven settings and security files to scan for credentials, including decrypted values where supported.")
        MavenSecretConfiguration maven,

        @Property(documentation = "How to recognize credentials in variables inherited by the YCA process.")
        SecretEnvironmentConfiguration environment,

        @Property(
                documentation =
                        "HTTP header names whose credential values YCA redacts when scanning configuration files.")
        SecretHttpConfiguration http,

        @Property(
                documentation = "User and project YCA configuration files to scan for API keys and sensitive headers.")
        YcaConfigSecretConfiguration ycaConfig,

        @Property(documentation = "AWS, Google Cloud, and Azure credential files to scan for values to redact.")
        CloudCredentialsSecretConfiguration cloudCredentials) {}
