---
description: Loop performance/security/quality critics against the codebase, delegate fixes to the matching layer agent, and repeat until no major issues remain
argument-hint: [optional scope path or focus area] [optional max-iterations, default 2]
---

# Review Loop

You (the main assistant — the "root shell") are the orchestrator for this entire command. You never fix code yourself in this loop; you dispatch every fix to the correct specialized agent and verify the result. Your job each iteration is: gather findings, triage them, delegate implementation, verify, record, and decide whether to continue.

Arguments: `$ARGUMENTS` — if it names a path/module, scope every critic's review to that area instead of the whole repo. If it includes a number, treat it as the max-iteration cap instead of the default of **2**. Otherwise review the whole repo with the default cap.

## Loop Overview

Repeat the following until convergence or the iteration cap is hit:

1. **Evaluate** — run `performance-critic`, `security-critic`, and `code-improvement-advisor` in parallel against the current code.
2. **Triage** — consolidate their findings into a single ranked list of action items.
3. **Check convergence** — if there are no major items left, stop the loop successfully (skip straight to the final report).
4. **Delegate** — route each action item to the correct implementer agent by hexagonal layer.
5. **Verify** — build and run the test suite after implementations land, before trusting the round's changes.
6. **Record** — append this iteration's full record (evaluated, found, delegated, implemented, verified) to the running report you are building. Do not wait until the end to write this up from memory — capture each iteration's detail immediately after it happens, since context may compact over a long loop.

Then go back to step 1. Code changed, so re-evaluate from scratch — do not reuse a previous iteration's findings as if they still apply.

## Step 1 — Evaluate (parallel, foreground)

Launch all three in a single message, each with `run_in_background: false` so you have every result before triaging:

- `performance-critic` — scoped to `$ARGUMENTS` if given, else the whole project. Ask it to benchmark against the current state and report PASS/FAIL per the CPU/RAM, execution-time-budget, load-balance, cleanup, and integrity criteria it already defines.
- `security-critic` — same scope. Ask for its ranked Critical/High/Medium/Low findings with concrete exploitation scenarios.
- `code-improvement-advisor` — same scope. Ask it to flag SOLID/hexagonal-architecture violations, code smells, and readability issues with before/after snippets.

Brief each agent with exactly what changed since the last iteration (if this isn't iteration 1), so it isn't re-deriving context it doesn't need — but still have it evaluate the *current* state fresh, not just the delta.

## Step 2 — Triage

Build one consolidated list from all three reports. For each item, record: source agent, severity, file/location, and which hexagonal layer it belongs to:

- Core domain/service logic (`core/domain`, `core/service`, `core/ports`) → **core-logic-architect**
- Input adapter (`adapter/in/cli`) → **input-adapter-creator**
- Output adapter (`adapter/out/docker`, `adapter/out/maven`, `adapter/out/console`, `adapter/out/coverage`, `adapter/out/config`) → **output-adapter-writer**
- Pure structural cruft (dead files, leftover directories — not a code-logic fix) → **redundancy-cleaner**

Severity bar for what counts as "major" (drives convergence in step 3):
- **security-critic**: any Critical or High finding.
- **performance-critic**: any FAIL verdict on the hard ceilings (90% CPU/RAM, the `T_run <= T_seq` sanity floor) or the execution-time budget.
- **code-improvement-advisor**: any SOLID/hexagonal-architecture violation or a code smell that risks correctness or maintainability — not pure style nits (naming bikeshedding, optional comment polish). Use judgment; when genuinely unsure whether something is major, treat it as major rather than silently dropping it.

Items below this bar are still worth recording in the report as minor/optional, but they do not block convergence and do not need to be delegated unless trivially bundled with a major fix already touching that file.

## Step 3 — Convergence check

If no major items remain from this iteration's evaluation: stop the loop, and go straight to the Final Report below.

If the iteration cap (`$ARGUMENTS` value, else 2) is reached with major items still outstanding: stop the loop, and say so plainly in the report — do not silently loop forever, and do not fabricate a "converged" result to end early.

## Step 4 — Delegate

For every major item, dispatch an implementation task to its matching agent from the routing table in Step 2, briefed with:
- The exact finding (what the critic/advisor reported, file/method, severity, exploitation scenario or failure detail).
- That this is a targeted fix for a specific reported issue — not an invitation to refactor beyond it.
- Any other item from this same iteration touching the same file, so two agents don't produce conflicting edits to the same code.

Items in different files/layers with no overlap can be dispatched in parallel (one message, multiple `Agent` calls). Items touching the same file must be sequenced, not parallelized.

Do not delegate to a critic/advisor agent to implement its own finding — they report only; implementation always goes to `core-logic-architect`, `input-adapter-creator`, `output-adapter-writer`, or `redundancy-cleaner`.

## Step 5 — Verify

After all of this iteration's delegated fixes land, run the project's build and test suite (`mvn test`, or `mvn package` if you need the packaged jar for a performance re-check). If the build or tests fail because of a fix just applied, treat that as part of this iteration — route the failure back to whichever agent implemented it for a correction before moving on, and note the correction in this iteration's record too.

Never commit or push anything during this loop. Leave all changes in the working tree for the user to review — this command's job is to converge the code, not to decide what ships.

## Step 6 — Record

Immediately after verification, write this iteration's section into the report (see format below). Do this before starting the next iteration's evaluation, not retroactively at the end.

## Final Report

When the loop ends (converged, or cap reached), write the full report to `.claude/review-loop-reports/review-loop-<UTC-timestamp>.md` (create the directory if needed), covering every iteration in order:

```markdown
# Review Loop Report — <date/time>

Scope: <whole repo | $ARGUMENTS path>
Iterations run: N / cap M
Outcome: CONVERGED (no major issues remaining) | CAP REACHED (issues remain — listed below)

## Iteration 1

### Evaluation
- performance-critic: <summary + verdicts>
- security-critic: <summary + findings by severity>
- code-improvement-advisor: <summary + findings>

### Action Items (major)
| # | Source | Severity | Location | Layer | Delegated to |
|---|--------|----------|----------|-------|--------------|
| 1 | security-critic | HIGH | DockerWorkerAdapter#createContainer | adapter-out | output-adapter-writer |
...

### Implementation Results
- Item 1: <what the agent changed, file(s) touched> — verified PASS/FAIL (build/tests)
...

### Minor/Optional Items Noted (not delegated)
- ...

## Iteration 2
... (same structure)

## Final Outcome
- Summary of what was fixed across all iterations.
- Any items still outstanding (if cap was reached), with severity and why they weren't resolved.
- Net before/after comparison if performance-critic's baselines make one meaningful (e.g. T_seq/T_run trend across iterations).
```

After writing the file, present the user a concise chat summary: iterations run, convergence outcome, count of items fixed vs. still outstanding, and the report's file path. Do not paste the entire report into chat — the file is the artifact of record.
