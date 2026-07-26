# Worker image for build-runner's DockerWorkerAdapter, "maven" runner.
#
# Bundled inside build-runner's own jar as a classpath resource and built
# automatically by DockerWorkerImageProvisioner the first time it is needed
# (tagged build-runner/worker:maven-<javaVersion>, e.g. build-runner/worker:maven-21)
# — there is no manual build step.
#
# DockerWorkerAdapter starts one container per ExecutionBatch, bind-mounting
# the project under test at /workspace/project (also the working directory)
# and the host's ~/.m2 at /root/.m2, then runs this container with one
# command-line argument per TestUnit#qualifiedName() in the batch (e.g.
# "org.example.FooTest" or "org.example.FooTest#someMethod"). This image's
# entrypoint is responsible for turning those tokens into an actual Maven
# test run and exiting non-zero if any of them fail.
#
# The base image's JDK version is parameterized by the JAVA_VERSION build
# arg (defaulting to 21 when not supplied), so DockerWorkerImageProvisioner
# can build a per-project-Java-version worker image (e.g. JAVA_VERSION=17
# for a project detected as targeting Java 17) from this same Dockerfile
# rather than needing one Dockerfile per version. An ARG declared before the
# first FROM is valid Dockerfile syntax specifically for substituting into
# that FROM line.
ARG JAVA_VERSION=21
FROM maven:3.9.9-eclipse-temurin-${JAVA_VERSION}

# Declares the resource footprint build-runner's pre-flight capacity check
# and per-container resource limits assume for this worker image. Read by
# DockerWorkerAdapter.describePerWorkerCost() via `docker inspect` and
# enforced as a hard CPU/memory ceiling on every container created from this
# image. If this image is ever missing these labels (e.g. rebuilt without
# them), DockerWorkerAdapter falls back to its own
# DEFAULT_PER_WORKER_CPU_CORES / DEFAULT_PER_WORKER_MEMORY_MB constants —
# those constants must be kept equal to the values below, and vice versa.
#
# cpu-cores raised from 1 to 2 (2026-07-26, performance-critic finding): a
# 1-core cap was measured pegging the container at 89-104% of its cap during
# the compile/JVM-bootstrap phase (which is CPU-bound), producing a ~66-67%
# startup-overhead ratio, while host aggregate CPU stayed under 25% even at
# N=4 workers on a 16-core host — i.e. the cap was starving workers on a host
# with cores to spare. Raising this proportionally lowers
# ExecutionOrchestrator#verifyCapacity's computed max-feasible-worker count
# for a given host (fewer, better-resourced workers) — that is the intended
# tradeoff, not a bug. memory-mb is left unchanged: measured RAM usage peaked
# at only ~36% of the 1024 MB cap, so it has headroom too but no evidence
# required raising it.
LABEL org.setu.worker.cpu-cores="2"
LABEL org.setu.worker.memory-mb="1024"

# Keeps Maven's own JVM heap comfortably under the 1024 MB container memory
# cap declared above. Surefire may fork a separate test JVM that does not
# automatically inherit MAVEN_OPTS, so this is a reasonable-effort safeguard
# against OOM, not a complete guarantee.
ENV MAVEN_OPTS="-Xmx768m"

COPY run-tests.sh /usr/local/bin/run-tests.sh
RUN chmod +x /usr/local/bin/run-tests.sh

ENTRYPOINT ["/usr/local/bin/run-tests.sh"]
