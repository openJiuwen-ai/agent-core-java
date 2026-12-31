/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that schema type names are independent of the JVM locale.
 */
@Isolated
class VectorDataTypeTest {
    @Test
    void parsesIntegerFieldsAndArrayElementsUnderTurkishLocale() {
        Locale previous = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));

            FieldSchema id = FieldSchema.fromDict(Map.of("name", "id", "type", "int64"));
            FieldSchema tags = FieldSchema.fromDict(Map.of("name", "tags", "type", "array", "element_type", "int32"));

            assertEquals(VectorDataType.INT64, id.getDtype());
            assertEquals(VectorDataType.INT32, tags.getElementType());
        } finally {
            Locale.setDefault(previous);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }
}
