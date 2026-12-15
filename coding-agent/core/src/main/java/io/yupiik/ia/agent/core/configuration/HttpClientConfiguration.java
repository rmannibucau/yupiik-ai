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
import java.util.Map;

@JsonModel
public record HttpClientConfiguration(
        @Property(
                defaultValue = "java.util.Map.of()",
                documentation =
                        "Extra `name=value` headers for shared HTTP requests, including `webfetch`, `websearch`, and HTTP-based MCP "
                                + "servers. Defaults to no extra headers. A `User-Agent` header replaces YCA's default Chrome user agent.")
        Map<String, String> headers,

        @Property(
                defaultValue = "false",
                documentation =
                        "Skip certificate and hostname verification. Off by default. Enable only for controlled test endpoints; this "
                                + "removes protections against impersonation.")
        boolean disableTlsCheck,

        @Property(
                defaultValue = "false",
                documentation =
                        "Allow the client to store and send cookies. Off by default. Some gateways use cookies for routing or cache "
                                + "reuse.")
        boolean enableCookies,

        @Property(
                defaultValue = "\"HTTP/1.1\"",
                documentation = "Preferred HTTP version: `HTTP/1.1` (default) or `HTTP_2`.")
        String version,

        @Property(defaultValue = "30", documentation = "Maximum seconds to establish a connection. Defaults to 30.")
        int connectTimeoutSeconds,

        @Property(
                defaultValue = "false",
                documentation =
                        "Log HTTP methods, URLs, headers, and payloads in a curl-style trace. Off by default. The authorization header "
                                + "is masked, but other request data may still be sensitive.")
        boolean debug,

        @Property(
                documentation =
                        "Proxy for the shared HTTP client, including model calls and HTTP tools. If `host` is blank, YCA keeps default "
                                + "proxy selection rather than installing an explicit proxy.")
        HttpClientProxyConfiguration proxy,

        @Property(
                documentation =
                        "Certificates trusted by the shared HTTP client. YCA can use the JVM trust store and add your PEM certificates. "
                                + "Ignored when `disableTlsCheck` is on.")
        HttpClientCertificateConfiguration certificates) {}
