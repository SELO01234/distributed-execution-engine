package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.WorkerPort;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerManagerTest {

    @Test
    void collectsResultFromEveryWorkerWithoutFailFast() {
        ExecutionBatch batchA = singleUnitBatch("batch-a", "org.example.ATest");
        ExecutionBatch batchB = singleUnitBatch("batch-b", "org.example.BTest");

        WorkerResult resultA = passed(batchA, "worker-a");
        WorkerResult resultB = failed(batchB, "worker-b");
        Map<BatchId, WorkerResult> canned = Map.of(batchA.id(), resultA, batchB.id(), resultB);

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> immediateHandle(canned.get(batch.id())));

        List<WorkerResult> results = new WorkerManager(port)
                .runBatches(List.of(batchA, batchB), Path.of("."), false, event -> { });

        assertEquals(2, results.size());
        assertTrue(results.contains(resultA));
        assertTrue(results.contains(resultB));
    }

    @Test
    void failFastTerminatesStillRunningWorkersAsSoonAsOneFails() {
        ExecutionBatch survivingBatch = singleUnitBatch("batch-survivor", "org.example.SlowTest");
        ExecutionBatch failingBatch = singleUnitBatch("batch-failure", "org.example.CrashTest");

        CompletableFuture<WorkerResult> survivingFuture = new CompletableFuture<>();
        AtomicInteger terminateCalls = new AtomicInteger();
        WorkerId survivorId = new WorkerId("worker-survivor");

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> {
            if (batch.id().equals(survivingBatch.id())) {
                // Never completes on its own; only completes once terminate() is invoked,
                // simulating a worker that is genuinely still running its batch.
                return handleBackedBy(survivorId, batch.id(), survivingFuture, () -> {
                    terminateCalls.incrementAndGet();
                    survivingFuture.complete(WorkerResult.crashed(survivorId, batch.id(), List.of(), Duration.ZERO,
                            new FailureDetail(null, "terminated early", null)));
                });
            }
            WorkerId failingId = new WorkerId("worker-failure");
            CompletableFuture<WorkerResult> future = new CompletableFuture<>();
            // Completes with a crash on a separate thread, independent of when the caller joins it.
            new Thread(() -> future.complete(WorkerResult.crashed(failingId, batch.id(), List.of(), Duration.ZERO,
                    new FailureDetail(null, "boom", null)))).start();
            return handleBackedBy(failingId, batch.id(), future, () -> { });
        });

        List<WorkerResult> results = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                new WorkerManager(port).runBatches(List.of(survivingBatch, failingBatch), Path.of("."), true, event -> { }));

        assertEquals(2, results.size());
        assertEquals(1, terminateCalls.get());
        assertTrue(results.get(0).isCrashed());
        assertTrue(results.get(1).isCrashed());
    }

    @Test
    void collectsACrashedResultWhenSubmissionThrowsWithoutFailFast() {
        ExecutionBatch batchA = singleUnitBatch("batch-a", "org.example.ATest");
        ExecutionBatch batchB = singleUnitBatch("batch-b", "org.example.BTest");
        WorkerResult resultA = passed(batchA, "worker-a");

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> {
            if (batch.id().equals(batchB.id())) {
                throw new IllegalStateException("docker daemon unreachable");
            }
            return immediateHandle(resultA);
        });

        List<WorkerResult> results = new WorkerManager(port).runBatches(List.of(batchA, batchB), Path.of("."), false, event -> { });

        assertEquals(2, results.size());
        assertEquals(resultA, results.get(0));
        assertTrue(results.get(1).isCrashed());
        assertEquals(batchB.id(), results.get(1).batchId());
        assertTrue(results.get(1).workerFailureDetail().orElseThrow().message().contains("docker daemon unreachable"));
    }

    @Test
    void failFastTerminatesAlreadyStartedWorkersAndSkipsRemainingBatchesWhenSubmissionThrows() {
        ExecutionBatch firstBatch = singleUnitBatch("batch-first", "org.example.FirstTest");
        ExecutionBatch failingSubmitBatch = singleUnitBatch("batch-bad-submit", "org.example.BadSubmitTest");
        ExecutionBatch neverAttemptedBatch = singleUnitBatch("batch-never-attempted", "org.example.NeverTest");

        CompletableFuture<WorkerResult> firstFuture = new CompletableFuture<>();
        AtomicInteger firstTerminateCalls = new AtomicInteger();
        WorkerId firstWorkerId = new WorkerId("worker-first");

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> {
            if (batch.id().equals(firstBatch.id())) {
                return handleBackedBy(firstWorkerId, batch.id(), firstFuture, () -> {
                    firstTerminateCalls.incrementAndGet();
                    firstFuture.complete(WorkerResult.crashed(firstWorkerId, batch.id(), List.of(), Duration.ZERO,
                            new FailureDetail(null, "terminated early", null)));
                });
            }
            if (batch.id().equals(failingSubmitBatch.id())) {
                throw new IllegalStateException("worker image not found");
            }
            throw new AssertionError("should never attempt to submit " + batch.id());
        });

        List<WorkerResult> results = new WorkerManager(port)
                .runBatches(List.of(firstBatch, failingSubmitBatch, neverAttemptedBatch), Path.of("."), true, event -> { });

        assertEquals(3, results.size());
        assertEquals(1, firstTerminateCalls.get());
        assertTrue(results.get(0).isCrashed());
        assertTrue(results.get(1).isCrashed());
        assertTrue(results.get(2).isCrashed());
        assertEquals(neverAttemptedBatch.id(), results.get(2).batchId());
    }

    @Test
    void failFastTerminatesTheSurvivorExactlyOnceWhenTwoWorkersFailIndependentlyAndConcurrently() {
        ExecutionBatch survivingBatch = singleUnitBatch("batch-survivor", "org.example.SlowTest");
        ExecutionBatch failingBatchOne = singleUnitBatch("batch-failure-1", "org.example.CrashTestOne");
        ExecutionBatch failingBatchTwo = singleUnitBatch("batch-failure-2", "org.example.CrashTestTwo");

        CompletableFuture<WorkerResult> survivingFuture = new CompletableFuture<>();
        AtomicInteger survivorTerminateCalls = new AtomicInteger();
        WorkerId survivorId = new WorkerId("worker-survivor");
        // Both failing workers rendezvous here so they complete at roughly the same
        // instant from separate threads, independently of one another — the actual
        // race the AtomicBoolean CAS guard in watchForFirstFailure protects against,
        // as opposed to one failure merely cascading into another's termination.
        CyclicBarrier bothFailingWorkersReady = new CyclicBarrier(2);

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> {
            if (batch.id().equals(survivingBatch.id())) {
                // Never completes on its own; only completes once terminate() is invoked,
                // simulating a worker that is genuinely still running its batch.
                return handleBackedBy(survivorId, batch.id(), survivingFuture, () -> {
                    survivorTerminateCalls.incrementAndGet();
                    survivingFuture.complete(WorkerResult.crashed(survivorId, batch.id(), List.of(), Duration.ZERO,
                            new FailureDetail(null, "terminated early", null)));
                });
            }
            WorkerId failingId = new WorkerId("worker-" + batch.id().value());
            CompletableFuture<WorkerResult> future = new CompletableFuture<>();
            new Thread(() -> {
                awaitBarrierUninterruptibly(bothFailingWorkersReady);
                future.complete(WorkerResult.crashed(failingId, batch.id(), List.of(), Duration.ZERO,
                        new FailureDetail(null, "boom", null)));
            }).start();
            return handleBackedBy(failingId, batch.id(), future, () -> { });
        });

        List<WorkerResult> results = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                new WorkerManager(port).runBatches(
                        List.of(survivingBatch, failingBatchOne, failingBatchTwo), Path.of("."), true, event -> { }));

        assertEquals(3, results.size());
        assertEquals(1, survivorTerminateCalls.get());
        assertTrue(results.stream().allMatch(WorkerResult::isCrashed));
    }

    @Test
    void doesNotRewatchOrRetermineAlreadyTerminatedHandlesAfterAMidRunSubmissionFailure() {
        // Two batches are already started (and thus already terminated by the
        // submission-failure catch block) at the moment a third batch's
        // submission throws under failFast. This is the exact gap that let
        // watchForFirstFailure be registered on already-terminated handles:
        // as soon as one of them completed (having just been terminated),
        // the first-failure-wins CAS would fire and terminate() the other
        // already-terminated handle a second time.
        ExecutionBatch firstBatch = singleUnitBatch("batch-first", "org.example.FirstTest");
        ExecutionBatch secondBatch = singleUnitBatch("batch-second", "org.example.SecondTest");
        ExecutionBatch failingSubmitBatch = singleUnitBatch("batch-bad-submit", "org.example.BadSubmitTest");

        CompletableFuture<WorkerResult> firstFuture = new CompletableFuture<>();
        CompletableFuture<WorkerResult> secondFuture = new CompletableFuture<>();
        AtomicInteger firstTerminateCalls = new AtomicInteger();
        AtomicInteger secondTerminateCalls = new AtomicInteger();
        WorkerId firstWorkerId = new WorkerId("worker-first");
        WorkerId secondWorkerId = new WorkerId("worker-second");

        WorkerPort port = stubbedCapacityPort((batch, projectPath, listener) -> {
            if (batch.id().equals(firstBatch.id())) {
                return handleBackedBy(firstWorkerId, batch.id(), firstFuture, () -> {
                    firstTerminateCalls.incrementAndGet();
                    firstFuture.complete(WorkerResult.crashed(firstWorkerId, batch.id(), List.of(), Duration.ZERO,
                            new FailureDetail(null, "terminated early", null)));
                });
            }
            if (batch.id().equals(secondBatch.id())) {
                return handleBackedBy(secondWorkerId, batch.id(), secondFuture, () -> {
                    secondTerminateCalls.incrementAndGet();
                    secondFuture.complete(WorkerResult.crashed(secondWorkerId, batch.id(), List.of(), Duration.ZERO,
                            new FailureDetail(null, "terminated early", null)));
                });
            }
            throw new IllegalStateException("worker image not found");
        });

        List<WorkerResult> results = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                new WorkerManager(port).runBatches(
                        List.of(firstBatch, secondBatch, failingSubmitBatch), Path.of("."), true, event -> { }));

        assertEquals(3, results.size());
        // Each already-started handle must be terminated exactly once by the
        // submission-failure catch block, and never a second time by
        // watchForFirstFailure reacting to that same termination.
        assertEquals(1, firstTerminateCalls.get());
        assertEquals(1, secondTerminateCalls.get());
        assertTrue(results.stream().allMatch(WorkerResult::isCrashed));
    }

    @Test
    void delegatesCapacityReportingToTheUnderlyingWorkerPort() {
        ResourceProfile availableCapacity = new ResourceProfile(8, 8192L * 1024 * 1024);
        ResourceProfile perWorkerCost = new ResourceProfile(1, 1024L * 1024 * 1024);
        WorkerPort port = stubbedCapacityPort(
                availableCapacity, perWorkerCost, (batch, projectPath, listener) -> immediateHandle(passed(batch, "worker")));

        WorkerManager manager = new WorkerManager(port);

        assertEquals(availableCapacity, manager.describeAvailableCapacity());
        assertEquals(perWorkerCost, manager.describePerWorkerCost());
    }

    private static void awaitBarrierUninterruptibly(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (BrokenBarrierException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void mapsAnUnexpectedExceptionalCompletionToACrashedResult() {
        ExecutionBatch batch = singleUnitBatch("batch-x", "org.example.XTest");
        CompletableFuture<WorkerResult> future = new CompletableFuture<>();
        future.completeExceptionally(new IllegalStateException("adapter exploded"));
        WorkerPort port = stubbedCapacityPort((b, projectPath, listener) -> handleBackedBy(new WorkerId("worker-x"), b.id(), future, () -> { }));

        List<WorkerResult> results = new WorkerManager(port).runBatches(List.of(batch), Path.of("."), false, event -> { });

        assertEquals(1, results.size());
        assertTrue(results.get(0).isCrashed());
        assertEquals("adapter exploded", results.get(0).workerFailureDetail().orElseThrow().message());
    }

    private static WorkerPort.WorkerHandle handleBackedBy(
            WorkerId workerId, BatchId batchId, CompletableFuture<WorkerResult> future, Runnable onTerminate) {
        return new WorkerPort.WorkerHandle() {
            @Override
            public WorkerId workerId() {
                return workerId;
            }

            @Override
            public BatchId batchId() {
                return batchId;
            }

            @Override
            public CompletableFuture<WorkerResult> result() {
                return future;
            }

            @Override
            public void terminate() {
                onTerminate.run();
            }
        };
    }

    private static WorkerPort.WorkerHandle immediateHandle(WorkerResult result) {
        return handleBackedBy(result.workerId(), result.batchId(), CompletableFuture.completedFuture(result), () -> { });
    }

    /**
     * Wraps a {@link SubmitStub} (the part of {@link WorkerPort} these tests
     * actually vary) into a full {@link WorkerPort}, reporting comfortably
     * feasible stub capacity (8 CPU cores / 8192 MB total, 1 core / 1024 MB
     * per worker) so tests unrelated to capacity reporting are unaffected by
     * its introduction.
     */
    private static WorkerPort stubbedCapacityPort(SubmitStub submit) {
        return stubbedCapacityPort(
                new ResourceProfile(8, 8192L * 1024 * 1024),
                new ResourceProfile(1, 1024L * 1024 * 1024),
                submit);
    }

    private static WorkerPort stubbedCapacityPort(
            ResourceProfile availableCapacity, ResourceProfile perWorkerCost, SubmitStub submit) {
        return new WorkerPort() {
            @Override
            public WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerEventListener listener) {
                return submit.submit(batch, projectPath, listener);
            }

            @Override
            public ResourceProfile describeAvailableCapacity() {
                return availableCapacity;
            }

            @Override
            public ResourceProfile describePerWorkerCost() {
                return perWorkerCost;
            }
        };
    }

    @FunctionalInterface
    private interface SubmitStub {
        WorkerPort.WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerPort.WorkerEventListener listener);
    }

    private static WorkerResult passed(ExecutionBatch batch, String workerId) {
        return WorkerResult.completed(new WorkerId(workerId), batch.id(),
                List.of(TestResult.passed(batch.testUnits().get(0).id(), Duration.ofMillis(5))),
                List.of(), Duration.ofMillis(5));
    }

    private static WorkerResult failed(ExecutionBatch batch, String workerId) {
        FailureDetail failure = new FailureDetail("AssertionError", "expected true", null);
        return WorkerResult.completed(new WorkerId(workerId), batch.id(),
                List.of(TestResult.failed(batch.testUnits().get(0).id(), Duration.ofMillis(5), failure)),
                List.of(), Duration.ofMillis(5));
    }

    private static ExecutionBatch singleUnitBatch(String batchId, String className) {
        TestUnit unit = TestUnit.ofClass(new TestUnitId(className), className);
        return new ExecutionBatch(new BatchId(batchId), List.of(unit));
    }
}
