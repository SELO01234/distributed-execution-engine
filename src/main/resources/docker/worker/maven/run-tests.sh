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

exec mvn --batch-mode --no-transfer-progress --fail-at-end \
    -Dtest="$test_arg" -DfailIfNoTests=true test
