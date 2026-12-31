package com.artifactsmmo.core.task

import com.artifactsmmo.client.models.GEHistoryEntry
import com.artifactsmmo.client.models.GrandExchangeOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskMasterGeShortcutTest {
    private fun ask(id: String, code: String, qty: Int, price: Int) =
        GrandExchangeOrder(id = id, code = code, quantity = qty, price = price, createdAt = "2026-01-01T00:00:00Z")

    private fun sold(code: String, price: Int, qty: Int = 10) = GEHistoryEntry(code = code, quantity = qty, price = price, soldAt = "2026-12-29")

    private val on = TaskMasterGeBuy(enabled = true, keepGold = 50_000, maxPerTask = 5_000, maxPerDay = 20_000, maxPricePercent = 150)

    private fun plan(routes: List<TaskMasterGeShortcut.Route>, needed: Int = 300, gold: Long = 100_000,
                     today: Long = 0, task: Long = 0, all: Boolean = false) =
        TaskMasterGeShortcut.plan(routes, needed, on, gold, today, task, all)

    @Test fun `buys the task item at a fair price`() {
        val r = TaskMasterGeShortcut.Route("bass", listOf(ask("a", "bass", 300, 5)), listOf(sold("bass", 5)))
        val (p, _) = plan(listOf(r))
        assertNotNull(p); assertEquals(300, p.quantity); assertEquals(1500, p.cost)
    }

    @Test fun `skips listings above 150 percent of recent sales`() {
        val r = TaskMasterGeShortcut.Route("bass", listOf(ask("a", "bass", 300, 9)), listOf(sold("bass", 5)))
        val (p, why) = plan(listOf(r))
        assertNull(p); assertTrue("<= 8g" in why, why)
    }

    @Test fun `no history means no purchase`() {
        val (p, why) = plan(listOf(TaskMasterGeShortcut.Route("bass", listOf(ask("a", "bass", 300, 1)), emptyList())))
        assertNull(p); assertTrue("no sale history" in why)
    }

    @Test fun `gold reserve and limits cap the purchase`() {
        val r = TaskMasterGeShortcut.Route("bass", listOf(ask("a", "bass", 300, 5)), listOf(sold("bass", 5)))
        assertEquals(100, plan(listOf(r), gold = 50_500).first?.quantity) // 500g above reserve
        assertEquals(200, plan(listOf(r), today = 19_000).first?.quantity) // 1000g left today
        assertEquals(40, plan(listOf(r), task = 4_800).first?.quantity) // 200g left on this task
        assertNull(plan(listOf(r), gold = 50_000).first)
    }

    @Test fun `partial fill allowed unless the character can't gather`() {
        val r = TaskMasterGeShortcut.Route("bass", listOf(ask("a", "bass", 120, 5)), listOf(sold("bass", 5)))
        assertEquals(120, plan(listOf(r)).first?.quantity)
        assertNull(plan(listOf(r), all = true).first)
    }

    @Test fun `prefers the cheaper raw ingredient and buys whole crafts`() {
        val cooked = TaskMasterGeShortcut.Route("cooked_bass", listOf(ask("c", "cooked_bass", 300, 12)), listOf(sold("cooked_bass", 12)))
        val raw = TaskMasterGeShortcut.Route("bass", listOf(ask("r", "bass", 301, 5)), listOf(sold("bass", 5)), perCraft = 2, raw = true)
        val (p, _) = plan(listOf(cooked, raw), needed = 150)
        assertNotNull(p); assertEquals("bass", p.itemCode); assertEquals(300, p.quantity); assertTrue(p.raw)
    }

    @Test fun `ledger counts per day and per task`() {
        var s = TaskMasterGeSpend().record("2026-12-30", "Ront", "bass:300", 1000)
        s = s.record("2026-12-30", "Shella", "ash_wood:200", 500)
        assertEquals(1500, s.spentToday)
        s = s.record("2026-12-31", "Ront", "bass:300", 200)
        assertEquals(200, s.spentToday); assertEquals(1200, s.spentOnTask("Ront", "bass:300"))
        assertEquals(0, s.spentOnTask("Ront", "gold_ore:100"))
    }
}
