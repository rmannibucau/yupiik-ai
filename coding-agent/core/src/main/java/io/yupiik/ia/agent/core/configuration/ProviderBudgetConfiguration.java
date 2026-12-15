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
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Trusted operator settings, never agent/request input. */
@JsonModel
@RootConfiguration("yca.provider.budget")
public record ProviderBudgetConfiguration(
        @Property(
                documentation =
                        "Absolute, normalized path to the shared provider request ledger. Leave it unset or blank and omit both"
                                + " id and slots to disable the budget. This is a trusted operator setting; do not pass it to agents.")
        String root,

        @Property(
                documentation =
                        "Shared provider or account identifier. Required when root is set. Use the same identifier in every"
                                + " participating forwarding process.")
        String id,

        @Property(
                documentation =
                        "Maximum simultaneous requests across participating processes. Required when root is set. Use the same"
                                + " positive whole number in every process, written in decimal without a sign, leading zeros or spaces."
                                + " If the shared budget is invalid or cannot be checked, requests are blocked.")
        String slots) {}
