/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import com.openjiuwen.core.common.security.UrlUtils;
import com.openjiuwen.harness.tools.web.WebHttpFetcher;
import com.openjiuwen.harness.tools.web.WebHttpResponse;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

/**
 * Public class WebFetchWebpageTool used by the Java parity implementation.
 * 
 * @since 0.1.7
 */
public class WebFetchWebpageTool {
    private static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);

    private final WebHttpFetcher fetcher;
    private final String language;

    /**
     * WebFetchWebpageTool.
     * 
     * @since 0.1.7
     */
    public WebFetchWebpageTool() {
        this("cn");
    }

    /**
     * WebFetchWebpageTool.
     * 
     * @param language language
     * @since 0.1.7
     */
    public WebFetchWebpageTool(String language) {
        this(WebFetchWebpageTool::defaultFetch, language);
    }

    /**
     * WebFetchWebpageTool.
     * 
     * @param fetcher fetcher
     * @since 0.1.7
     */
    public WebFetchWebpageTool(WebHttpFetcher fetcher) {
        this(fetcher, "cn");
    }

    /**
     * WebFetchWebpageTool.
     * 
     * @param fetcher fetcher
     * @param language language
     * @since 0.1.7
     */
    public WebFetchWebpageTool(WebHttpFetcher fetcher, String language) {
        this.fetcher = fetcher;
        this.language = language == null || language.isBlank() ? "cn" : language;
    }

    /**
     * getLanguage.
     * 
     * @return the result
     * @since 0.1.7
     */
    public String getLanguage() {
        return language;
    }

    /**
     * invoke.
     * 
     * @param url url
     * @return the result
     * @since 0.1.7
     */
    public ToolOutput invoke(String url) {
        if (url == null || url.isBlank()) {
            return ToolOutput.builder().success(false).error("url is required").build();
        }
        try {
            UrlUtils.checkUrlIsValid(url);
            WebHttpResponse response = fetcher.fetch("GET", url);
            boolean isRequestSuccessful = response.statusCode() >= 200 && response.statusCode() < 300;
            return ToolOutput.builder().success(isRequestSuccessful).data(response.text())
                    .error(isRequestSuccessful ? null : "http status " + response.statusCode()).build();
        } catch (Exception ex) {
            return ToolOutput.builder().success(false).error(ex.getMessage()).build();
        }
    }

    static WebHttpResponse defaultFetch(String method, String url) throws Exception {
        String currentMethod = method;
        String currentUrl = url;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            UrlUtils.checkUrlIsValid(currentUrl);
            java.net.URLConnection urlConnection = URI.create(currentUrl).toURL().openConnection();
            if (!(urlConnection instanceof HttpURLConnection connection)) {
                throw new IllegalStateException("Only HTTP(S) URL is supported");
            }
            try {
                connection.setRequestMethod(currentMethod);
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                int status = connection.getResponseCode();
                String location = connection.getHeaderField("Location");
                if (REDIRECT_STATUSES.contains(status) && location != null && !location.isBlank()) {
                    if (redirects == MAX_REDIRECTS) {
                        throw new IllegalStateException("Too many redirects");
                    }
                    currentUrl = resolveRedirectUrl(currentUrl, location);
                    currentMethod = "GET";
                    continue;
                }
                java.io.InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                if (stream == null) {
                    return new WebHttpResponse(status, "");
                }
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String text = reader.lines().collect(Collectors.joining("\n"));
                    return new WebHttpResponse(status, text);
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IllegalStateException("Too many redirects");
    }

    static String resolveRedirectUrl(String currentUrl, String location) {
        String nextUrl = URI.create(currentUrl).resolve(location.trim()).toString();
        UrlUtils.checkUrlIsValid(nextUrl);
        return nextUrl;
    }
}
