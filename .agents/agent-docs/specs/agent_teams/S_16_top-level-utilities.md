---
title: "Team display time and worktree names"
author: antonjli
id: S_16_top-level-utilities
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/timefmt/TimeFormat.java
  - core/src/main/java/com/openjiuwen/agentteams/worktree/SlugValidator.java
  - core/src/test/java/com/openjiuwen/agentteams/timefmt/TimeFormatCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/worktree/SlugValidatorCompatibilityTest.java
---

# Team display time and worktree names

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/timefmt/TimeFormat.java), GitCode, 2026 (code repository).

Two utilities translate values for external consumers. Display formatting loses time precision. A worktree slug can have a different representation when converted into a branch name.

## Relative time

In the English fixture, negative deltas and deltas under ten seconds display as `just now`. Ten seconds displays as `10s ago` and one minute as `1m ago`. Preserve the original timestamps for ordering. Restore the language setting after a formatting test.

## Slugs and branches

A valid slash-separated slug can be accepted while a dot segment is rejected. Branch-name generation replaces the slashes. Keep the original slug alongside the derived branch name when tracing [Member worktree recovery and cleanup](S_18_member-worktrees.md).

## Implementation and regression checks

[`TimeFormat`](../../../../core/src/main/java/com/openjiuwen/agentteams/timefmt/TimeFormat.java) · [`SlugValidator`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/SlugValidator.java)

- [`TimeFormatCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/timefmt/TimeFormatCompatibilityTest.java) · `justNowBucket_negativeDelta`
- [`TimeFormatCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/timefmt/TimeFormatCompatibilityTest.java) · `justNowBucket_under10Seconds`
- [`TimeFormatCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/timefmt/TimeFormatCompatibilityTest.java) · `secondsAgoBucket_10Seconds`
- [`TimeFormatCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/timefmt/TimeFormatCompatibilityTest.java) · `minutesAgoBucket_1Minute`
- [`SlugValidatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/SlugValidatorCompatibilityTest.java) · `shouldValidateSlugWithSlashes`
- [`SlugValidatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/SlugValidatorCompatibilityTest.java) · `shouldRejectDotSegment`
- [`SlugValidatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/SlugValidatorCompatibilityTest.java) · `shouldReplaceSlashesInBranchName`
