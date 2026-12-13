package dev.forge.controller.api;

import dev.forge.controller.task.ForgeTask;
import dev.forge.controller.task.TaskAttempt;
import dev.forge.controller.task.TaskStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;


public record WorkflowTaskResponse(
        String key,
        String taskId,
        String status,
        List<String> dependsOn,
        String kind,
        String assignment,
        String workerId,
        String attemptId,
        String commit,
        String artifact,
        String summary,
        List<String> tests
) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static boolean isCodex(ForgeTask task) {
        return "forge-codex".equals(task.getCommand());
    }

    public static WorkflowTaskResponse from(ForgeTask task, List<String> dependencies, TaskAttempt latest) {
        boolean codex = isCodex(task);
        JsonNode spec = codex && !task.getArguments().isEmpty()
                ? parseObject(task.getArguments().getFirst()) : null;
        String kind = codex ? "CODEX" : "COMMAND";
        String assignment = null;
        if (spec != null) {
            if ("integrate".equals(spec.path("mode").stringValue(""))) {
                kind = "COMBINE";
            }
            String prompt = spec.path("prompt").stringValue("");
            if (!prompt.isBlank()) {
                assignment = prompt.length() > 4000 ? prompt.substring(0, 3999) + "…" : prompt;
            }
        }
        String attempt = latest != null && latest.getWorkerId() != null
                && latest.getWorkerId().equals(task.getWorkerId()) ? latest.getId() : null;
        Receipt result = spec != null && task.getStatus() == TaskStatus.SUCCEEDED
                ? receipt(task, spec) : Receipt.EMPTY;

        return new WorkflowTaskResponse(task.getWorkflowTaskKey(), task.getId(), task.getStatus().name(),
                dependencies, kind, assignment, task.getWorkerId(), attempt,
                result.commit(), result.artifact(), result.summary(), result.tests());
    }

    private record Receipt(String commit, String artifact, String summary, List<String> tests) {
        private static final Receipt EMPTY = new Receipt(null, null, null, List.of());
    }

    private static Receipt receipt(ForgeTask task, JsonNode spec) {
        JsonNode result = parseObject(task.getStdout());
        if (result == null) {
            return Receipt.EMPTY;
        }
        // A replay can return the original attempt's receipt. Identity is the
        // logical task and its immutable inputs, not the transport attempt.
        String commit = result.path("commit").stringValue("");
        String artifact = result.path("artifact").stringValue("");
        JsonNode report = result.path("report");
        JsonNode tests = report.path("tests");
        if (!task.getId().equals(result.path("task_id").stringValue(""))
                || !spec.path("base").isString() || !spec.path("base").equals(result.path("base"))
                || !spec.path("repo").isString() || !spec.path("repo").equals(result.path("repo"))
                || !commit.matches("[0-9a-f]{40}") || !artifact.matches("[A-Za-z0-9_-]{1,120}")
                || !artifact.equals(spec.path("publish").stringValue(""))
                || !report.path("success").booleanValue(false) || !report.path("summary").isString()
                || !tests.isArray() || !tests.valueStream().allMatch(JsonNode::isString)) {
            return Receipt.EMPTY;
        }
        return new Receipt(commit, artifact, report.path("summary").stringValue(),
                tests.valueStream().map(JsonNode::stringValue).toList());
    }

    private static JsonNode parseObject(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(value);
            return node != null && node.isObject() ? node : null;
        } catch (JacksonException ignored) {
            // A malformed or truncated runner response must not break the whole workflow view.
            return null;
        }
    }
}
