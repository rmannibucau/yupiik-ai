/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.handlebars.helper.HelperContext;
import io.yupiik.fusion.framework.handlebars.helper.SafeString;
import io.yupiik.ia.agent.core.security.VaultService;
import java.util.regex.Pattern;

@ApplicationScoped
public class VaultTemplateHelper implements CustomDynamicHeaderTemplateHelper {
    private static final Pattern TEMPLATE = Pattern.compile("\\{\\{[^}]*\\bvault\\b");
    private final VaultService vault;

    public VaultTemplateHelper(final VaultService vault) {
        this.vault = vault;
    }

    public static boolean usesHelper(final String template) {
        return template != null && TEMPLATE.matcher(template).find();
    }

    @Override
    public String name() {
        return "vault";
    }

    @Override
    public Object apply(final HelperContext context) {
        final var args = context.args();
        if (args.size() != 1 || !(args.getFirst() instanceof String key)) {
            throw new IllegalArgumentException("vault expects one secret name, e.g. {{vault \"provider-key\"}}");
        }
        return new SafeString(vault.read(key));
    }

    protected String resolveReference(final String reference) {
        return vault.resolveReference(reference);
    }
}
