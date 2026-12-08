# ChristmasSeason for Fabric 🎄

Winter biomes, snowstorms, gifts, decorations and festive mobs for Fabric servers. This is the
Fabric version of the [ChristmasSeason](https://modrinth.com/plugin/christmas-season) Paper/Folia
plugin ([source](https://github.com/BoondockSulfur/ChristmasSeason)) with the same features, commands,
permissions and config files.

Server-side only: players join with a vanilla client, no client mod or resource pack needed.

## Features

- **Winter biomes** around players: biomes turn snowy while the event runs and are restored
  exactly afterwards (SQLite snapshot, backups, compare and repair commands). Natural snow and
  ice and everything players build stay untouched.
- **Snowstorms** on a configurable rhythm.
- **Gift chests** near players with weighted loot tiers, protected from hoppers and explosions.
- **Glowing decorations** that disappear after a while.
- **Wichtel** steal items and play harmless pranks, **elves** bring stolen items back, heal,
  hand out treats and grow crops, **snowmen** pelt players without damage. Players can opt out
  with `/xmasoptout`.
- **Custom looks:** Wichtel, elves, snowmen and gifts can wear a head with your own texture (no
  resource pack needed) or a model from your resource pack; elves can hover and flap wings,
  gifts can drop as decoration items; decoration and loot items can use models too. An example
  resource pack is included in the plugin repository.
- **Advent calendar** (`/advent`) with one reward per day.
- **Schedule:** start and end the season automatically (time zone aware).
- **Claim protection:** no spawns, mischief or biome changes inside claims (see Integrations).
- Languages: English and German.

## Requirements

| | Version |
|---|---|
| Minecraft | 26.3 |
| Fabric Loader | 0.19.3 or newer (or Quilt Loader) |
| Fabric API | any version for 26.3 |
| Java | 25 |

SQLite, SnakeYAML, fabric-permissions-api, Common Protection API and Text Placeholder API are
bundled in the jar.

## Installation

1. Put the jar and Fabric API into `mods/`.
2. Start the server once; the config files are created in `config/christmas-season/`.
3. Set `snowWorld` and the schedule in `config.yml`, then `/xmas reload`.
4. `/xmas on` starts the event, `/xmas off` ends it and restores the biomes.

## Commands

| Command | Description |
|---|---|
| `/xmas on` \| `off` \| `status` \| `reload` | Event control |
| `/xmas storm <on\|off\|toggle\|pulse>` | Snowstorm control |
| `/xmas feature <name> [on\|off]` | Switch single features |
| `/xmas biome <info\|status\|set\|restore\|compare\|fix-diff\|convert-all\|clearsnap>` | Biome tools |
| `/xmas backup <list\|create\|restore\|clear>` | Snapshot backups |
| `/xmas stats` | Gift statistics |
| `/xmas debug [verbose]` | Debug output |
| `/xmas update check` | Check for a newer version |
| `/xmasgift` | Spawn a gift chest at your position (on air or a snow layer) |
| `/advent [day]` | Open today's advent door (aliases `/adventskalender`, `/xmasadvent`) |
| `/xmasoptout <wichtel\|elves\|snowmen\|all>` | Switch festive mobs off for yourself |

## Permissions

Works with any permission mod that supports fabric-permissions-api (e.g. LuckPerms). Without
one, admin permissions require operator level 2 and player permissions are granted to everyone.

| Permission | Default | Description |
|---|---|---|
| `xmas.admin` | OP | All `/xmas` commands, `/xmasgift`, update notices |
| `xmas.advent` | everyone | `/advent` |
| `xmas.optout` | everyone | `/xmasoptout` |
| `xmas.bypass.snowmen` | nobody | Snowmen never target this player |

## Configuration

- `config.yml`: event, schedule, biomes, snowstorm, gifts, decorations, advent calendar,
  claim protection, update checker
- `mobs.yml`: Wichtel, elves and snowmen
- `messages_<language>.yml`: all texts

Missing keys are added on startup with their comments; existing values are never changed (the
previous file is kept as `.old`). The event state is stored in `data/state.yml`.

### Custom looks

`appearance` sections: `wichtel`, `elves`, `snowmen` in `mobs.yml`, `gifts` in `config.yml`.

- `mode: head` – a player head; `headTexture` takes the *Value* (Base64) of a head (e.g. from
  minecraft-heads.com), a `textures.minecraft.net` URL or the texture hash. Every player sees
  it, no resource pack needed.
- `mode: model` – an item with a model from your resource pack (`model`, e.g.
  `christmasseason:elf`). Elves and snowmen turn invisible and carry the model, their name
  stays visible; `scale`, `offsetY`, `bob` (hover) and, for elves, `wings` (model, `offsetY`,
  `offsetBack`, `strokeTicks`) adjust it.
- Wichtel: the look is worn on the head. `outfit` dresses them in dyed leather (`helmet`,
  `chestplate`, `leggings`, `boots` as `#RRGGBB`) and/or an `equipment` texture from the pack,
  without armor points. With `mode: model` the zombie is hidden unless `hideZombie: false`.
- Gifts: `mode: trapped_chest` makes gifts trapped chests, so the pack can give them their own
  chest texture. With a head or model gifts are barrels under the look; broken, they drop a gift
  item that can be placed again as a decoration gift.

`decoration.models` in `config.yml` maps decoration materials to resource pack models, e.g.
`MELON_SLICE: "christmasseason:candy_cane"`; loot entries take `model` as well. Items with a
model cannot be placed as blocks, so a food item as base makes the decoration edible. Model keys
point to item model definitions (`assets/<namespace>/items/<name>.json`). Players without the
pack see a missing texture, so use `model` only with a server resource pack.

## Integrations

- **Claims:** every claim mod that supports the
  [Common Protection API](https://github.com/Patbox/common-protection-api) (e.g. Flan, Get Off My
  Lawn), plus [Open Parties and Claims](https://modrinth.com/mod/open-parties-and-claims).
  `regionIntegration.allowInClaims` allows spawns inside claims, `biome.exclude.claims` keeps
  claimed chunks unchanged. Stealing, pranks and crop growing never happen inside claims.
- **Placeholders** ([Text Placeholder API](https://modrinth.com/mod/placeholder-api)):
  `%xmas:active%`, `%xmas:snowstorm%`, `%xmas:days_until_start%`, `%xmas:days_left%`,
  `%xmas:gifts_opened_total%`, `%xmas:tracked_mobs%`, `%xmas:tracked_gifts%`, and per player
  `%xmas:gifts_opened%`, `%xmas:advent_claimed%`, `%xmas:advent_today%` (`closed`/`claimed`/`open`).

## API for other mods

```java
ChristmasSeasonEvents.STATE_CHANGED.register((active, cause) -> { ... });
ChristmasSeasonEvents.ALLOW_GIFT_SPAWN.register((level, pos) -> true);   // false cancels
ChristmasSeasonEvents.GIFT_OPENED.register((player, pos) -> { ... });
ChristmasSeasonEvents.ALLOW_ADVENT_CLAIM.register((player, day) -> true); // false cancels
```

All events fire on the server thread.

## Building

```bash
./gradlew build
```

The jar is written to `build/libs/`. Requires Java 25.

## License

MIT, see [LICENSE](LICENSE).
