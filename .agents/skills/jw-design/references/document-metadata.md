# Document metadata

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

The [specification index](../../../agent-docs/specs/INDEX.md) groups contracts by directory. Each specification has a YAML header. Copy a nearby header and adjust all fields for the new behavior.

| Field | Meaning |
| --- | --- |
| `title` | Human-readable page title, matching its first heading. |
| `author` | Author of this document, independent of the Java package ownership. |
| `id` | Filename without `.md`. The directory disambiguates identical local numbers. |
| `type` | `S` for a current specification, `F` for a feature record or `B` for a fix record. |
| `modules` | Logical topic IDs from [MODULES.yaml](../../../agent-docs/architecture/MODULES.yaml). |
| `files` | Repository-relative paths to the relevant Java implementation and tests. |
| `commit` | In retrospective records, the full Java commit ID of the change being described. |

A path in `files` is rooted at the repository. A Markdown link is relative to the page itself. A pinned source link records the revision inspected. Update it when a material revision changes the contract. See the [specification outline](../../jw-dev/references/spec-template.md).
