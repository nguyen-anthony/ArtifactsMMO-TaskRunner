# Achievement progression campaign

## Implemented milestones: current-account dry run and queue-aware refinement

Branch: `feature/achievement-progression`, based on `redesign-queue-infrastructure`.

The first milestone is **not autonomous execution**. It reads the account's actual
characters, achievements, bank, pending items and current events, then proposes
bounded next work. It works for a fresh account or existing mid-season characters.
There is no assumption that all five characters have the same levels. In particular,
combat/gathering in the 40s with an equipment crafter in the 30s results in current
recipe-unlock training, not a new level-1 campaign.

Open **Progression** in the SPA (`#/progression`):

1. Choose the equipment crafter and optional lead cook/alchemist.
2. Leave the soft level spread at five, or adjust it.
3. Exclude any character that should not receive campaign proposals.
4. Enable **read-only previews**, then save.
5. Inspect achievement progress, proposed assignments and blockers. Use **Refresh
   current account** to request a new snapshot.

The home Docker deployment needs the normal server and web rebuild/redeploy to
expose this page. Do not run a second production engine locally alongside it.

### Queue-aware refinement

The preview now explains the next batch in more detail:

- Craft and training proposals show recipe input quantities, usable bank stock,
  the recipient's inventory, bank reservations, shortages and pending rewards.
- Achievement details show missing intermediate/leaf material chains, skill
  unlocks and the final achievement action. Recipe yields and shared inputs within
  a goal's dependency tree are accounted for. Bills for separate goals remain
  independent; do not sum overlapping achievement bills as a campaign budget.
- Live pending/running/suspended queue rows are inspected without mutating them.
  A matching achievement action or material-production step waits on related
  work. Output is not added to bank stock and task completion never supplies
  achievement credit. Expired/terminal rows do not suppress proposals.
- Craft-and-recycle tasks can supply lifetime crafting credit but are **not**
  treated as promised bank output. Processed gathering likewise does not promise
  raw material stock. Known queued consumers are displayed alongside shortages;
  this is not yet a complete reservation ledger for every task type.
- Queue capture is bounded to 200 rows plus an overflow sentinel. A failed,
  truncated or unreadable queue disables unmatched character assignments and
  marks them review-only rather than silently ignoring existing work.
- Daily offering candidates preserve accepted brackets, skip completed categories,
  prefer ready inputs/current XP brackets, and recognize existing daily work.
  Rotation/per-character reads are optional: errors, mismatches and expiration
  produce warnings, not made-up zero progress or automatic acceptance.
- Active events show captured deadlines. Event, daily and task expiry can make a
  cached preview stale before the normal ten-minute TTL, without bypassing refresh
  throttling. Preparation, route and combat feasibility remain explicit reviews.

Goal IDs now encode season, achievement code and objective definition
(type/target/threshold), rather than objective list position. They survive
reordering, progress updates and patch-version changes; they change across seasons
or objective-definition changes. They are logical identities, **not** persistent
campaign-owned task links. No database migration or execution switch was added.

### Reviewing your real account after deployment

Development validation uses fixtures and mocked HTTP; it has not inspected your
authenticated account. Rebuild/redeploy your existing server and web, then:

1. Refresh Progression and verify the captured roster, specialist roles and levels.
2. Check the bank/material bills against stock you want protected. Pending items
   and other characters' equipment cannot fund the displayed bills.
3. Inspect `waiting work` goals and their task IDs. Confirm manual work and future
   schedules are intentionally being left alone, not duplicated.
4. Inspect the equipment crafter's next skill unlock and bounded training inputs.
5. Review accepted daily brackets, available inputs and event deadlines.
6. Share any surprising goal, proposal or material bill before execution is enabled.

The acceptance review is still human-led. Nothing in this milestone queues work,
accepts offerings, claims items, or spends gold/currency.

### Safety boundary

- The campaign starts disabled. Enabling it enables **reads and previews only**.
- No task is enqueued, reprioritized, cancelled or claimed by the planner.
- No gold/item currency is spent; bank expansions and purchases remain reviews.
- No pending item is claimed, no item is deleted, and no character action is sent.
- Existing cleanup, restocking, events, raids, fillers and manual work continue
  according to their existing configuration. Enabling this page does **not** pause
  those other producers.
- Campaign exclusions do not disable workers or remove shared achievement credit.
- There is no execution endpoint or execution flag in campaign configuration.
- Server-side tokens stay in the existing client; the SPA receives no credentials.

## Policies agreed before implementation

- Run 24/7; account completion means all achievements in the selected season.
- One configurable equipment crafter for weaponcrafting, gearcrafting and jewelry.
- Configurable lead cook/alchemist with qualified helpers; specialists can differ.
- Approximate five-level spread is a preference, not an eligibility barrier.
- Existing task priorities and manual ownership remain authoritative.
- Self-sufficient-first; future NPC/GE buys require protected shared reserves,
  price caps, per-purchase/daily limits and persisted commitments.
- No autonomous deletion, paid event spawning or membership purchases.
- Do not switch to money-making automatically after achievement completion.

## Research findings underlying the design

The public Season 9 catalog inspected on 29 November 2026 has 91 achievements,
210 points and 138 objectives. Repeated lifetime targets merge to 127 distinct
targets. The implementation reads live definitions instead of hardcoding that
count or requiring 210 forever.

- Lifetime gathering/drop/craft/use/NPC progress is not current inventory. Buying
  an item does not satisfy a gathering or combat-drop objective; buying finished
  equipment does not satisfy crafting; GE trades do not satisfy NPC trades.
- 500 daily offerings require at least 34 daily rotations at the maximum 15
  account completions per UTC day. Start offerings early.
- 500 pearls have an unmodified expectation of 50,000 salmon gathers, versus
  150,000 trout/bass gathers. Prior activity, gear and favors change the deficit.
- The powerful-rune NPC objective costs 150 non-tradeable Sonnengott coins. Its
  base raid damage reward caps at 25 coins per instance; buying the finished rune
  is not a shortcut for that NPC objective.
- Magic/strange gathering unlocks at 35; event and boss milestones do not follow
  only ten-level brackets. Alchemy gathering tiers are 1, 20, 40 and 50, so
  crafting/offering XP must bridge gaps.
- Current crafting XP uses total recipe material units, not distinct ingredient
  codes. Output quantity does not multiply XP. Refining uses a different multiplier.
- Random drops have no finite guaranteed completion count; expected counts are
  estimates, never the achievement completion predicate.

Sources: [live API](https://api.artifactsmmo.com/),
[OpenAPI](https://api.artifactsmmo.com/openapi.json),
[achievements](https://docs.artifactsmmo.com/concepts/achievements/),
[skills](https://docs.artifactsmmo.com/concepts/skills/),
[offerings](https://docs.artifactsmmo.com/concepts/seasonal_altar/), and
[raids](https://docs.artifactsmmo.com/concepts/raids/).

## Implementation layout

- `domain/.../progression/ProgressionModels.kt`: serializable policy, goals,
  character summaries, proposals and snapshots returned to the UI; no I/O.
- `client/models/MyDetails.kt`: full achievement objective/reward data. Missing
  progress remains null/unknown rather than becoming zero.
- `engine/.../progression/ProgressionSnapshotReader.kt`: GET-only capture through
  the existing gateway and rate limiter. Static catalogs are cached by version
  and season; reads at either end detect season changes during capture.
- `ProgressionPlanner.kt`: pure planning from supplied state. Distinguishes
  lifetime progress from stock, chooses bounded recipe/gathering steps, proposes
  specialist training at current unlocks, coalesces overlaps, and allocates one
  ordinary proposal per eligible character with a shared bank input budget.
- `ProgressionWorkContext.kt`: read-only queue interpretation and related-work links.
- `ProgressionPlanDetails.kt`: bounded material bills, dependency chains and daily candidates.
- `ProgressionService.kt`: on-demand cache, failed-refresh handling and policy
  persistence through existing `config_entries` (`progression/default`). No
  database schema migration is needed for this preview milestone.
- `server/api/ProgressionRoutes.kt`: authenticated state/refresh/config routes.
- `web/src/pages/Progression.svelte`: roles, levels, official progress and proposals.

API:

| Method | Route | Effect |
| --- | --- | --- |
| GET | `/api/progression` | Read cached state; capture if enabled and due |
| POST | `/api/progression/refresh` | Request a rate-limited GET-only capture |
| PUT | `/api/progression/config` | Persist policy and re-evaluate preview |

No background campaign job is started. An enabled page open can refresh a snapshot
older than ten minutes. Explicit refreshes are limited to one attempt per minute,
including failures. Concurrent requests share one service mutex. Static item,
resource, monster, achievement, event and NPC catalogs are fetched in pages of 25 and cached
for up to 24 hours within a season/version. Account/bank/event/pending/queue reads are
fresh per capture. Read requests still count toward the game's shared IP limits.
Daily context adds one public rotation GET and up to five character-offering GETs
per refresh; these reuse the existing client and limiter. No action or simulation
endpoint is called to construct a preview.

Partial or changing pagination rejects the capture. Empty bank contents are valid.
Account achievement codes, points and objective definitions must match the full
public seasonal catalog; omitted achievements cannot produce false completion.
Reads are sequential, not atomic: active workers may change progress and stock
during capture. All future execution must revalidate its own inputs.
A failed refresh retains the last good preview with an explicit stale/error flag.
Snapshots/proposals are ephemeral; policy survives restart. Reopening after restart
rebuilds from game state rather than replaying stale proposals.

## Known limits of this milestone

- It is an explainable next-step preview, not an optimal full-season gear/XP plan.
- Combat, raid, NPC/use, recycling and daily choices remain explicit reviews.
  Combat safety, route/item conditions and event preparation time are not proven
  by character level and are not simulated during refresh.
- Candidate source ranking uses availability and base drop rates, not a calibrated
  account-time optimizer. Shared material branches are next-batch estimates,
  not the final aggregate season bill.
- Skill-training previews identify a current eligible recipe/node and next unlock;
  they show a bounded batch input bill, not an exact XP-to-level material total.
- Only bank stock not reserved by current plans and the selected crafter's
  inventory can fund a direct craft. Other characters' equipment and pending
  rewards are displayed/recognized but are not assumed transferable now.
- Existing task IDs/priorities are shown and related work suppresses duplicates,
  without changing queues. Quantified future production commitments, complete
  reservations and persistent goal/task ownership tracking remain future work.
- Daily candidates use coarse stock/bracket preferences, not an optimal time or
  combat-safe sourcing calculation. Their independent bills can compete for stock.
- An exhausted recipe source/cycle is blocked, not automatically bought/deleted.
- Current XP estimator is Season 9-specific. Future mechanics need verification.
- Actual server objective progress is authoritative; do not infer completed
  achievements from inventory or successful queue-task completion.

## Next milestones

1. Review the refined dry run against the deployed account. Calibrate decisions
   and aggregate campaign demand where the review reveals gaps.
2. Add persistent campaign goal/task linkage, compound account-stock/objective stop
   conditions, reservations for all consumers and bounded no-progress recovery.
3. Build a tested executable 1→10 vertical slice that also resumes mid-season.
4. Add useful gear/XP routes, cook/alchemist supply demand and approved shared spending.
5. Add demand-aware active-event reconciliation, safe dynamic parties and raid quotas.
6. Implement exact use/NPC cleanup and campaign-owned completion shutdown.

Before live execution, contract-test crafting output credit, batch XP around
level-ups, raid counter/payout semantics, rest cooldown and bank expansion response
shape. The official rest pages disagree (absolute HP vs percentage); the existing
food and gear estimators also differ. The local simulator omits special effects
and treats 100-turn raid survival as a loss, so it cannot validate endgame alone.

## Validation

Use ordinary unit/mock tests, not `:engine:integrationTest`, for this milestone:

```bash
./gradlew :domain:test :client:test :engine:test :server:test --no-configuration-cache
```

From `web/`, use `npm run check` and `npm run build`. No new dependencies are required.
Coverage includes mid-season levels, unknown progress, recipe yields, overlap,
roles/exclusions, event waits, empty banks, shared ingredients, refresh failure and
throttling, authentication, and proving previews do not touch queue/worker operations.
Refinement tests add stable objective identity, queue-aware duplicate suppression,
recycle/processed-output provenance, pending stock separation, dependency-tree
stock sharing, bounded training bills, accepted daily brackets, optional-read
failure/cancellation, queue overflow and early deadline staleness.

The domain/client/engine/server test command and frontend checks/build succeeded
locally. Database-backed Testcontainers tests were skipped because no Docker
socket is available in this development environment. No live character actions
or sandbox integration tests were run.
