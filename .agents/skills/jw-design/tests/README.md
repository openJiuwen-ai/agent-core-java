# Checking specification references

> Source · openJiuwen contributors, [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents), openJiuwen contributors, GitCode, 2026 (code repository).

Run the [source file](../scripts/CheckSpecs.java) from the repository root with JDK 17. It reads the [specification index](../../../agent-docs/specs/INDEX.md) and the pages under that directory.

```sh
java .agents/skills/jw-design/scripts/CheckSpecs.java
```

The check compares the visible `S_*.md` pages with their relative index links. Each page must have a matching plain `id` line. It compares unquoted Java path list entries in the header with relative inline Markdown links in the body, then checks that the targets exist. Use the [metadata conventions](../references/document-metadata.md) for new entries.

## Regression cases

Try one change at a time in a disposable copy. Keep the actual working tree intact.

| Fixture | Expected result |
| --- | --- |
| Unmodified checkout | Exit zero with no output. |
| Remove every index link for a page | Nonzero exit and the missing page path. |
| Point an index entry at a nonexistent page | Nonzero exit and a stale link diagnostic. |
| Change a page ID without renaming the file | Nonzero exit and a mismatched ID diagnostic. |
| Rename a Java file in the header alone | Nonzero exit with a missing or undeclared path. |

Validation failures raise one `IllegalStateException` listing all detected issues. This lets a Java caller handle the failure and gives the command-line launcher a nonzero exit status.

This lightweight check recognizes the repository's formatting conventions. It does not parse arbitrary Markdown or YAML, verify method names or execute JUnit. Follow the [testing guide](../../jw-testing/SKILL.md) to check actual behavior.
