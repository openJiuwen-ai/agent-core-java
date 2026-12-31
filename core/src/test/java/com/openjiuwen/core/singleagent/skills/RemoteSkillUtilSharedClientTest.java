/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;

/**
 * Remote skill utilities share one process-wide HTTP client unless a caller injects its own.
 *
 * @since 0.1.19
 */
class RemoteSkillUtilSharedClientTest {

    @Test
    void defaultConstructor_twoInstances_shareOneHttpClient() {
        RemoteSkillUtil first = new RemoteSkillUtil("sysop-a");
        RemoteSkillUtil second = new RemoteSkillUtil("sysop-b");

        assertThat(first.httpClientForTesting()).contains(RemoteSkillUtil.sharedHttpClientForTesting());
        assertThat(second.httpClientForTesting()).contains(RemoteSkillUtil.sharedHttpClientForTesting());
    }

    @Test
    void injectedClientConstructor_doesNotUseSharedClient() {
        HttpClient injected = HttpClient.newHttpClient();

        RemoteSkillUtil util = new RemoteSkillUtil("sysop-a", injected);

        assertThat(util.httpClientForTesting()).contains(injected);
        assertThat(util.httpClientForTesting().orElseThrow())
                .isNotSameAs(RemoteSkillUtil.sharedHttpClientForTesting());
    }

    @Test
    void nullTransportConstructor_fallsBackToSharedClient() {
        RemoteSkillUtil util = new RemoteSkillUtil("sysop-a", RemoteSkillUtil.GITHUB_API, null, null);

        assertThat(util.httpClientForTesting()).contains(RemoteSkillUtil.sharedHttpClientForTesting());
    }
}
