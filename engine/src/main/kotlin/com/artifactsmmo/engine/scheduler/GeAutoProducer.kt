package com.artifactsmmo.engine.scheduler

import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.PendingItem
import com.artifactsmmo.core.task.GeConfig
import com.artifactsmmo.domain.queue.NewTask
import com.artifactsmmo.domain.queue.TaskSource
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.queue.TaskQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset

/**
 * Grand Exchange automation (config kind `ge`): queues an unassigned `ge_claim` when the account
 * has pending items, and - with auto trade on - `ge_sell` / `ge_buy` tasks for the sell and buy
 * rules. Every task is deduped per item so at most one runs at a time.
 */
class GeAutoProducer(
    private val queue: TaskQueue,
    private val configs: TypedConfigs,
    private val bank: () -> Map<String, Int>,
    private val pending: suspend () -> List<PendingItem>,
    /** Open orders of everyone for an item ("sell" / "buy"). */
    private val orders: suspend (code: String, type: String) -> List<GrandExchangeOrder>,
    /** The account's own open orders for an item. */
    private val myOrders: suspend (code: String, type: String) -> List<GrandExchangeOrder>,
    private val bankGold: suspend () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollMillis: Long = 5 * 60_000L,
    private val log: (String) -> Unit = {},
) {
    /** What the last tick decided, per rule/claim (shown in the UI). */
    @Volatile var lastDecisions: List<String> = emptyList()
        private set
    @Volatile var lastTickMillis: Long = 0
        private set

    /** UTC day -> item -> gold committed by queued buy tasks (in memory; resets on restart). */
    private val spent = mutableMapOf<Pair<String, String>, Long>()

    fun start(scope: CoroutineScope, initialDelayMillis: Long = 90_000): Job = scope.launch {
        delay(initialDelayMillis)
        while (isActive) {
            try { tick() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("GeAutoProducer: ${e.message}") }
            delay(pollMillis)
        }
    }

    suspend fun tick(): List<String> {
        val config = configs.ge()
        val now = clock()
        val out = mutableListOf<String>()

        if (config.autoClaim) {
            val items = pending()
            if (items.isNotEmpty()) {
                val spec = TaskSpec.GeClaim()
                val t = enqueue(spec, config.claimPriority, CLAIM_KEY, now)
                out += "claim: ${items.size} pending item(s) -> " + if (t != null) "queued task ${t.id}" else "already queued"
            }
        }

        if (config.autoTrade) {
            val bankNow = bank()
            for (r in config.sellRules.filter { it.enabled }) {
                val excess = (bankNow[r.itemCode] ?: 0) - r.keep
                if (excess < r.batch) { out += "sell ${r.itemCode}: ${maxOf(excess, 0)} above keep, waiting for ${r.batch}"; continue }
                val open = myOrders(r.itemCode, "sell").size
                if (open >= r.maxOpenOrders) { out += "sell ${r.itemCode}: $open open order(s), max ${r.maxOpenOrders}"; continue }
                val spec = TaskSpec.GeSell(r.itemCode, r.batch, r.minPrice, r.undercut, r.fillBuyOrders, itemName = r.itemName)
                out += "sell ${r.itemCode}: " + queueOrDry(config, spec, sellKey(r.itemCode), now, "${r.batch}x at >= ${r.minPrice}g")
            }

            val day = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate().toString()
            spent.keys.removeAll { it.first != day }
            var gold: Int? = null
            for (r in config.buyRules.filter { it.enabled }) {
                val have = bankNow[r.itemCode] ?: 0
                val want = minOf(r.batch, r.targetQuantity - have)
                if (want <= 0) { out += "buy ${r.itemCode}: bank has $have / ${r.targetQuantity}"; continue }
                val mine = myOrders(r.itemCode, "sell").map { it.id }.toSet()
                val asks = orders(r.itemCode, "sell").filter { it.id !in mine && it.price <= r.maxPrice }.sortedBy { it.price }
                if (asks.isEmpty()) { out += "buy ${r.itemCode}: no listings at <= ${r.maxPrice}g"; continue }
                val g = gold ?: bankGold().also { gold = it }
                var budget = (g - r.goldFloor).toLong()
                if (r.dailyCap > 0) budget = minOf(budget, r.dailyCap - (spent[day to r.itemCode] ?: 0))
                var qty = 0
                var cost = 0L
                for (a in asks) {
                    val q = minOf(want - qty, a.quantity, ((budget - cost) / a.price).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
                    if (q <= 0) break
                    qty += q
                    cost += q.toLong() * a.price
                }
                if (qty <= 0) { out += "buy ${r.itemCode}: no gold to spend (floor ${r.goldFloor}g, daily cap ${r.dailyCap}g)"; continue }
                val spec = TaskSpec.GeBuy(r.itemCode, qty, r.maxPrice, itemName = r.itemName, keepBankGold = r.goldFloor)
                val res = queueOrDry(config, spec, buyKey(r.itemCode), now, "${qty}x for ~${cost}g")
                if (res.startsWith("queued")) {
                    spent.merge(day to r.itemCode, cost, Long::plus)
                    gold = g - cost.toInt()
                }
                out += "buy ${r.itemCode}: $res"
            }
        }
        lastDecisions = out
        lastTickMillis = now
        return out
    }

    private suspend fun queueOrDry(config: GeConfig, spec: TaskSpec, key: String, now: Long, what: String): String {
        if (config.dryRun) return "dry run, would queue $what"
        val t = enqueue(spec, config.priority, key, now) ?: return "already queued"
        log("GE auto: queued ${spec.typeName} $what (task ${t.id})")
        return "queued task ${t.id}: $what"
    }

    private suspend fun enqueue(spec: TaskSpec, priority: Int, key: String, now: Long) = queue.enqueue(
        NewTask(
            type = spec.typeName, spec = spec.toJson(), source = TaskSource.SYSTEM, priority = priority,
            dedupeKey = key, expiresAtMillis = now + TTL_MILLIS,
        )
    )

    companion object {
        const val TTL_MILLIS = 6 * 60 * 60_000L
        const val CLAIM_KEY = "ge:claim"
        fun sellKey(code: String) = "ge:sell:$code"
        fun buyKey(code: String) = "ge:buy:$code"
    }
}
