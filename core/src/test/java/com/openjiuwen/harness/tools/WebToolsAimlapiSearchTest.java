/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.prompts.tools.PaidSearchMetadataProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Covers the AI/ML API backend of the paid web search tool.
 */
class WebToolsAimlapiSearchTest {
    private static final String KEY = "test-aimlapi-key";
    private static final List<String> ENV_KEYS = List.of(
            "BOCHA_API_KEY", "PERPLEXITY_API_KEY", "SERPER_API_KEY", "JINA_API_KEY", "AIMLAPI_API_KEY",
            "PAID_SEARCH_PROVIDER", "WEB_PAID_SEARCH_PROVIDER", "FREE_SEARCH_PROXY_URL"
    );

    private final Map<String, String> originalProperties = new LinkedHashMap<>();
    private final List<WebTools.HttpRequestSpec> requests = new ArrayList<>();

    @BeforeEach
    void isolateEnvironment() {
        for (String key : ENV_KEYS) {
            originalProperties.put(key, System.getProperty(key));
            // WebTools prefers JVM properties; empty values mask the host environment.
            System.setProperty(key, "");
        }
        WebTools.resetHttpTransport();
    }

    @AfterEach
    void restoreEnvironment() {
        WebTools.resetHttpTransport();
        originalProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @Test
    void explicitProviderCallsToolboxWebSearchOnExactHost() throws Exception {
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> searchResult("https://example.com/a", "https://example.com/b", "https://example.com/c"));

        String result = invokePaid(Map.of("query", "openjiuwen", "provider", "aimlapi", "max_results", 2));

        assertThat(result).contains("Paid search provider: aimlapi", "https://example.com/a", "https://example.com/b")
                .doesNotContain("https://example.com/c");
        assertThat(requests).hasSize(1);
        WebTools.HttpRequestSpec spec = requests.get(0);
        assertThat(spec.method()).isEqualTo("POST");
        assertThat(spec.url()).isEqualTo("https://tools.aimlapi.com/v1/tools/run");
        assertThat(URI.create(spec.url()).getHost()).isEqualTo("tools.aimlapi.com");
        assertThat(spec.headers()).containsEntry("Authorization", "Bearer " + KEY);
        assertThat(spec.jsonBody()).containsEntry("tool", "web/search")
                .containsEntry("input", Map.of("query", "openjiuwen"));
        assertThat(spec.kwargs()).containsEntry("_no_redirect", true);
    }

    @Test
    void autoModeUsesAimlapiWhenItIsTheOnlyConfiguredKey() throws Exception {
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> searchResult("https://example.com/auto"));

        assertThat(WebTools.isPaidSearchEnabled()).isTrue();
        String result = invokePaid(Map.of("query", "openjiuwen"));

        assertThat(result).contains("Paid search provider: aimlapi", "https://example.com/auto");
        assertThat(requests).extracting(WebTools.HttpRequestSpec::url)
                .containsExactly("https://tools.aimlapi.com/v1/tools/run");
    }

    @Test
    void autoModeKeepsExistingProviderFirstWhenBothKeysAreSet() throws Exception {
        System.setProperty("SERPER_API_KEY", "serper-key");
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> WebTools.HttpResult.json(200, spec.url(),
                Map.of("organic", List.of(Map.of("link", "https://example.com/serper")))));

        String result = invokePaid(Map.of("query", "openjiuwen", "provider", "auto"));

        assertThat(result).contains("Paid search provider: serper");
        assertThat(requests).extracting(WebTools.HttpRequestSpec::url)
                .containsExactly("https://google.serper.dev/search");
        assertThat(requests.get(0).headers().toString()).doesNotContain(KEY);
    }

    @Test
    void keyIsNotSentToOtherHostsWhenOtherProvidersFailFirst() throws Exception {
        System.setProperty("SERPER_API_KEY", "serper-key");
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> spec.url().startsWith("https://google.serper.dev/")
                ? WebTools.HttpResult.of(500, spec.url(), "")
                : searchResult("https://example.com/fallback"));

        String result = invokePaid(Map.of("query", "openjiuwen"));

        assertThat(result).contains("Paid search provider: aimlapi", "https://example.com/fallback");
        for (WebTools.HttpRequestSpec spec : requests) {
            boolean carriesKey = spec.headers().toString().contains(KEY);
            assertThat(carriesKey).isEqualTo("tools.aimlapi.com".equals(URI.create(spec.url()).getHost()));
        }
    }

    @Test
    void redirectIsNotFollowedAndKeyStaysOnToolboxHost() throws Exception {
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> WebTools.HttpResult.of(302, spec.url(),
                Map.of("Location", "https://evil.example/v1/tools/run"), new byte[0]));

        String result = invokePaid(Map.of("query", "openjiuwen", "provider", "aimlapi"));

        assertThat(result).startsWith("[ERROR]: paid search failed.").contains("aimlapi: unexpected redirect HTTP 302")
                .doesNotContain(KEY);
        assertThat(requests).hasSize(1);
        assertThat(URI.create(requests.get(0).url()).getHost()).isEqualTo("tools.aimlapi.com");
        assertThat(requests.get(0).kwargs()).containsEntry("_no_redirect", true);
    }

    @Test
    void toolRunErrorIsReportedAsFailure() throws Exception {
        System.setProperty("AIMLAPI_API_KEY", KEY);
        transport(spec -> WebTools.HttpResult.json(200, spec.url(), Map.of("is_error", true, "status", "failed")));

        String result = invokePaid(Map.of("query", "openjiuwen", "provider", "aimlapi"));

        assertThat(result).contains("[ERROR]: paid search failed.", "aimlapi: tool run failed: failed");
    }

    @Test
    void missingKeyIsReportedWithoutRequest() throws Exception {
        transport(spec -> searchResult("https://example.com/never"));

        String result = invokePaid(Map.of("query", "openjiuwen", "provider", "aimlapi"));

        assertThat(result).contains("aimlapi: AIMLAPI_API_KEY");
        assertThat(requests).isEmpty();
    }

    @Test
    void metadataListsAimlapiProvider() {
        Map<String, Object> params = PaidSearchMetadataProvider.getPaidSearchInputParams("en");

        assertThat(params.toString()).contains("auto|bocha|perplexity|serper|jina|aimlapi");
    }

    private void transport(Function<WebTools.HttpRequestSpec, WebTools.HttpResult> responder) {
        WebTools.setHttpTransport(spec -> {
            requests.add(spec);
            return responder.apply(spec);
        });
    }

    private static WebTools.HttpResult searchResult(String... urls) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (String url : urls) {
            results.add(Map.of("url", url, "title", "t", "snippet", "s"));
        }
        return WebTools.HttpResult.json(200, "https://tools.aimlapi.com/v1/tools/run", Map.of(
                "tool", "web/search",
                "status", "completed",
                "is_error", false,
                "output", Map.of("results", results)));
    }

    private static String invokePaid(Map<String, Object> inputs) throws Exception {
        return String.valueOf(new WebTools.WebPaidSearchTool().invoke(inputs));
    }
}
