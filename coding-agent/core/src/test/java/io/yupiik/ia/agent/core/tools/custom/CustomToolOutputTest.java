/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class CustomToolOutputTest {
    @Test
    void omittedAndNullSuccessDefaultToTrue(final JsonMapper mapper) {
        assertTrue(new CustomToolOutput(null, null, null, null).success());
        for (final var json : List.of("{}", "{\"success\":null}", "{\"success\":true}")) {
            final var decoded = mapper.fromString(CustomToolOutput.class, json);
            assertTrue(decoded.success());
            assertNull(decoded.result());
            assertNull(decoded.error());
            assertNull(decoded.data());
        }
        assertFalse(
                mapper.fromString(CustomToolOutput.class, "{\"success\":false}").success());
    }

    @Test
    void generatedCodecReadsTypedFieldsAndPolymorphicData(final JsonMapper mapper) {
        for (final var data : List.of("null", "true", "42", "\"text\"", "[]", "{\"items\":[true,\"text\",null]}")) {
            final var decoded = mapper.fromString(
                    CustomToolOutput.class,
                    "{\"success\":false,\"error\":\"failed\",\"result\":\"details\",\"data\":" + data + "}");
            assertFalse(decoded.success());
            assertEquals("failed", decoded.error());
            assertEquals("details", decoded.result());
            assertEquals(mapper.fromString(Object.class, data), decoded.data());
            assertEquals(decoded, mapper.fromString(CustomToolOutput.class, mapper.toString(decoded)));
        }
    }

    @Test
    void generatedCodecRejectsWrongTypedFields(final JsonMapper mapper) {
        for (final var json : List.of(
                "{\"success\":\"false\"}",
                "{\"success\":0}",
                "{\"success\":{}}",
                "{\"success\":[]}",
                "{\"error\":false}",
                "{\"error\":42}",
                "{\"error\":{}}",
                "{\"error\":[]}",
                "{\"result\":true}",
                "{\"result\":42}",
                "{\"result\":{}}",
                "{\"result\":[]}")) {
            assertThrows(RuntimeException.class, () -> mapper.fromString(CustomToolOutput.class, json), json);
        }
    }
}
