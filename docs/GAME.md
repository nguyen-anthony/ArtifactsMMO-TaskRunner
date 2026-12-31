# ArtifactsMMO: game and API notes

These are facts learned while building this engine. Most were verified against the live API. The authoritative references are the `artifacts-docs` submodule, `openapi.json` and https://docs.artifactsmmo.com.

## API basics

| Environment | API | Websocket |
|---|---|---|
| Production | `https://api.artifactsmmo.com` | `wss://realtime.artifactsmmo.com` |
| Sandbox | `https://api.sandbox.artifactsmmo.com` | `wss://realtime.sandbox.artifactsmmo.com` |
| Beta | `https://api.beta.artifactsmmo.com` | – |

- **Token:** the same token (`ARTIFACTS_TOKEN`) works everywhere. Sandbox cheats need a membership.
- **Rate limits:** there are buckets (action, data, …), including an hourly DATA bucket. Exhausting it stalls every GET, so cache character reads.
- **Cooldowns:** every action returns a cooldown. Group fights set the cooldown of all participants.
- **Common error codes** (classified in `client/.../gateway/ErrorPolicy.kt`):

  | Code | Meaning |
  |---|---|
  | 429 | Rate limited |
  | 486 | Action already in progress / participants not together |
  | 497 | Inventory full |
  | 478 | Missing items |
  | 492 | Not enough gold |
  | 598 | Wrong tile |
  | 499 | Character in cooldown |
  | 404 | Item not found in bank |
  | 433–438 | Grand Exchange |
  | 574–577 | Offerings |

- **Pagination:** list endpoints take `page` and `size`, up to 100.
- **Item filters:** `/items?min_level&max_level`. Monster and resource drop search: `/monsters?drop=code`, `/resources?drop=code`.
- **Simulation:** `POST /simulation/fight` accepts fake characters. Fields: `level`, `<slot>_slot`, `utility1_slot`, `utility1_slot_quantity`, …; items need not be owned.
  - The results include per-character `final_hp` (in request order) and turn logs, such as `Character_1 used Greater Health Potion…`.
  - Multi-character fights and sims are only allowed against `boss` monsters.
  - Real multi-character fights require everyone on the same tile.

## Characters and items

- **Account shape:** 5 characters, max level 50, plus gathering/crafting skills that also cap at 50.
- **Equipment slots:** weapon, shield, helmet, body_armor, leg_armor, boots, ring1, ring2, amulet, artifact1–3, rune, utility1–2 (stackable potions), and a bag.
- **Item usability** is the item's `conditions` (e.g. `level gt 39`), not its displayed level. Example: `greater_health_potion` (L40) is usable from level 35.
- **Equipping:** equipping onto an occupied slot unequips first, which fails with 497 when the inventory is full. Tools are weapons, so swapping tools needs a free slot.
- **Tools:** effects are `<skill>_gathering` for mining, woodcutting, fishing and alchemy, and `<skill>_crafting` for crafting and refining. Negative values are cooldown reductions, so more negative is better.
  - Cooking tools are weapons with subtype `tool`.
- **Artifacts:**
  - `altar_doll`: −10% on all gathering and crafting cooldowns.
  - `altar_totem`: combat stats and 50 prospecting.
- **Stats:** prospecting raises drop chance, and wisdom raises XP. Characters 10+ levels above a monster, or at level 50, get no combat XP.
- **Runes:**
  - `healing_rune` / `greater_healing_rune`: `healing` heals the wearer % of max HP every 3 turns.
  - `greater_healing_rune` also has `healing_aura`, which heals the party.
  - Sources: `healing_rune` costs 10k gold from `rune_vendor`; the greater runes cost 100 sandwhisper coins each from `sandwhisper_trader`.
- **Recycling:** returns about ⌊(recipe total − 1) / 5⌋ + 1 items. Enhanced recycling costs gold.
- **Craft yield:** some recipes yield more than 1 item per action.

## Combat

- **Turns:** fights alternate turns. Damage is per element (fire/earth/water/air), and resistance reduces damage per element. Critical strikes, lifesteal and threat also apply.
- **Party fights:** the boss attacks the member with the highest threat, so the tank needs threat (e.g. `mithril_ring`) and HP. Tied threat or HP is risky.
- **Utilities:** health potions trigger at low HP, and splash potions heal the party. Boost and resistance potions trigger at fight start. Each use consumes a potion.
- **Raids:** boss HP is shared, and a raid fight counts **only if won**: the party must survive 100 turns or kill the boss.
- **Death:** a lost fight sends the character to (0,0). The engine deliberately loses a fight to escape when stranded with no reachable bank.
- **Boss drops:** rolled per participant. A drop `rate` of N means a 1-in-N chance per kill.

## World

- **Region graph:** the map has an overworld and interiors/islands. Transitions can cost items (keys, gold) or require a held item (`has_item`, e.g. `cultist_cloak`, which an equipped copy satisfies).
- **Achievement-locked tiles:**
  - Rosenblood (`clean_the_lab`: 100 `cultist_alchemist` kills).
  - Sandwhisper Isle bank and `sandwhisper_potion` (`secure_the_island`: 50 `sea_marauder` kills).
- **Teleport/return potions:** `recall_potion`, `forest_bank_potion`, `sandwhisper_potion`, … Some are achievement-gated.
- **Events:** temporary monsters, resources, NPC merchants and event bosses (e.g. `duskworm`), from `GET /events/active`. Event NPCs trade in item currencies.
- **Permanent NPCs:**

  | NPC | Sells | For |
  |---|---|---|
  | `tailor`, `sorceress`, `beastmaster`, `cultist_wizard` | various | various |
  | `tasks_trader` | Task Master rewards | tasks coins (needs an achievement) |
  | `archaeologist` | books, life_crystal, `sandwhisper_codex` (24 `codex_page`), `new_year_star` (6 `star_fragment`) | pages, shards, star fragments; `star_fragment` = 100 `star_dust` |
  | `rune_vendor` | healing/lifesteal/protection/burn/healing-aura runes | gold |
  | `sandwhisper_trader` | greater runes (100), `sandwhisper_bag` (230, +50 inventory), `sandwhisper_key` (5) | sandwhisper coins |

- **Task Master:** monster and item tasks reward tasks coins. Cancelling a task costs coins, and 6 coins buy one reward exchange.
- **Grand Exchange:**
  - Sell orders hold up to 100 items each, with at most 100 open orders per account.
  - Buy orders lock gold. Filled items go to pending items and must be claimed.
  - Every action requires standing on the GE tile.
- **Seasonal altar:** daily offerings in 1 combat + 2 skill categories, each with 4 level brackets. You can accept one and complete one per category per day. Completing one grants 25% of the current level's XP, and the favor gives +50% XP/drops on the target until 00:00 UTC.

## Account snapshot (late December 2026; re-check live before relying on it)

- **Characters:** Ront, Shella, Shuckle, Reila and Olivia, all level 50.
  - Shuckle is the only weapon/gear/jewelry crafter.
  - Reila is the main fisher and cook. Reila and Olivia mostly gather.
  - Ront tanks party fights (adamantite_sword, air).
- **Owned top gear (examples):**
  - Weapons: hell_reaper, adamantite_sword, desert_whip, moonlight_staff.
  - Armour: adamantite_shield, magic_shield, duskarmor, duskpants, dark_horned_helmet.
  - Jewelry and artifacts: mithril_ring (worn in pairs), amulet_of_the_grand_master, altar_totem, perfect_pearl, books.
  - Runes: 2 greater_healing_rune, 5 healing_rune.
- **Boss results** (optimizer kits; party Ront/Shella/Shuckle, Ront tanking):

  | Boss | Without potions | With potions | Notes |
  |---|---|---|---|
  | **Duskworm** (event) | 100% | – | No potions needed. |
  | **Sandwhisper Empress** | 0% | 100% | Per fight: ~12 greater_health + 5 health_splash + 1 air_res. No owned or craftable Duskworm-skin item enables a potion-free win. |

- **Empress drops:** `codex_page` 1/50, `sandwhisper_coin` 1/5 (1–2), `star_dust` 1/100.
- **Farming Sandwarden:** it is the better source of coins (1/2, 1–2) and keys (1/20). Every character wins solo without potions.
- **Magic sap is scarce:** the user prefers not to spend enhanced potions (they cost magic sap). Plan with greater_health and health_splash.
- **Goals in order:** farm the Empress reliably → baby dragons → event dragons → fennec → Sonnengott. Next purchases: `sandwhisper_bag` (achievement), then a third greater_healing_rune for Ront.
