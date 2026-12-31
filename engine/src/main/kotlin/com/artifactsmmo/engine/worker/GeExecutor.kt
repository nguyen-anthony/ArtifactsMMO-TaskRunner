package com.artifactsmmo.engine.worker

import com.artifactsmmo.client.ArtifactsApiException
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.core.task.ActionHelper
import com.artifactsmmo.domain.task.TaskSpec

/** Pure Grand Exchange order math (see [GeExecutor]). */
object GePlanner {
    /** The API's per-action quantity cap (sell orders, buys, fills). */
    const val MAX_PER_ACTION = 100

    data class Take(val orderId: String, val quantity: Int, val price: Int)

    /** Sell-order price: 1 below the cheapest other listing, never under [floor]; [floor] if not undercutting. */
    fun listPrice(floor: Int, undercut: Boolean, lowestOtherAsk: Int?): Int =
        if (!undercut || lowestOtherAsk == null) floor else maxOf(floor, lowestOtherAsk - 1)

    /**
     * Cheapest-first purchases from [asks] (price <= [maxPrice]) for up to [wanted] items, limited
     * by [space] inventory slots-worth of items and [gold]. One [Take] per order, each <= 100.
     */
    fun planBuys(asks: List<GrandExchangeOrder>, maxPrice: Int, wanted: Int, space: Int, gold: Long): List<Take> {
        var left = minOf(wanted, space)
        var budget = gold
        val out = mutableListOf<Take>()
        for (o in asks.filter { it.price <= maxPrice }.sortedBy { it.price }) {
            if (left <= 0) break
            val affordable = (budget / o.price).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val q = minOf(left, o.quantity, MAX_PER_ACTION, affordable)
            if (q <= 0) break
            out += Take(o.id, q, o.price)
            left -= q
            budget -= q.toLong() * o.price
        }
        return out
    }

    /** Highest-paying buy orders at >= [minPrice] for up to [have] items, each fill <= 100. */
    fun planFills(bids: List<GrandExchangeOrder>, minPrice: Int, have: Int): List<Take> {
        var left = have
        val out = mutableListOf<Take>()
        for (o in bids.filter { it.price >= minPrice }.sortedByDescending { it.price }) {
            while (left > 0) {
                val already = out.filter { it.orderId == o.id }.sumOf { it.quantity }
                val q = minOf(left, o.quantity - already, MAX_PER_ACTION)
                if (q <= 0) break
                out += Take(o.id, q, o.price)
                left -= q
            }
            if (left <= 0) break
        }
        return out
    }

    /** Split [quantity] into sell orders of at most 100. */
    fun chunks(quantity: Int): List<Int> =
        if (quantity <= 0) emptyList() else List((quantity + MAX_PER_ACTION - 1) / MAX_PER_ACTION) { i ->
            minOf(MAX_PER_ACTION, quantity - i * MAX_PER_ACTION)
        }
}

/**
 * Grand Exchange tasks: `ge_sell`, `ge_buy`, `ge_buy_order`, `ge_cancel`, `ge_claim`.
 * Progress (items sold/listed/bought) is kept in [RunState.recycled] so a resumed task
 * doesn't redo finished work.
 */
class GeExecutor(private val helper: ActionHelper) : TaskExecutor {

    override suspend fun start(ctx: ExecContext) {
        if (ctx.state.prepared) return
        // Start with room to carry: bank everything but the item being sold.
        val keep = (ctx.spec as? TaskSpec.GeSell)?.let { setOf(it.itemCode) } ?: emptySet()
        runCatching { ctx.previousChar = helper.depositInventoryExcept(ctx.character, keep) }
            .onFailure { rethrowCancellation(it); ctx.status("Inventory deposit failed: ${it.message}") }
        ctx.state.prepared = true
    }

    override suspend fun step(ctx: ExecContext): StepOutcome = when (val spec = ctx.spec) {
        is TaskSpec.GeSell -> sell(ctx, spec)
        is TaskSpec.GeBuy -> buy(ctx, spec)
        is TaskSpec.GeBuyOrder -> buyOrder(ctx, spec)
        is TaskSpec.GeCancel -> cancel(ctx, spec)
        is TaskSpec.GeClaim -> claim(ctx, spec)
        else -> StepOutcome.Fail("Not a Grand Exchange task: ${spec.typeName}")
    }

    private fun freeSpace(c: Character) = c.inventoryMaxItems - c.inventory.sumOf { it.quantity }

    // ── Sell ──

    private suspend fun sell(ctx: ExecContext, spec: TaskSpec.GeSell): StepOutcome {
        val name = ctx.character
        val code = spec.itemCode
        val left = spec.quantity - ctx.state.recycled
        if (left <= 0) return StepOutcome.Complete("Sold/listed ${ctx.state.recycled}x ${spec.itemName}")

        var char = helper.refreshCharacter(name)
        var have = helper.getItemQuantity(char, code)
        if (have < left) {
            val bank = helper.getBankItemQuantity(code)
            val take = minOf(left - have, bank, freeSpace(char))
            if (take > 0) {
                ctx.status("Withdrawing ${take}x ${spec.itemName} to sell...")
                char = helper.bankWithdrawItems(name, listOf(SimpleItem(code, take)))
                have = helper.getItemQuantity(char, code)
            }
        }
        val batch = minOf(have, left)
        if (batch <= 0) {
            return if (ctx.state.recycled > 0) StepOutcome.Complete("Sold/listed ${ctx.state.recycled}x ${spec.itemName}; none left")
            else StepOutcome.Fail("No ${spec.itemName} in the bank or inventory to sell")
        }

        ctx.status("Going to the Grand Exchange...")
        char = helper.navigateToGrandExchange(name, char)
        val mine = helper.geMyOrders(code).map { it.id }.toSet()
        var remaining = batch

        val fills = when {
            spec.buyOrderId != null -> {
                val bid = helper.geOrders(code, "buy").firstOrNull { it.id == spec.buyOrderId }
                    ?: return finishOrFail(ctx, spec, "Buy order ${spec.buyOrderId} is gone")
                GePlanner.planFills(listOf(bid), minPrice = 1, have = remaining)
            }
            spec.fillBuyOrders || !spec.listRemainder -> GePlanner.planFills(
                helper.geOrders(code, "buy").filter { it.id !in mine }, spec.price, remaining,
            )
            else -> emptyList()
        }
        var filledNow = 0
        for (f in fills) {
            ctx.status("Selling ${f.quantity}x ${spec.itemName} into a buy order at ${f.price}g...")
            val ok = runCatching { char = helper.geFill(name, f.orderId, f.quantity) }
                .onFailure { rethrowCancellation(it); ctx.status("Fill failed: ${it.message}") }.isSuccess
            if (ok) {
                remaining -= f.quantity
                filledNow += f.quantity
                ctx.state.recycled += f.quantity
            }
        }
        if (spec.buyOrderId != null || !spec.listRemainder) {
            ctx.previousChar = char
            return when {
                ctx.state.recycled >= spec.quantity -> StepOutcome.Complete("Sold ${ctx.state.recycled}x ${spec.itemName} into buy orders")
                filledNow == 0 -> finishOrFail(ctx, spec,
                    spec.buyOrderId?.let { "Buy order $it can't take more" } ?: "No buy orders at >= ${spec.price}g left")
                else -> StepOutcome.Continue()
            }
        }

        if (remaining > 0) {
            val lowest = helper.geOrders(code, "sell").filter { it.id !in mine }.minOfOrNull { it.price }
            val price = GePlanner.listPrice(spec.price, spec.undercut, lowest)
            for (q in GePlanner.chunks(remaining)) {
                ctx.status("Listing ${q}x ${spec.itemName} at ${price}g each...")
                try {
                    char = helper.geCreateSellOrder(name, code, q, price)
                } catch (e: ArtifactsApiException) {
                    if (e.errorCode == 433) return StepOutcome.Fail("Too many open GE orders (max 100); listed ${ctx.state.recycled}x so far")
                    if (e.errorCode == 437) return StepOutcome.Fail("${spec.itemName} can't be sold on the Grand Exchange")
                    throw e
                }
                ctx.state.recycled += q
            }
        }
        ctx.previousChar = char
        return StepOutcome.Continue()
    }

    private fun finishOrFail(ctx: ExecContext, spec: TaskSpec.GeSell, why: String): StepOutcome =
        if (ctx.state.recycled > 0) StepOutcome.Complete("Sold ${ctx.state.recycled}x ${spec.itemName}; $why")
        else StepOutcome.Fail(why)

    // ── Buy from sell orders ──

    private suspend fun buy(ctx: ExecContext, spec: TaskSpec.GeBuy): StepOutcome {
        val name = ctx.character
        val code = spec.itemCode
        val left = spec.quantity - ctx.state.recycled
        var char = helper.refreshCharacter(name)
        if (left <= 0) return finishBuy(ctx, spec, char, "Bought ${ctx.state.recycled}x ${spec.itemName}")

        if (freeSpace(char) <= 0) {
            ctx.status("Inventory full, banking purchases...")
            char = bankItem(name, char, code)
            if (freeSpace(char) <= 0) char = helper.depositInventoryExcept(name, emptySet(), char)
            if (freeSpace(char) <= 0) return StepOutcome.Fail("Inventory is full")
        }

        val mine = helper.geMyOrders(code, "sell").map { it.id }.toSet()
        val asks = helper.geOrders(code, "sell").filter { it.id !in mine && (spec.orderId == null || it.id == spec.orderId) }
        val bankGold = runCatching { helper.getBankGold() }.getOrDefault(0)
        val spendable = (bankGold - spec.keepBankGold).coerceAtLeast(0)
        var plan = GePlanner.planBuys(asks, spec.maxPrice, left, freeSpace(char), char.gold.toLong() + spendable)
        if (plan.isEmpty()) {
            val why = when {
                asks.none { it.price <= spec.maxPrice } -> "no listings at <= ${spec.maxPrice}g"
                else -> "not enough gold"
            }
            return finishBuy(ctx, spec, char, "Bought ${ctx.state.recycled}x ${spec.itemName}; $why")
        }

        val cost = plan.sumOf { it.quantity.toLong() * it.price }
        if (char.gold < cost) {
            val need = (cost - char.gold).toInt()
            ctx.status("Withdrawing ${need}g for the purchase...")
            char = helper.bankWithdrawGold(name, need)
            plan = GePlanner.planBuys(asks, spec.maxPrice, left, freeSpace(char), char.gold.toLong())
        }

        ctx.status("Going to the Grand Exchange...")
        char = helper.navigateToGrandExchange(name, char)
        for (t in plan) {
            ctx.status("Buying ${t.quantity}x ${spec.itemName} at ${t.price}g...")
            try {
                char = helper.geBuy(name, t.orderId, t.quantity)
                ctx.state.recycled += t.quantity
            } catch (e: ArtifactsApiException) {
                // 434/404: the listing changed under us - re-read the market next step.
                if (e.errorCode == 434 || e.errorCode == 404) break
                if (e.errorCode == 435) continue
                throw e
            }
        }
        ctx.previousChar = char
        return StepOutcome.Continue()
    }

    /** Claim GE pending deliveries of the item (if any), bank the item and any leftover task gold. */
    private suspend fun finishBuy(ctx: ExecContext, spec: TaskSpec.GeBuy, start: Character, message: String): StepOutcome {
        var char = start
        runCatching {
            for (p in helper.pendingItems().filter { p -> p.source == "grand_exchange" && p.items.any { it.code == spec.itemCode } }) {
                if (freeSpace(char) < p.items.sumOf { it.quantity }) char = bankItem(ctx.character, char, spec.itemCode)
                char = helper.claimPendingItem(ctx.character, p.id)
            }
        }.onFailure { rethrowCancellation(it); ctx.status("Claiming pending items failed: ${it.message}") }
        if (ctx.state.recycled == 0 && helper.getItemQuantity(char, spec.itemCode) == 0) return StepOutcome.Fail(message)
        char = bankItem(ctx.character, char, spec.itemCode)
        ctx.previousChar = char
        return StepOutcome.Complete(message)
    }

    private suspend fun bankItem(name: String, char: Character, code: String): Character {
        val q = helper.getItemQuantity(char, code)
        return if (q > 0) helper.bankDepositItems(name, listOf(SimpleItem(code, q))) else char
    }

    // ── Buy order ──

    private suspend fun buyOrder(ctx: ExecContext, spec: TaskSpec.GeBuyOrder): StepOutcome {
        if (ctx.state.recycled > 0) return StepOutcome.Complete("Buy order placed")
        if (spec.quantity <= 0 || spec.price <= 0) return StepOutcome.Fail("Quantity and price must be positive")
        val name = ctx.character
        var char = helper.refreshCharacter(name)
        val cost = spec.quantity.toLong() * spec.price
        if (char.gold < cost) {
            val need = cost - char.gold
            val bankGold = helper.getBankGold()
            if (bankGold < need) return StepOutcome.Fail("Need ${cost}g, have ${char.gold}g + ${bankGold}g in the bank")
            ctx.status("Withdrawing ${need}g for the buy order...")
            char = helper.bankWithdrawGold(name, need.toInt())
        }
        ctx.status("Going to the Grand Exchange...")
        char = helper.navigateToGrandExchange(name, char)
        try {
            char = helper.geCreateBuyOrder(name, spec.itemCode, spec.quantity, spec.price)
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 433) return StepOutcome.Fail("Too many open GE orders (max 100)")
            if (e.errorCode == 437) return StepOutcome.Fail("${spec.itemName} can't be traded on the Grand Exchange")
            throw e
        }
        ctx.state.recycled = spec.quantity
        ctx.previousChar = char
        return StepOutcome.Complete("Buy order placed: ${spec.quantity}x ${spec.itemName} at ${spec.price}g (fills arrive as pending items)")
    }

    // ── Cancel ──

    private suspend fun cancel(ctx: ExecContext, spec: TaskSpec.GeCancel): StepOutcome {
        val name = ctx.character
        var char = helper.refreshCharacter(name)
        if (ctx.state.recycled == 0) {
            val order = helper.geMyOrders().firstOrNull { it.id == spec.orderId }
                ?: return StepOutcome.Complete("Order ${spec.orderId} is no longer open")
            if (order.type == "sell" && freeSpace(char) < order.quantity) {
                char = helper.depositInventoryExcept(name, emptySet(), char)
                if (freeSpace(char) < order.quantity) return StepOutcome.Fail("Not enough inventory space for ${order.quantity} returned items")
            }
            ctx.status("Going to the Grand Exchange...")
            char = helper.navigateToGrandExchange(name, char)
            val goldBefore = char.gold
            try {
                char = helper.geCancel(name, spec.orderId)
            } catch (e: ArtifactsApiException) {
                if (e.errorCode == 404) return StepOutcome.Complete("Order ${spec.orderId} is no longer open")
                if (e.errorCode == 438) return StepOutcome.Fail("Order ${spec.orderId} isn't ours")
                throw e
            }
            ctx.state.recycled = 1
            // Bank what came back: items of a sell order, the refunded gold of a buy order.
            val refund = char.gold - goldBefore
            if (order.type == "sell") char = bankItem(name, char, order.code)
            if (refund > 0) char = helper.bankDepositGold(name, refund)
        }
        ctx.previousChar = char
        return StepOutcome.Complete("Cancelled order ${spec.orderId}")
    }

    // ── Claim pending items ──

    private suspend fun claim(ctx: ExecContext, spec: TaskSpec.GeClaim): StepOutcome {
        val name = ctx.character
        val pending = helper.pendingItems().filter { spec.pendingIds.isEmpty() || it.id in spec.pendingIds }
        var char = helper.refreshCharacter(name)
        val claimed = mutableMapOf<String, Int>()
        var gold = 0
        var count = 0
        for (p in pending) {
            val size = p.items.sumOf { it.quantity }
            if (freeSpace(char) < size) {
                ctx.status("Banking inventory to make room...")
                char = helper.depositInventoryExcept(name, emptySet(), char)
                if (freeSpace(char) < size) {
                    ctx.status("Skipping pending '${p.description}': needs $size free inventory")
                    continue
                }
            }
            ctx.status("Claiming ${p.description.ifEmpty { p.id }}...")
            try {
                char = helper.claimPendingItem(name, p.id)
            } catch (e: ArtifactsApiException) {
                if (e.errorCode == 404) continue  // claimed by someone else meanwhile
                throw e
            }
            p.items.forEach { claimed.merge(it.code, it.quantity, Int::plus) }
            gold += p.gold
            count++
        }
        val deposit = claimed.mapNotNull { (code, _) ->
            helper.getItemQuantity(char, code).takeIf { it > 0 }?.let { SimpleItem(code, it) }
        }
        if (deposit.isNotEmpty()) char = helper.bankDepositItems(name, deposit)
        if (gold > 0) char = helper.bankDepositGold(name, gold)
        ctx.previousChar = char
        val what = claimed.entries.joinToString { "${it.value}x ${it.key}" }
        return StepOutcome.Complete(if (count == 0) "No pending items to claim" else "Claimed $count pending item(s): $what")
    }
}
