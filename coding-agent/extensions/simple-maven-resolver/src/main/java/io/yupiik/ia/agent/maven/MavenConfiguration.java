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
package io.yupiik.ia.agent.maven;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@ApplicationScoped
@RootConfiguration("yca.maven")
public record MavenConfiguration(
        @Property(
                defaultValue =
                        "java.nio.file.Path.of(System.getProperty(\"user.home\", \".\"), \".m2\", \"repository\").toString()",
                documentation = "Local Maven repository directory. Defaults to ~/.m2/repository.")
        String localRepository,

        @Property(documentation = "Ordered trusted HTTP(S) Maven repositories. Empty means local-only.")
        List<Repository> repositories,

        @Property(documentation = "Trusted Maven settings.xml path. Defaults to ~/.m2/settings.xml.")
        String settingsXml,

        @Property(
                defaultValue = "" + MavenConfiguration.DEFAULT_MAX_DOWNLOAD_BYTES,
                documentation = "Maximum downloaded JAR size in bytes. Must be positive. Defaults to 100 MiB.")
        long maxDownloadBytes) {
    private static final long DEFAULT_MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;

    public MavenConfiguration(final String localRepository, final List<Repository> repositories) {
        this(localRepository, repositories, null);
    }

    public MavenConfiguration(
            final String localRepository, final List<Repository> repositories, final String settingsXml) {
        this(localRepository, repositories, settingsXml, DEFAULT_MAX_DOWNLOAD_BYTES);
    }

    public MavenConfiguration {
        if (maxDownloadBytes <= 0) {
            throw new IllegalArgumentException("Maven maxDownloadBytes must be positive");
        }
        repositories = repositories == null ? List.of() : List.copyOf(repositories);
        if (settingsXml == null) {
            settingsXml = Path.of(System.getProperty("user.home", "."), ".m2", "settings.xml")
                    .toString();
        }
    }

    public record Repository(
            @Property(documentation = "Optional server ID in Maven settings.xml.")
            String id,

            @Property(documentation = "HTTP(S) Maven repository base URL.")
            String url,

            @Property(documentation = "Additional request headers for this repository.")
            Map<String, String> headers,

            @Property(documentation = "Allowed slash-separated Maven path prefixes. Empty allows all paths.")
            List<String> includes,

            @Property(documentation = "Denied slash-separated Maven path prefixes. Takes precedence over includes.")
            List<String> excludes,

            @Property(
                    defaultValue = "false",
                    documentation =
                            "Allow sending credentials over unencrypted HTTP to this repository. Off by default.")
            boolean allowCredentialsOverHttp) {
        public Repository {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            includes = includes == null ? List.of() : List.copyOf(includes);
            excludes = excludes == null ? List.of() : List.copyOf(excludes);
        }

        public Repository(final String id, final String url) {
            this(id, url, null, null, null, false);
        }
    }
}
