package dev.forge.controller.grpc;

import dev.forge.controller.api.WorkerController;
import dev.forge.controller.api.WorkerResponse;
import dev.forge.proto.HeartbeatRequest;
import dev.forge.proto.HeartbeatResponse;
import dev.forge.proto.WorkerActivity;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class CodexHeartbeatTest {
    private final String id = UUID.randomUUID().toString();
    @InjectMocks private ForgeControllerService controller;
    @Mock private StreamObserver<HeartbeatResponse> current;
    @Mock private StreamObserver<HeartbeatResponse> stale;

    @AfterEach
    void unregister() {
        WorkerRegistry.getWorkers().remove(id);
    }

    private WorkerResponse response() {
        return new WorkerController().getWorkers().getBody().stream()
                .filter(worker -> id.equals(worker.id())).findFirst().orElseThrow();
    }

    @Test
    void onlyCurrentSessionCanAdvertiseReadinessAndObservedPhases() {
        WorkerRegistry.register(new WorkerState(id, "current", "mac-a", 8, 1024, "Darwin"));
        var event = WorkerActivity.newBuilder().setTaskId("task").setAttemptId("attempt")
                .setPhase("observed:turn.started").setUpdatedAtUnixMs(12345).build();
        var request = HeartbeatRequest.newBuilder().setWorkerId(id).setSessionId("current")
                .setCodexSlots(1).addCodexActivity(event)
                .addCodexActivity(event.toBuilder().setPhase("private command text")).build();
        controller.heartbeat(request, current);
        verify(current).onNext(HeartbeatResponse.newBuilder().setAccepted(true).build());

        controller.heartbeat(request.toBuilder().setSessionId("old").setCodexSlots(4)
                .clearCodexActivity().build(), stale);
        verify(stale).onNext(HeartbeatResponse.newBuilder().setAccepted(false).build());
        assertEquals(1, response().codexSlots());
        assertEquals(List.of(new WorkerState.CodexActivity("task", "attempt",
                "observed:turn.started", 12345)), response().codexActivity());

        controller.heartbeat(HeartbeatRequest.newBuilder().setWorkerId(id).setSessionId("current")
                .build(), current);
        assertEquals(0, response().codexSlots());
        assertTrue(response().codexActivity().isEmpty());
    }
}
