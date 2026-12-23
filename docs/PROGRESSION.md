# Achievement progression campaign

## Implemented milestones: previews, bounded execution, training, prerequisite ladders, helpers and finite multi-goal scheduling

### Using the Progression tab

1. **Settings** (button at the top right): choose your roles, characters to leave out,
   and turn on planning. This is set once.
2. The **summary** shows season points, whether automation is running or paused, any
   running plan (one line per character), and Pause/Resume/Stop.
3. **Goals** are grouped: *Ready*, *Needs training* (with a one-line summary such as
   "Alex mining +5 · Sam jewelrycrafting +8"), *Waiting or blocked*, *Not automatable
   yet* and *Done*. Material bills and dependencies sit behind each goal's **Details**.
4. **Plan it** opens a short review: who does each part (suggested characters first,
   with qualified alternatives), how many achievement units, and an effort limit
   (Small 50, Medium 100 or Large 200 actions). Exact steps, tries, the final
   skill-up recipe and manual helpers are under **Advanced**. Tick *Run this plan on …*
   and **Approve (starts paused)**, then press **Resume** in the summary.
5. **Add to campaign instead** collects 2–5 goals; set one total action limit and approve
   the campaign. Goals run one at a time.
6. **Account snapshot** (collapsed) holds levels, queued tasks, events and offerings.

The sections below describe the underlying rules; their older UI wording (for example
"Approve paused slice") maps onto the review screen above. All safety checks are
unchanged and enforced by the server.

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
or objective-definition changes. Approved execution slices now persist their goal
identity and queue-task link separately from the preview policy.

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

The acceptance review is still human-led. Opening/refreshing previews does not
queue work, accept offerings, claim items, or spend gold/currency.

### Bounded execution slice (disabled until separately approved and resumed)

The **Bounded campaign execution** section can execute one reviewed gathering or
crafting objective slice. An explicitly selected specialist owns training and the
achievement action; crafting slices may also approve up to two fixed material-helper
jobs. It is not a switch for autonomous seasonal completion.

1. Rebuild/redeploy server and web; review a preview less than two minutes old.
2. Select an incomplete gathering/crafting objective and its character. Start with
   one progress unit and a small action budget. The maximums are 25 objective units
   and 200 action attempts; moves and bank transfers count too.
3. If the objective recipe is locked, separately enable **bounded specialist
   training**, enter a reviewed training recipe code (the preview's `train_craft`
   proposal is suggested), and set its craft-attempt cap. Otherwise leave training off.
4. Optionally add up to two helpers for a crafting slice. Select distinct characters,
   distinct missing material codes, exact delivery quotas (1–100 units) and individual
   action caps. Quotas must match the missing inputs for the approved maximum batch;
   the server rejects an incorrect quota with the required quantity. Reduce the
   batch/training cap if that material demand exceeds 100 units.
5. Check the acknowledgement and **Approve paused slice**. This creates one durable
   objective task and the explicitly requested helper tasks at priority 25. None can
   run while paused or before all task links are saved.
6. Inspect every task link, character, quota, training recipe/skill target and material
   bill, then explicitly **Resume real execution** for this whole bounded crew.
7. Use **Refresh execution status** to inspect actual official progress/budget.
   Pause frees the character for other work. Stop cancels only this approval's
   linked objective/helper tasks. No manual tasks or producer settings are changed.

### Coordinated material helpers

- Helpers are optional, explicitly named and independently qualified. They may
  gather ordinary resources or perform unlocked non-equipment crafts (including
  cooking, alchemy and basic refining). Equipment crafts remain with the configured
  specialist. Helper training, automatic reassignment, helper-to-helper material
  chains, duplicate output codes and multiple simultaneous objectives are not supported.
- A helper has one immutable output quota, a per-helper action cap, a durable task
  link, production/deposit counters and a bounded material bill. Every helper move,
  gather, craft, withdrawal and deposit also debits the **same 1–200 action budget**
  as the specialist. Caps are not multiplied by the number of characters. Debits
  are serialized under the approval controller's mutex before requests are sent.
- The specialist is not claimable while any helper is pending, leaving its worker
  free for other work. Helpers may run concurrently, but their prospective outputs
  never enter usable stock. Parent and helper input bills allocate existing bank
  stock once; each character sees its own reservation, not the other helpers' claims.
- Helpers deposit only their assigned output, in bounded partial deliveries. The
  output present at their first observation is a protected baseline: it is not
  simply withdrawn from the bank or donated as if newly produced. Ordinary recipe
  inputs already in inventory may fund the explicitly approved material job.
  Surplus from a final recipe yield can remain in helper inventory; no cleanup,
  recycling, deletion or post-quota production follows.
- Each deposit has a durable write-ahead receipt (quantity, attempt token, inventory
  and bank preimage). A successful response confirms it once. After a lost response
  or restart, both the expected inventory reduction and sufficient bank increase
  must be observed before confirming the receipt. Ambiguous/conflicting evidence
  stops the entire slice for review; the deposit is not blindly repeated.
- Once all deliveries are confirmed, the specialist captures **actual current bank
  stock** before training/crafting. If supplied materials have disappeared, it stops
  rather than replacing a completed helper job, buying inputs or duplicating that
  helper's sourcing. Deliveries are never achievement credit: only the official
  objective progress terminates the campaign successfully.
- Pause disables all unissued crew actions and releases live claims; one already
  authorized action per character can still finish. Normal manual/event/raid
  preemption checkpoints the same helper row without cleanup. Resume/restart keeps
  task identity, quotas, receipts and remaining shared budget. Inventory/material
  bills are reconciled afresh; known queued competing work stops the slice instead
  of cancelling manual work.
- A failed/exhausted helper or an unexpectedly cancelled/ended child fails the slice;
  siblings and parent receive no further action authorization. Stop cancels only
  exactly linked campaign-owned rows. There is no automatic child-task regeneration.
  An enqueue/linking crash leaves paused, non-executable orphan rows; inspect/cancel
  those specific queue rows before approving new work. Never use a broad queue reset.
- Bank reads/deposits are not transactional with external clients or unrelated game
  actions. Receipt reconciliation may conservatively stop if another consumer moved
  the delivery. Avoid manually rearranging approved output stacks during a helper
  job: the baseline is inventory accounting, not an external provenance tracker.

Execution restrictions:

- Ordinary gathering and unconditional recipes only. Recipes and gathering sources
  must be unlocked either now or by an approved **prerequisite stage** (below).
  Separately approved root training can still raise the specialist's root crafting
  skill with one fixed recipe, at most ten levels and 1–100 crafts. All stage and
  training caps together cannot exceed the overall action budget. Equipment
  skills still require the configured equipment crafter. Dynamic helper selection,
  helper training, conditional items and routes requiring transitions/potions are deferred.
- Only standard, unconditioned destinations reachable on foot are allowed.
  There is no teleport, transition, NPC/GE, gold transfer, gear upgrade/equip,
  combat, event, offering, recycling, deletion or bank expansion fallback.
- Existing threshold reserve floors and other bank claims are subtracted before
  planning a withdrawal. Related queued production or known competing consumers
  stop the slice for review, rather than cancelling or duplicating user work.
- Each worker step re-reads season/version, official objective progress, character,
  bank and queue state. It performs at most one explicit primitive action. Intermediate
  sourcing reuses the acquisition planner with combat disabled. Crafts send quantity
  **one craft**, not an unbounded production batch. Recipe yield can overshoot the
  requested objective-unit slice; official progress remains the stop predicate.
- A write-ahead durable action debit occurs **before** sending an action. Timeout,
  ambiguous success and process restart never refund that attempt. On resume,
  inspect actual server progress/stock/position before deciding the next action.
- Root achievement crafts have a second durable cap derived from the approved
  progress increment and recipe yield. Even if stock changes, missing/delayed
  official credit cannot authorize extra root crafts after that cap; stop for
  reconciliation instead of blindly repeating an ambiguous craft.
- Training crafts have their own durable, write-ahead cap. Actual official skill
  levels and XP, not an estimated leveling bill, determine when to stop training
  and begin objective crafting. Level jumps skip unnecessary remaining training.
  Three training crafts with unchanged official level/XP stop even if inventory
  changed, including when material sourcing occurs between crafts. Exhaustion stops
  before sourcing another training batch. An ambiguous last craft consumes its
  attempt; a fresh unlock observation may advance the chain without retraining.
- Training recipes must remain XP-eligible through the requested unlock (using the
  documented conservative XP window). This check does not promise that the batch
  will earn enough XP. Unknown XP, recipe-contract changes, or lost role/skill
  eligibility stop the slice. Recipe skill, level, ingredients and yield are frozen
  at approval. Old approvals/clients do not gain training authority through defaults.
- Three consecutive debited attempts without observable relevant stock, position
  skill-XP or objective-progress changes stop the slice. Rare-drop runs can hit this bound;
  there is no automatic escalation/reapproval. Budget exhaustion, missing routes,
  skill/role changes and unknown state also stop for review.
- Approvals expire after six hours. Paused approvals remain paused after restart;
  RUNNING approvals resume with the remaining durable budget. Turning previews off
  prevents further campaign actions. Pause cannot undo an already-authorized,
  in-flight action; it takes effect before the next authorization.
- Final crafting outputs may remain in the character inventory. No completion or
  cancellation cleanup sends further game actions. A stopped slice is not marked
  achieved merely because a queue task ended.

Approval/budget/progress records (last 20 slices) live in
`config_entries`, kind `progression_execution`, key `default`. The linked queue
row is `TaskSpec.CampaignRun`, type `campaign_run`, source `system`; no schema
migration is needed. The ordinary task API and generic config writes reject
campaign task creation/approval editing. Only the dedicated authenticated API can
create an approval, and task execution verifies its exact task ID, character,
source, priority, dedupe key and run ID.
Helper rows use the same `campaign_run` type, with an additional `helperId` in the
spec and an exact helper-specific dedupe key. Old specs/approvals default to no
helper authority. The ordinary task API also rejects forged helper specs.

Approval is saved paused **before** queue insertion/linking. If a process fails
between those writes, an orphan remains paused and cannot execute: stop it and
approve again after reviewing fresh state. No automatic enqueue retry can create
duplicate seasonal work. Normal task preemption/restart retains the same task/run
identity; execution does not rely on the worker's approximate display counters.

### Prerequisite skill and recipe ladders

A slice can now approve an ordered **ladder** of up to four training stages for its
selected character, run before root training and the achievement action. This covers
gathering unlocks, intermediate crafting skills (for example mining for bars) and
switching the specialist between two or three recipes as each stops giving XP.

1. Refresh Progression. Each incomplete crafting/gathering goal that needs training
   shows a **Prerequisite ladder** with the character, each stage's recipe or
   resource, from/target levels and a conservative attempt-cap estimate. Deeper
   prerequisites (gathering, intermediates) come first. Suggestions that exceed one
   slice are flagged.
2. In the execution form choose the goal, then **Use suggested ladder (editable)**.
   Review/edit each stage's kind, code, target level and attempt cap, or add/remove
   stages. Nothing is created until the usual acknowledged approval.
3. Approval validates the whole chain against fresh account state, simulating only
   the approved target levels: every stage's recipe/resource must be unlocked by the
   current level or an earlier stage, stay inside its XP window to the target, move at
   most ten levels, and unlock something this slice needs (the objective tree, a later
   stage or root training). Targets above the needed level are rejected. Limits:
   **4 stages including root training, 3 per skill, 1–100 attempts per stage**, all
   caps within the slice's 1–200 action budget. Equipment-skill stages require the
   configured equipment crafter. The achievement item and helper outputs cannot be stages.
4. While running, the slice card shows each stage as done, skipped (already
   satisfied), active or waiting, with official level/XP and attempts.

Execution rules:

- Before every action the official level for every stage skill is re-read; the first
  stage whose target is not yet reached is active. Levels earned elsewhere skip stages
  with no training actions. The recipe switch therefore happens exactly at the
  observed unlock, never on an estimate.
- Each stage attempt is debited write-ahead from both the stage cap and the shared
  slice/campaign budget, and is never refunded after a lost response or restart.
- Craft stages source inputs through the same restricted acquisition path (ordinary
  gathering, unlocked crafts, bank withdrawals, walking routes). Their remaining inputs
  join the bounded material bill and live claims; unknown levels are billed conservatively.
  Gather stages walk to the approved resource; its drops become approved campaign
  items for deposit only.
- A stage stops the slice when its cap is exhausted, after three attempts with
  unchanged official level/XP, when its recipe/resource changes or leaves its XP
  window, or when the level regresses. The slice never extends a cap or switches to
  an unapproved recipe, resource or character.
- Gathering XP follows the game rule that a level-L resource gives XP up to skill level
  L + 11 (for example level 1 → 12, level 10 → 21, level 20 → 31), the same window as
  crafting. This is an approval/stop predicate, not a promise that a cap earns enough XP.
- The specialist's stages run on the slice's own character. Other characters train
  only as approved **suppliers** (next section).
- Old approvals and clients default to no stages and gain no new authority.

### Shared ladders across characters

A crafting slice can approve up to two **suppliers** (three characters in total) that
train their own ladder, produce a fixed input quota and deposit it for the specialist.

- Preview: the goal's ladder lists the specialist's stages plus one supplier per input the
  specialist cannot yet make (non-equipment only), with that supplier's stages and quota.
  The suggested supplier needs the fewest training levels, then prefers characters with no
  queued work and a level spread close to the group. Every qualified alternative is listed
  with its own stages; you choose. A second supplier is suggested only when a qualified
  character is free; otherwise the remaining input stays with the specialist.
- Approval: **Use suggested shared ladder** fills every lane; changing a supplier swaps in
  that candidate's stages. Supplier stages follow the same rules as specialist stages
  (4 stages, 3 per skill, ≤10 levels, XP window, must unlock what its hand-off needs,
  never past it), never train equipment skills or craft the hand-off itself, and must
  leave room in the supplier's action cap for production. All specialist and supplier
  stage caps together must fit the shared slice budget.
- Execution: suppliers and the specialist train in parallel. Supplier attempts are
  debited write-ahead from the stage cap, the supplier cap and the shared slice/campaign
  budget. When a supplier's bag fills during training it may deposit only its own stage
  drops/outputs; these are not deliveries. Hand-off deposits keep the existing receipt
  reconciliation. The specialist finishes its own stages, then waits until every
  delivery is confirmed.
- Stops: a supplier's exhausted stage cap, three attempts without XP, a changed
  recipe/resource, regression or a lost unprovable deposit stops the whole slice. Work is
  never moved to another character.

### Approval-gated multi-goal scheduling

The execution form can also assemble **2–5 distinct objective slices** into one
finite campaign. Configure each selection (including its named character, training
recipe/cap, helpers/quotas, progress increment and local action cap), then **Add
reviewed selection to campaign**. Review every listed selection, set the shared
campaign cap, acknowledge and **Approve listed campaign, paused**. Each selection's
reviewed preview must still be less than two minutes old; refreshing does not silently
renew older selections. Remove and re-add any expired selection.

- Approval persists frozen intent only. Explicit whole-campaign **Resume** permits
  the engine-owned scheduler to select slices, and permits their normal workers to
  perform game actions. Opening/refreshing execution status never schedules work.
- There is still only one live approval account-wide: a standalone slice or a
  multi-goal campaign, never both. Scheduler-owned slices reject individual
  pause/resume/stop requests; use the whole-campaign controls.
- One slice (plus its explicitly approved helpers) may run at a time. Remaining
  slices have no queue rows or live material claims. All task links from the previous
  slice must finalize before another slice starts, including when a process restarts
  between durable slice completion and queue completion.
- Before each handoff, capture fresh official progress, roster, bank and queue state.
  Skip any frozen slice target already satisfied elsewhere, without producing items.
  A slice target is a fixed progress increment, **not** necessarily the whole achievement.
- Rank only the frozen choices: prefer already-unlocked work, then the smaller
  missing-input bill from current physical stock, then fewer helpers, with a stable
  goal-ID tie-break. Characters and specialist roles are never selected/reassigned
  automatically. Inputs are re-billed serially, so an initial shared bank stack cannot
  fund multiple slices after it has actually been consumed. Future outputs are not stock.
  This is readiness ranking, not a global XP/time optimizer or a recipe-ladder planner.
- Wait on related existing production/consumers rather than replacing/cancelling
  user work. If all slices remain blocked for **12 scheduling checks**, fail for review.
  The counter persists across restarts and is not reset on Resume. The scheduler checks
  every 30 seconds; active slices retain normal worker priorities and checkpoint preemption.
- Campaign cap: **1–1000 total action attempts**, no greater than the sum of local
  slice caps (each 1–200). Every specialist/helper primitive atomically debits both
  the slice and campaign records in the same persisted document before dispatch.
  At activation the local cap is additionally clipped to the remaining campaign cap.
  Pausing, handoffs, failed/lost responses and restarts never refund or renew attempts.
  All slices expire together **six hours** after campaign approval.
- One failed/exhausted/cancelled/orphaned slice stops the entire campaign. No replacement
  slices, enqueue retries, helper reassignment, extra goals, new recipes or budget
  replenishment follow. Three unchanged action observations/unchanged training crafts
  retain their existing slice-level stopping rules. Whole-campaign Pause and Stop gate
  every future slice and action; an already-authorized in-flight action may finish.
- Enqueue uses a durable started-slice marker **before** queue insertion. Interrupted
  linking remains non-executable and is never retried automatically. Inspect specific
  orphan rows; do not reset the queue. An interrupted, fully linked but still paused
  slice requires review/Resume rather than silently gaining authority.
- Helper quotas remain fixed. If a not-yet-started slice's quotas no longer equal its
  fresh missing-input bill (including because training became unnecessary or materials
  appeared), stop for review instead of producing redundant output or rewriting the
  approved jobs. Earlier goals therefore cannot silently change later helper contracts.
- Running campaigns resume scheduling after restart with their original task IDs,
  targets, budgets and expiry. Paused campaigns stay paused. Version/season changes,
  incomplete queue coverage and failed reconciliation stop conservatively.

The shared campaign record and `CampaignRun.campaignId` live alongside the last 20
slice records in `progression_execution/default`; old documents default to no
scheduler authority. Campaign history is retained only while all of its slice records
are retained. Generic task/config APIs still cannot create or edit these approvals.
All previous action exclusions remain unchanged: **no purchases, combat, paid travel,
conditional routes, destructive cleanup or automatic full-season authority**.

The campaign now persists a **bounded remaining material bill**, not an entire
season budget. It includes the maximum remaining approved training crafts and
root achievement crafts. Recursive ingredient branches share one stock pool;
intermediate recipe yields and inventory are accounted for without double-spending
sibling inputs. Pending rewards and proposed output never become usable stock.
Training output is not assumed to fund future crafts until it actually exists.
Bills exceeding safe quantity/depth bounds fail closed.

`materialCommitments` records only the bank-backed portion of that bill;
`materialShortages` records remaining leaf shortages to gather. Both survive
restart in the existing approval document. Paused approvals retain intent without
holding stock. Each active observation re-plans against fresh physical stock,
other claims and threshold floors, persists the bill, and installs it in the shared
reservation ledger before debiting/dispatching an action. Bill claims stay active
between steps. Pause, preemption, stop and completion release them without game
cleanup; resume re-acquires from fresh state, not promised stock.

Running intent is rehydrated against fresh stock before producers/workers start.
A lost/partial response cannot resurrect consumed stock. A startup read failure or
season/version change fails only that slice for review, not unrelated workers.
Owner-managed bill claims are replaced by fresh reconciliation rather than expired
by the legacy TTL or consumed by delayed/duplicate WebSocket withdrawal messages.
Confirmed HTTP withdrawals now consume their managed live claim **inside the
shared bank-withdraw mutex**, before another helper checks its allocation. A late
WebSocket log cannot consume that claim a second time. Restart re-plans remaining
crew bills from actual inventory/bank stock, not a stale pre-withdrawal claim.
They still expire with the six-hour approval if the worker never runs again.
Newly queued restock, GE and toolkit work use reservation-aware bank availability;
known competing work stops the campaign rather than cancelling user work.
At the withdrawal boundary, higher-priority live work on another character pauses
the campaign and releases its material claim before the competing check. Resuming
that campaign again requires an explicit user control; the manual/event/raid task
is not cancelled or reprioritized.

The shared BankService boundary checks campaign claims even for legacy consumers.
Item withdrawals serialize the check and POST within this process so concurrent
consumers cannot independently pass against the same unreserved surplus. External
game clients can still race a withdrawal; API rejection stops/reconciles safely,
without a purchase fallback. This is durable **campaign** commitment intent integrated
with the shared ledger, not a transactional persistent ownership ledger for every
legacy task, external client or in-flight account action. Those broader guarantees
remain future work.

### Solo combat plans

Kill-count (`combat_kill`) and monster-drop (`combat_drop`) goals now appear under
*Ready*. A fight plan uses one character against one ordinary or elite monster. For a
drop goal, the plan picks the lowest-level monster that drops the item; bosses, raids and
event monsters are rejected.

- When the plan starts, it chooses the best gear the character already owns (equipped,
  inventory or bank) and freezes that choice. Utility, rune and artifact slots are never
  touched. If the best owned gear predicts below the win-rate setting (Settings, default
  95%), the plan stops before any fight.
- Before every fight it equips the frozen gear, rests to full HP and re-checks the
  predicted win rate. The check is local and falls back to the game's simulator when
  monster effects apply.
- It stops on: one lost fight; won fights without official progress beyond
  3 × drop rate + 3; missing approved gear; a full inventory with no drops to bank; or a
  monster change.
- Not included: food, potions, buying gear, helpers or training steps for fight plans,
  and group bosses or raids.

### Safety boundary

- The campaign starts disabled. Enabling it enables **reads and previews only**.
- No task is enqueued, reprioritized, cancelled or claimed by the planner.
- No gold/item currency is spent; bank expansions and purchases remain reviews.
- Previews claim no pending items, delete no items and send no character actions.
  Separately approved and resumed slices can perform only the bounded actions above.
- Existing cleanup, restocking, events, raids, fillers and manual work continue
  according to their existing configuration. Enabling this page does **not** pause
  those other producers.
- Campaign exclusions do not disable workers or remove shared achievement credit.
- Preview configuration contains no execution flag. Dedicated approvals and controls
  are separate from enabling the preview.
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
- `CampaignController.kt`: durable approval, task linkage, budgets, pause/resume/stop.
- `CampaignLadders.kt`: prerequisite-stage validation, XP windows and editable ladder suggestions.
- `CampaignScheduling.kt` / `CampaignScheduler.kt`: pure fixed-choice readiness ranking
  and engine-owned periodic handoff checks; no game-action dispatch in the scheduler.
- `CampaignExecutor.kt` / `SafeCampaignOps.kt`: worker-integrated, single-action,
  objective-aware execution with no unrestricted legacy crafting/navigation fallback.
- `CampaignMaterials.kt` / `CampaignCommitments.kt`: bounded recursive batch bills,
  persistent commitment intent and lifecycle-managed live claims.
- `CampaignHelperPlanning.kt` / `CampaignHelperExecutor.kt` / `SafeCampaignHelperOps.kt`:
  explicit helper validation, shared-budget execution and bounded stock handoffs.
- `CampaignBankGuard.kt`: shared withdrawal-boundary enforcement for campaign claims.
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
| GET | `/api/progression/execution` | Read/reconcile approval/task status; no game actions |
| POST | `/api/progression/execution/approve` | Explicit acknowledged goal approval; enqueue paused task |
| POST | `/api/progression/execution/{id}/resume` | Enable only this approved bounded slice |
| POST | `/api/progression/execution/{id}/pause` | Persist pause, including when engine is down |
| POST | `/api/progression/execution/{id}/stop` | Revoke approval; cancel only its linked task |
| POST | `/api/progression/execution/campaigns/approve` | Acknowledge and persist 2–5 frozen slices, paused; no enqueue |
| POST | `/api/progression/execution/campaigns/{id}/resume` | Permit bounded scheduling and execution for this fixed set |
| POST | `/api/progression/execution/campaigns/{id}/pause` | Pause every slice and future handoff, including when engine is down |
| POST | `/api/progression/execution/campaigns/{id}/stop` | Revoke remaining goals; cancel only exactly linked owned tasks |

The background scheduler is inert without an explicitly approved and resumed
multi-goal campaign. Explicit slices run through the existing worker pool.
An enabled page open can refresh a snapshot
older than ten minutes. Explicit refreshes are limited to one attempt per minute,
including failures. Concurrent requests share one service mutex. Static item,
resource, monster, achievement, event and NPC catalogs are fetched in pages of 25 and cached
for up to 24 hours within a season/version. Account/bank/event/pending/queue reads are
fresh per capture. Read requests still count toward the game's shared IP limits.
Daily preview context adds one public rotation GET and up to five character-offering GETs
per refresh; these reuse the existing client and limiter. No action or simulation
endpoint is called to construct a preview. Running execution revalidates account,
bank and queue before each action, reusing cached catalogs but skipping daily reads.
This adds read traffic under the same gateway limiter; starting a slice is not free
of upstream read cost.

Partial or changing pagination rejects the capture. Empty bank contents are valid.
Account achievement codes, points and objective definitions must match the full
public seasonal catalog; omitted achievements cannot produce false completion.
Reads are sequential, not atomic: active workers may change progress and stock
during capture. All future execution must revalidate its own inputs.
A failed refresh retains the last good preview with an explicit stale/error flag.
Snapshots/proposals are ephemeral; policy and explicit execution approvals survive
restart. Reopening rebuilds from game state rather than replaying stale proposals.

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
  reservations for every consumer remain future work. Approved slices persist their
  own goal/task ownership and action-budget records.
- Daily candidates use coarse stock/bracket preferences, not an optimal time or
  combat-safe sourcing calculation. Their independent bills can compete for stock.
- An exhausted recipe source/cycle is blocked, not automatically bought/deleted.
- Current XP estimator is Season 9-specific. Future mechanics need verification.
- Actual server objective progress is authoritative; do not infer completed
  achievements from inventory or successful queue-task completion.

## Next milestones

1. Review the refined dry run against the deployed account. Calibrate decisions
   and aggregate campaign demand where the review reveals gaps.
2. Extend ladders to validated conditional routes; fully transactional ownership for
   every legacy consumer remains future work.
3. Extend the finite multi-goal scheduler only after acceptance: richer dependency
   ranking (stage progress is already counted), without silently increasing authority.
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
Scheduler tests include a three-objective mocked-HTTP campaign with helpers and
specialist training, serialized handoffs, restart checkpoints, fresh external-credit
skips, consumed shared stock, concurrent durable budget debits, orphan enqueue
interruption, bounded existing-work waits, authorization/API gates and whole-campaign
pause/stop. No development test enables a live engine or performs real account actions.
Ladder tests cover an uneven account (mining 10, jewelry 20) that gathers to unlock an
intermediate bar, climbs two jewelry recipes and earns official credit over mocked
HTTP, plus restart mid-ladder, lost stage responses, external level jumps, cap/no-XP
stops and rejected invalid ladders. Shared-ladder tests run a specialist and a mining
supplier in parallel (supplier trains, crafts and deposits a bar; specialist climbs two
recipes, waits, then earns credit), plus lost supplier responses, restarts, supplier
no-XP stops, invalid supplier ladders and the free-third-character rule.
Docker-backed database integration tests and a deployed preview plus a separately
selected tiny live slice remain required acceptance work; offline success is not
account acceptance or authorization to deploy/execute.
Coverage includes mid-season levels, unknown progress, recipe yields, overlap,
roles/exclusions, event waits, empty banks, shared ingredients, refresh failure and
throttling, authentication, and proving previews do not touch queue/worker operations.
Refinement tests add stable objective identity, queue-aware duplicate suppression,
recycle/processed-output provenance, pending stock separation, dependency-tree
stock sharing, bounded training bills, accepted daily brackets, optional-read
failure/cancellation, queue overflow and early deadline staleness.
Execution tests cover paused-by-default approval, explicit resume, persisted budget
debits, restart/ambiguous response reconciliation, official-progress stopping,
no-progress bounds, pause/preemption without cleanup, manual task isolation,
reservation conflicts, unsupported routes and HTTP action allowlisting with mocks.
Specialist tests exercise fresh and mid-season gathering → intermediate crafting →
training → achievement chains, observed multi-level unlocks, fixed recipe contracts,
unknown XP/invalid training rejection, lost final training responses, craft/no-XP
caps, worker preemption with durable counters, and cross-character priority yielding.
Material tests cover shared inputs/yields, bounded quantities, JSON compatibility,
active claims/restoration/release/expiry, late-log safety and serialized surplus checks.
Helper tests run two concurrent suppliers and one specialist through the complete
material → training → achievement chain with mocked HTTP. They cover shared inputs,
partial/lost/conflicting deliveries, starting-inventory protection, shared action caps,
manual preemption/checkpoints, cancellation, forged ownership, invalid qualifications,
enqueue/link crashes, no regeneration, API auth/defaults and preserved manual tasks.

The domain/client/engine/server test command and frontend checks/build succeeded
locally. Database-backed Testcontainers tests were skipped because no Docker
socket is available in this development environment. No live character actions
or sandbox integration tests were run.
