#!/bin/sh
# Entrypoint for build-runner's worker image.
#
# Receives one argument per TestUnit#qualifiedName() in the batch (a bare
# "org.example.FooTest" for a class-level unit, or "org.example.FooTest#bar"
# for a method-level one) and runs them all in a single Maven invocation
# against the project bind-mounted at the current working directory (set to
# /workspace/project by DockerWorkerAdapter). Exits with Maven's own exit
# code: 0 if every requested test passed, non-zero otherwise — that exit
# code is the only thing DockerWorkerAdapter inspects to decide the whole
# batch's outcome, so it must reflect Maven's real result.
set -eu

if [ "$#" -eq 0 ]; then
    echo "run-tests.sh: no test units given" >&2
    exit 2
fi

# Surefire's -Dtest accepts a comma-separated list of the exact
# "ClassName" / "ClassName#method" patterns TestUnit#qualifiedName() already
# produces, so the batch's arguments only need joining, not reformatting.
test_arg=$(IFS=,; echo "$*")

# JaCoCo is invoked here by full ad-hoc plugin coordinates rather than being
# declared in the target project's own pom.xml, keeping this tool's
# "CI-platform/build-tool agnostic" design intact (see CLAUDE.md) — it never
# assumes or modifies the target project's build configuration. Running
# "prepare-agent" and "test" in the same Maven invocation attaches the JaCoCo
# Java agent to the very same Surefire-forked JVM that "test" runs, producing
# raw hit data at target/jacoco.exec inside this worker's isolated,
# bind-mounted target/ directory. Deliberately does NOT also run "report"
# here: a partial per-worker report would only reflect the subset of tests
# this one container ran, which would be misleading: the real, complete
# report is produced once, centrally, after every worker's raw exec data has
# been staged and merged (see CoverageArtifactStaging and
# JacocoCoverageMergeAdapter on the build-runner side).
#
# The version pinned below must be kept identical to the
# <jacoco.version> property in this project's own pom.xml, which pins the
# org.jacoco.core/org.jacoco.report versions JacocoCoverageMergeAdapter uses
# to read this exact .exec format back. If either changes, update the other.
#
# --offline: the host's ~/.m2 is now bind-mounted read-only (DockerWorkerAdapter
# no longer allows a worker container to write into the invoking user's real
# Maven cache — see DockerWorkerAdapter's Javadoc), so this run must not
# attempt any network dependency/plugin-metadata resolution: that would either
# fail outright against a read-only cache or, worse, silently retry over the
# network on every single worker container. This assumes the project's
# dependencies and plugins are already warm in the cache (true for a cache
# that has ever built this project before) and is also a partial mitigation
# for a separate, known, NOT fully fixed performance issue: every worker
# container still runs a full "test" lifecycle (recompiling main+test
# sources from scratch) rather than reusing a single shared compilation
# across workers, which measured as the dominant cost of per-worker startup.
# A full fix (compile once, bind-mount compiled output read-only into every
# worker, run only the test-execution goal per container) was judged too
# invasive for a targeted fix and is left for a follow-up change.
exec mvn --offline --batch-mode --no-transfer-progress --fail-at-end \
    org.jacoco:jacoco-maven-plugin:0.8.15:prepare-agent \
    -Dtest="$test_arg" -DfailIfNoTests=true test
