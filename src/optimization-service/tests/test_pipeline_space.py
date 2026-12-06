import unittest


import test_support  # Configure isolation before importing application modules.

from pipeline_space import PipelineSearchSpace
from parameters.miners import MINER_CATALOG


class PipelineSearchSpaceTest(unittest.TestCase):
    def test_alpha_search_space_excludes_sharp_and_dollar(self):
        alpha_spec = MINER_CATALOG["alpha"]
        self.assertEqual(
            [variant.key for variant in alpha_spec.variants],
            ["classic", "plus", "plus_plus", "robust"],
        )
        self.assertEqual(
            alpha_spec.parameters["alpha_version"].choices,
            ["CLASSIC", "PLUS", "PLUS_PLUS", "ROBUST"],
        )

        space = PipelineSearchSpace(excluded_miners=("ilp", "hybrid_ilp"))
        alpha_variant = space.variables[space.index_by_key["miner::alpha::variant"]]
        self.assertEqual(alpha_variant.choices, ["classic", "plus", "plus_plus", "robust"])

    def test_split_catalog_exposes_single_sm_variant(self):
        split_spec = MINER_CATALOG["split"]
        variant_keys = [variant.key for variant in split_spec.variants]
        self.assertEqual(variant_keys, ["sm"])
        self.assertEqual(set(split_spec.parameters.keys()), {"epsilon", "eta"})

    def test_build_space_has_basic_selectors(self):
        space = PipelineSearchSpace(excluded_miners=("split",))
        self.assertIn("preprocessing::selected", space.index_by_key)
        self.assertIn("miner::selected", space.index_by_key)
        self.assertNotIn("split", space.miner_keys)
        self.assertGreater(len(space.variables), 0)

    def test_decode_returns_pipeline_shape(self):
        space = PipelineSearchSpace(excluded_miners=("split",))
        values = [(var.min_val + var.max_val) / 2 for var in space.variables]
        decoded = space.decode(values)

        self.assertIn("preprocessing", decoded)
        self.assertIn("miner", decoded)
        self.assertIn("parameters", decoded["preprocessing"])
        self.assertIn("parameters", decoded["miner"])
        self.assertIn(decoded["preprocessing"]["key"], space.preprocessing_keys)
        self.assertIn(decoded["miner"]["key"], space.miner_keys)

    def test_decode_without_preprocessing_when_all_excluded(self):
        space = PipelineSearchSpace(
            excluded_miners=("split",),
            excluded_preprocessings=(
                "matrix_filter",
                "repair_log_filter",
                "variant_filter",
                "projection_filter",
            ),
        )
        values = [(var.min_val + var.max_val) / 2 for var in space.variables]
        decoded = space.decode(values)

        self.assertNotIn("preprocessing", decoded)
        self.assertEqual(decoded["preprocessings"], [])
        self.assertIn("miner", decoded)
        self.assertNotIn("preprocessing::selected", space.index_by_key)
        self.assertEqual(space.preprocessing_keys, [])

    def test_hybrid_ilp_lp_filter_gating(self):
        space = PipelineSearchSpace(excluded_miners=("split",))
        for selector, label, included in (
            (0, "None", set()),
            (1, "Sequence Encoding Filter", {"sequence_encoding_cutoff_level"}),
            (2, "Slack Variable Filter", {"slack_variable_filter_threshold"}),
        ):
            with self.subTest(filter=label):
                values = [var.min_val for var in space.variables]
                values[space.index_by_key["miner::selected"]] = space.miner_keys.index("hybrid_ilp")
                values[space.index_by_key["miner::hybrid_ilp::variant"]] = 0
                values[space.index_by_key["miner::hybrid_ilp::param::lp_filter"]] = selector
                decoded = space.decode(values)
                params = decoded["miner"]["parameters"]
                self.assertEqual("hybrid_ilp", decoded["miner"]["key"])
                self.assertEqual(label, params["lp_filter"])
                optional = {"slack_variable_filter_threshold", "sequence_encoding_cutoff_level"}
                self.assertEqual(included, optional.intersection(params))

    def test_variant_level_exclusion_removes_alpha_plus_plus_only(self):
        space = PipelineSearchSpace(excluded_miners=("ilp", "hybrid_ilp", "alpha:plus_plus"))
        self.assertIn("alpha", space.miner_keys)
        alpha_variant = space.variables[space.index_by_key["miner::alpha::variant"]]
        self.assertEqual(["classic", "plus", "robust"], alpha_variant.choices)
        self.assertEqual(["classic", "plus", "robust"], [v.key for v in space.variants_by_miner["alpha"]])
        seen_labels = set()
        for raw_idx in (0.0, 0.49, 0.5, 1.0, 1.5, 2.0, 3.0):
            values = [var.min_val for var in space.variables]
            values[space.index_by_key["miner::selected"]] = space.miner_keys.index("alpha")
            values[space.index_by_key["miner::alpha::variant"]] = raw_idx
            decoded = space.decode(values)
            seen_labels.add(decoded["miner"]["variant"])
        self.assertEqual({"Alpha", "Alpha+", "AlphaR"}, seen_labels)
        self.assertNotIn("Alpha++", seen_labels)

    def test_excluding_all_variants_of_family_excludes_family(self):
        space = PipelineSearchSpace(excluded_miners=("ilp", "hybrid_ilp", "split::sm"))
        self.assertNotIn("split", space.miner_keys)
        self.assertNotIn("miner::split::variant", space.index_by_key)


if __name__ == "__main__":
    unittest.main()
