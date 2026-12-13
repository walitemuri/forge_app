package dev.forge.controller.api;

import dev.forge.controller.task.ForgeTask;
import dev.forge.controller.task.TaskAttempt;
import dev.forge.controller.task.TaskAttemptRegistry;
import dev.forge.controller.task.TaskRegistry;
import dev.forge.controller.workflow.ForgeWorkflow;
import dev.forge.controller.workflow.ForgeWorkflowRepository;
import dev.forge.controller.workflow.WorkflowService;
import dev.forge.controller.workflow.WorkflowStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CodexWorkflowTest {
    private static final String SPEC = """
            {"repo":"demo", "base":"123", "mode":"integrate", "publish":"final", "prompt":"Run tests"}
            """;
    private static final String RECEIPT = """
            {"task_id":"join", "attempt_id":"first", "repo":"demo", "base":"123", "artifact":"final",
             "commit":"0123456789abcdef0123456789abcdef01234567",
             "report":{"success":true,"summary":"All checks pass","tests":["unit"]}}
            """;

    @Test
    void workflowShowsCurrentAttemptAndReplayedReceipt() {
        var workflows = mock(ForgeWorkflowRepository.class);
        var tasks = mock(TaskRegistry.class);
        var attempts = mock(TaskAttemptRegistry.class);
        var service = new WorkflowService(workflows, tasks, attempts, null, null);
        var parent = new ForgeWorkflow("parent", "Demo");
        var join = new ForgeTask("join", "forge-codex", List.of(SPEC), 1, 10, List.of(), "parent", "combine");
        var retry = new TaskAttempt("replay", "join", 2);
        retry.markDispatched("mac-b", "current");
        join.markDispatched("mac-b");
        join.complete(true, 0, RECEIPT, "");
        when(workflows.findById("parent")).thenReturn(Optional.of(parent));
        when(workflows.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(parent));
        when(tasks.getByWorkflowId("parent")).thenReturn(List.of(join));
        when(attempts.getLatestForTask("join")).thenReturn(retry);
        var response = service.getWorkflow("parent").tasks().getFirst();
        assertEquals("COMBINE", response.kind());
        assertEquals("Run tests", response.assignment());
        assertEquals("mac-b", response.workerId());
        assertEquals("replay", response.attemptId());
        assertEquals("final", response.artifact());
        assertEquals("0123456789abcdef0123456789abcdef01234567", response.commit());
        assertEquals("All checks pass", response.summary());
        assertEquals(List.of("unit"), response.tests());
        var summary = service.getWorkflows().getFirst();
        assertTrue(summary.codex());
        assertFalse(summary.active());

        var failed = new ForgeTask("a", "forge-codex", List.of("{}"), 1, 10, List.of(), "parent", "part-1");
        failed.complete(false, 1, "", "");
        join.markRunning();
        when(tasks.getByWorkflowId("parent")).thenReturn(List.of(failed, join));
        summary = service.getWorkflows().getFirst();
        assertEquals(WorkflowStatus.FAILED, summary.status());
        assertTrue(summary.active());
    }

    @Test
    void unknownOutputAndUnrelatedReceiptsAreNeverInterpretedAsResults() {
        var task = new ForgeTask("join", "forge-codex", List.of(SPEC), 1, 10, List.of());
        for (String stdout : List.of("{broken", "[]", RECEIPT.replace("join", "other"),
                RECEIPT.replace("final", "other"), RECEIPT.replace("true", "false"))) {
            task.complete(true, 0, stdout, "");
            var response = WorkflowTaskResponse.from(task, List.of(), null);
            assertNull(response.artifact());
            assertNull(response.summary());
            assertTrue(response.tests().isEmpty());
        }
        var command = new ForgeTask("join", "echo", List.of(SPEC), 1, 10, List.of());
        command.complete(true, 0, RECEIPT, "");
        var generic = WorkflowTaskResponse.from(command, List.of(), null);
        assertEquals("COMMAND", generic.kind());
        assertNull(generic.assignment());
        assertNull(generic.commit());
    }
}
