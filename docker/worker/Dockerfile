# Worker image for build-runner's DockerWorkerAdapter.
#
# DockerWorkerAdapter starts one container per ExecutionBatch, bind-mounting
# the project under test at /workspace/project (also the working directory)
# and the host's ~/.m2 at /root/.m2, then runs this container with one
# command-line argument per TestUnit#qualifiedName() in the batch (e.g.
# "org.example.FooTest" or "org.example.FooTest#someMethod"). This image's
# entrypoint is responsible for turning those tokens into an actual Maven
# test run and exiting non-zero if any of them fail.
#
# Build once, locally:
#   docker build -t build-runner/worker:latest docker/worker
FROM maven:3.9.9-eclipse-temurin-21

COPY run-tests.sh /usr/local/bin/run-tests.sh
RUN chmod +x /usr/local/bin/run-tests.sh

ENTRYPOINT ["/usr/local/bin/run-tests.sh"]
