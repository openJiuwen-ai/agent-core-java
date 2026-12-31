# Java design register

> Source · openJiuwen
> contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69),
> GitCode, 2026 (code repository). Layout adapted
> from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents)
> by the same contributors, GitCode, 2026 (code repository).

This register is reserved for Java decisions and proposals with a traceable source. The initial inventory records
implemented behavior in [specifications](../specs/INDEX.md) and selected changes in
the [history index](../DOCUMENT_HISTORY_INDEX.md). No proposal or approval status has been inferred from source code.

| Directory    | What belongs here                                                       |
|--------------|-------------------------------------------------------------------------|
| `proposals/` | An option with an open design question and links to affected contracts. |
| `active/`    | A selected design with evidence of the decision and work in progress.   |
| `archive/`   | A completed, withdrawn or superseded design with its outcome.           |

| Status | Note                                                                                 | Question it answers                                                                                                  |
|--------|--------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------|
| Active | [Enterprise memory local integration](active/D_20261228_memory-local-integration.md) | How lite retrieval, request-scoped tenant identity, and the local `jiuwen2` HTTP memory path are split and verified. |

Use the [authoring guide](README.md) and [template](../../skills/jw-design/assets/templates/design.md). Link a real
issue or discussion when one exists.
