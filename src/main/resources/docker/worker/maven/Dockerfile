# Worker image for build-runner's DockerWorkerAdapter, "maven" runner.
#
# Bundled inside build-runner's own jar as a classpath resource and built
# automatically by DockerWorkerImageProvisioner the first time it is needed
# (tagged build-runner/worker:maven) — there is no manual build step.
#
# DockerWorkerAdapter starts one container per ExecutionBatch, bind-mounting
# the project under test at /workspace/project (also the working directory)
# and the host's ~/.m2 at /root/.m2, then runs this container with one
# command-line argument per TestUnit#qualifiedName() in the batch (e.g.
# "org.example.FooTest" or "org.example.FooTest#someMethod"). This image's
# entrypoint is responsible for turning those tokens into an actual Maven
# test run and exiting non-zero if any of them fail.
FROM maven:3.9.9-eclipse-temurin-21

# Declares the resource footprint build-runner's pre-flight capacity check
# and per-container resource limits assume for this worker image. Read by
# DockerWorkerAdapter.describePerWorkerCost() via `docker inspect` and
# enforced as a hard CPU/memory ceiling on every container created from this
# image. If this image is ever missing these labels (e.g. rebuilt without
# them), DockerWorkerAdapter falls back to its own
# DEFAULT_PER_WORKER_CPU_CORES / DEFAULT_PER_WORKER_MEMORY_MB constants —
# those constants must be kept equal to the values below, and vice versa.
LABEL org.setu.worker.cpu-cores="1"
LABEL org.setu.worker.memory-mb="1024"

# Keeps Maven's own JVM heap comfortably under the 1024 MB container memory
# cap declared above. Surefire may fork a separate test JVM that does not
# automatically inherit MAVEN_OPTS, so this is a reasonable-effort safeguard
# against OOM, not a complete guarantee.
ENV MAVEN_OPTS="-Xmx768m"

COPY run-tests.sh /usr/local/bin/run-tests.sh
RUN chmod +x /usr/local/bin/run-tests.sh

ENTRYPOINT ["/usr/local/bin/run-tests.sh"]
