# SocialHub V242 — Threads Reliability Patch
Base: a1055e6431a6b33da8b61b88178435bcabbc25f1 (uploaded archive). This is a partial overlay, NOT a complete backend.

Changes:
- Scheduled Sheet path only: retry transient parent creation failure at most once (HTTP 500/502/503/504 or HTTP timeout); total parent attempts still capped at 3 including the existing 4279004 policy. No recreation of children. An unused remote container may remain after timeout.
- Classify transient pre-publish failures as terminal FAILED with a distinct marker, provided no publish submission started. Existing unknown/other failures and any uncertain publish outcome still stop the run. No automatic job-level retry or reset.
- Skip only these verified FAILED jobs for subsequent already scheduled work; stop after 3 consecutive such failures, or when current pending work drains with failures outstanding. Other review, pacing, approval, identity and writeback guards remain in force. FAILED entries remain visible for operator follow-up; no automated repair of historical NEEDS_REVIEW.
- Recover missing permalink for a known PUBLISHED job via scoped GET-only lookup, at most 3 GET checks in a recovery invocation. If that recovery fails, stop run for review. No re-publish. Report confirmed URL only after database commit. Preserve original sheet-specific writeback permissions.
- No DB migration, frontend, Fanpage, Group, runtime configuration or CD files. Existing 5-minute/rolling-limit policy unchanged; actual cap depends on existing config and admission guard.

Validation:
- Three changed Java source files parsed successfully using JDK 21 compiler parser (syntax only).
- Four isolated policy test methods passed against extracted actual static policy code with a minimal assertion harness, including existing propagation tests. This is NOT a full JUnit/Maven run.
- Full Spring compilation, SQL integration, runtime and live Meta checks NOT run: archive lacks pom.xml and the rest of the backend, environment has JDK 21 instead of project JDK 25, no Maven installed.

Apply only to a clean worktree with the same baseline versions of the two production files. Run targeted Maven tests and verify with the full backend before committing/deploying. Review any historical uncertain jobs separately; do not reset or retry blindly.
