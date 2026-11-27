# Changelog

## [Unreleased]

### Added
- **Biome:** `biome.exclude.biomes` keeps chosen biomes (e.g. a desert) unconverted.

### Fixed
- **Biome:** snow under vines, glow lichen and other hanging blocks is removed on restore.
- **Biome:** ice under lily pads is thawed on restore.

## [2.6.0] - 2026-11-26

### Added
- First Fabric version of ChristmasSeason with the features, commands, permissions and config files of the Paper plugin.
- Claim protection via Common Protection API and Open Parties and Claims (`regionIntegration.allowInClaims`, `biome.exclude.claims`).
- Placeholders via Text Placeholder API (`%xmas:<name>%`).
- `ChristmasSeasonEvents` for other mods.
- Runs on Quilt as well.
