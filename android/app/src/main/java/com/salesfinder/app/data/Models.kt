package com.salesfinder.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Mirrors backend/sales_finder/deals.py + api.py. Unknown fields are ignored.

@Serializable
data class BarcodeInfo(
    val kind: String,
    val digits: String = "",
    val gtin: String? = null,
    val error: String? = null,
)

@Serializable
data class Offer(
    val description: String? = null,
    @SerialName("unit_price") val unitPrice: Double,
    @SerialName("buy_qty") val buyQty: Double = 1.0,
    @SerialName("members_only") val membersOnly: Boolean = false,
    val club: String? = null,
    val ends: String? = null,
    val conditions: List<String> = emptyList(),
)

@Serializable
data class UnitPrice(val price: Double, val per: String)

@Serializable
data class OtherStorePrice(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val price: Double,
    /** The other store's name for it, when it's a similar product and not the same barcode. */
    val similar: String? = null,
)

/** Something the user doesn't want in the deal lists: one product, or every name with these words. */
@Serializable
data class HiddenRule(val kind: String, val value: String, val name: String? = null)

/** What hiding by [words] would take out of the lists now; [kept] stays because the user buys it. */
@Serializable
data class HidePreview(
    val words: List<String> = emptyList(), val total: Int = 0,
    val names: List<String> = emptyList(), val kept: List<String> = emptyList(),
)

@Serializable
data class Nearby(
    @SerialName("is_deal") val isDeal: Boolean,
    @SerialName("cheapest_other") val cheapestOther: OtherStorePrice,
    @SerialName("stores_compared") val storesCompared: Int = 0,
    @SerialName("pct_below") val pctBelow: Double,
)

/** How far below the cheapest of the user's other stores this store sells a product. */
@Serializable
data class Lead(
    @SerialName("cheapest_other") val cheapestOther: OtherStorePrice,
    @SerialName("other_chains") val otherChains: Int = 0,
    val saving: Double,
    @SerialName("pct_below") val pctBelow: Double,
    /** Cheaper here than at the user's usually-cheapest store (named): listed first. */
    @SerialName("beats_cheapest_store") val beatsCheapestStore: String? = null,
)

@Serializable
data class History(
    @SerialName("is_deal") val isDeal: Boolean,
    val days: Int = 0,
    val median: Double? = null,
    @SerialName("pct_below") val pctBelow: Double? = null,
)

@Serializable
data class VsAverage(
    @SerialName("average_other") val averageOther: Double,
    @SerialName("stores_compared") val storesCompared: Int,
    @SerialName("pct_below") val pctBelow: Double,
)

@Serializable
data class StorePrice(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    @SerialName("item_code") val itemCode: String,
    val gtin: String? = null,
    val name: String? = null,
    @SerialName("regular_price") val regularPrice: Double,
    @SerialName("effective_price") val effectivePrice: Double,
    @SerialName("is_weighted") val isWeighted: Boolean = false,
    @SerialName("unit_price") val unitPrice: UnitPrice? = null,
    val offer: Offer? = null,
    @SerialName("members_offer") val membersOffer: Offer? = null,
    val history: History? = null,
    val nearby: Nearby? = null,
    @SerialName("vs_average") val vsAverage: VsAverage? = null,
    @SerialName("is_notable_deal") val isNotableDeal: Boolean = false,
    @SerialName("possible_code_collision") val possibleCodeCollision: Boolean = false,
    @SerialName("savings_pct") val savingsPct: Double? = null,
    /** Set on a store's "on sale" / "cheapest here" lists. */
    val lead: Lead? = null,
    /** Name lookups: "same" = this store's item of that name; "similar" = the closest one. */
    val match: String? = null,
)

@Serializable
data class Product(
    val name: String? = null,
    val manufacturer: String? = null,
    val quantity: Double? = null,
    val unit: String? = null,
    @SerialName("is_weighted") val isWeighted: Boolean = false,
)

@Serializable
data class StoreRef(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
)

@Serializable
data class ScanResult(
    val barcode: BarcodeInfo,
    val found: Boolean,
    val product: Product? = null,
    val cheapest: StorePrice? = null,
    val stores: List<StorePrice> = emptyList(),
    @SerialName("not_carried_at") val notCarriedAt: List<StoreRef> = emptyList(),
    val note: String? = null,
    /** This user marked the product "I buy this". Null when the server can't tell. */
    val watched: Boolean? = null,
    /** What the household paid last time (per unit, or per kg). */
    val paid: Paid? = null,
    /** Where the household usually shops (most receipts). */
    @SerialName("usual_store") val usualStore: StoreRef? = null,
    @SerialName("stale_stores") val staleStores: List<StaleStore> = emptyList(),
)

@Serializable
data class Paid(val price: Double, val date: String? = null)

/** One row of the price search: a barcoded product, or produce grouped by name ("עגבניה", per kg). */
@Serializable
data class SearchResult(
    val kind: String,
    val key: String,
    val name: String,
    val size: String? = null,
    @SerialName("is_weighted") val isWeighted: Boolean = false,
    val price: Double,
    @SerialName("regular_price") val regularPrice: Double,
    val offer: Offer? = null,
    val store: String? = null,
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val stores: Int = 0,
    @SerialName("of_stores") val ofStores: Int = 0,
    val bought: Int = 0,
    val paid: Double? = null,
)

@Serializable
data class StoreInfo(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val label: String,
    @SerialName("prices_as_of") val pricesAsOf: String? = null,
    val stale: Boolean = false,
    val address: String? = null,
    val city: String? = null,
    /** Online-only (delivery) store: never "you're in it". */
    val online: Boolean = false,
    /** ready | loading (just added, prices downloading) | failed | missing */
    val status: String = "ready",
) {
    val key: String get() = "$chain:$storeId"
}

/** The store they usually go to ("chain:id"); not [chosen]: read off their receipts. */
@Serializable
data class UsualStore(val store: String? = null, val chosen: Boolean = false)

/** A branch from the catalog of every chain that publishes prices. */
@Serializable
data class CatalogStore(
    val chain: String,
    @SerialName("chain_name") val chainName: String,
    @SerialName("store_id") val storeId: String,
    val name: String,
    val label: String,
    val address: String? = null,
    val city: String? = null,
    val online: Boolean = false,
    /** Already collected (by this user or another): adding it is instant. */
    val added: Boolean = false,
)

@Serializable
data class IndexRow(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val index: Double,
    val products: Int,
)

@Serializable
data class PriceIndex(
    @SerialName("min_stores") val minStores: Int = 3,
    val stores: List<IndexRow> = emptyList(),
)

@Serializable
data class StoreOverview(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val deals: List<StorePrice> = emptyList(),
    @SerialName("best_value") val bestValue: List<StorePrice> = emptyList(),
)

@Serializable
data class Overview(
    @SerialName("price_index") val priceIndex: PriceIndex,
    val stores: List<StoreOverview> = emptyList(),
)

// --- receipts (POST /receipts) ---------------------------------------------------

@Serializable
data class ReceiptStore(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val label: String? = null,
)

@Serializable
data class GapItem(
    val name: String? = null,
    @SerialName("item_code") val itemCode: String,
    val amount: Double,
    val unit: String,                       // "kg" | "units"
    val paid: Double,
    @SerialName("cost_there") val costThere: Double,
    val gap: Double,                        // paid - cost there; > 0 means cheaper there
    @SerialName("name_there") val nameThere: String? = null,
    val match: String,                      // "exact" | "approximate" (produce matched by name)
    @SerialName("offer_there") val offerThere: String? = null,
)

@Serializable
data class StoreComparison(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    @SerialName("items_matched") val itemsMatched: Int,
    @SerialName("items_total") val itemsTotal: Int,
    @SerialName("paid_for_matched") val paidForMatched: Double,
    @SerialName("cost_there") val costThere: Double,
    val saving: Double,
    @SerialName("saving_pct") val savingPct: Double,
    @SerialName("biggest_gap") val biggestGap: GapItem? = null,
    val items: List<GapItem> = emptyList(),
)

@Serializable
data class ReceiptResult(
    val error: String? = null,
    val store: ReceiptStore? = null,
    @SerialName("purchased_at") val purchasedAt: String? = null,
    val total: Double? = null,
    val comparisons: List<StoreComparison> = emptyList(),
    @SerialName("unrecognized_lines") val unrecognizedLines: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    @SerialName("new_receipt") val newReceipt: Boolean? = null,
    val completeness: Completeness? = null,
    /** Set once the receipt is saved; its lines can then be edited. */
    @SerialName("receipt_id") val receiptId: Long? = null,
    /** Every line as read, including ones the user removed. */
    val lines: List<ReceiptLine> = emptyList(),
    /** This receipt was uploaded before. */
    @SerialName("duplicate_of") val duplicateOf: DuplicateOf? = null,
)

@Serializable
data class ReceiptLine(
    @SerialName("line_no") val lineNo: Int,
    val code: String,
    val name: String? = null,
    val qty: Double? = null,
    @SerialName("weight_kg") val weightKg: Double? = null,
    @SerialName("unit_price") val unitPrice: Double? = null,
    val total: Double? = null,
    /** The user removed it (misread): left out of the comparison and their products. */
    val excluded: Boolean = false,
    /** Found in the store's price list. */
    val recognized: Boolean = true,
)

@Serializable
data class ReceiptSummary(
    @SerialName("receipt_id") val receiptId: Long,
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    @SerialName("purchased_at") val purchasedAt: String? = null,
    val total: Double? = null,
    val lines: Int = 0,
    val complete: Boolean? = null,
)

/** A product alerts cover: from the user's receipts, or marked "I buy this". */
@Serializable
data class MyProduct(
    /** GTIN-14, or chain:item_code for produce. */
    val product: String,
    val name: String? = null,
    val barcode: String? = null,
    @SerialName("from_receipts") val fromReceipts: Boolean = false,
    @SerialName("times_bought") val timesBought: Int = 0,
    @SerialName("last_bought") val lastBought: String? = null,
    @SerialName("last_paid") val lastPaid: Double? = null,
    @SerialName("per_kg") val perKg: Boolean = false,
    @SerialName("last_store") val lastStore: String? = null,
    val watched: Boolean = false,
    /** The same product's other variants (brand / kashrut), removed together with it. */
    val also: List<String> = emptyList(),
    val variants: List<String> = emptyList(),
)

@Serializable
data class SearchHit(
    val barcode: String,
    val name: String,
    val manufacturer: String? = null,
    /** How many chains sell it. */
    val chains: Int = 0,
)

/** Whether the lines read add up to the printed total. */
@Serializable
data class Completeness(
    @SerialName("lines_sum") val linesSum: Double,
    @SerialName("printed_total") val printedTotal: Double? = null,
    val complete: Boolean,
    /** > 0: items worth this much were not read; < 0: read more than the total (likely counted twice). */
    @SerialName("missing_amount") val missingAmount: Double? = null,
    /** The date or receipt number (top) / the total or item count (bottom) was read. */
    @SerialName("header_seen") val headerSeen: Boolean = false,
    @SerialName("footer_seen") val footerSeen: Boolean = false,
    @SerialName("printed_items") val printedItems: Int? = null,
    @SerialName("lines_read") val linesRead: Int? = null,
    /** null (complete), "add_rest" (the bottom wasn't photographed) or "retake" (all there, misread). */
    val suggest: String? = null,
)

@Serializable
data class DuplicateOf(
    @SerialName("receipt_id") val receiptId: Long,
    @SerialName("first_uploaded_at") val firstUploadedAt: String? = null,
    /** This copy was read better and replaced the saved one. */
    val replaced: Boolean = false,
)

// --- personal alerts ---------------------------------------------------------------

/** A product this user buys that is cheaper at one store than at their others, or on a big promotion. */
@Serializable
data class Alert(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    @SerialName("item_code") val itemCode: String,
    val gtin: String? = null,
    val name: String? = null,
    @SerialName("regular_price") val regularPrice: Double,
    @SerialName("effective_price") val effectivePrice: Double,
    @SerialName("is_weighted") val isWeighted: Boolean = false,
    @SerialName("unit_price") val unitPrice: UnitPrice? = null,
    val offer: Offer? = null,
    @SerialName("members_offer") val membersOffer: Offer? = null,
    val history: History? = null,
    val nearby: Nearby? = null,
    @SerialName("is_notable_deal") val isNotableDeal: Boolean = false,
    /** GTIN-14, or chain:item_code for produce codes. */
    val product: String? = null,
    /** The name as on the user's receipt's chain, when matched to another chain by name. */
    @SerialName("your_name") val yourName: String? = null,
    @SerialName("times_bought") val timesBought: Int = 0,
    @SerialName("last_bought") val lastBought: String? = null,
    val watched: Boolean = false,
    /** exact | approximate (produce matched by name) */
    val match: String = "exact",
    /** deal | stock_up */
    val reasons: List<String> = emptyList(),
    /** Per unit (or kg), against the cheapest other store or the usual price. */
    val saving: Double = 0.0,
) {
    fun asStorePrice() = StorePrice(
        chain, storeId, store, itemCode, gtin, name, regularPrice, effectivePrice, isWeighted, unitPrice,
        offer, membersOffer, history, nearby, null, isNotableDeal,
    )
}

@Serializable
data class StoreAlerts(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val alerts: List<Alert> = emptyList(),
)

@Serializable
data class AlertsResult(
    /** False: no receipts or marked products yet, so these are deals on staples. */
    val personal: Boolean,
    val products: Int = 0,
    val stores: List<StoreAlerts> = emptyList(),
    /** Long-lasting products on a big promotion: buy several now. */
    @SerialName("stock_up") val stockUp: List<StockUp> = emptyList(),
    /** Size of the whole stock-up list (home only). */
    @SerialName("stock_up_total") val stockUpTotal: Int = 0,
    @SerialName("stale_stores") val staleStores: List<StaleStore> = emptyList(),
)

/** One of the user's stores whose prices stopped arriving [since] then: it's in no comparison. */
@Serializable
data class StaleStore(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val since: String? = null,
)

@Serializable
data class StockUp(
    val product: String? = null,
    val name: String? = null,
    val gtin: String? = null,
    @SerialName("item_code") val itemCode: String,
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val price: Double,
    val regular: Double,
    val offer: Offer? = null,
    @SerialName("off_pct") val offPct: Double,
    val ends: String? = null,
    @SerialName("buy_qty") val buyQty: Double = 1.0,
    /** One of the user's own products (from receipts or marked). */
    val yours: Boolean = false,
    val category: String? = null,
    /** Identical rows of one store folded in (sizes of the same diapers). */
    val variants: Int = 1,
)

@Serializable
data class StockUpPage(
    val total: Int,
    val categories: List<CategoryCount> = emptyList(),
    val items: List<StockUp> = emptyList(),
    @SerialName("stale_stores") val staleStores: List<StaleStore> = emptyList(),
)

/** What a month's receipts cost, and what the same items cost elsewhere (today's prices). */
@Serializable
data class MonthSummary(
    val month: String,
    val receipts: Int,
    val spent: Double,
    @SerialName("best_single_store") val bestSingleStore: SingleStoreSaving? = null,
    @SerialName("split_saving") val splitSaving: Double = 0.0,
    @SerialName("top_overpaid") val topOverpaid: List<Overpaid> = emptyList(),
)

@Serializable
data class SingleStoreSaving(val store: String, val saving: Double)

@Serializable
data class Overpaid(
    val name: String,
    val overpaid: Double,
    val times: Int = 1,
    @SerialName("cheaper_at") val cheaperAt: String? = null,
    @SerialName("bought_at") val boughtAt: String? = null,
)

/** A filter chip on a store's lists. */
@Serializable
data class CategoryCount(val id: String, val label: String, val count: Int)

@Serializable
data class HouseholdStatus(
    @SerialName("in_household") val inHousehold: Boolean,
    val members: Int = 1,
    /** The shared store list (when in a household, or the list kept after leaving). */
    val stores: List<String>? = null,
)

@Serializable
data class HouseholdInvite(val code: String, @SerialName("expires_at") val expiresAt: String, val minutes: Int = 15)

// --- shopping list -----------------------------------------------------------------

@Serializable
data class ShoppingItem(
    val id: Long,
    val text: String,
    /** GTIN, when the user tied the item to a product (optional). */
    val product: String? = null,
    @SerialName("product_name") val productName: String? = null,
    val checked: Boolean = false,
    /** How many ("2 חלב" is kept as text "חלב", qty 2). */
    val qty: Int = 1,
    /** Set on an add that found the item already on the list and added to its quantity. */
    val merged: Boolean = false,
)

@Serializable
data class ShoppingList(val items: List<ShoppingItem> = emptyList(), val version: String = "")

@Serializable
data class ListSyncResult(
    val items: List<ShoppingItem> = emptyList(),
    val version: String = "",
    /** Op id of an "add" -> the line it made (or added to). */
    val ids: Map<String, Long> = emptyMap(),
    /** They seem to have just finished shopping, and there's no receipt yet. */
    @SerialName("ask_receipt") val askReceipt: Boolean = false,
)

@Serializable
data class ListVersion(val version: String)

@Serializable
data class ListSuggestion(val text: String, val product: String? = null, val source: String = "list")

@Serializable
data class PlanPrice(
    val store: String? = null,
    val chain: String? = null,
    @SerialName("store_id") val storeId: String? = null,
    val name: String? = null,
    val price: Double,
    val qty: Int = 1,
    val gtin: String? = null,
    /** exact (the product chosen) | bought (what they bought before) | similar (by the words) */
    val match: String = "similar",
    @SerialName("is_weighted") val isWeighted: Boolean = false,
    /** The offer counted in [price]. */
    val offer: String? = null,
    /** Units to take for [price] (more than [qty] when a multi-buy offer is worth it) and what they cost together. */
    val buy: Int? = null,
    val pay: Double? = null,
    /** A multi-buy offer not counted in [price]: it needs more units than it's worth taking. */
    val tip: OfferTip? = null,
    /** Loose vegetables counted by the piece: about how much [qty] of them weigh. [price] is for that. */
    val kg: Double? = null,
    @SerialName("unit_price") val unitPrice: Double? = null,
) {
    val buyMore: Boolean get() = (buy ?: qty) > qty
}

@Serializable
data class OfferTip(@SerialName("unit_price") val unitPrice: Double, val buy: Int, val condition: String? = null)

/** The cheapest way to buy exactly the planned amount. */
@Serializable
data class AsPlanned(val store: String? = null, val price: Double)

/** An item whose counted price needs more units than planned. */
@Serializable
data class BuyMore(val id: Long, val text: String, val qty: Int, val buy: Int, val pay: Double)

@Serializable
data class PlanItem(
    val id: Long,
    val text: String,
    val product: String? = null,
    val guess: String? = null,
    val cheapest: PlanPrice? = null,
    /** Other stores at the cheapest price: then no store is "the cheapest". */
    val tied: List<String> = emptyList(),
    /** Set when [cheapest] needs buying more than planned. */
    @SerialName("as_planned") val asPlanned: AsPlanned? = null,
    val prices: List<PlanPrice> = emptyList(),
)

@Serializable
data class PlanStore(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    @SerialName("items_found") val itemsFound: Int,
    /** Items found at any of the stores: what a store is measured against. */
    @SerialName("of_items") val ofItems: Int = 0,
    val total: Double,
    val missing: List<String> = emptyList(),
    /** What the missing items typically cost at the other stores. */
    @SerialName("missing_cost") val missingCost: Double = 0.0,
    /** total + missingCost: the like-for-like figure stores are ranked by. */
    val estimated: Double = 0.0,
    /** The household's usual store (most of its receipts). */
    val usual: Boolean = false,
    /** An online store (Victory). */
    val online: Boolean = false,
    /** Units beyond the planned amounts, for offers worth it: paid at the till, not in [estimated]. */
    val extra: Double = 0.0,
    val delivery: Double = 0.0,
    /** The bottom line: [estimated] with [delivery]. Stores are ranked by it. */
    @SerialName("final") val sum: Double = estimated,
    /** Has at least half of the items and takes an order this size; otherwise it isn't a place to do this shopping. */
    val enough: Boolean = true,
    /** The smallest order this online shop takes, when the list there comes to less. */
    @SerialName("min_order") val minOrder: Double? = null,
)

@Serializable
data class PlanTrip(
    @SerialName("priced_items") val pricedItems: Int = 0,
    /** Shown only next to an option worth weighing against it. */
    val usual: TripStore? = null,
    /** The usually-cheapest store, when it saves enough to be worth the trip. */
    val cheapest: TripStore? = null,
    /** An online order, when it costs about the same with delivery. */
    val online: TripStore? = null,
    /** Sales on list items at stores the household only passes by. */
    @SerialName("drop_in") val dropIn: List<DropInStore> = emptyList(),
)

@Serializable
data class TripStore(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val total: Double,
    @SerialName("items_found") val itemsFound: Int,
    @SerialName("of_items") val ofItems: Int,
    val missing: List<String> = emptyList(),
    /** Like for like: missing items counted at their price elsewhere. */
    val estimated: Double,
    /** What the units beyond the planned amounts add at the till; not in [estimated]. */
    val extra: Double = 0.0,
    @SerialName("buy_more") val buyMore: List<BuyMore> = emptyList(),
    val delivery: Double? = null,
    @SerialName("with_delivery") val withDelivery: Double? = null,
)

@Serializable
data class DropInStore(
    val chain: String,
    @SerialName("store_id") val storeId: String,
    val store: String? = null,
    val items: List<DropInItem> = emptyList(),
)

@Serializable
data class DropInItem(val id: Long, val text: String, val name: String? = null, val price: Double, val instead: Double,
    val offer: String? = null, val saving: Double, val qty: Int = 1, val buy: Int? = null, val pay: Double? = null)

@Serializable
data class ShoppingPlan(
    val items: List<PlanItem> = emptyList(),
    val stores: List<PlanStore> = emptyList(),
    val best: PlanStore? = null,
    val trip: PlanTrip? = null,
    val unmatched: List<String> = emptyList(),
    /** Stores left out: their prices stopped arriving. */
    @SerialName("stale_stores") val staleStores: List<StaleStore> = emptyList(),
)

@Serializable
data class ListCandidate(
    val gtin: String,
    val name: String? = null,
    val bought: Int = 0,
    val chains: Int = 0,
    @SerialName("from_price") val fromPrice: Double? = null,
)
