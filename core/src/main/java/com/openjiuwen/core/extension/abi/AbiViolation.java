/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.abi;

import java.util.Objects;

/**
 * One binary-incompatibility finding.
 *
 * @param className     the contract class that is incompatible
 * @param member        the offending member, for example {@code handle(Object,Object)}
 * @param detail        human-readable explanation of the mismatch
 */
record AbiViolation(String className, String member, String detail) {

    public AbiViolation {
        Objects.requireNonNull(className, "className");
    }

    @Override
    public String toString() {
        return className + "#" + member + ": " + detail;
    }
}
