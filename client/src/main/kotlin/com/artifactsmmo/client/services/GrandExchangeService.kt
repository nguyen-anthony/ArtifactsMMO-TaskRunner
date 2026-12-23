package com.artifactsmmo.client.services

import com.artifactsmmo.client.ApiTransport
import com.artifactsmmo.client.BaseApiService
import com.artifactsmmo.client.models.*
import io.ktor.client.*
import io.ktor.client.request.parameter

/**
 * Service for Grand Exchange trading operations
 */
class GrandExchangeService(transport: ApiTransport) : BaseApiService(transport) {

    /**
     * Get all sell orders
     */
    suspend fun getOrders(
        itemCode: String? = null,
        seller: String? = null,
        type: String? = null,
        page: Int = 1,
        size: Int = 50
    ): DataPage<GrandExchangeOrder> {
        return get<DataPage<GrandExchangeOrder>>("/grandexchange/orders") {
            itemCode?.let { parameter("code", it) }
            seller?.let { parameter("account", it) }
            type?.let { parameter("type", it) }
            parameter("page", page)
            parameter("size", size)
        }
    }

    /** Recent completed sales of [itemCode], newest first. */
    suspend fun getHistory(itemCode: String, page: Int = 1, size: Int = 50): DataPage<GEHistoryEntry> {
        return get<DataPage<GEHistoryEntry>>("/grandexchange/history/$itemCode") {
            parameter("page", page)
            parameter("size", size)
        }
    }

    /**
     * Get a specific sell order
     */
    suspend fun getOrder(orderId: String): GrandExchangeOrder {
        return get<ApiResponse<GrandExchangeOrder>>("/grandexchange/orders/$orderId").data
    }

    /** Your account's open orders; [type] "sell" / "buy" / null = both. */
    suspend fun getMyOrders(
        itemCode: String? = null,
        type: String? = null,
        page: Int = 1,
        size: Int = 50
    ): DataPage<GrandExchangeOrder> {
        return get<DataPage<GrandExchangeOrder>>("/my/grandexchange/orders") {
            itemCode?.let { parameter("code", it) }
            type?.let { parameter("type", it) }
            parameter("page", page)
            parameter("size", size)
        }
    }

    /** Your account's completed GE transactions, newest first. */
    suspend fun getMyHistory(itemCode: String? = null, page: Int = 1, size: Int = 50): DataPage<GEHistoryEntry> {
        return get<DataPage<GEHistoryEntry>>("/my/grandexchange/history") {
            itemCode?.let { parameter("code", it) }
            parameter("page", page)
            parameter("size", size)
        }
    }

    /** Create a sell order (max 100 per order); the items leave the inventory until sold or cancelled. */
    suspend fun createSellOrder(
        characterName: String,
        itemCode: String,
        quantity: Int,
        price: Int
    ): GECreateOrderData {
        val body = GESellOrderRequest(code = itemCode, quantity = quantity, price = price)
        return post<ApiResponse<GECreateOrderData>>("/my/$characterName/action/grandexchange/create_sell_order", body).data
    }

    /** Create a buy order; the gold is locked and bought items land in the account's pending items. */
    suspend fun createBuyOrder(
        characterName: String,
        itemCode: String,
        quantity: Int,
        price: Int
    ): GECreateOrderData {
        val body = GESellOrderRequest(code = itemCode, quantity = quantity, price = price)
        return post<ApiResponse<GECreateOrderData>>("/my/$characterName/action/grandexchange/create_buy_order", body).data
    }

    /** Buy up to 100 items from a sell order. */
    suspend fun buyOrder(
        characterName: String,
        orderId: String,
        quantity: Int
    ): GETransactionData {
        val body = GEBuyOrderRequest(id = orderId, quantity = quantity)
        return post<ApiResponse<GETransactionData>>("/my/$characterName/action/grandexchange/buy", body).data
    }

    /** Sell up to 100 inventory items into someone's buy order; the gold is paid immediately. */
    suspend fun fillBuyOrder(characterName: String, orderId: String, quantity: Int): GETransactionData {
        val body = GEBuyOrderRequest(id = orderId, quantity = quantity)
        return post<ApiResponse<GETransactionData>>("/my/$characterName/action/grandexchange/fill", body).data
    }

    /** Cancel one of your orders: sell -> items back to the inventory, buy -> gold refunded. */
    suspend fun cancelOrder(characterName: String, orderId: String): GETransactionData {
        val body = GECancelOrderRequest(id = orderId)
        return post<ApiResponse<GETransactionData>>("/my/$characterName/action/grandexchange/cancel", body).data
    }

    /** Unclaimed pending items of the account (GE buy-order fills, achievement rewards, ...). */
    suspend fun getPendingItems(page: Int = 1, size: Int = 100): DataPage<PendingItem> {
        return get<DataPage<PendingItem>>("/my/pending_items") {
            parameter("page", page)
            parameter("size", size)
        }
    }

    /** Claim one pending item into [characterName]'s inventory (497 if it doesn't fit). */
    suspend fun claimPendingItem(characterName: String, pendingId: String): ClaimPendingItemData {
        return post<ApiResponse<ClaimPendingItemData>>("/my/$characterName/action/claim_item/$pendingId", null).data
    }
}

