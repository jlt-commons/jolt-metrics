# Changelog

Notable changes to jolt-metrics. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow SemVer.

## [Unreleased]

## [0.9.0] - 2026-12-13

### Breaking

- JSON reports are **schema 2** (`"schema_version": 2`). An abstraction's `saving` is now in **bits**, not a count of syntax nodes, so it isn't comparable with the `saving` in reports from 0.8.x and earlier. Anything that parsed `report.json` and compared or thresholded `saving` across runs needs to revisit those thresholds. The `Saves` column of the HTML and Markdown reports changes meaning the same way.

### Changed

- An abstraction's saving weighs each syntax node by how unlikely the code's own grammar makes it where it stands, as idiom mining does (Allamanis and Sutton, FSE 2014; Allamanis et al., TSE 2018). Shapes the code is full of rank lower than code built on the project's own names. A use costs the choice of the new function among the nodes of its kind, and a parameter costs the bits an average node carries. ([#36])
- Matches of one pattern that overlap, as in a chain of the pattern, count once: the largest is taken first and uses up the code a smaller one inside it would need. ([#36])
- A use whose parameter would be code over a local the pattern binds is no longer counted, neither as a use nor as code a use takes up, since no caller could pass it in. ([#36])

### Internal

- The grammar moves to `metrics.grammar`, keeping `metrics.abstraction` under the file-length limit. ([#36])

For 0.8.4 and earlier, see the [GitHub releases](https://github.com/jlt-commons/jolt-metrics/releases).

[0.9.0]: https://github.com/jlt-commons/jolt-metrics/compare/v0.8.4...v0.9.0
[#36]: https://github.com/jlt-commons/jolt-metrics/pull/36
