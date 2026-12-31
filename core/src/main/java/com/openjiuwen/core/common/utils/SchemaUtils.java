/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.common.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.exception.ValidationError;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors Python's {@code SchemaUtils} in
 * {@code openjiuwen/core/common/utils/schema_utils.py}.
 *
 * <p>Schema utility class for handling JSON Schema validation, data formatting,
 * and default value population. Uses Jackson for JSON processing. Provides:
 * <ul>
 *   <li>{@link #formatWithSchema} — format data according to schema, filling defaults</li>
 *   <li>{@link #validateWithSchema} — validate data against a JSON Schema</li>
 *   <li>{@link #getSchemaDict} — extract schema from a class via Jackson</li>
 * </ul>
 */
public final class SchemaUtils {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SchemaUtils() {
    }

    /**
     * Format data according to the provided JSON Schema, filling in default values
     * for missing properties.
     *
     * @param data   the data to format (may be null)
     * @param schema JSON Schema dictionary
     * @return formatted data with defaults populated
     * @throws ValidationError if data is null or cannot be formatted
     */
    public static Map<String, Object> formatWithSchema(Map<String, Object> data,
                                                       Map<String, Object> schema) {
        return formatWithSchema(data, schema, false, false);
    }

    /**
     * Format data according to the provided JSON Schema, optionally skipping
     * validation while still applying defaults.
     */
    public static Map<String, Object> formatWithSchema(Map<String, Object> data,
                                                       Map<String, Object> schema,
                                                       boolean skipValidate) {
        return formatWithSchema(data, schema, false, skipValidate);
    }

    /**
     * Format data according to the provided JSON Schema, optionally removing null
     * values and/or skipping validation.
     *
     * @param data          the data to format
     * @param schema        JSON Schema dictionary
     * @param skipNoneValue if true, recursively remove null values before formatting
     * @param skipValidate  if true, skip schema validation
     * @return formatted data with defaults populated
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> formatWithSchema(Map<String, Object> data,
                                                       Map<String, Object> schema,
                                                       boolean skipNoneValue,
                                                       boolean skipValidate) {
        if (data == null) {
            throw new ValidationError(StatusCode.SCHEMA_FORMAT_INVALID,
                    null, null, null,
                    Map.of("reason", "data is null", "data", "null"));
        }

        try {
            Map<String, Object> newData = skipNoneValue ? removeNoneValues(data) : data;
            Map<String, Object> dataWithDefaults = applyDefaults(newData == null ? Map.of() : newData, schema);

            if (!skipValidate) {
                validateWithSchema(dataWithDefaults, schema);
            }

            return dataWithDefaults;
        } catch (ValidationError e) {
            throw e;
        } catch (Exception e) {
            throw new ValidationError(StatusCode.SCHEMA_FORMAT_INVALID,
                    null, null, e,
                    Map.of("reason", e.getMessage(), "data", String.valueOf(data)));
        }
    }

    /**
     * Validate data against a JSON Schema dictionary.
     * <p>
     * Performs basic structural validation: required fields, type checking,
     * string constraints (minLength, maxLength), numeric constraints (minimum, maximum).
     *
     * @param data   the data to validate
     * @param schema JSON Schema dictionary
     * @throws ValidationError if validation fails
     */
    @SuppressWarnings("unchecked")
    public static void validateWithSchema(Map<String, Object> data,
                                          Map<String, Object> schema) {
        if (data == null) {
            throw new ValidationError(StatusCode.SCHEMA_VALIDATE_INVALID,
                    null, null, null,
                    Map.of("reason", "data is null", "data", "null"));
        }

        try {
            Map<String, Object> properties = getMapOrEmpty(schema, "properties");
            List<String> required = getListOrEmpty(schema, "required");

            validateExtraFields(data, schema, properties);

            // Check required fields
            for (String field : required) {
                if (!data.containsKey(field)) {
                    throw new IllegalArgumentException(
                            "Missing required field: " + field);
                }
            }

            // Validate field constraints
            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                String fieldName = entry.getKey();
                if (!data.containsKey(fieldName)) {
                    continue;
                }

                Object value = data.get(fieldName);
                if (value == null && !required.contains(fieldName)) {
                    continue;
                }
                Map<String, Object> fieldSchema = (Map<String, Object>) entry.getValue();
                validateField(fieldName, value, fieldSchema);
            }
        } catch (ValidationError e) {
            throw e;
        } catch (Exception e) {
            throw new ValidationError(StatusCode.SCHEMA_VALIDATE_INVALID,
                    null, null, e,
                    Map.of("reason", e.getMessage(), "data", String.valueOf(data)));
        }
    }

    private static void validateExtraFields(Map<String, Object> data, Map<String, Object> schema,
                                            Map<String, Object> properties) {
        // Python SchemaUtils uses Pydantic's extra="forbid" default for declared properties.
        if (!schema.containsKey("properties")
                || !Boolean.FALSE.equals(schema.getOrDefault("additionalProperties", false))) {
            return;
        }
        for (String field : data.keySet()) {
            if (!properties.containsKey(field)) {
                throw new IllegalArgumentException("Extra field is not permitted: " + field);
            }
        }
    }

    /**
     * Get a schema dictionary representation from a Java class using Jackson.
     *
     * @param clazz the class to introspect
     * @return JSON Schema-like dictionary
     */
    public static Map<String, Object> getSchemaDict(Class<?> clazz) {
        if (clazz == null) {
            return null;
        }

        try {
            JsonNode schemaNode = MAPPER.valueToTree(
                    MAPPER.getSerializationConfig()
                            .introspect(MAPPER.constructType(clazz)));
            // Build a simple schema from the class fields
            return buildSchemaFromClass(clazz);
        } catch (Exception e) {
            return buildSchemaFromClass(clazz);
        }
    }

    /**
     * Convert a JSON Schema dictionary to a lightweight dynamic schema model.
     *
     * <p>Mirrors Python's {@code SchemaUtils.get_schema_class} in
     * {@code openjiuwen/core/common/utils/schema_utils.py} for JSON object
     * schemas used by the translated tests.</p>
     *
     * @param schema JSON Schema dictionary
     * @return a dynamic schema model class, or null when schema is null
     */
    public static DynamicSchemaModelClass getSchemaClass(Map<String, Object> schema) {
        if (schema == null) {
            return null;
        }
        return new DynamicSchemaModelClass(schema);
    }

    /**
     * Format data using a dynamic schema model, filling defaults and preserving
     * original alias names in the returned map.
     *
     * @param data input values
     * @param schema dynamic schema model class
     * @return formatted map using schema aliases
     */
    public static Map<String, Object> formatWithSchema(Map<String, Object> data,
                                                       DynamicSchemaModelClass schema) {
        if (schema == null) {
            throw new ValidationError(StatusCode.SCHEMA_FORMAT_INVALID,
                    null, null, null,
                    Map.of("reason", "schema is null", "data", String.valueOf(data)));
        }
        try {
            return schema.newInstance(data).modelDump(true);
        } catch (ValidationError e) {
            throw e;
        } catch (Exception e) {
            throw new ValidationError(StatusCode.SCHEMA_FORMAT_INVALID,
                    null, null, e,
                    Map.of("reason", e.getMessage(), "data", String.valueOf(data)));
        }
    }

    // ==================== Internal helpers ====================

    /**
     * Lightweight Java counterpart for a Python Pydantic model class generated
     * from a JSON Schema dictionary.
     */
    public static final class DynamicSchemaModelClass {
        private final Map<String, Object> schema;
        private final Map<String, FieldSpec> fields;
        private final boolean allowExtra;

        private DynamicSchemaModelClass(Map<String, Object> schema) {
            this.schema = deepCopyMap(schema);
            this.fields = buildFieldSpecs(this.schema);
            this.allowExtra = Boolean.TRUE.equals(this.schema.get("additionalProperties"));
        }

        public DynamicSchemaModel newInstance(Map<String, Object> data) {
            Map<String, Object> input = data == null ? Collections.emptyMap() : data;
            Map<String, Object> values = new LinkedHashMap<>();

            for (FieldSpec field : fields.values()) {
                Object value;
                if (input.containsKey(field.alias())) {
                    value = input.get(field.alias());
                } else if (input.containsKey(field.name())) {
                    value = input.get(field.name());
                } else if (field.schema().containsKey("default")) {
                    value = copyDefaultValue(field.schema().get("default"));
                } else if (field.required()) {
                    throw new ValidationError(StatusCode.SCHEMA_VALIDATE_INVALID,
                            null, null, null,
                            Map.of("reason", "Missing required field: " + field.alias(), "data", input.toString()));
                } else {
                    value = null;
                }

                if (value != null) {
                    validateField(field.alias(), value, field.schema());
                }
                values.put(field.name(), value);
            }

            if (!allowExtra) {
                for (String key : input.keySet()) {
                    if (!isKnownField(key)) {
                        throw new ValidationError(StatusCode.SCHEMA_VALIDATE_INVALID,
                                null, null, null,
                                Map.of("reason", "Extra field not permitted: " + key, "data", input.toString()));
                    }
                }
            }

            return new DynamicSchemaModel(fields, values);
        }

        public Map<String, Object> getOriginalSchema() {
            return deepCopyMap(schema);
        }

        private boolean isKnownField(String key) {
            for (FieldSpec field : fields.values()) {
                if (field.name().equals(key) || field.alias().equals(key)) {
                    return true;
                }
            }
            return false;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, FieldSpec> buildFieldSpecs(Map<String, Object> schema) {
            Map<String, Object> properties = getMapOrEmpty(schema, "properties");
            List<String> required = getListOrEmpty(schema, "required");
            Map<String, FieldSpec> specs = new LinkedHashMap<>();

            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                String alias = entry.getKey();
                String name = sanitizeFieldName(alias, properties);
                Map<String, Object> fieldSchema = entry.getValue() instanceof Map
                        ? new LinkedHashMap<>((Map<String, Object>) entry.getValue())
                        : new LinkedHashMap<>();
                specs.put(name, new FieldSpec(name, alias, required.contains(alias), fieldSchema));
            }

            return specs;
        }

        private static String sanitizeFieldName(String fieldName, Map<String, Object> properties) {
            if (!fieldName.startsWith("_")) {
                return fieldName;
            }
            String sanitized = fieldName.replaceFirst("^_+", "");
            if (sanitized.isEmpty() || properties.containsKey(sanitized)) {
                return "field" + fieldName;
            }
            return sanitized;
        }
    }

    /**
     * Lightweight Java counterpart for a Python Pydantic model instance.
     */
    public static final class DynamicSchemaModel {
        private final Map<String, FieldSpec> fields;
        private final Map<String, Object> values;

        private DynamicSchemaModel(Map<String, FieldSpec> fields, Map<String, Object> values) {
            this.fields = new LinkedHashMap<>(fields);
            this.values = new LinkedHashMap<>(values);
        }

        public Object get(String fieldName) {
            return values.get(fieldName);
        }

        public Map<String, Object> modelDump() {
            return modelDump(false);
        }

        public Map<String, Object> modelDump(boolean byAlias) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, FieldSpec> entry : fields.entrySet()) {
                String outputName = byAlias ? entry.getValue().alias() : entry.getValue().name();
                result.put(outputName, copyDefaultValue(values.get(entry.getKey())));
            }
            return result;
        }
    }

    private record FieldSpec(String name, String alias, boolean required, Map<String, Object> schema) {
    }

    /**
     * Apply default values from schema to data for missing fields.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> applyDefaults(Map<String, Object> data,
                                                     Map<String, Object> schema) {
        Map<String, Object> result = new LinkedHashMap<>(data);
        Map<String, Object> properties = getMapOrEmpty(schema, "properties");

        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String fieldName = entry.getKey();
            Map<String, Object> fieldSchema = (Map<String, Object>) entry.getValue();

            if (!result.containsKey(fieldName) && fieldSchema.containsKey("default")) {
                Object defaultValue = fieldSchema.get("default");
                // Deep copy mutable defaults
                result.put(fieldName, copyDefaultValue(defaultValue));
            }
        }

        return result;
    }

    @SuppressWarnings("unchecked")
    private static Object copyDefaultValue(Object defaultValue) {
        if (defaultValue instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) defaultValue);
        } else if (defaultValue instanceof List) {
            return new ArrayList<>((List<?>) defaultValue);
        }
        return defaultValue;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Map) {
                copy.put(entry.getKey(), deepCopyMap((Map<String, Object>) value));
            } else if (value instanceof List) {
                copy.put(entry.getKey(), new ArrayList<>((List<?>) value));
            } else {
                copy.put(entry.getKey(), value);
            }
        }
        return copy;
    }

    /**
     * Validate a single field value against its schema constraints.
     */
    @SuppressWarnings("unchecked")
    private static void validateField(String fieldName, Object value,
                                      Map<String, Object> fieldSchema) {
        String type = (String) fieldSchema.get("type");
        if (type == null) {
            return;
        }

        // Type checking
        switch (type) {
            case "string" -> {
                if (!(value instanceof String)) {
                    throw new IllegalArgumentException("Input should be a valid string");
                }
                validateStringConstraints(fieldName, (String) value, fieldSchema);
            }
            case "integer" -> {
                if (!(value instanceof Number)) {
                    if (value instanceof String) {
                        throw new IllegalArgumentException(
                                "Input should be a valid integer, unable to parse string as an integer");
                    }
                    throw new IllegalArgumentException("Input should be a valid integer");
                }
                validateNumericConstraints(fieldName, ((Number) value).doubleValue(), fieldSchema);
            }
            case "number" -> {
                if (!(value instanceof Number)) {
                    if (value instanceof String) {
                        throw new IllegalArgumentException(
                                "Input should be a valid number, unable to parse string as a number");
                    }
                    throw new IllegalArgumentException("Input should be a valid number");
                }
                validateNumericConstraints(fieldName, ((Number) value).doubleValue(), fieldSchema);
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) {
                    throw new IllegalArgumentException("Input should be a valid boolean");
                }
            }
            case "array" -> {
                if (!(value instanceof List)) {
                    throw new IllegalArgumentException("Input should be a valid array");
                }
                validateArrayConstraints(fieldName, (List<?>) value, fieldSchema);
            }
            case "object" -> {
                if (!(value instanceof Map)) {
                    throw new IllegalArgumentException("Input should be a valid object");
                }
            }
            default -> { /* no-op for unknown types */ }
        }
    }

    private static void validateStringConstraints(String fieldName, String value,
                                                  Map<String, Object> fieldSchema) {
        Integer minLength = getIntOrNull(fieldSchema, "minLength");
        Integer maxLength = getIntOrNull(fieldSchema, "maxLength");

        if (minLength != null && value.length() < minLength) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' length " + value.length() +
                            " is less than minLength " + minLength);
        }
        if (maxLength != null && value.length() > maxLength) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' length " + value.length() +
                            " exceeds maxLength " + maxLength);
        }
    }

    private static void validateNumericConstraints(String fieldName, double value,
                                                   Map<String, Object> fieldSchema) {
        Number minimum = (Number) fieldSchema.get("minimum");
        Number maximum = (Number) fieldSchema.get("maximum");

        if (minimum != null && value < minimum.doubleValue()) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' value " + value +
                            " is less than minimum " + minimum);
        }
        if (maximum != null && value > maximum.doubleValue()) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' value " + value +
                            " exceeds maximum " + maximum);
        }
    }

    private static void validateArrayConstraints(String fieldName, List<?> value,
                                                 Map<String, Object> fieldSchema) {
        Integer minItems = getIntOrNull(fieldSchema, "minItems");
        Integer maxItems = getIntOrNull(fieldSchema, "maxItems");

        if (minItems != null && value.size() < minItems) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' size " + value.size() +
                            " is less than minItems " + minItems);
        }
        if (maxItems != null && value.size() > maxItems) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' size " + value.size() +
                            " exceeds maxItems " + maxItems);
        }
    }

    /**
     * Build a basic schema dictionary from class fields via reflection.
     */
    private static Map<String, Object> buildSchemaFromClass(Class<?> clazz) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("title", clazz.getSimpleName());

        Map<String, Object> properties = new LinkedHashMap<>();
        for (var field : clazz.getDeclaredFields()) {
            Map<String, Object> fieldSchema = new LinkedHashMap<>();
            Class<?> fieldType = field.getType();

            if (fieldType == String.class) {
                fieldSchema.put("type", "string");
            } else if (fieldType == int.class || fieldType == Integer.class
                    || fieldType == long.class || fieldType == Long.class) {
                fieldSchema.put("type", "integer");
            } else if (fieldType == double.class || fieldType == Double.class
                    || fieldType == float.class || fieldType == Float.class) {
                fieldSchema.put("type", "number");
            } else if (fieldType == boolean.class || fieldType == Boolean.class) {
                fieldSchema.put("type", "boolean");
            } else if (List.class.isAssignableFrom(fieldType)) {
                fieldSchema.put("type", "array");
            } else if (Map.class.isAssignableFrom(fieldType)) {
                fieldSchema.put("type", "object");
            } else {
                fieldSchema.put("type", "object");
            }

            properties.put(field.getName(), fieldSchema);
        }

        schema.put("properties", properties);
        return schema;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getMapOrEmpty(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    private static List<String> getListOrEmpty(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof List) {
            return (List<String>) value;
        }
        return Collections.emptyList();
    }

    private static Integer getIntOrNull(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return null;
    }

    // ==================== Null-value cleaning ====================

    /**
     * Recursively remove null values from a data structure.
     * <p>
     * Traverses through maps and lists, removing any null values while
     * preserving the structure for non-null values.
     *
     * @param data the input map to clean
     * @return a new map without null values, or null if all values were null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> removeNoneValues(Map<String, Object> data) {
        if (data == null) {
            return null;
        }
        Map<String, Object> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            Object cleanedValue = removeNoneValue(entry.getValue());
            if (cleanedValue != null) {
                cleaned.put(entry.getKey(), cleanedValue);
            }
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    /**
     * Recursively clean a single value.
     */
    @SuppressWarnings("unchecked")
    private static Object removeNoneValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map) {
            Map<String, Object> mapValue = (Map<String, Object>) value;
            Map<String, Object> cleaned = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : mapValue.entrySet()) {
                Object cv = removeNoneValue(entry.getValue());
                if (cv != null) {
                    cleaned.put(entry.getKey(), cv);
                }
            }
            return cleaned.isEmpty() ? null : cleaned;
        }
        if (value instanceof List) {
            List<?> listValue = (List<?>) value;
            List<Object> cleaned = new ArrayList<>();
            for (Object item : listValue) {
                Object cv = removeNoneValue(item);
                if (cv != null) {
                    cleaned.add(cv);
                }
            }
            return cleaned.isEmpty() ? null : cleaned;
        }
        return value;
    }
}
