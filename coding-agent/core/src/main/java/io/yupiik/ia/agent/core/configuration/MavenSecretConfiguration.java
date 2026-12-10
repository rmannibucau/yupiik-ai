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
 * Maven settings secrets: paths to the Maven settings file and its security file whose values are
 * treated as secrets and redacted on the wire.
 */
@JsonModel
public record MavenSecretConfiguration(
        @Property(
                defaultValue = "\"~/.m2/settings.xml\"",
                documentation =
                        "Maven settings file to scan for credentials, including server passwords, keystore passphrases, encrypted "
                                + "credentials, and selected profile properties and HTTP header values. Defaults to `~/.m2/settings.xml`; `~` "
                                + "expands to the user home.")
        String settings,

        @Property(
                defaultValue = "\"~/.m2/settings-security4.xml\"",
                documentation =
                        "Maven 4 security settings used to recognize decrypted credentials as well as their encrypted form. Defaults to "
                                + "`~/.m2/settings-security4.xml`. Maven 3 legacy credentials are recognized in encrypted form only.")
        String masterSecret,

        @Property(
                defaultValue = "java.util.List.of(\"gpg.keyname\")",
                documentation =
                        "Exact Maven profile property names whose values should be treated as secrets, ignoring case. Omit or leave "
                                + "empty to use `gpg.keyname`.")
        List<String> profilePropertyNames,

        @Property(
                defaultValue = "java.util.List.of(\"PASSWORD\", \"PASSWD\", \"PASSPHRASE\", \"SECRET\", \"TOKEN\", "
                        + "\"APIKEY\", \"CREDENTIAL\", \"PRIVATEKEY\", \"KEY\", \"CIPHER\")",
                documentation =
                        "Keywords that identify secret Maven profile properties. Matching ignores case and separators; for example, "
                                + "`gpg.passphrase` matches `PASSPHRASE`. Only the value is masked. Omit or leave empty to keep the built-in "
                                + "keyword list.")
        List<String> profilePropertyKeywords) {}
