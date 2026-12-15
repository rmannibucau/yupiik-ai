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

/** A single PEM-encoded X.509 certificate (base64 between BEGIN CERTIFICATE / END CERTIFICATE markers). */
@JsonModel
public record CustomCertificateConfiguration(
        @Property(
                documentation =
                        "X.509 certificate in PEM format, including the `BEGIN CERTIFICATE` and `END CERTIFICATE` lines. Leading or "
                                + "trailing whitespace and other text outside the certificate are allowed.")
        String pem) {}
