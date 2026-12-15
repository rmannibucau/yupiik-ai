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
 * Process-environment secret harvesting: the rules deciding which environment-variable NAME (from
 * {@link System#getenv()}) marks its value as a secret. All keyword/qualifier constants that used to
 * live in {@code SecretNames} are now configurable, keeping the same defaults, and a {@code
 * knownSafeValues} allowlist lets well-known harmless env names (the shell's {@code PWD}/{@code
 * OLDPWD} working-directory vars) never be harvested even though they would match a keyword.
 */
@JsonModel
public record SecretEnvironmentConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "At startup, scan process environment variables whose names suggest credentials and remember their exact values "
                                + "for redaction. On by default. Names in `knownSafeValues` are skipped.")
        boolean harvestEnvironment,

        @Property(
                defaultValue =
                        "java.util.List.of(\"PASSWORD\", \"PASSWD\", \"PWD\", \"SECRET\", \"TOKEN\", \"APIKEY\", "
                                + "\"CREDENTIAL\", \"PRIVATEKEY\", \"AUTHORIZATION\")",
                documentation =
                        "Words that identify credential-bearing environment variables, such as `PASSWORD`, `SECRET`, and `TOKEN`. "
                                + "Matching ignores case and separators. YCA also combines these words with `qualifiers` to recognize names such "
                                + "as `CLIENT_SECRET`.")
        List<String> keywords,

        @Property(
                defaultValue =
                        "java.util.List.of(\"API\", \"CLIENT\", \"ACCESS\", \"REFRESH\", \"PRIVATE\", \"AUTH\", \"DB\")",
                documentation =
                        "Prefix words combined with secret keywords to recognize names such as `ACCESS_TOKEN` and `DB_PASSWORD`. "
                                + "Defaults to `API`, `CLIENT`, `ACCESS`, `REFRESH`, `PRIVATE`, `AUTH`, and `DB`.")
        List<String> qualifiers,

        @Property(
                defaultValue = "java.util.List.of(\"PWD\", \"OLDPWD\", \"SDKMAN_OLD_PWD\")",
                documentation =
                        "Exact, case-sensitive names to skip when scanning the process environment. Defaults to `PWD`, `OLDPWD`, and "
                                + "`SDKMAN_OLD_PWD`, which hold directory paths rather than credentials. This does not exclude keys read from "
                                + "files.")
        List<String> knownSafeValues) {}
