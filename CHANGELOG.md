# Changelog

## [2.8.0+26.4] - 2026-12-12

### Changed
- **Minecraft 26.4:** build for 26.4 (Fabric API 0.169.3, fabric-permissions-api 0.7.2); 26.3 stays on 2.8.0.
- **Block-precise biomes:** snapshots, conversion and restore work per block, as Minecraft 26.4 stores biomes; snapshots taken with 26.3 are still restored.
- `biome.verticalStep` is no longer used.

## [2.8.0] - 2026-12-08

### Added
- **Custom looks:** Wichtel, elves, snowmen and gifts can use a head texture or a resource pack model (`appearance` in `mobs.yml` and `config.yml`).
- **Wichtel outfit:** dyed leather or a resource pack equipment texture without armor points; `hideZombie` for model mode.
- **Elves:** hover (`bob`) and flapping wings (`wings`).
- **Gifts:** `trapped_chest` mode; gifts with a look drop a gift item that can be placed as decoration.
- **Decorations and loot:** decoration items (`decoration.models`) and loot entries (`model`) can use resource pack models; decoration items with a model cannot be placed.

### Fixed
- Snowmen no longer attack creepers.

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
