package dev.forge.controller.scheduler;

import dev.forge.controller.grpc.WorkerRegistry;
import dev.forge.controller.grpc.WorkerState;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CodexTaskSchedulerTest {
    private final TaskScheduler scheduler = new TaskScheduler();
    private Map<String, WorkerState> original;

    @BeforeEach
    void isolateRegistry() {
        original = Map.copyOf(WorkerRegistry.getWorkers());
        WorkerRegistry.getWorkers().clear();
    }

    @AfterEach
    void restoreRegistry() {
        WorkerRegistry.getWorkers().clear();
        WorkerRegistry.getWorkers().putAll(original);
    }

    @SuppressWarnings("unchecked")
    private WorkerState register(String id, int slots) {
        var worker = new WorkerState(id, "session", id, 8, 1024, "Darwin");
        worker.setCommandStream(mock(StreamObserver.class));
        worker.updateHeartbeat(0, 0, 0, slots, List.of());
        WorkerRegistry.register(worker);
        return worker;
    }

    @Test
    void concurrentAssignmentsReserveAtMostOneSlotPerMac() throws Exception {
        var first = register("mac-a", 1);
        var second = register("mac-b", 1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Optional<WorkerState>>> submissions = IntStream.range(0, 16)
                    .mapToObj(i -> executor.submit(() -> scheduler.selectAndReserveWorker(true, null)))
                    .toList();
            int reserved = 0;
            for (var submission : submissions) {
                if (submission.get().isPresent()) reserved++;
            }
            assertEquals(2, reserved);
            assertEquals(1, first.getOutstandingTasks());
            assertEquals(1, second.getOutstandingTasks());
        }
    }

    @Test
    void codexRequiresReadinessAndConnectionWhileOrdinaryCommandsStillRun() {
        var legacy = register("legacy", 0);
        register("offline", 1).setOnline(false);
        register("disconnected", 1).setCommandStream(null);
        assertTrue(scheduler.selectAndReserveWorker(true, null).isEmpty());
        assertSame(legacy, scheduler.selectAndReserveWorker().orElseThrow());
        legacy.updateHeartbeat(0, 0, 1, 1, List.of());
        legacy.releaseTask();
        assertTrue(scheduler.selectAndReserveWorker(true, null).isEmpty());
        legacy.updateHeartbeat(0, 0, 0, 1, List.of());
        assertSame(legacy, scheduler.selectAndReserveWorker(true, null).orElseThrow());
        legacy.releaseTask();
        legacy.updateHeartbeat(0, 0, 0, 0, List.of());
        assertTrue(scheduler.selectAndReserveWorker(true, null).isEmpty());
    }

    @Test
    void retryWaitsForOwnerEvenWhenAnotherMacIsIdle() {
        register("mac-a", 1);
        var owner = register("mac-b", 1);
        owner.setOnline(false);
        assertTrue(scheduler.selectAndReserveWorker(true, "mac-b").isEmpty());
        owner.setOnline(true);
        assertSame(owner, scheduler.selectAndReserveWorker(true, "mac-b").orElseThrow());
        assertTrue(scheduler.selectAndReserveWorker(true, "mac-b").isEmpty());
    }
}
