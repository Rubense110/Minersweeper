import os
import random
import unittest

from jmetal.core.solution import FloatSolution
from jmetal.util.comparator import DominanceWithConstraintsComparator
from jmetal.util.evaluator import SequentialEvaluator


import test_support  # Configure isolation before importing application modules.

from optimizer import PipelineNSGAIIIOptimizer, SeededPolynomialMutation, SeededSBXCrossover, ThreadPoolEvaluator
from pareto import feasible_non_dominated_evaluation_ids
from pipeline_space import PipelineSearchSpace
from problem import PipelineOptimizationProblem


class PipelineNSGAIIIOptimizerTest(test_support.OptimizerTestCase):
    @staticmethod
    def _solution(evaluation_id, objectives, constraint, is_feasible):
        solution = FloatSolution([0.0], [1.0], len(objectives), 1)
        solution.objectives = list(objectives)
        solution.constraints = [constraint]
        solution.attributes["evaluation_id"] = evaluation_id
        solution.attributes["is_feasible"] = is_feasible
        return solution

    def _build_problem(self, seed=None):
        space = PipelineSearchSpace(excluded_miners=("split",))

        def evaluator(_log, pipeline, _metrics):
            params = pipeline["miner"]["parameters"]
            quality = float(len(params)) / 10.0
            return test_support.evaluation_result({
                "fitness": quality,
                "precision": quality * 0.9,
                "simplicity": quality * 0.8,
                "generalisation": quality * 0.7,
            })

        return PipelineOptimizationProblem(
            log_path="dummy.xes",
            metrics_list=["fitness", "precision", "simplicity", "generalisation"],
            required_metrics=["fitness", "precision", "simplicity", "generalisation"],
            search_space=space,
            evaluator=evaluator,
            rng=random.Random(seed) if seed is not None else None,
        )

    def test_direct_optimizer_caps_workers_and_closes_executor_after_run(self):
        from unittest.mock import patch
        problem = self._build_problem()
        with patch.dict(os.environ, {"OPT_MAX_EVALUATION_WORKERS": "2"}), patch("optimizer.os.cpu_count", return_value=16):
            optimizer = PipelineNSGAIIIOptimizer(problem=problem, max_evaluations=4, population_size=4, n_partitions=1, n_workers=16)
            self.assertEqual(2, optimizer.effective_config["n_workers"])
            evaluator = optimizer.algorithm.population_evaluator
            self.assertEqual(2, evaluator.max_workers)
            optimizer.run()
            with self.assertRaises(RuntimeError):
                evaluator.executor.submit(lambda: None)

    def test_optimizer_runs_and_returns_non_dominated(self):
        problem = self._build_problem()

        optimizer = PipelineNSGAIIIOptimizer(
            problem=problem,
            max_evaluations=12,
            n_partitions=1,
        )
        optimizer.run()

        self.assertIsNotNone(optimizer.get_result())
        self.assertGreater(len(optimizer.get_result()), 0)
        self.assertIsNotNone(optimizer.get_non_dominated())
        self.assertGreater(len(optimizer.get_non_dominated()), 0)

    def test_feasible_solution_dominates_infeasible_solution_with_better_objectives(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(), max_evaluations=4, n_partitions=1)
        feasible = self._solution("feasible", [-0.8, -0.8, -0.8, -0.8], 0.0, True)
        infeasible = self._solution("infeasible", [-1.0, -1.0, -1.0, -1.0], -1.0, False)

        front = optimizer._calculate_non_dominated([feasible, infeasible])

        self.assertIsInstance(optimizer.algorithm.dominance_comparator, DominanceWithConstraintsComparator)
        self.assertEqual([feasible], front)
        self.assertEqual({"feasible"}, feasible_non_dominated_evaluation_ids([feasible, infeasible]))

    def test_feasible_front_keeps_mutually_non_dominated_solutions_and_excludes_infeasible(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(), max_evaluations=4, n_partitions=1)
        first = self._solution("first", [-0.9, -0.3], 0.0, True)
        second = self._solution("second", [-0.3, -0.9], 0.0, True)
        infeasible = self._solution("infeasible", [-1.0, -1.0], -1.0, False)

        self.assertEqual([first, second], optimizer._calculate_non_dominated([first, second, infeasible]))

    def test_feasible_front_is_empty_when_every_solution_is_infeasible(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(), max_evaluations=4, n_partitions=1)
        first = self._solution("first", [-1.0, -1.0], -1.0, False)
        second = self._solution("second", [-0.5, -0.5], -1.0, False)

        self.assertEqual([], optimizer._calculate_non_dominated([first, second]))

    def test_valid_solution_dominates_failed_evaluation_with_better_objectives(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(), max_evaluations=4, n_partitions=1)
        valid = self._solution("valid", [-0.5] * 4, 0.0, True)
        failed = self._solution("failed", [-1.0] * 4, -1.0, True)
        failed.attributes["evaluation_error"] = "invalid metric"
        self.assertEqual(-1, optimizer.algorithm.dominance_comparator.compare(valid, failed))
        self.assertEqual([valid], optimizer._calculate_non_dominated([valid, failed]))

    def test_public_front_excludes_errors_even_with_legacy_zero_constraint(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(), max_evaluations=4, n_partitions=1)
        valid = self._solution("valid", [-0.5] * 4, 0.0, True)
        failed = self._solution("failed", [-1.0] * 4, 0.0, True)
        failed.attributes["evaluation_error"] = "invalid metric"
        self.assertEqual([valid], optimizer._calculate_non_dominated([valid, failed]))
        self.assertEqual([], optimizer._calculate_non_dominated([failed]))
        self.assertEqual({"valid"}, feasible_non_dominated_evaluation_ids([valid, failed]))

    def test_optimizer_uses_sequential_evaluator_by_default(self):
        problem = self._build_problem()
        optimizer = PipelineNSGAIIIOptimizer(problem=problem, max_evaluations=4, n_partitions=1)
        self.assertIsInstance(optimizer.algorithm.population_evaluator, SequentialEvaluator)

    def test_optimizer_uses_thread_pool_evaluator_when_n_workers_gt_one(self):
        problem = self._build_problem()
        optimizer = PipelineNSGAIIIOptimizer(problem=problem, max_evaluations=4, n_partitions=1, n_workers=3)
        self.assertIsInstance(optimizer.algorithm.population_evaluator, ThreadPoolEvaluator)

    def test_optimizer_invalid_workers_raises(self):
        problem = self._build_problem()
        with self.assertRaises(ValueError):
            PipelineNSGAIIIOptimizer(problem=problem, n_workers=0)

    def test_population_derived_from_odd_reference_count_is_rounded_up(self):
        optimizer = PipelineNSGAIIIOptimizer(problem=self._build_problem(),
            population_size=None, n_partitions=4, max_evaluations=72, seed=42)
        self.assertEqual(35, optimizer.effective_config['reference_direction_count'])
        self.assertIsNone(optimizer.effective_config['requested_population_size'])
        self.assertEqual(36, optimizer.effective_config['population_size'])
        optimizer.run()
        self.assertEqual([36,72], [s['evaluations_done'] for s in optimizer.get_population_snapshots()])

    def test_population_rejects_invalid_sizes_before_evaluation(self):
        for size in (0, -3, 2.5, True, 'bad'):
            with self.subTest(size=size), self.assertRaisesRegex(ValueError, 'population_size'):
                PipelineNSGAIIIOptimizer(problem=self._build_problem(), population_size=size)

    def test_optimizer_captures_generation_snapshots(self):
        problem = self._build_problem()

        optimizer = PipelineNSGAIIIOptimizer(
            problem=problem,
            max_evaluations=8,
            population_size=4,
            n_partitions=1,
        )
        optimizer.run()

        snapshots = optimizer.get_population_snapshots()
        self.assertEqual(2, len(snapshots))
        self.assertEqual([1, 2], [snapshot["snapshot_index"] for snapshot in snapshots])
        self.assertEqual([4, 8], [snapshot["evaluations_done"] for snapshot in snapshots])
        self.assertTrue(all(len(snapshot["solutions"]) == 4 for snapshot in snapshots))


    def test_seeded_variation_operators_modify_solution_variables(self):
        parent1 = FloatSolution([0.0, 0.0], [1.0, 1.0], 2, 0)
        parent2 = FloatSolution([0.0, 0.0], [1.0, 1.0], 2, 0)
        parent1.variables = [0.2, 0.8]
        parent2.variables = [0.8, 0.2]

        crossover = SeededSBXCrossover(probability=1.0, distribution_index=20.0, rng=random.Random(7))
        offspring = crossover.execute([parent1, parent2])

        self.assertNotEqual(parent1.variables, offspring[0].variables)
        self.assertNotEqual(parent2.variables, offspring[1].variables)

        mutation_target = FloatSolution([0.0, 0.0], [1.0, 1.0], 2, 0)
        mutation_target.variables = [0.5, 0.5]
        mutation = SeededPolynomialMutation(probability=1.0, distribution_index=20.0, rng=random.Random(11))
        mutation.execute(mutation_target)

        self.assertNotEqual([0.5, 0.5], mutation_target.variables)

    def test_reevaluation_does_not_copy_parent_evaluation_payload(self):
        class EvaluationPayload:
            def __deepcopy__(self, memo):
                raise AssertionError("discarded evaluation payload was copied")

        parent = FloatSolution([0.0], [1.0], 2, 0)
        parent.variables = [0.3]
        parent.attributes.update(metrics=EvaluationPayload(), retained={"values": [1]})
        crossover = SeededSBXCrossover(
            probability=1.0,
            distribution_index=20.0,
            rng=random.Random(7),
            discarded_attributes=PipelineOptimizationProblem.reevaluated_attributes(),
        )

        first, second = crossover.execute([parent, parent])

        self.assertIs(first, second)
        self.assertEqual(parent.variables, first.variables)
        self.assertIn("metrics", parent.attributes)
        self.assertNotIn("metrics", first.attributes)
        self.assertEqual(parent.attributes["retained"], first.attributes["retained"])
        self.assertIsNot(parent.attributes["retained"], first.attributes["retained"])

    def test_seeded_optimizer_reproduces_final_population(self):
        def run_once():
            problem = self._build_problem(seed=42)
            optimizer = PipelineNSGAIIIOptimizer(
                problem=problem,
                max_evaluations=8,
                population_size=4,
                n_partitions=1,
                seed=42,
                rng=problem.rng,
            )
            optimizer.run()
            return [
                [round(value, 10) for value in solution.variables]
                for solution in optimizer.get_result()
            ]

        self.assertEqual(run_once(), run_once())

    def test_seeded_operators_match_upstream_values_and_random_stream(self):
        import copy
        from unittest.mock import patch
        from jmetal.operator.crossover import SBXCrossover
        from jmetal.operator.mutation import PolynomialMutation
        lower, upper = [0., -1., .5, 0.], [1., 1., .5, 1.]
        parents = [FloatSolution(lower, upper, 2, 0) for _ in range(2)]
        parents[0].variables, parents[1].variables = [0., -.8, .5, 1.], [1., .7, .5, 0.]
        originals = [list(p.variables) for p in parents]
        for probability in (0., .9, 1.):
            for seed in (0, 1, 42, 2**53 - 1):
                with self.subTest(probability=probability, seed=seed):
                    reference, private = random.Random(seed), random.Random(seed)
                    with patch('jmetal.operator.crossover.random', reference):
                        expected = SBXCrossover(probability, 20).execute(parents)
                    actual = SeededSBXCrossover(probability, 20, private).execute(parents)
                    self.assertEqual([p.variables for p in expected], [p.variables for p in actual])
                    self.assertEqual(reference.getstate(), private.getstate())
                    reference, private = random.Random(seed), random.Random(seed)
                    with patch('jmetal.operator.mutation.random', reference):
                        expected = PolynomialMutation(probability, 20).execute(copy.deepcopy(parents[0]))
                    actual = SeededPolynomialMutation(probability, 20, private).execute(copy.deepcopy(parents[0]))
                    self.assertEqual(expected.variables, actual.variables)
                    self.assertEqual(reference.getstate(), private.getstate())
        self.assertEqual(originals, [p.variables for p in parents])

    def test_executor_is_closed_when_algorithm_fails_or_is_cancelled(self):
        from execution_control import JobCancelled
        from unittest.mock import patch
        for error in (RuntimeError('algorithm failed'), JobCancelled('cancelled'), KeyboardInterrupt()):
            with self.subTest(error=type(error).__name__):
                optimizer = PipelineNSGAIIIOptimizer(self._build_problem(), n_workers=2)
                evaluator = optimizer.algorithm.population_evaluator
                evaluator.executor.submit(lambda: None).result(5)
                with patch.object(optimizer.algorithm, 'run', side_effect=error):
                    with self.assertRaises(type(error)):
                        optimizer.run()
                with self.assertRaises(RuntimeError):
                    evaluator.executor.submit(lambda: None)


if __name__ == "__main__":
    unittest.main()
