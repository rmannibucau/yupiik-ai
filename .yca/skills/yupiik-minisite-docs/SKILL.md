---
name: yupiik-minisite-docs
description: Use before editing the Yupiik AI documentation minisite or assessing documentation impact from user-visible changes.
---

1. Read `documentation/src/main/minisite/content/coding-agent/authoring.adoc` for the canonical rules and checks.
2. Name the reader and their immediate question. Decide whether they need a lesson, a procedure, a fact, or an explanation. Find the canonical page before creating another one.
3. Check changed claims against implementation, generated metadata, tests, or an accepted design decision. Edit the source for generated material. Flag missing evidence for review.
4. Make the smallest useful edit. Link to other content instead of repeating it. Preserve published URLs and anchors, and check navigation when moving material.
5. Run deterministic examples and relevant existing site checks when feasible. Report what you verified, what you could not verify, and why any user-visible change needed no documentation update.
