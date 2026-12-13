"""Offline tests for the JSON DAG submitted to Forge."""
import json
import unittest

from scripts.codex_workflow import build_workflow


class CodexWorkflowTest(unittest.TestCase):
    def test_each_scope_has_one_independent_assignment_and_one_shared_goal(self):
        goal = 'Apply the "holiday" discount.\nKeep rounding consistent.'
        parts = ["Implement in price.py", "Test in test_price.py", "Document in README.md"]
        base = "a" * 40
        workflow = build_workflow(goal, parts, "store", base, timeout=120, prefix="discount")
        tasks = workflow["tasks"]
        self.assertEqual(len(tasks), len(parts) + 1)
        self.assertEqual(len({task["key"] for task in tasks}), len(tasks))
        specs = []
        for task in tasks:
            self.assertEqual(task["command"], "forge-codex")
            self.assertEqual(task["timeoutSeconds"], 120)
            self.assertEqual(task["maxAttempts"], 1)
            self.assertEqual(len(task["arguments"]), 1)
            spec = json.loads(task["arguments"][0])
            self.assertEqual(spec["repo"], "store")
            self.assertEqual(spec["base"], base)
            self.assertIn(goal, spec["prompt"])
            specs.append(spec)

        for task, spec, part in zip(tasks, specs, parts):
            self.assertEqual(task["dependsOn"], [])
            self.assertEqual(spec["mode"], "code")
            self.assertFalse(spec.get("inputs"))
            self.assertIn(part, spec["prompt"])
        self.assertEqual(len({spec["publish"] for spec in specs}), len(tasks))
        self.assertEqual(tasks[-1]["dependsOn"], [task["key"] for task in tasks[:-1]])
        self.assertEqual(specs[-1]["mode"], "integrate")
        self.assertEqual(specs[-1]["inputs"], [spec["publish"] for spec in specs[:-1]])

    def test_repeated_submissions_have_distinct_artifact_keys(self):
        def publications():
            workflow = build_workflow("Discount", ["Code", "Tests"], "store", "a" * 40)
            return {json.loads(task["arguments"][0])["publish"] for task in workflow["tasks"]}

        self.assertTrue(publications().isdisjoint(publications()))

    def test_one_scope_cannot_create_a_parallel_workflow(self):
        with self.assertRaises(ValueError):
            build_workflow("Discount", ["Code"], "store", "a" * 40)


if __name__ == "__main__":
    unittest.main()
