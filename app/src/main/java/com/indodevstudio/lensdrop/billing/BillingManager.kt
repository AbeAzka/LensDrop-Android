package com.indodevstudio.lensdrop.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.*
import com.indodevstudio.lensdrop.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlin.coroutines.resume

class BillingManager(
    context: Context,
    private val scope: CoroutineScope
) : PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("lensdrop_billing_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var currentAccountId: String? = null

    // Default wajib FALSE sebelum akun terikat (user belum login = bukan Pro)
    private val _isPro = MutableStateFlow(false)
    val isPro: StateFlow<Boolean> = _isPro.asStateFlow()

    private val _isPurchasePending = MutableStateFlow(false)
    val isPurchasePending: StateFlow<Boolean> = _isPurchasePending.asStateFlow()

    private val _proProductDetails = MutableStateFlow<ProductDetails?>(null)
    val proProductDetails: StateFlow<ProductDetails?> = _proProductDetails.asStateFlow()

    private val _lifetimeProductDetails = MutableStateFlow<ProductDetails?>(null)
    val lifetimeProductDetails: StateFlow<ProductDetails?> = _lifetimeProductDetails.asStateFlow()

    @Volatile
    private var isConnecting = false

    private val billingClient: BillingClient = BillingClient.newBuilder(appContext)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build()
        )
        .enableAutoServiceReconnection()
        .build()

    /**
     * Sinkronkan BillingManager dengan akun yang sedang login di aplikasi.
     * - Jika accountId == null (belum login / baru logout), status Pro dipaksa menjadi FALSE.
     * - Jika berganti ke akun lain, cache Pro dibaca khusus untuk akun tersebut lalu diverifikasi ulang ke Play Store.
     */
    fun setBoundAccount(accountId: String?) {
        val normalizedId = accountId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        currentAccountId = normalizedId

        if (normalizedId == null) {
            _isPurchasePending.value = false
            _isPro.value = false
            return
        }

        // Muat status awal khusus untuk akun ini (false jika akun baru)
        _isPro.value = readAccountProState(normalizedId)

        if (billingClient.isReady) {
            scope.launch(Dispatchers.IO) {
                refreshActivePurchases()
            }
        } else {
            startConnection()
        }
    }

    private fun readAccountProState(accountId: String): Boolean {
        val devOverride = BuildConfig.DEBUG && prefs.getBoolean("dev_override_pro_$accountId", false)
        return devOverride || prefs.getBoolean("cached_is_pro_$accountId", false)
    }

    private fun hashAccountId(accountId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(accountId.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(48)
    }

    fun startConnection(onConnected: (() -> Unit)? = null) {
        if (billingClient.isReady) {
            queryProductsAndPurchases()
            onConnected?.invoke()
            return
        }

        if (isConnecting) return
        isConnecting = true

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                isConnecting = false
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryProductsAndPurchases()
                    onConnected?.invoke()
                }
            }

            override fun onBillingServiceDisconnected() {
                isConnecting = false
            }
        })
    }

    fun queryProductsAndPurchases() {
        scope.launch(Dispatchers.IO) {
            querySubscriptionDetails()
            queryLifetimeDetails()
            refreshActivePurchases()
        }
    }

    fun restorePurchases(onComplete: (Boolean) -> Unit) {
        val accountId = currentAccountId
        if (accountId.isNullOrEmpty()) {
            _isPro.value = false
            onComplete(false)
            return
        }

        if (!billingClient.isReady) {
            startConnection {
                scope.launch(Dispatchers.IO) {
                    val active = refreshActivePurchases()
                    withContext(Dispatchers.Main) { onComplete(active) }
                }
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            val active = refreshActivePurchases()
            withContext(Dispatchers.Main) { onComplete(active) }
        }
    }

    private suspend fun querySubscriptionDetails() {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(ProFeatureConfig.SUBSCRIPTION_ID_PRO)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                )
            ).build()

        val details = suspendCancellableCoroutine<ProductDetails?> { continuation ->
            billingClient.queryProductDetailsAsync(params) { billingResult, productDetailsResult ->
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    continuation.resume(productDetailsResult.productDetailsList.firstOrNull())
                } else {
                    continuation.resume(null)
                }
            }
        }
        _proProductDetails.value = details
    }

    private suspend fun queryLifetimeDetails() {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(ProFeatureConfig.INAPP_ID_LIFETIME)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                )
            ).build()

        val details = suspendCancellableCoroutine<ProductDetails?> { continuation ->
            billingClient.queryProductDetailsAsync(params) { billingResult, productDetailsResult ->
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    continuation.resume(productDetailsResult.productDetailsList.firstOrNull())
                } else {
                    continuation.resume(null)
                }
            }
        }
        _lifetimeProductDetails.value = details
    }

    suspend fun refreshActivePurchases(): Boolean {
        val accountId = currentAccountId
        // Jika user belum login, jangan pernah aktifkan Pro
        if (accountId.isNullOrEmpty()) {
            _isPurchasePending.value = false
            _isPro.value = false
            return false
        }

        if (!billingClient.isReady) return readAccountProState(accountId)

        val (subsOk, subsList) = queryPurchasesByType(BillingClient.ProductType.SUBS)
        val (inappOk, inappList) = queryPurchasesByType(BillingClient.ProductType.INAPP)

        if (!subsOk && !inappOk) {
            return readAccountProState(accountId)
        }

        val expectedHash = hashAccountId(accountId)

        // Cek apakah pembelian memiliki obfuscatedAccountId yang cocok dengan akun yang sedang login
        fun isOwnedByCurrentAccount(purchase: Purchase): Boolean {
            val purchaseAccountHash = purchase.accountIdentifiers?.obfuscatedAccountId
            return if (!purchaseAccountHash.isNullOrEmpty()) {
                purchaseAccountHash == expectedHash
            } else {
                // Fallback untuk transaksi lama sebelum obfuscatedAccountId diterapkan:
                // Hanya izinkan jika belum diklaim akun lain di perangkat ini
                val ownerKey = "owner_${purchase.purchaseToken}"
                val existingOwner = prefs.getString(ownerKey, null)
                if (existingOwner == null) {
                    prefs.edit().putString(ownerKey, accountId).apply()
                    true
                } else {
                    existingOwner == accountId
                }
            }
        }

        val validSubs = subsList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.SUBSCRIPTION_ID_PRO) &&
                    isOwnedByCurrentAccount(it)
        }
        val validLifetime = inappList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.INAPP_ID_LIFETIME) &&
                    isOwnedByCurrentAccount(it)
        }

        val hasPending = (subsList + inappList).any {
            it.purchaseState == Purchase.PurchaseState.PENDING &&
                    isOwnedByCurrentAccount(it)
        }
        _isPurchasePending.value = hasPending

        val devOverride = BuildConfig.DEBUG && prefs.getBoolean("dev_override_pro_$accountId", false)
        val active = validSubs || validLifetime || devOverride
        updateProStatus(accountId, active)

        (subsList + inappList)
            .filter {
                it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                        !it.isAcknowledged &&
                        isOwnedByCurrentAccount(it)
            }
            .forEach { purchase ->
                acknowledgePurchase(purchase)
            }

        return active
    }

    private suspend fun queryPurchasesByType(productType: String): Pair<Boolean, List<Purchase>> =
        suspendCancellableCoroutine { cont ->
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(productType)
                .build()
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    cont.resume(true to purchases)
                } else {
                    cont.resume(false to emptyList())
                }
            }
        }

    fun launchSubscriptionFlow(activity: Activity, offerToken: String): Boolean {
        val accountId = currentAccountId ?: return false
        val details = _proProductDetails.value ?: return false

        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .setOfferToken(offerToken)
            .build()

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .setObfuscatedAccountId(hashAccountId(accountId))
            .build()

        return billingClient.launchBillingFlow(activity, flowParams).responseCode ==
                BillingClient.BillingResponseCode.OK
    }

    fun launchLifetimeFlow(activity: Activity): Boolean {
        val accountId = currentAccountId ?: return false
        val details = _lifetimeProductDetails.value ?: return false

        val offerToken = details.oneTimePurchaseOfferDetailsList
            ?.firstOrNull { it.purchaseOptionId == ProFeatureConfig.PURCHASE_OPTION_LIFETIME }
            ?.offerToken
            ?: details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken

        val productParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)

        if (!offerToken.isNullOrEmpty()) {
            productParamsBuilder.setOfferToken(offerToken)
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParamsBuilder.build()))
            .setObfuscatedAccountId(hashAccountId(accountId))
            .build()

        return billingClient.launchBillingFlow(activity, flowParams).responseCode ==
                BillingClient.BillingResponseCode.OK
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        val accountId = currentAccountId
        if (accountId.isNullOrEmpty()) {
            _isPro.value = false
            return
        }

        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (purchase in purchases) {
                when (purchase.purchaseState) {
                    Purchase.PurchaseState.PURCHASED -> {
                        _isPurchasePending.value = false
                        prefs.edit().putString("owner_${purchase.purchaseToken}", accountId).apply()
                        if (!purchase.isAcknowledged) {
                            acknowledgePurchase(purchase)
                        }
                        updateProStatus(accountId, true)
                    }
                    Purchase.PurchaseState.PENDING -> {
                        _isPurchasePending.value = true
                    }
                }
            }
        } else if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            scope.launch(Dispatchers.IO) {
                refreshActivePurchases()
            }
        }
    }

    private fun acknowledgePurchase(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(params) { _ -> }
    }

    private fun updateProStatus(accountId: String, isProActive: Boolean) {
        prefs.edit().putBoolean("cached_is_pro_$accountId", isProActive).apply()
        if (currentAccountId == accountId) {
            _isPro.value = isProActive
        }
    }

    fun grantDeveloperProAccess() {
        val accountId = currentAccountId ?: return
        if (!BuildConfig.DEBUG) return
        prefs.edit().putBoolean("dev_override_pro_$accountId", true).apply()
        updateProStatus(accountId, true)
    }

    fun clearDeveloperProAccess() {
        val accountId = currentAccountId ?: return
        prefs.edit().remove("dev_override_pro_$accountId").apply()
        scope.launch(Dispatchers.IO) {
            refreshActivePurchases()
        }
    }

    fun endConnection() {
        isConnecting = false
        billingClient.endConnection()
    }
}