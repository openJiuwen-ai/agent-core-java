/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import java.text.Normalizer;
import java.util.Locale;

/**
 * NFKC plus compact matching so fullwidth and spaced injection text still hits.
 */
final class TextNormalizer {
    private TextNormalizer() {
    }

    static String nfkc(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return normalized.replaceAll("[\\u200B\\u200C\\u200D\\uFEFF]", "")
                .toLowerCase(Locale.ROOT);
    }

    static String compact(String text) {
        return nfkc(text).replaceAll("[^\\p{IsAlphabetic}\\p{IsDigit}]", "");
    }
}
