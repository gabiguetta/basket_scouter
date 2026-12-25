package com.salesfinder.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import com.salesfinder.app.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(message: String) : IOException(message)

/** 502-504 come from Tailscale's relay when the server behind it isn't answering (e.g. the PC just woke up). */
private val UNAVAILABLE = 502..504

private fun serverError(code: Int) =
    ApiException(if (code in UNAVAILABLE) "השרת לא זמין כרגע. נסו שוב בעוד רגע." else "שגיאת שרת $code")

/** Asks again before giving up when the server is briefly unavailable. Only for reading: sending twice could act twice. */
internal class RetryUnavailable(private val waitsMs: List<Long> = listOf(700, 2000)) : okhttp3.Interceptor {
    override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
        var resp = chain.proceed(chain.request())
        if (chain.request().method != "GET") return resp
        for (wait in waitsMs) {
            if (resp.code !in UNAVAILABLE || chain.call().isCanceled()) break
            resp.close()
            Thread.sleep(wait)
            resp = chain.proceed(chain.request())
        }
        return resp
    }
}

/** Client for the sales_finder HTTP API (backend/sales_finder/api.py). */
class Api(serverUrl: String, private val deviceId: String? = null) : ListRemote {
    private val base: HttpUrl = serverUrl.trim().trimEnd('/').toHttpUrlOrNull()
        ?: throw ApiException("כתובת שרת לא תקינה: $serverUrl")

    /** Throws if the server can't be reached or answers with an error. */
    suspend fun health() {
        get(listOf("health"), emptyMap(), JsonObject.serializer())
    }

    suspend fun stores(): List<StoreInfo> =
        get(listOf("stores"), emptyMap(), ListSerializer(StoreInfo.serializer()))

    suspend fun scan(barcode: String, favorites: Set<String>): ScanResult =
        get(listOf("scan", barcode), storesParam(favorites), ScanResult.serializer())

    /** As-you-type price lookup by name; adds nothing anywhere. */
    suspend fun searchPrices(q: String, favorites: Set<String>): List<SearchResult> =
        get(listOf("search"), storesParam(favorites) + ("q" to q), ListSerializer(SearchResult.serializer()))

    /** The product page for produce and other items without a barcode ("עגבניה|1"). */
    suspend fun lookupName(key: String, favorites: Set<String>): ScanResult =
        get(listOf("lookup", "name"), storesParam(favorites) + ("key" to key), ScanResult.serializer())

    suspend fun overview(favorites: Set<String>): Overview =
        get(listOf("overview"), storesParam(favorites) + ("per_store" to "0"), Overview.serializer())

    /** Alerts plus the top of the stock-up list, for the home screen. */
    suspend fun home(favorites: Set<String>): AlertsResult =
        get(listOf("home"), storesParam(favorites), AlertsResult.serializer())

    suspend fun alerts(favorites: Set<String>): AlertsResult =
        get(listOf("alerts"), storesParam(favorites), AlertsResult.serializer())

    /** What a store sells for at least ₪1 less than the user's other stores, best first. */
    suspend fun cheaperHere(chain: String, storeId: String, favorites: Set<String>, offset: Int, limit: Int,
                            category: String? = null, query: String = ""): List<StorePrice> =
        get(listOf("stores", chain, storeId, "cheaper"),
            storesParam(favorites) + mapOf("offset" to "$offset", "limit" to "$limit") + categoryParam(category) +
                (if (query.isBlank()) emptyMap() else mapOf("q" to query.trim().take(100))),
            ListSerializer(StorePrice.serializer()))

    /** Filter chips for a store's "cheaper here" list. */
    suspend fun categories(chain: String, storeId: String, favorites: Set<String>): List<CategoryCount> =
        get(listOf("stores", chain, storeId, "categories"), storesParam(favorites) + ("kind" to "cheaper"),
            ListSerializer(CategoryCount.serializer()))

    /** Everything worth stocking up on at the user's stores: their own products first. */
    suspend fun stockUp(favorites: Set<String>, offset: Int, limit: Int, category: String? = null): StockUpPage =
        get(listOf("stock-up"), storesParam(favorites) + mapOf("offset" to "$offset", "limit" to "$limit") + categoryParam(category),
            StockUpPage.serializer())

    // --- hiding products from the deal lists ----------------------------------------------

    suspend fun hidden(): List<HiddenRule> = get(listOf("hidden"), emptyMap(), ListSerializer(HiddenRule.serializer()))

    suspend fun hidePreview(words: String, favorites: Set<String>): HidePreview =
        get(listOf("hidden", "preview"), storesParam(favorites) + ("words" to words.take(200)), HidePreview.serializer())

    /** [id]: the product's GTIN, or chain:code for in-store codes. */
    suspend fun hideProduct(id: String, name: String?) = hide("product", id, name)

    suspend fun hideWords(words: String) = hide("words", words, null)

    private suspend fun hide(kind: String, value: String, name: String?) {
        post(listOf("hidden"), buildJsonObject {
            put("kind", kind)
            put("value", value)
            name?.let { put("name", it.take(200)) }
        }.toString(), HiddenRule.serializer())
    }

    suspend fun restoreHidden(kind: String, value: String) =
        send("DELETE", listOf("hidden"), mapOf("kind" to kind, "value" to value))

    suspend fun restoreAllHidden() = send("DELETE", listOf("hidden"))

    private fun categoryParam(c: String?) = if (c == null) emptyMap() else mapOf("category" to c)

    suspend fun summary(month: String, favorites: Set<String>): MonthSummary =
        get(listOf("summary"), storesParam(favorites) + ("month" to month), MonthSummary.serializer())

    // --- shopping list (shared by the household; see ShoppingStore) ------------------------------------------

    override suspend fun syncList(ops: JsonArray): ListSyncResult =
        post(listOf("list", "sync"), buildJsonObject { put("ops", ops) }.toString(), ListSyncResult.serializer(), http = listClient)

    override suspend fun listVersion(): String = get(listOf("list", "version"), emptyMap(), ListVersion.serializer(), listClient).version

    suspend fun listSuggest(q: String): List<ListSuggestion> =
        get(listOf("list", "suggest"), mapOf("q" to q), ListSerializer(ListSuggestion.serializer()))

    /** Where to buy the unchecked items: each store's total, the best store, a two-store split. */
    suspend fun listPlan(favorites: Set<String>): ShoppingPlan =
        get(listOf("list", "plan"), storesParam(favorites) + ("pieces" to "true"), ShoppingPlan.serializer())

    suspend fun listCandidates(id: Long, favorites: Set<String>): List<ListCandidate> =
        get(listOf("list", "$id", "candidates"), storesParam(favorites), ListSerializer(ListCandidate.serializer()))

    // --- household: phones that share receipts, products and stores ---------------------

    suspend fun usualStore(): UsualStore = get(listOf("usual-store"), emptyMap(), UsualStore.serializer())

    /** null: go by the receipts again. */
    suspend fun setUsualStore(key: String?): UsualStore =
        post(listOf("usual-store"), buildJsonObject { put("store", key) }.toString(), UsualStore.serializer(), "PUT")

    suspend fun household(): HouseholdStatus = get(listOf("household"), emptyMap(), HouseholdStatus.serializer())

    suspend fun householdInvite(): HouseholdInvite = post(listOf("household", "invite"), null, HouseholdInvite.serializer())

    suspend fun householdJoin(code: String, stores: Set<String>): HouseholdStatus =
        post(listOf("household", "join"),
            buildJsonObject {
                put("code", code)
                put("stores", buildJsonArray { stores.forEach { add(JsonPrimitive(it)) } })
            }.toString(),
            HouseholdStatus.serializer())

    suspend fun householdLeave(): HouseholdStatus = post(listOf("household", "leave"), null, HouseholdStatus.serializer())

    suspend fun setHouseholdStores(stores: Set<String>): HouseholdStatus =
        post(listOf("household", "stores"), buildJsonArray { stores.sorted().forEach { add(JsonPrimitive(it)) } }.toString(),
            HouseholdStatus.serializer(), method = "PUT")

    private suspend fun <T> post(path: List<String>, jsonBody: String?, deserializer: DeserializationStrategy<T>,
                                 method: String = "POST", http: OkHttpClient = client): T = withContext(Dispatchers.IO) {
        val url = base.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()
        val body = (jsonBody ?: "").toRequestBody(if (jsonBody != null) "application/json".toMediaType() else null)
        http.newCall(request(url).method(method, body).build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            when {
                resp.code == 404 && path.lastOrNull() == "join" -> throw ApiException("הקוד שגוי או שפג תוקפו. בקשו קוד חדש.")
                resp.code == 409 -> throw ApiException("הטלפון כבר משותף עם בית אחר. הפסיקו את השיתוף הקודם קודם.")
                !resp.isSuccessful -> throw serverError(resp.code)
                else -> json.decodeFromString(deserializer, text)
            }
        }
    }

    suspend fun receipts(): List<ReceiptSummary> =
        get(listOf("receipts"), emptyMap(), ListSerializer(ReceiptSummary.serializer()))

    suspend fun receipt(id: Long, favorites: Set<String>): ReceiptResult =
        get(listOf("receipts", "$id"), storesParam(favorites), ReceiptResult.serializer())

    /** Remove a misread line from a saved receipt, or bring it back. */
    suspend fun setLineExcluded(receiptId: Long, lineNo: Int, excluded: Boolean) =
        send("PATCH", listOf("receipts", "$receiptId", "lines", "$lineNo"), mapOf("excluded" to "$excluded"))

    suspend fun deleteReceipt(id: Long) = send("DELETE", listOf("receipts", "$id"))

    suspend fun myProducts(): List<MyProduct> =
        get(listOf("my-products"), emptyMap(), ListSerializer(MyProduct.serializer()))

    suspend fun removeMyProduct(product: String) = send("DELETE", listOf("my-products", product))

    /** Undo [removeMyProduct]. */
    suspend fun restoreMyProduct(product: String, watch: Boolean) =
        send("PUT", listOf("my-products", product), mapOf("watch" to "$watch"))

    /** Tell the server the user dropped a store (it stops collecting it if this device added it). */
    suspend fun removeStore(chain: String, storeId: String) = send("DELETE", listOf("stores", chain, storeId))

    suspend fun searchStores(query: String): List<CatalogStore> =
        get(listOf("stores", "catalog"), mapOf("q" to query), ListSerializer(CatalogStore.serializer()))

    /** Start collecting a branch; its prices download on the server within a minute or two. */
    suspend fun addStore(chain: String, storeId: String): StoreInfo = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegment("stores").addPathSegment(chain).addPathSegment(storeId).build()
        client.newCall(request(url).post(ByteArray(0).toRequestBody()).build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw serverError(resp.code)
            json.decodeFromString(StoreInfo.serializer(), body)
        }
    }

    suspend fun search(query: String): List<SearchHit> =
        get(listOf("products", "search"), mapOf("q" to query), ListSerializer(SearchHit.serializer()))

    private suspend fun send(method: String, path: List<String>, query: Map<String, String> = emptyMap()) =
        withContext(Dispatchers.IO) {
            val url = base.newBuilder().apply {
                path.forEach { addPathSegment(it) }
                query.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build()
            val body = if (method == "DELETE") null else ByteArray(0).toRequestBody()
            client.newCall(request(url).method(method, body).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw serverError(resp.code)
            }
        }

    /** Mark or unmark a product "I buy this"; marked products are covered by alerts. */
    suspend fun setWatched(barcode: String, watched: Boolean) = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegment("watchlist").addPathSegment(barcode).build()
        val req = request(url).apply { if (watched) put(ByteArray(0).toRequestBody()) else delete() }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw serverError(resp.code)
        }
    }

    /** Upload a receipt photo (JPEG). OCR runs on the server and takes a few seconds. */
    /** [photos]: one receipt, top to bottom; a long one may take several overlapping photos. */
    /** A receipt photo (JPEG) or PDF. */
    class ReceiptFile(val bytes: ByteArray, val pdf: Boolean)

    suspend fun uploadReceipt(photos: List<ReceiptFile>, favorites: Set<String>): ReceiptResult = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegment("receipts").apply {
            storesParam(favorites).forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            photos.forEachIndexed { i, f ->
                if (f.pdf) addFormDataPart("image", "receipt-${i + 1}.pdf", f.bytes.toRequestBody("application/pdf".toMediaType()))
                else addFormDataPart("image", "receipt-${i + 1}.jpg", f.bytes.toRequestBody("image/jpeg".toMediaType()))
            }
        }.build()
        uploadClient.newCall(request(url).post(body).build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            when {
                resp.code == 422 -> throw ApiException("לא הצלחנו לקרוא שורות מהקבלה. צלמו שוב: ישר, מואר ובפוקוס.")
                !resp.isSuccessful -> throw serverError(resp.code)
                else -> json.decodeFromString(ReceiptResult.serializer(), text)
            }
        }
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).apply {
        deviceId?.let { header("X-Device-Id", it) }
    }

    private fun storesParam(favorites: Set<String>) =
        if (favorites.isEmpty()) emptyMap() else mapOf("stores" to favorites.sorted().joinToString(","))

    private suspend fun <T> get(
        path: List<String>,
        query: Map<String, String>,
        deserializer: DeserializationStrategy<T>,
        http: OkHttpClient = client,
    ): T = withContext(Dispatchers.IO) {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        http.newCall(request(url).build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw serverError(resp.code)
            json.decodeFromString(deserializer, body)
        }
    }

    companion object {
        /** System DNS first; if the server's name doesn't resolve, its fixed Tailscale address
         *  (TLS still checks the certificate against the name). */
        private val fallbackDns = object : okhttp3.Dns {
            private val host = runCatching { java.net.URI(BuildConfig.SERVER).host }.getOrNull()
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                try {
                    okhttp3.Dns.SYSTEM.lookup(hostname)
                } catch (e: java.net.UnknownHostException) {
                    if (hostname != host || BuildConfig.SERVER_IP.isBlank()) throw e
                    listOf(java.net.InetAddress.getByName(BuildConfig.SERVER_IP))
                }
        }
        private val client = OkHttpClient.Builder()
            .dns(fallbackDns)
            .addInterceptor(RetryUnavailable())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)   // first /overview after new data takes a few seconds
            .build()
        /** The list works without an answer and asks again, so it gives up soon and says it's offline. */
        private val listClient = client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
        private val uploadClient = client.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    }
}
