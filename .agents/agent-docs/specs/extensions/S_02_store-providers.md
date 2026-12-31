---
title: "Store provider discovery and registration"
author: antonjli
id: S_02_store-providers
type: S
modules:
  - extensions
files:
  - core/src/main/java/com/openjiuwen/spi/store/KVStoreFactory.java
  - core/src/main/java/com/openjiuwen/spi/store/KVStoreProvider.java
  - core/src/main/java/com/openjiuwen/spi/store/vector/VectorStoreFactory.java
  - core/src/main/java/com/openjiuwen/spi/store/vector/VectorStoreProvider.java
  - core/src/test/java/com/openjiuwen/spi/store/KVStoreFactorySpiTest.java
  - retrieval/src/test/java/com/openjiuwen/spi/store/vector/VectorStoreFactorySpiTest.java
---

# Store provider discovery and registration

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/spi/store/KVStoreFactory.java), GitCode, 2026 (code repository).

The store factories under `com.openjiuwen.spi.store` resolve a type to a provider. Discovery establishes which implementations are available to this JVM. A creation call then supplies configuration to the selected provider.

## What the registry retains

The key-value factory permits explicit registration over an existing type. In the in-memory fixture, two creation calls return different stores. Sharing a provider entry does not imply shared stored data. Check unknown types separately from missing configuration.

## Module boundary

The SPI vector factory in `core` returns the SPI store interface. The retrieval artifact also has a class named `VectorStoreFactory`. Check the import and return type before tracing a retrieval failure. Configuration compatibility is checked at [Knowledge base and index compatibility](../retrieval/S_01_index-compatibility.md).

## Implementation and regression checks

[`KVStoreFactory`](../../../../core/src/main/java/com/openjiuwen/spi/store/KVStoreFactory.java) · [`KVStoreProvider`](../../../../core/src/main/java/com/openjiuwen/spi/store/KVStoreProvider.java) · [`VectorStoreFactory`](../../../../core/src/main/java/com/openjiuwen/spi/store/vector/VectorStoreFactory.java) · [`VectorStoreProvider`](../../../../core/src/main/java/com/openjiuwen/spi/store/vector/VectorStoreProvider.java)

- [`KVStoreFactorySpiTest`](../../../../core/src/test/java/com/openjiuwen/spi/store/KVStoreFactorySpiTest.java) · `discoversInMemoryProvider`
- [`KVStoreFactorySpiTest`](../../../../core/src/test/java/com/openjiuwen/spi/store/KVStoreFactorySpiTest.java) · `registerOverridesExisting`
- [`KVStoreFactorySpiTest`](../../../../core/src/test/java/com/openjiuwen/spi/store/KVStoreFactorySpiTest.java) · `createReturnsDifferentInstances`
- [`KVStoreFactorySpiTest`](../../../../core/src/test/java/com/openjiuwen/spi/store/KVStoreFactorySpiTest.java) · `createUnknownTypeThrows`
- [`VectorStoreFactorySpiTest`](../../../../retrieval/src/test/java/com/openjiuwen/spi/store/vector/VectorStoreFactorySpiTest.java) · `discoversInMemoryProvider`
- [`VectorStoreFactorySpiTest`](../../../../retrieval/src/test/java/com/openjiuwen/spi/store/vector/VectorStoreFactorySpiTest.java) · `createUnknownTypeThrows`
