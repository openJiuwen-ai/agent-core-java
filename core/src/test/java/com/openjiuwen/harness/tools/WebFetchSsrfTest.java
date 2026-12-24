/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.harness.tools.web.WebHttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WebFetchSsrfTest {

    @Test
    void rejectsPrivateAndNonHttpTargetsBeforeCallingFetcher() {
        AtomicInteger calls = new AtomicInteger();
        WebFetchWebpageTool tool = new WebFetchWebpageTool((method, url) -> {
            calls.incrementAndGet();
            return new WebHttpResponse(200, "secret");
        });

        for (String url : List.of("http://127.0.0.1:18080/secret.txt",
                "http://169.254.169.254/latest/meta-data/",
                "http://[::1]/",
                "file:///etc/passwd")) {
            ToolOutput output = tool.invoke(url);
            assertThat(output.isSuccess()).isFalse();
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void defaultFetchRejectsInternalTargetsBeforeConnecting() {
        assertThatThrownBy(() -> WebFetchWebpageTool.defaultFetch("GET", "http://127.0.0.1:18080/"))
                .isInstanceOf(BaseError.class);
        assertThatThrownBy(() -> WebFetchWebpageTool.defaultFetch("GET", "http://169.254.169.254/"))
                .isInstanceOf(BaseError.class);
        assertThatThrownBy(() -> WebFetchWebpageTool.defaultFetch("GET", "file:///etc/passwd"))
                .isInstanceOf(BaseError.class);
    }

    @Test
    void resolveRedirectUrlRejectsInternalAndNonHttpTargets() {
        assertThatThrownBy(() -> WebFetchWebpageTool.resolveRedirectUrl(
                "https://example.com/start", "http://127.0.0.1/secret"))
                .isInstanceOf(BaseError.class);
        assertThatThrownBy(() -> WebFetchWebpageTool.resolveRedirectUrl(
                "https://example.com/start", "http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(BaseError.class);
        assertThatThrownBy(() -> WebFetchWebpageTool.resolveRedirectUrl(
                "https://example.com/start", "file:///etc/passwd"))
                .isInstanceOf(BaseError.class);
    }

    @Test
    void webToolsFetchRejectsInternalUrlAndRedirectWithoutSendingRequest() throws Exception {
        List<String> requested = new ArrayList<>();
        WebTools.setHttpTransport(spec -> {
            requested.add(spec.url());
            if (spec.url().startsWith("https://example.com/redirect")) {
                return WebTools.HttpResult.of(302, spec.url(),
                        Map.of("Location", "http://127.0.0.1/secret"), new byte[0]);
            }
            return WebTools.HttpResult.of(200, spec.url(), Map.of("Content-Type", "text/plain"),
                    "secret".getBytes(StandardCharsets.UTF_8));
        });
        try {
            String direct = String.valueOf(new WebTools.WebFetchWebpageTool()
                    .invoke(Map.of("url", "http://127.0.0.1:18080/secret.txt")));
            assertThat(direct).contains("[ERROR]");
            assertThat(requested).isEmpty();

            String redirected = String.valueOf(new WebTools.WebFetchWebpageTool()
                    .invoke(Map.of("url", "https://example.com/redirect")));
            assertThat(redirected).contains("[ERROR]");
            assertThat(requested).containsExactly("https://example.com/redirect");
        } finally {
            WebTools.resetHttpTransport();
        }
    }
}
