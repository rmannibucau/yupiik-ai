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
 * AWS / GCP / Azure credential-file secret harvesting: the well-known local credential files whose
 * long-lived credential values are redacted on the wire. Only static, long-lived secret values are
 * harvested (AWS secret access keys / session tokens, GCP OAuth client secret / refresh token);
 * short-lived token caches (AWS SSO cache, Azure MSAL/access-token JSON) are deliberately not
 * scanned by default - add their paths to the matching provider's {@code locations} to opt in.
 */
@JsonModel
public record CloudCredentialsSecretConfiguration(
        @Property(documentation = "Amazon Web Services (AWS) files to scan for credentials to redact.")
        Aws aws,

        @Property(documentation = "Google Cloud files to scan for credentials to redact.")
        Gcp gcp,

        @Property(documentation = "Microsoft Azure files to scan for credentials to redact.")
        Az az) {

    @JsonModel
    public record Aws(
            @Property(
                    defaultValue = "java.util.List.of(\"~/.aws/credentials\", \"~/.aws/config\")",
                    documentation =
                            "AWS INI files to scan for `aws_secret_access_key` and `aws_session_token`. Defaults to `~/.aws/credentials` "
                                    + "and `~/.aws/config`. Single sign-on and CLI caches are not scanned by default. `~` expands to the user home.")
            List<String> locations) {}

    @JsonModel
    public record Gcp(
            @Property(
                    defaultValue = "java.util.List.of(\"~/.config/gcloud/application_default_credentials.json\")",
                    documentation = "Google Cloud files to scan for `client_secret` and `refresh_token`. Defaults to "
                            + "`~/.config/gcloud/application_default_credentials.json`. The `credentials.db` and `access_tokens.db` databases "
                            + "are not scanned by default. `~` expands to the user home.")
            List<String> locations) {}

    @JsonModel
    public record Az(
            @Property(
                    defaultValue = "java.util.List.of()",
                    documentation =
                            "Azure files to scan for secrets, such as a file containing a service principal credential. Defaults to no "
                                    + "files. `~` expands to the user home.")
            List<String> locations) {}
}
