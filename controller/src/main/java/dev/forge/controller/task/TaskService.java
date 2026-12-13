package dev.forge.controller.task;

import dev.forge.controller.grpc.WorkerState;
import dev.forge.controller.scheduler.TaskScheduler;
import dev.forge.proto.ControllerMessage;
import dev.forge.proto.TaskAssignment;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

import dev.forge.controller.grpc.WorkerRegistry;
import dev.forge.proto.CancelTask;
import java.util.ArrayList;

import dev.forge.controller.workflow.WorkflowExecutionGuard;
import dev.forge.controller.event.ExecutionEventService;
import dev.forge.controller.event.ExecutionEventType;

@Service
public class TaskService {

    private final TaskRegistry taskRegistry;

    private final TaskAttemptRegistry
            taskAttemptRegistry;

    private final WorkflowExecutionGuard
        workflowExecutionGuard;

    private final ExecutionEventService
        executionEventService;
        
    private final TaskScheduler taskScheduler;


    public TaskService(
        TaskRegistry taskRegistry,
        TaskAttemptRegistry taskAttemptRegistry,
        TaskScheduler taskScheduler,
        WorkflowExecutionGuard workflowExecutionGuard,
        ExecutionEventService executionEventService) {

        this.taskRegistry =
                taskRegistry;

        this.taskAttemptRegistry =
                taskAttemptRegistry;

        this.taskScheduler =
                taskScheduler;

        this.workflowExecutionGuard =
                workflowExecutionGuard;

        this.executionEventService =
                executionEventService;
    }

    public ForgeTask submitTask(
            String command,
            List<String> arguments,
            int maxAttempts,
            int timeoutSeconds,
            List<String> dependsOnTaskIds) {

        String taskId =
                UUID.randomUUID()
                        .toString();


        List<String> dependencyIds =
                dependsOnTaskIds == null
                        ? List.of()
                        : dependsOnTaskIds
                                .stream()
                                .distinct()
                                .toList();


        List<ForgeTask> dependencies =
                new ArrayList<>();


        /*
        * Every dependency must already exist.
        *
        * Since the new task does not exist yet,
        * this also prevents self-dependencies.
        */
        for (String dependencyId :
                dependencyIds) {

            if (dependencyId == null
                    || dependencyId.isBlank()) {

                throw new IllegalArgumentException(
                        "Dependency task id must not be empty"
                );
            }


            ForgeTask dependency =
                    taskRegistry.get(
                            dependencyId
                    );


            if (dependency == null) {

                throw new IllegalArgumentException(
                        "Dependency task "
                                + dependencyId
                                + " does not exist"
                );
            }


            dependencies.add(
                    dependency
            );
        }


        ForgeTask task =
                new ForgeTask(
                        taskId,
                        command,
                        arguments,
                        maxAttempts,
                        timeoutSeconds,
                        dependencyIds
                );


        /*
        * A task is runnable when:
        *
        * - it has no dependencies, OR
        * - every dependency already succeeded.
        *
        * Otherwise DependencyCoordinator will
        * continue watching it.
        */
        boolean allDependenciesSucceeded =
                dependencies
                        .stream()
                        .allMatch(
                                dependency ->
                                        dependency.getStatus()
                                                == TaskStatus.SUCCEEDED
                        );


        if (allDependenciesSucceeded) {

            task.markPending();
        }
        else {

            task.markBlocked();
        }


        task =
                taskRegistry.register(
                        task
                );


        executionEventService.record(
                ExecutionEventType.TASK_CREATED,
                task.getWorkflowId(),
                task.getId(),
                null,
                null,
                "Task created"
        );


        executionEventService.record(
                task.getStatus() == TaskStatus.PENDING
                        ? ExecutionEventType.TASK_PENDING
                        : ExecutionEventType.TASK_BLOCKED,
                task.getWorkflowId(),
                task.getId(),
                null,
                null,
                "Task entered " + task.getStatus() + " state"
        );


        System.out.println(
                "＋ TASK CREATED: "
                        + taskId
                        + " status="
                        + task.getStatus()
                        + " dependsOn="
                        + dependencyIds
        );


        return task;
    }
        /*
        * Manual retry only.
        *
        * Automatic retries come later.
        */
    public synchronized boolean retryAutomatically(
        String taskId) {

    ForgeTask task =
            taskRegistry.get(
                    taskId
            );


    if (task == null) {
        return false;
    }
    if (workflowExecutionGuard
        .isCancellationRequested(task)) {

        throw new IllegalArgumentException(
                "Task "
                        + taskId
                        + " cannot be retried because "
                        + "its workflow cancellation "
                        + "was requested"
        );
    }
    if (workflowExecutionGuard
            .isCancellationRequested(task)) {

        return false;
    }

    if (task.isCancelRequested()) {
        return false;
    }


    if (task.getStatus() != TaskStatus.LOST
            && task.getStatus() != TaskStatus.FAILED) {

        return false;
    }


    TaskAttempt latestAttempt =
            taskAttemptRegistry
                    .getLatestForTask(
                            taskId
                    );


    if (latestAttempt == null) {
        return false;
    }


    /*
     * maxAttempts is the total number
     * of physical executions.
     */
    if (latestAttempt.getAttemptNumber()
            >= task.getMaxAttempts()) {

        return false;
    }


    int nextAttemptNumber =
            latestAttempt
                    .getAttemptNumber()
                    + 1;


    try {

        dispatchAttempt(
                task,
                nextAttemptNumber
        );


        System.out.println(
                "↻ AUTOMATIC RETRY: task="
                        + taskId
                        + " attempt="
                        + nextAttemptNumber
                        + "/"
                        + task.getMaxAttempts()
        );


        return true;
    }

    catch (IllegalStateException exception) {

        /*
         * Usually no worker capacity is available.
         * Leave FAILED/LOST intact so the retry
         * coordinator can try again later.
         */
        System.out.println(
                "Automatic retry deferred: task="
                        + taskId
                        + " reason="
                        + exception.getMessage()
        );


        return false;
    }
}

    public synchronized ForgeTask retryTask(
            String taskId) {

        ForgeTask task =
                taskRegistry.get(
                        taskId
                );


        if (task == null) {
            return null;
        }
        if (task.isCancelRequested()) {

                throw new IllegalArgumentException(
                        "Task "
                                + taskId
                                + " cannot be retried because cancellation was requested"
                );
        }
        if (task.isCancelRequested()) {

        throw new IllegalArgumentException(
                "Task "
                        + taskId
                        + " cannot be retried because cancellation was requested"
        );
     }

        if (task.getStatus() != TaskStatus.LOST
                && task.getStatus() != TaskStatus.FAILED) {

            throw new IllegalArgumentException(
                    "Task "
                            + taskId
                            + " cannot be retried from status "
                            + task.getStatus()
            );
        }


        TaskAttempt latestAttempt =
                taskAttemptRegistry
                        .getLatestForTask(
                                taskId
                        );


        if (latestAttempt == null) {

            throw new IllegalStateException(
                    "Task "
                            + taskId
                            + " has no execution attempts"
            );
        }


        if (latestAttempt.getStatus()
                != TaskAttemptStatus.LOST
                && latestAttempt.getStatus()
                != TaskAttemptStatus.FAILED) {

            throw new IllegalArgumentException(
                    "Latest attempt "
                            + latestAttempt.getId()
                            + " is not retryable from status "
                            + latestAttempt.getStatus()
            );
        }


        int nextAttemptNumber =
                latestAttempt
                        .getAttemptNumber()
                        + 1;


        dispatchAttempt(
                task,
                nextAttemptNumber
        );


        return taskRegistry.get(
                taskId
        );
    }


    private void dispatchAttempt(
            ForgeTask task,
            int attemptNumber) {
        /*
         * Reserve capacity before creating the attempt.
         *
         * If no worker exists, we don't create a useless
         * CREATED attempt.
         */
        boolean codex = "forge-codex".equals(task.getCommand());
        // Local journals belong to the original device, even across workflow retries.
        String owner = codex ? taskAttemptRegistry.getForTask(task.getId()).stream()
                .map(TaskAttempt::getWorkerId)
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(null) : null;
        WorkerState worker =
                (codex ? taskScheduler.selectAndReserveWorker(true, owner)
                        : taskScheduler.selectAndReserveWorker())
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "No available Forge workers"
                                        )
                        );


        String attemptId =
                UUID.randomUUID().toString();


        TaskAttempt attempt =
                new TaskAttempt(
                        attemptId,
                        task.getId(),
                        attemptNumber
                );


        attempt =
                taskAttemptRegistry.save(
                        attempt
                );


        executionEventService.record(
                ExecutionEventType.ATTEMPT_CREATED,
                task.getWorkflowId(),
                task.getId(),
                attempt.getId(),
                null,
                "Execution attempt "
                        + attempt.getAttemptNumber()
                        + " created"
        );


        /*
         * Persist ownership before sending over gRPC.
         */
        task.markDispatched(
                worker.getWorkerId()
        );

        taskRegistry.save(
                task
        );


        attempt.markDispatched(
                worker.getWorkerId(),
                worker.getSessionId()
        );

        attempt =
                taskAttemptRegistry.save(
                        attempt
                );


        executionEventService.record(
                ExecutionEventType.TASK_DISPATCHED,
                task.getWorkflowId(),
                task.getId(),
                attempt.getId(),
                worker.getWorkerId(),
                "Task dispatched to worker "
                        + worker.getWorkerId()
        );


        executionEventService.record(
                ExecutionEventType.ATTEMPT_DISPATCHED,
                task.getWorkflowId(),
                task.getId(),
                attempt.getId(),
                worker.getWorkerId(),
                "Attempt "
                        + attempt.getAttemptNumber()
                        + " dispatched"
        );


        TaskAssignment assignment =
                TaskAssignment
                        .newBuilder()
                        .setTaskId(
                                task.getId()
                        )
                        .setAttemptId(
                                attemptId
                        )
                        .setCommand(
                                task.getCommand()
                        )
                        .addAllArguments(
                                task.getArguments()
                        )
                        .setTimeoutSeconds(
                                task.getTimeoutSeconds()
                        )
                        .build();


        ControllerMessage message =
                ControllerMessage
                        .newBuilder()
                        .setTaskAssignment(
                                assignment
                        )
                        .build();


        boolean sent =
                worker.sendCommand(
                        message
                );


        if (!sent) {

            worker.releaseTask();


            attempt.failBeforeStart(
                    "Failed to dispatch task to worker "
                            + worker.getWorkerId()
            );

            taskAttemptRegistry.save(
                    attempt
            );


            task.setStatus(
                    TaskStatus.FAILED
            );

            taskRegistry.save(
                    task
            );


            executionEventService.record(
                    ExecutionEventType.ATTEMPT_FAILED,
                    task.getWorkflowId(),
                    task.getId(),
                    attempt.getId(),
                    worker.getWorkerId(),
                    "Attempt failed before execution because dispatch failed"
            );


            executionEventService.record(
                    ExecutionEventType.TASK_FAILED,
                    task.getWorkflowId(),
                    task.getId(),
                    attempt.getId(),
                    worker.getWorkerId(),
                    "Task dispatch failed"
            );


            throw new IllegalStateException(
                    "Failed to dispatch attempt "
                            + attemptNumber
                            + " to worker "
                            + worker.getWorkerId()
            );
        }


        System.out.println();
        System.out.println(
                "=== TASK DISPATCHED ==="
        );

        System.out.println(
                "Task:    "
                        + task.getId()
        );

        System.out.println(
                "Attempt: "
                        + attemptId
        );

        System.out.println(
                "Attempt number: "
                        + attemptNumber
        );

        System.out.println(
                "Worker:  "
                        + worker.getWorkerId()
        );

        System.out.println(
                "Command: "
                        + task.getCommand()
        );

        System.out.println(
                "Outstanding: "
                        + worker.getOutstandingTasks()
        );

        System.out.println(
                "Effective load: "
                        + worker.getEffectiveLoad()
        );

        System.out.println(
                "======================="
        );

        System.out.println();
    }
    public synchronized boolean
        tryDispatchPendingTask(
                String taskId) {
        

        ForgeTask task =
                taskRegistry.get(
                        taskId
                );

        if (workflowExecutionGuard
                .isCancellationRequested(task)) {

            task.requestCancellation();
            task.markCancelled();

            taskRegistry.save(
                    task
            );

            System.out.println(
                    "■ WORKFLOW-CANCELLED PENDING TASK: "
                            + taskId
            );

            return true;
        }

        /*
        * It may have been cancelled or changed
        * since the coordinator read the queue.
        */
        if (task == null
                || task.getStatus()
                != TaskStatus.PENDING) {

                return true;
        }

        if (workflowExecutionGuard
                .isCancellationRequested(task)) {

            return true;
        }


        if (task.isCancelRequested()) {

                return true;
        }


        try {

                TaskAttempt latestAttempt =
                        taskAttemptRegistry
                                .getLatestForTask(
                                        taskId
                                );


                int nextAttemptNumber =
                        latestAttempt == null
                                ? 1
                                : latestAttempt
                                        .getAttemptNumber()
                                        + 1;


                dispatchAttempt(
                        task,
                        nextAttemptNumber
                );

                return true;
        }
        catch (IllegalStateException exception) {

                /*
                * Most commonly:
                * no worker currently has capacity.
                *
                * Leave the task PENDING.
                */
                System.out.println(
                        "Pending dispatch deferred: task="
                                + taskId
                                + " reason="
                                + exception.getMessage()
                );


                return false;
        }
    }
    public synchronized ForgeTask cancelTask(
                String taskId) {

        ForgeTask task =
                taskRegistry.get(
                        taskId
                );

        if (task == null) {

                return null;
        }


        /*
        * Repeated cancellation is idempotent.
        */
        if (task.getStatus()
                == TaskStatus.CANCELLED) {

                return task;
        }
        if (task.getStatus()
                == TaskStatus.CREATED
                || task.getStatus()
                == TaskStatus.PENDING
                || task.getStatus()
                == TaskStatus.BLOCKED) {

                task.requestCancellation();

                task.markCancelled();


                taskRegistry.save(
                        task
                );


                executionEventService.record(
                        ExecutionEventType.TASK_CANCELLED,
                        task.getWorkflowId(),
                        task.getId(),
                        null,
                        null,
                        "Task cancelled before dispatch"
                );


                System.out.println(
                        "■ UNDISPATCHED TASK CANCELLED: "
                                + taskId
                );


                return taskRegistry.get(
                        taskId
                        );
        }

        if (task.getStatus()
                != TaskStatus.DISPATCHED
                && task.getStatus()
                != TaskStatus.RUNNING) {

                throw new IllegalArgumentException(
                        "Task "
                                + taskId
                                + " cannot be cancelled from status "
                                + task.getStatus()
                );
        }


        if (task.isCancelRequested()) {

                return task;
        }


        TaskAttempt attempt =
                taskAttemptRegistry
                        .getLatestForTask(
                                taskId
                        );


        if (attempt == null) {

                throw new IllegalStateException(
                        "Task "
                                + taskId
                                + " has no execution attempt"
                );
        }


        if (attempt.getStatus()
                != TaskAttemptStatus.DISPATCHED
                && attempt.getStatus()
                != TaskAttemptStatus.RUNNING) {

                throw new IllegalArgumentException(
                        "Attempt "
                                + attempt.getId()
                                + " cannot be cancelled from status "
                                + attempt.getStatus()
                );
        }


        /*
        * Persist intent BEFORE sending the command.
        *
        * If the controller crashes immediately afterward,
        * we still remember that this task must not retry.
        */
        task.requestCancellation();

        taskRegistry.save(
                task
        );


        WorkerState worker =
                WorkerRegistry.get(
                        attempt.getWorkerId()
                );


        if (worker == null) {

                throw new IllegalStateException(
                        "Worker "
                                + attempt.getWorkerId()
                                + " is unavailable; cancellation request was recorded"
                );
        }


        CancelTask cancellation =
                CancelTask
                        .newBuilder()
                        .setTaskId(
                                taskId
                        )
                        .setAttemptId(
                                attempt.getId()
                        )
                        .build();


        ControllerMessage message =
                ControllerMessage
                        .newBuilder()
                        .setCancelTask(
                                cancellation
                        )
                        .build();


        boolean sent =
                worker.sendCommand(
                        message
                );


        if (!sent) {

                throw new IllegalStateException(
                        "Unable to deliver cancellation to worker "
                                + attempt.getWorkerId()
                                + "; cancellation request was recorded"
                );
        }


        System.out.println(
                "■ CANCELLATION REQUESTED: task="
                        + taskId
                        + " attempt="
                        + attempt.getId()
                        + " worker="
                        + attempt.getWorkerId()
        );


        return taskRegistry.get(
                taskId
        );
    }
    public ForgeTask getTask(
            String taskId) {

        return taskRegistry.get(
                taskId
        );
    }
}
