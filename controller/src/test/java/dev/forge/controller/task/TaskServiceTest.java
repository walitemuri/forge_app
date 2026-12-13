package dev.forge.controller.task;

import dev.forge.controller.scheduler.TaskScheduler;
import dev.forge.controller.workflow.WorkflowExecutionGuard;
import dev.forge.controller.event.ExecutionEventService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;


@ExtendWith(MockitoExtension.class)
class TaskServiceTest {

    @Mock
    private TaskRegistry taskRegistry;

    @Mock
    private TaskAttemptRegistry taskAttemptRegistry;

    @Mock
    private TaskScheduler taskScheduler;

    @Mock
    private WorkflowExecutionGuard workflowExecutionGuard;

    @Mock
    private ExecutionEventService executionEventService;

    private TaskService taskService;


    @BeforeEach
    void setUp() {

        taskService =
                new TaskService(
                        taskRegistry,
                        taskAttemptRegistry,
                        taskScheduler,
                        workflowExecutionGuard,
                        executionEventService
                );
    }


    @Test
    void firstCodexDispatchRequiresReadyWorkerAndHasNoOwner() {
        var task = new ForgeTask("unit", "forge-codex", List.of("{}"), 1, 60, List.of());
        task.markPending();
        when(taskRegistry.get("unit")).thenReturn(task);

        assertFalse(taskService.tryDispatchPendingTask("unit"));
        verify(taskScheduler).selectAndReserveWorker(true, null);
        assertEquals(TaskStatus.PENDING, task.getStatus());
    }

    @Test
    void workflowRetryPreservesCodexOwnerEvenAfterAttemptWithoutWorker() {
        var task = new ForgeTask("unit", "forge-codex", List.of("{}"), 2, 60, List.of(),
                "parent", "part-1");
        var owned = new TaskAttempt("first", "unit", 1);
        owned.markDispatched("mac-a", "earlier-session");
        owned.markLost();
        var interrupted = new TaskAttempt("second", "unit", 2);
        interrupted.markLost();
        task.resetForWorkflowRetry();
        when(taskRegistry.get("unit")).thenReturn(task);
        when(taskAttemptRegistry.getLatestForTask("unit")).thenReturn(interrupted);
        when(taskAttemptRegistry.getForTask("unit")).thenReturn(List.of(owned, interrupted));

        assertFalse(taskService.tryDispatchPendingTask("unit"));
        verify(taskScheduler).selectAndReserveWorker(true, "mac-a");
        assertEquals(TaskStatus.PENDING, task.getStatus());
    }

    @Test
    void pendingTaskIsOfferedToScheduler() {

        ForgeTask task =
                task("pending-task");

        task.markPending();

        when(taskRegistry.get(task.getId()))
                .thenReturn(task);

        when(taskScheduler.selectAndReserveWorker())
                .thenReturn(Optional.empty());


        boolean dispatched =
                taskService.tryDispatchPendingTask(
                        task.getId()
                );


        assertFalse(dispatched);

        assertEquals(
                TaskStatus.PENDING,
                task.getStatus()
        );

        verify(taskScheduler)
                .selectAndReserveWorker();
    }


    @Test
    void blockedTaskIsNotOfferedToScheduler() {

        ForgeTask task =
                task("blocked-task");

        task.markBlocked();

        when(taskRegistry.get(task.getId()))
                .thenReturn(task);


        boolean handled =
                taskService.tryDispatchPendingTask(
                        task.getId()
                );


        assertTrue(handled);

        verifyNoInteractions(
                taskScheduler
        );
    }


    @Test
    void blockedTaskCanBeCancelled() {

        ForgeTask task =
                task("blocked-task");

        task.markBlocked();

        when(taskRegistry.get(task.getId()))
                .thenReturn(task);


        ForgeTask cancelled =
                taskService.cancelTask(
                        task.getId()
                );


        assertEquals(
                TaskStatus.CANCELLED,
                cancelled.getStatus()
        );

        assertTrue(
                cancelled.isCancelRequested()
        );

        verify(taskRegistry)
                .save(task);
    }


    private ForgeTask task(
            String taskId) {

        return new ForgeTask(
                taskId,
                "echo",
                List.of("hello"),
                1,
                30,
                null
        );
    }
}
