# Minersweeper

Use `origin/develop` as the reference for optimization reviews and start independent work from that line. Continue dependent work from its review branch.

Exclude `declarative-rules` from reviews, branch comparisons, benchmarks, merges and integrations until the user explicitly asks to recover it. The branch is reserved for later work.

Use CPU-only Colab runtimes for remote benchmarks. Release the runtimes when the samples have been collected.

For conformance, assume token replay (`replay-token`) in analysis, benchmarks, and optimization work unless the user explicitly requests another mode.

Preserve evaluation parallelism when reducing memory use. A single-worker run can diagnose sequential costs. Validate optimizations at the same worker count, with the same inputs and limits, and check end-to-end time as well as RAM.
