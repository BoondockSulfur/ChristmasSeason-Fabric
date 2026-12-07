# Changelog

## [2.8.0] - 2026-12-07

### Added
- **Custom looks:** Wichtel can wear a head with your own texture (no resource pack needed) or a resource pack model (`wichtel.appearance` in `mobs.yml`).
- **Decorations:** decoration items can use resource pack models (`decoration.models`).

## [2.7.1] - 2026-12-02

### Changed
- **Performance:** chunk loads no longer query the snapshot database.

### Fixed
- **Gifts:** the second rare item only drops in addition to the first, as documented.
- **Gifts:** `/xmasgift` never replaces a block.

## [2.7.0] - 2026-11-28

### Added
- **Biome:** `biome.exclude.biomes` keeps chosen biomes (e.g. a desert) unconverted.

### Fixed
- **Biome:** snow and ice under vines, lily pads, ladders and similar blocks are removed on restore.
- **Biome:** snow and ice that got built over during the event are removed on restore.
- **Biome:** snow that spilled into neighbouring chunks is removed even if they are not loaded at `/xmas off`.

## [2.6.0] - 2026-11-26

### Added
- First Fabric version of ChristmasSeason with the features, commands, permissions and config files of the Paper plugin.
- Claim protection via Common Protection API and Open Parties and Claims (`regionIntegration.allowInClaims`, `biome.exclude.claims`).
- Placeholders via Text Placeholder API (`%xmas:<name>%`).
- `ChristmasSeasonEvents` for other mods.
- Runs on Quilt as well.
