package dev.forge.controller.grpc;

import dev.forge.proto.ControllerMessage;
import dev.forge.proto.WorkerActivity;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;


public class WorkerState {

    private final String workerId;
    private final String sessionId;
    private final String hostname;
    private final int cpuCores;
    private final long memoryBytes;
    private final String operatingSystem;

    private volatile long lastHeartbeat;
    private volatile double cpuUsage;
    private volatile long memoryUsed;
    private volatile int runningTasks;
    private volatile boolean online;
    private volatile int codexSlots;
    private volatile List<CodexActivity> codexActivity = List.of();

    private static final Set<String> CODEX_PHASES = Set.of(
            "preparing", "codex_running", "finalizing", "completed",
            "observed:command_execution", "observed:file_change", "observed:agent_message",
            "observed:mcp_tool_call", "observed:web_search", "observed:turn.started",
            "observed:turn.completed", "observed:turn.failed", "observed:error");

    public record CodexActivity(String taskId, String attemptId, String phase, long updatedAtUnixMs) {}

    public int getCodexSlots() {
        return codexSlots;
    }

    public List<CodexActivity> getCodexActivity() {
        return codexActivity;
    }

    public void setCodexSlots(int slots) {
        codexSlots = Math.max(0, Math.min(slots, 4));
    }

    public boolean hasCodexCapacity() {
        // Conservative: general tasks also consume these slots.
        return getEffectiveLoad() < codexSlots;
    }

    /*
     * Tasks dispatched by the controller that have not
     * finished yet.
     *
     * This includes tasks currently running as well as
     * tasks waiting in the worker's local queue.
     */
    private final AtomicInteger outstandingTasks =
            new AtomicInteger(0);

    /*
     * Long-lived gRPC connection used to send commands
     * to this worker.
     */
    private volatile StreamObserver<ControllerMessage> commandStream;


    public WorkerState(
            String workerId,
            String sessionId,
            String hostname,
            int cpuCores,
            long memoryBytes,
            String operatingSystem) {

        this.workerId = workerId;
        this.sessionId = sessionId;
        this.hostname = hostname;
        this.cpuCores = cpuCores;
        this.memoryBytes = memoryBytes;
        this.operatingSystem = operatingSystem;

        this.lastHeartbeat =
                System.currentTimeMillis();

        this.online = true;
    }


    public synchronized boolean sendCommand(
            ControllerMessage message) {

        if (!online || commandStream == null) {
            return false;
        }

        try {

            commandStream.onNext(message);

            return true;
        }
        catch (RuntimeException exception) {

            System.err.println(
                    "Failed to send command to "
                            + workerId
                            + ": "
                            + exception.getMessage()
            );

            commandStream = null;

            return false;
        }
    }


    // =========================================================
    // Controller-side task reservations
    // =========================================================

    public void reserveTask() {

        outstandingTasks.incrementAndGet();
    }


    public void releaseTask() {

        outstandingTasks.updateAndGet(
                current ->
                        Math.max(
                                0,
                                current - 1
                        )
        );
    }


    public int getOutstandingTasks() {

        return outstandingTasks.get();
    }


    /*
     * runningTasks:
     *     latest value reported by worker heartbeat
     *
     * outstandingTasks:
     *     tasks the controller knows it has assigned
     *
     * We use max() instead of adding them because the same
     * running task may appear in both numbers.
     */
    public int getEffectiveLoad() {

        return Math.max(
                runningTasks,
                outstandingTasks.get()
        );
    }


    // =========================================================
    // Command stream
    // =========================================================

    public boolean hasCommandStream() {

        return commandStream != null;
    }


    /*
     * Install a new authoritative command stream.
     *
     * A worker process can reconnect before the controller has
     * observed the old transport closing. Both streams carry the
     * same session ID, so session fencing alone cannot distinguish
     * them.
     *
     * Publish the new stream BEFORE terminating the previous one.
     * That way an old stream's cleanup callback cannot accidentally
     * clear the newly installed stream.
     */
    public synchronized void replaceCommandStream(
            StreamObserver<ControllerMessage> newStream) {

        StreamObserver<ControllerMessage> previousStream =
                commandStream;


        if (previousStream == newStream) {
            return;
        }


        commandStream =
                newStream;


        if (previousStream == null) {
            return;
        }


        try {

            previousStream.onError(
                    Status.UNAVAILABLE
                            .withDescription(
                                    "Worker command stream superseded by reconnect"
                            )
                            .asRuntimeException()
            );

        }
        catch (RuntimeException exception) {

            /*
             * The previous transport may already be closing.
             * The authoritative pointer is still correct because
             * it was replaced before attempting onError().
             */
            System.err.println(
                    "Failed to close superseded command stream for "
                            + workerId
                            + ": "
                            + exception.getMessage()
            );
        }
    }


    /*
     * Compare-and-clear for stream cleanup.
     *
     * This must be one synchronized operation. A separate
     *
     *     getCommandStream() == expected
     *     setCommandStream(null)
     *
     * sequence races with a reconnect installing a new stream
     * between those two calls.
     */
    public synchronized void clearCommandStreamIfCurrent(
            StreamObserver<ControllerMessage> expectedStream) {

        if (commandStream
                == expectedStream) {

            commandStream =
                    null;
        }
    }


    public void setCommandStream(
            StreamObserver<ControllerMessage> commandStream) {

        this.commandStream = commandStream;
    }


    public StreamObserver<ControllerMessage> getCommandStream() {

        return commandStream;
    }


    /*
     * Force the currently installed command stream to end.
     *
     * Merely setting commandStream = null is not enough:
     * the worker process can remain blocked in its gRPC Read()
     * forever and therefore never enter its reconnect loop.
     *
     * Detach the stream first so an old stream callback cannot
     * accidentally interfere with a later replacement stream.
     */
    public synchronized void disconnectCommandStream(
            String reason) {

        StreamObserver<ControllerMessage> stream =
                commandStream;

        commandStream = null;


        if (stream == null) {
            return;
        }


        try {

            stream.onError(
                    Status.UNAVAILABLE
                            .withDescription(reason)
                            .asRuntimeException()
            );

        }
        catch (RuntimeException exception) {

            /*
             * The transport may already be closed.
             *
             * Our local state is still correct because the
             * reference was cleared before attempting onError().
             */
            System.err.println(
                    "Failed to close command stream for "
                            + workerId
                            + ": "
                            + exception.getMessage()
            );
        }
    }


    // =========================================================
    // Worker identity
    // =========================================================

    public String getWorkerId() {

        return workerId;
    }


    public String getSessionId() {

        return sessionId;
    }


    public boolean hasSession(
            String sessionId) {

        return this.sessionId.equals(
                sessionId
        );
    }


    public String getHostname() {

        return hostname;
    }


    public int getCpuCores() {

        return cpuCores;
    }


    public long getMemoryBytes() {

        return memoryBytes;
    }


    public String getOperatingSystem() {

        return operatingSystem;
    }


    // =========================================================
    // Heartbeat state
    // =========================================================

    public long getLastHeartbeat() {

        return lastHeartbeat;
    }


    public void updateHeartbeat(
            double cpuUsage,
            long memoryUsed,
            int runningTasks,
            int slots,
            List<WorkerActivity> activity) {

        this.cpuUsage = cpuUsage;
        this.memoryUsed = memoryUsed;
        this.runningTasks = runningTasks;
        setCodexSlots(slots);
        // Replace the recent history on each heartbeat. It may include completed
        // assignments, so only the durable task and attempt determine live status.
        this.codexActivity = activity.stream()
                .limit(32)
                .filter(event -> event.getUpdatedAtUnixMs() > 0
                        && event.getTaskId().matches("[A-Za-z0-9_-]{1,120}")
                        && event.getAttemptId().matches("[A-Za-z0-9_-]{1,120}")
                        && CODEX_PHASES.contains(event.getPhase()))
                .map(event -> new CodexActivity(event.getTaskId(), event.getAttemptId(),
                        event.getPhase(), event.getUpdatedAtUnixMs()))
                .toList();

        this.lastHeartbeat =
                System.currentTimeMillis();

        this.online = true;
    }


    public void refreshRegistration() {

        this.lastHeartbeat =
                System.currentTimeMillis();

        this.online = true;
    }


    public void setOnline(
            boolean online) {

        this.online = online;
    }


    public boolean isOnline() {

        return online;
    }


    public double getCpuUsage() {

        return cpuUsage;
    }


    public long getMemoryUsed() {

        return memoryUsed;
    }


    public int getRunningTasks() {

        return runningTasks;
    }
    public int getTaskCapacity() {

    return Math.max(
            1,
            Math.min(
                    cpuCores,
                    4
            )
        );
    }


    public boolean hasTaskCapacity() {

        return getEffectiveLoad()
                < getTaskCapacity();
    }
}
