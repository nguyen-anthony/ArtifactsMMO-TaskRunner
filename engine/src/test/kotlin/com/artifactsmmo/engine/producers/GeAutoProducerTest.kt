package com.artifactsmmo.engine.producers

import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.PendingItem
import com.artifactsmmo.core.task.GeBuyRule
import com.artifactsmmo.core.task.GeConfig
import com.artifactsmmo.core.task.GeSellRule
import com.artifactsmmo.domain.task.TaskSpec
import com.artifactsmmo.engine.config.ConfigStore
import com.artifactsmmo.engine.config.TypedConfigs
import com.artifactsmmo.engine.scheduler.GeAutoProducer
import com.artifactsmmo.engine.worker.FakeTaskQueue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GeAutoProducerTest {
    private class MemConfigs : ConfigStore {
        val data = mutableMapOf<String, MutableMap<String, JsonElement>>()
        override suspend fun list(kind: String) = data[kind].orEmpty().toMap()
        override suspend fun put(kind: String, key: String, value: JsonElement) { data.getOrPut(kind) { mutableMapOf() }[key] = value }
        override suspend fun delete(kind: String, key: String) { data[kind]?.remove(key) }
    }

    private fun ask(id: String, qty: Int, price: Int) =
        GrandExchangeOrder(id = id, type = "sell", code = "ash_wood", quantity = qty, price = price, createdAt = "")

    private val queue = FakeTaskQueue { 0L }
    private val configs = TypedConfigs(MemConfigs())
    private var bank = mapOf("feather" to 350, "ash_wood" to 20)
    private var pending = listOf<PendingItem>()
    private var mySells = mapOf<String, List<GrandExchangeOrder>>()
    private val producer = GeAutoProducer(
        queue, configs, bank = { bank }, pending = { pending },
        orders = { code, _ -> if (code == "ash_wood") listOf(ask("a", 30, 3), ask("b", 100, 2), ask("c", 100, 9)) else emptyList() },
        myOrders = { code, _ -> mySells[code].orEmpty() },
        bankGold = { 150 },
    )

    @Test
    fun claimsPendingItemsOnlyWhenThereAreAny() = runTest {
        producer.tick()
        assertTrue(queue.list().isEmpty())
        pending = listOf(PendingItem(id = "p1"))
        producer.tick()
        producer.tick()
        assertEquals(TaskSpec.GeClaim(), TaskSpec.fromJson(queue.list().single().spec))
    }

    @Test
    fun rulesQueueSellBatchesAndAffordableBuys() = runTest {
        configs.putGe(GeConfig(
            autoClaim = false, autoTrade = true,
            sellRules = listOf(GeSellRule("feather", keep = 100, batch = 100, minPrice = 2), GeSellRule("ash_wood", batch = 100)),
            buyRules = listOf(GeBuyRule("ash_wood", maxPrice = 3, targetQuantity = 500, batch = 200, goldFloor = 50)),
        ))

        producer.tick()

        val specs = queue.list().map { TaskSpec.fromJson(it.spec) }
        assertEquals(2, specs.size, "$specs")
        assertEquals(TaskSpec.GeSell("feather", 100, 2, undercut = true, fillBuyOrders = false), specs[0])
        // 100 gold above the floor: 50x at 2g (cheapest first) = 100g.
        assertEquals(TaskSpec.GeBuy("ash_wood", 50, 3, keepBankGold = 50), specs[1])
    }

    @Test
    fun sellRuleWaitsWhileOpenOrdersAreAtTheLimitAndDryRunQueuesNothing() = runTest {
        configs.putGe(GeConfig(autoClaim = false, autoTrade = true, sellRules = listOf(GeSellRule("feather", batch = 100))))
        mySells = mapOf("feather" to listOf(ask("mine", 100, 5)))
        producer.tick()
        assertTrue(queue.list().isEmpty())

        mySells = emptyMap()
        configs.putGe(GeConfig(autoClaim = false, autoTrade = true, dryRun = true, sellRules = listOf(GeSellRule("feather", batch = 100))))
        val decisions = producer.tick()
        assertTrue(queue.list().isEmpty())
        assertTrue(decisions.single().contains("dry run"), "$decisions")
    }
}
