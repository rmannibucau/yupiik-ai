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
 * HTTP proxy settings of the shared HTTP client. When {@code host} is blank (the
 * default) no explicit proxy is configured and the JDK uses its default selection
 * ({{@code http.proxyHost}, {@code https.proxyHost} system properties, {@code HTTPS_PROXY}
 * environment variable, ...).
 */
@JsonModel
public record HttpClientProxyConfiguration(
        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Hostname of the explicit HTTP proxy. Leave blank (default) to keep default proxy selection, such as the JVM's "
                                + "`http.proxyHost` setting.")
        String host,

        @Property(
                defaultValue = "8080",
                documentation =
                        "Port of the explicit proxy. Defaults to 8080. Used only when a proxy host is set; an `HTTPS_PROXY` URL without "
                                + "a port also uses 8080.")
        int port,

        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Username for Basic proxy authentication. Leave blank (default) for no credentials. With an explicit proxy, the "
                                + "client can retry after an HTTP 407 challenge. The JVM disables Basic authentication for HTTPS tunnels by "
                                + "default; enabling it requires setting `jdk.http.auth.tunneling.disabledSchemes` at JVM startup.")
        String user,

        @Property(
                defaultValue = "\"\"",
                documentation = "Password for the proxy username. Leave blank (default) if not required.")
        String password,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Hostnames to connect to directly when an explicit proxy is set. Match an exact name, a suffix such as "
                                + "`.internal.example` (including the bare domain), or a wildcard such as `*.internal.example`. A lone `*` "
                                + "bypasses all hosts. Names are matched without ports and ignoring case. Defaults to no exceptions.")
        List<String> noProxyHosts) {}
