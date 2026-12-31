/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.resourcemanager;

import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.SysOperation;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Mirrors Python's {@code SysOperationMgr} in
 * {@code openjiuwen/core/runner/resources_manager/sys_operation_manager.py}.
 */
public class SysOperationManager {

    private final ThreadSafeDict<String, SysOperation> sysOperations = new ThreadSafeDict<>();
    private final ThreadSafeDict<String, Object> compatibilityOperations = new ThreadSafeDict<>();
    private final Map<String, String> sandboxKeyOwnerMap = new LinkedHashMap<>();
    private final Object registrationLock = new Object();

    public void addSysOperation(String sysOperationId, SysOperation sysOperationInstance) {
        if (sysOperationId == null) {
            throw ErrorHelper.buildError(
                    StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR,
                    "process",
                    "add",
                    "error_msg",
                    "sys_operation_id can not be none"
            );
        }
        synchronized (registrationLock) {
            if (sysOperations.containsKey(sysOperationId)) {
                throw ErrorHelper.buildError(
                        StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR,
                        "process",
                        "add",
                        "error_msg",
                        "already exists sys_operation_card " + sysOperationId
                );
            }
            String isolationKeyTemplate = sysOperationInstance.getIsolationKeyTemplate();
            if (isolationKeyTemplate != null && !isolationKeyTemplate.isEmpty()) {
                if (sandboxKeyOwnerMap.containsKey(isolationKeyTemplate)) {
                    String existingOperationId = sandboxKeyOwnerMap.get(isolationKeyTemplate);
                    if (!existingOperationId.equals(sysOperationId)) {
                        throw new IllegalArgumentException(
                                "Isolation key template '" + isolationKeyTemplate + "' is already registered "
                                        + "by operation '" + existingOperationId + "'. Cannot register operation '"
                                        + sysOperationId + "' with the same sandbox configuration."
                        );
                    }
                }
                sandboxKeyOwnerMap.put(isolationKeyTemplate, sysOperationId);
            }
            sysOperations.put(sysOperationId, sysOperationInstance);
        }
    }

    public SysOperation removeSysOperation(String sysOperationId) {
        if (sysOperationId == null) {
            throw ErrorHelper.buildError(
                    StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR,
                    "process",
                    "remove",
                    "error_msg",
                    "sys_operation_id can not be none"
            );
        }
        synchronized (registrationLock) {
            SysOperation sysOperation = sysOperations.pop(sysOperationId, null);
            if (sysOperation == null) {
                compatibilityOperations.pop(sysOperationId, null);
            }
            if (sysOperation != null && sysOperation.getIsolationKeyTemplate() != null
                    && !sysOperation.getIsolationKeyTemplate().isEmpty()) {
                sandboxKeyOwnerMap.remove(sysOperation.getIsolationKeyTemplate());
            }
            return sysOperation;
        }
    }

    public SysOperation getSysOperation(String sysOperationId) {
        if (sysOperationId == null) {
            throw ErrorHelper.buildError(
                    StatusCode.SYS_OPERATION_MANAGER_PROCESS_ERROR,
                    "process",
                    "get",
                    "error_msg",
                    "sys_operation_id can not be none"
            );
        }
        return sysOperations.get(sysOperationId);
    }

    public void put(String sysOperationId, Object sysOperation) {
        compatibilityOperations.put(sysOperationId, sysOperation);
    }

    public boolean contains(String sysOperationId) {
        return sysOperations.get(sysOperationId) != null || compatibilityOperations.get(sysOperationId) != null;
    }

    public int size() {
        return sysOperations.size() + compatibilityOperations.size();
    }

    public Object get(String sysOperationId) {
        Object compatibilityValue = compatibilityOperations.get(sysOperationId);
        return compatibilityValue != null ? compatibilityValue : sysOperations.get(sysOperationId);
    }

    Map<String, String> getSandboxKeyOwnerSnapshot() {
        synchronized (registrationLock) {
            return new LinkedHashMap<>(sandboxKeyOwnerMap);
        }
    }
}
