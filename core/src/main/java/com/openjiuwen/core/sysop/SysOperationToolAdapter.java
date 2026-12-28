/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.sysop.result.DownloadFileChunkData;
import com.openjiuwen.core.sysop.result.DownloadFileData;
import com.openjiuwen.core.sysop.result.DownloadFileResult;
import com.openjiuwen.core.sysop.result.DownloadFileStreamResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCodeData;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeStreamResult;
import com.openjiuwen.core.sysop.result.ReadFileChunkData;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.ReadFileStreamResult;
import com.openjiuwen.core.sysop.result.UploadFileChunkData;
import com.openjiuwen.core.sysop.result.UploadFileData;
import com.openjiuwen.core.sysop.result.UploadFileResult;
import com.openjiuwen.core.sysop.result.UploadFileStreamResult;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adapter for converting {@link SysOperation} operations to local-function tools.
 *
 * <p>Mirrors Python's {@code SysOperationToolAdapter} in
 * {@code openjiuwen/core/sys_operation/tool_adapter.py}.</p>
 */
public final class SysOperationToolAdapter {

    private SysOperationToolAdapter() {
    }

    /**
     * Legacy alias for {@link ToolBinding}.
     */
    public record ToolEntry(String toolId, LocalFunction localFunction) {
        public ToolBinding toBinding() {
            return new ToolBinding(toolId, localFunction);
        }
    }

    public static List<ToolBinding> extractTools(SysOperationCard card, SysOperation instance) {
        return buildToolBindings(card, instance);
    }

    private static List<ToolBinding> buildToolBindings(SysOperationCard card, SysOperation instance) {
        List<ToolBinding> tools = new ArrayList<>();
        for (String opType : OperationRegistry.getToolExtractionOperationNames(card.getMode())) {
            BaseOperation subOperation = instance.getOperation(opType);
            if (subOperation == null) {
                continue;
            }
            List<ToolCard> toolCards = subOperation.listTools();
            if (toolCards == null || toolCards.isEmpty()) {
                continue;
            }
            for (ToolCard toolCard : toolCards) {
                String toolId = SysOperationCard.generateToolId(card.getId(), opType, toolCard.getName());
                ToolCard newCard = ToolCard.builder()
                        .id(toolId)
                        .name(toolCard.getName())
                        .description(toolCard.getDescription())
                        .inputParams(toolCard.getInputParams())
                        .properties(toolCard.getProperties())
                        .build();
                List<Method> methods = resolveMethods(subOperation, toolCard.getName());
                if (methods.isEmpty()) {
                    continue;
                }
                LocalFunction localFunction = new OperationTool(newCard, subOperation, methods, opType);
                tools.add(new ToolBinding(toolId, localFunction));
            }
        }
        return tools;
    }

    /** Retains operation identity when an agent runs the tool in an authorized skill sandbox. */
    public static final class OperationTool extends LocalFunction {
        private final String operationType;

        private OperationTool(ToolCard card, BaseOperation operation, List<Method> methods, String operationType) {
            super(card, inputs -> invokeMethod(operation, methods, inputs));
            this.operationType = operationType;
        }

        /**
         * Binds this tool to an authorized sandbox operation.
         *
         * @param target sandbox that will execute the tool call
         * @return function bound to that sandbox
         */
        public LocalFunction bind(SysOperation target) {
            BaseOperation operation = target.getOperation(operationType);
            if (operation == null || operation.getMode() != OperationMode.SANDBOX) {
                throw new IllegalStateException("Sandbox operation unavailable: " + operationType);
            }
            var methods = resolveMethods(operation, getCard().getName());
            return new OperationTool(getCard(), operation, methods, operationType);
        }

        @Override
        protected Object adaptInvokeResult(Object result, Map<String, Object> inputs) {
            return collectStreamResult(result, getCard().getName(), inputs);
        }
    }

    public static String getToolIdPrefix(String sysOperationId) {
        return sysOperationId + ".";
    }

    public static List<String> getToolIdPrefix(List<String> sysOperationIds) {
        return sysOperationIds.stream().map(SysOperationToolAdapter::getToolIdPrefix).toList();
    }

    private static Object invokeMethod(BaseOperation target, List<Method> methods, Map<String, Object> inputs) {
        Method method = selectMethod(methods, inputs);
        try {
            return adaptResult(method.invoke(target, resolveArguments(method, inputs)));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Cannot invoke operation method " + method.getName()
                    + " with inputs " + inputs, exception);
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("Cannot access operation method " + method.getName(), exception);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("Operation method failed: " + method.getName(), cause);
        }
    }

    private static List<Method> resolveMethods(BaseOperation operation, String methodName) {
        String javaName = BaseOperation.snakeToCamel(methodName);
        List<Method> methods = new ArrayList<>();
        for (Method method : operation.getClass().getMethods()) {
            if (method.getName().equals(javaName) || method.getName().equals(methodName)) {
                methods.add(method);
            }
        }
        return methods;
    }

    private static Method selectMethod(List<Method> methods, Map<String, Object> inputs) {
        Method bestMethod = null;
        int bestScore = Integer.MIN_VALUE;
        for (Method method : methods) {
            try {
                resolveArguments(method, inputs);
            } catch (IllegalArgumentException exception) {
                continue;
            }
            int score = compatibilityScore(method, inputs);
            if (score > bestScore) {
                bestScore = score;
                bestMethod = method;
            }
        }
        if (bestMethod == null) {
            throw new IllegalArgumentException("No compatible operation method for inputs " + inputs);
        }
        return bestMethod;
    }

    private static int compatibilityScore(Method method, Map<String, Object> inputs) {
        int score = 0;
        for (Parameter parameter : method.getParameters()) {
            if (inputs == null || !inputs.containsKey(parameter.getName())) {
                continue;
            }
            Object value = inputs.get(parameter.getName());
            Class<?> targetType = wrapPrimitive(parameter.getType());
            if (value != null && targetType.isInstance(value)) {
                score += 3;
            } else {
                score += 1;
            }
        }
        return score;
    }

    private static Object[] resolveArguments(Method method, Map<String, Object> inputs) {
        Parameter[] parameters = method.getParameters();
        if (parameters.length == 0) {
            return new Object[0];
        }
        if (parameters.length == 1 && Map.class.isAssignableFrom(parameters[0].getType())) {
            return new Object[]{inputs};
        }
        Object[] args = new Object[parameters.length];
        for (int index = 0; index < parameters.length; index += 1) {
            Parameter parameter = parameters[index];
            Object value = inputs == null ? null : inputs.get(parameter.getName());
            if (value == null) {
                value = defaultValue(parameter.getType());
            } else {
                value = convertArgument(value, parameter.getType());
            }
            args[index] = value;
        }
        return args;
    }

    private static Object convertArgument(Object value, Class<?> targetType) {
        Class<?> expectedType = wrapPrimitive(targetType);
        if (value == null || expectedType.isInstance(value)) {
            return value;
        }
        if (targetType.isEnum() && value instanceof String text) {
            return convertEnumValue(targetType, text);
        }
        throw new IllegalArgumentException("Value " + value + " is not compatible with "
                + targetType.getSimpleName());
    }

    private static Object convertEnumValue(Class<?> targetType, String value) {
        try {
            Method fromValue = targetType.getMethod("fromValue", String.class);
            return fromValue.invoke(null, value);
        } catch (NoSuchMethodException exception) {
            // Fall through to enum-name matching for enum types without a Python literal helper.
        } catch (IllegalAccessException | InvocationTargetException exception) {
            throw new IllegalArgumentException("Cannot convert enum value " + value
                    + " to " + targetType.getSimpleName(), exception);
        }
        for (Object constant : targetType.getEnumConstants()) {
            Enum<?> enumValue = (Enum<?>) constant;
            if (enumValue.name().equalsIgnoreCase(value)) {
                return enumValue;
            }
        }
        throw new IllegalArgumentException("No enum constant " + targetType.getSimpleName() + " for value " + value);
    }

    private static Class<?> wrapPrimitive(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == char.class) {
            return Character.class;
        }
        return type;
    }

    private static Object adaptResult(Object result) {
        if (result instanceof Flow.Publisher<?> publisher) {
            return publisherIterator(publisher);
        }
        return result;
    }

    private static Iterator<Object> publisherIterator(Flow.Publisher<?> publisher) {
        Object end = new Object();
        BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        @SuppressWarnings({"rawtypes", "unchecked"})
        Flow.Publisher<Object> typedPublisher = (Flow.Publisher) publisher;
        typedPublisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Object item) {
                queue.offer(item);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                queue.offer(end);
            }

            @Override
            public void onComplete() {
                queue.offer(end);
            }
        });
        return new Iterator<>() {
            private Object next;
            private boolean finished;

            @Override
            public boolean hasNext() {
                if (finished) {
                    return false;
                }
                if (next != null) {
                    return true;
                }
                next = takeNext();
                if (next != end) {
                    return true;
                }
                finished = true;
                Throwable throwable = error.get();
                if (throwable != null) {
                    throw new IllegalStateException("Stream publisher failed", throwable);
                }
                return false;
            }

            @Override
            public Object next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Object value = next;
                next = null;
                return value;
            }

            private Object takeNext() {
                try {
                    return queue.take();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for stream publisher", exception);
                }
            }
        };
    }

    private static Object collectStreamResult(Object result, String toolName, Map<String, Object> inputs) {
        Iterator<?> iterator = streamIterator(result);
        if (iterator == null) {
            return result;
        }
        List<Object> chunks = new ArrayList<>();
        while (iterator.hasNext()) {
            chunks.add(iterator.next());
        }
        return aggregateStreamChunks(chunks, toolName, inputs);
    }

    private static Iterator<?> streamIterator(Object result) {
        if (result instanceof Iterator<?> iterator) {
            return iterator;
        }
        if (result instanceof Flow.Publisher<?> publisher) {
            return publisherIterator(publisher);
        }
        return null;
    }

    private static Object aggregateStreamChunks(List<Object> chunks, String toolName, Map<String, Object> inputs) {
        Object first = firstNonNull(chunks);
        if (first instanceof ExecuteCmdStreamResult || "execute_cmd_stream".equals(toolName)) {
            return aggregateExecuteCmd(chunks, inputs);
        }
        if (first instanceof ExecuteCodeStreamResult || "execute_code_stream".equals(toolName)) {
            return aggregateExecuteCode(chunks, inputs);
        }
        if (first instanceof ReadFileStreamResult || "read_file_stream".equals(toolName)) {
            return aggregateReadFile(chunks, inputs);
        }
        if (first instanceof UploadFileStreamResult || "upload_file_stream".equals(toolName)) {
            return aggregateUploadFile(chunks, inputs);
        }
        if (first instanceof DownloadFileStreamResult || "download_file_stream".equals(toolName)) {
            return aggregateDownloadFile(chunks, inputs);
        }
        return chunks;
    }

    private static ExecuteCmdResult aggregateExecuteCmd(List<Object> chunks, Map<String, Object> inputs) {
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Integer exitCode = null;
        int code = StatusCode.SUCCESS.getCode();
        String message = "Command executed successfully";
        for (Object chunk : chunks) {
            if (!(chunk instanceof ExecuteCmdStreamResult streamResult)) {
                continue;
            }
            if (streamResult.getCode() != StatusCode.SUCCESS.getCode()) {
                code = streamResult.getCode();
                message = streamResult.getMessage();
            }
            ExecuteCmdChunkData data = streamResult.getData();
            if (data == null) {
                continue;
            }
            if (data.getExitCode() != null) {
                exitCode = data.getExitCode();
            }
            appendChunkText(stdout, stderr, data.getType(), data.getText());
        }
        ExecuteCmdResult result = new ExecuteCmdResult();
        result.setCode(code);
        result.setMessage(message);
        result.setData(ExecuteCmdData.builder()
                .command(stringInput(inputs, "command"))
                .cwd(cwdInput(inputs))
                .exitCode(exitCode)
                .stdout(stdout.toString())
                .stderr(stderr.toString())
                .shellType(stringInput(inputs, "shellType", "shell_type"))
                .build());
        return result;
    }

    private static ExecuteCodeResult aggregateExecuteCode(List<Object> chunks, Map<String, Object> inputs) {
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Integer exitCode = null;
        int code = StatusCode.SUCCESS.getCode();
        String message = StatusCode.SUCCESS.getErrmsg();
        for (Object chunk : chunks) {
            if (!(chunk instanceof ExecuteCodeStreamResult streamResult)) {
                continue;
            }
            if (streamResult.getCode() != StatusCode.SUCCESS.getCode()) {
                code = streamResult.getCode();
                message = streamResult.getMessage();
            }
            ExecuteCodeChunkData data = streamResult.getData();
            if (data == null) {
                continue;
            }
            if (data.getExitCode() != null) {
                exitCode = data.getExitCode();
            }
            appendChunkText(stdout, stderr, data.getType(), data.getText());
        }
        ExecuteCodeResult result = new ExecuteCodeResult();
        result.setCode(code);
        result.setMessage(message);
        result.setData(ExecuteCodeData.builder()
                .codeContent(stringInput(inputs, "code"))
                .language(stringInput(inputs, "language"))
                .exitCode(exitCode)
                .stdout(stdout.toString())
                .stderr(stderr.toString())
                .build());
        return result;
    }

    private static ReadFileResult aggregateReadFile(List<Object> chunks, Map<String, Object> inputs) {
        String path = stringInput(inputs, "path");
        String mode = stringInput(inputs, "mode");
        StringBuilder text = new StringBuilder();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean isBinary = false;
        int code = StatusCode.SUCCESS.getCode();
        String message = StatusCode.SUCCESS.getErrmsg();
        for (Object chunk : chunks) {
            if (!(chunk instanceof ReadFileStreamResult streamResult)) {
                continue;
            }
            if (streamResult.getCode() != StatusCode.SUCCESS.getCode()) {
                code = streamResult.getCode();
                message = streamResult.getMessage();
            }
            ReadFileChunkData data = streamResult.getData();
            if (data == null) {
                continue;
            }
            if (data.getPath() != null && !data.getPath().isBlank()) {
                path = data.getPath();
            }
            if (data.getMode() != null && !data.getMode().isBlank()) {
                mode = data.getMode();
            }
            Object content = data.getChunkContent();
            if (content instanceof byte[] chunkBytes) {
                isBinary = true;
                bytes.writeBytes(chunkBytes);
            } else if (content != null) {
                text.append(content);
            }
        }
        ReadFileResult result = new ReadFileResult();
        result.setCode(code);
        result.setMessage(message);
        result.setData(ReadFileData.builder()
                .path(path)
                .mode(mode)
                .content(isBinary ? bytes.toByteArray() : text.toString())
                .build());
        return result;
    }

    private static UploadFileResult aggregateUploadFile(List<Object> chunks, Map<String, Object> inputs) {
        String localPath = stringInput(inputs, "localPath", "local_path");
        String targetPath = stringInput(inputs, "targetPath", "target_path");
        int size = 0;
        int code = StatusCode.SUCCESS.getCode();
        String message = StatusCode.SUCCESS.getErrmsg();
        for (Object chunk : chunks) {
            if (!(chunk instanceof UploadFileStreamResult streamResult)) {
                continue;
            }
            if (streamResult.getCode() != StatusCode.SUCCESS.getCode()) {
                code = streamResult.getCode();
                message = streamResult.getMessage();
            }
            UploadFileChunkData data = streamResult.getData();
            if (data == null) {
                continue;
            }
            if (data.getLocalPath() != null) {
                localPath = data.getLocalPath();
            }
            if (data.getTargetPath() != null) {
                targetPath = data.getTargetPath();
            }
            size += Math.max(data.getChunkSize(), 0);
        }
        UploadFileResult result = new UploadFileResult();
        result.setCode(code);
        result.setMessage(message);
        result.setData(UploadFileData.builder()
                .localPath(localPath)
                .targetPath(targetPath)
                .size(size)
                .build());
        return result;
    }

    private static DownloadFileResult aggregateDownloadFile(List<Object> chunks, Map<String, Object> inputs) {
        String sourcePath = stringInput(inputs, "sourcePath", "source_path");
        String localPath = stringInput(inputs, "localPath", "local_path");
        int size = 0;
        int code = StatusCode.SUCCESS.getCode();
        String message = StatusCode.SUCCESS.getErrmsg();
        for (Object chunk : chunks) {
            if (!(chunk instanceof DownloadFileStreamResult streamResult)) {
                continue;
            }
            if (streamResult.getCode() != StatusCode.SUCCESS.getCode()) {
                code = streamResult.getCode();
                message = streamResult.getMessage();
            }
            DownloadFileChunkData data = streamResult.getData();
            if (data == null) {
                continue;
            }
            if (data.getSourcePath() != null) {
                sourcePath = data.getSourcePath();
            }
            if (data.getLocalPath() != null) {
                localPath = data.getLocalPath();
            }
            size += Math.max(data.getChunkSize(), 0);
        }
        DownloadFileResult result = new DownloadFileResult();
        result.setCode(code);
        result.setMessage(message);
        result.setData(DownloadFileData.builder()
                .sourcePath(sourcePath)
                .localPath(localPath)
                .size(size)
                .build());
        return result;
    }

    private static void appendChunkText(StringBuilder stdout, StringBuilder stderr, String type, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if ("stderr".equals(type)) {
            stderr.append(text);
            return;
        }
        stdout.append(text);
    }

    private static Object firstNonNull(List<Object> chunks) {
        for (Object chunk : chunks) {
            if (chunk != null) {
                return chunk;
            }
        }
        return null;
    }

    private static String cwdInput(Map<String, Object> inputs) {
        String cwd = stringInput(inputs, "cwd");
        return cwd == null || cwd.isBlank() ? "." : cwd;
    }

    private static String stringInput(Map<String, Object> inputs, String... keys) {
        if (inputs == null) {
            return null;
        }
        for (String key : keys) {
            Object value = inputs.get(key);
            if (value != null) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == double.class) {
            return 0.0d;
        }
        if (type == char.class) {
            return '\0';
        }
        return null;
    }

    /**
     * Mirrors Python's tuple {@code (tool_id, LocalFunction)} from
     * {@code openjiuwen/core/sys_operation/tool_adapter.py}.
     */
    public record ToolBinding(String toolId, LocalFunction localFunction) {
    }
}
