# OrbitalWolves

Add-on for [OrbitalPlus](https://github.com/grigorehunduu-droid/OrbitalPlus).

## What it does
- **Orbital wolves**: wolves from the OrbitalPlus wolf strike get netherite wolf armor, invisibility, Strength and Speed.
- **Railguns bypass totems**: OrbitalPlus railgun arrows ignore Totems of Undying.
- **Orbital Null Rod** (`/nullrod [small|medium|large|mega|all] [player]`): aim, ender pearls rain from the sky, and a black fake player
  ("Null", a Mannequin in max netherite) spawns where each pearl lands, each with a random 10-digit name. Every legion also gets a Commander (name made of underscores, max mace, full quartz flow armor trims, tougher).
  Nulls never attack on sight: only whoever hits you, whoever you hit, or whoever hits them. Sneak + right-click sends them away. `/nullrod clear` removes all.
- **Supreme Null Commander** (`/nullrod supreme [player]`): one boss with a PvP AI - elytra mace dives that lead the target (damage grows with fall height), Wind Burst combo re-dives, crit-hops, circle strafing, arrow dodging, pearling after runners, golden apples when low, and 3 totems.
- **Worker Nulls** (Worker Null Rod, `/worker`): helpers that never fight. They float through blocks and dig an area or only its edge (down to bedrock with `deep`), mine whole ore veins, chop trees and replant, harvest and replant farms, and pick up dropped items. Loot goes into linked chests (`/worker chest`), with a trash list.
- **Worker builds** (`/worker build`): Worker Nulls build .litematic, .schem (WorldEdit) and .nbt (structure block) files with blocks from linked chests. They clear the spot first (loot to chests), build bottom-up, and pause until missing materials are added. `/worker build litematica` builds the Litematica ghost exactly where it is placed (reads the Litematica save on the server PC). Preview box, rotate, move, materials list.
- **Supreme assassin**: `/scommander kill <player>` - the Supreme Null Commander appears 100 blocks away, flies in with an elytra, mace-dives and hunts the player until they die, then teleports back and hands over their loot in shulker boxes (`status`, `stop`).
- **Smart squads** (normal Nulls + Royal Guards): jobs per legion (swordsmen, shields, archers, medic, mace Commander that leap-smashes), ring fighting where only the closest 6 engage and the rest rotate in, retreat-and-heal, pearls, arrow dodging, call for help, formation following, orders (left-click target, sneak+left-click follow/guard/stay, `/nullrod follow|guard|stay|attack <player>|calm`), pillaring/digging/wall breaching, Royal bodyguards, the Supreme as general. Workers fight back and call a 12-Null backup legion.
- **Null Assassin Rod** (`/nassassin give`): a pack of 35 sword fighters (random names like `_gapbey7b_`, netherite with redstone flow trims, totems). Duelists, cobweb throwers and flankers; only the closest 8 engage while the rest circle and rotate in; hits timed to i-frames with W-taps. `/nassassin kill <player>` sends all 35 running in from 100 blocks away.
- **Supreme weapons**: the Supreme Commander uses the secret weapons in fights and calls OrbitalPlus strikes during contracts, immune to his own blasts.
- **Wraith Rod** (`/wraith give`): a pack of 12 invisible Wraiths in max netherite with lapis rib trims - mace divers, spear lancers, riptide/trident fighters and brawlers that surround the target and time hits for i-frames. `/wraith kill <player>` sends the whole pack in from 100 blocks away in formation.
- **Build gatherers**: when a build runs out of blocks, the workers auto-craft/cut/smelt from chest items using the game's own recipes, and extra Worker Nulls are summoned to mine/chop/pick plants and hunt mobs (never pets, named, babies, penned animals or the last 2 of a kind) for the raw materials (underground or real trees only, never near chests/beds/signs, never under the build). Things that can't be gathered (wool, etc.) are listed for you to add.
- **Pearl trap refill** (`/ptrap [status|fill|on|off]`): keeps one ender pearl per online player floating in a bubble-column stasis
  chamber at the spot set in `config.yml`. Only refills while the bubble column is there.
- **Secret weapons** (`/sw give <weapon|all> [player]`, alias of `/sweapon`):
  Black Hole Rod, Freeze Ray, Mirror Rod, Storm Rod, Trapdoor Rod, Chicken Curse, Ghost Cloak, Yeet Stick,
  Item Magnet, Homing Swarm, Null Swarm Bomb, Swap Rod.
- **Fill dispensers** (`/filldispensers [status|stop]`): puts a water bucket in every dispenser in every world (skips ones that already have one).
- **Chunk loader** (`/chunkload add <name> [radius]`, `remove [name]`, `list`): keeps an area like an iron farm loaded and running forever, even with nobody online.
- **Royal Guard Rod** (`/royalguard give [player]`, `/royalguard kings`): the king's Null Rod. Comes in small/medium/large/mega. Guards wear full max diamond, have a knight skin and real-looking names, a gold-trimmed Captain with a mace, and drop no gear. Players with `orbitalwolves.royalguard.receive` get it once automatically.

Permissions (op by default): `orbitalwolves.nullrod`, `orbitalwolves.trap`, `orbitalwolves.weapons`.
Everything is tunable in `config.yml`. Requires **OrbitalPlus**.
## Build

Needs **JDK 25** and the Paper 26.2 server jar (or `paper-api` 26.2).

```
javac --release 25 -encoding UTF-8 -cp paper-26.2.jar;libraries/* -d build src/**/*.java
copy src\*.yml build\
jar --create --file OrbitalWolves-1.0.0.jar -C build .
```

Or grab the ready jar from **Releases**, drop it in `plugins/` and restart.
Made for **Paper 26.2**.

## Talking Commander (optional)

With [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) on the server, the Supreme Commander talks. Players speak to him in proximity voice chat (or type `commander ...` near it); Google Gemini understands them and he answers out loud with a Gemini voice. His owner can give orders by voice (kill <player>, stop, follow, stay, guard).

Put your own Gemini API key in `plugins/OrbitalWolves/gemini-key.txt` (the plugin creates the file). `/commandervoice` shows the status, `/commandervoice test` makes a Commander speak. Note: what players say near a Commander is sent to Google Gemini.

### Groq (optional, recommended)

Put a free Groq API key (https://console.groq.com/keys) in `plugins/OrbitalWolves/groq-key.txt`. The Supreme Commander then hears you with Whisper and thinks with a fast open model on Groq (about 1 second), and Gemini is only used for his voice. Without it, Gemini does everything (its free plan allows about 20 messages a day per model). Voice near the Commander is sent to Groq and Google.
