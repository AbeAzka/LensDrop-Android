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
import kotlin.coroutines.resume

class BillingManager(
    context: Context,
    private val scope: CoroutineScope
) : PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("lensdrop_billing_prefs", Context.MODE_PRIVATE)

    private val _isPro = MutableStateFlow(readInitialProState())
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

    private fun readInitialProState(): Boolean {
        val devOverride = BuildConfig.DEBUG && prefs.getBoolean("dev_override_pro", false)
        return devOverride || prefs.getBoolean("cached_is_pro", false)
    }

    /**
     * Panggil di MainActivity.onCreate() dan MainActivity.onResume()
     * agar otomatis memulihkan status Pro saat aplikasi di-install ulang.
     */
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

    /**
     * Panggil saat user menekan tombol "Pulihkan Pembelian / Restore Purchases".
     */
    fun restorePurchases(onComplete: (Boolean) -> Unit) {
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
        if (!billingClient.isReady) return _isPro.value

        val (subsOk, subsList) = queryPurchasesByType(BillingClient.ProductType.SUBS)
        val (inappOk, inappList) = queryPurchasesByType(BillingClient.ProductType.INAPP)

        // Jika kedua query gagal (misalnya perangkat offline), pertahankan status cache lokal
        if (!subsOk && !inappOk) {
            return _isPro.value
        }

        val validSubs = subsList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.SUBSCRIPTION_ID_PRO)
        }
        val validLifetime = inappList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.INAPP_ID_LIFETIME)
        }

        val hasPending = (subsList + inappList).any {
            it.purchaseState == Purchase.PurchaseState.PENDING
        }
        _isPurchasePending.value = hasPending

        val devOverride = BuildConfig.DEBUG && prefs.getBoolean("dev_override_pro", false)
        val active = validSubs || validLifetime || devOverride
        updateProStatus(active)

        (subsList + inappList)
            .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isAcknowledged }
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
        val details = _proProductDetails.value ?: return false
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .setOfferToken(offerToken)
            .build()

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()

        return billingClient.launchBillingFlow(activity, flowParams).responseCode ==
                BillingClient.BillingResponseCode.OK
    }

    fun launchLifetimeFlow(activity: Activity): Boolean {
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
            .build()

        return billingClient.launchBillingFlow(activity, flowParams).responseCode ==
                BillingClient.BillingResponseCode.OK
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (purchase in purchases) {
                when (purchase.purchaseState) {
                    Purchase.PurchaseState.PURCHASED -> {
                        _isPurchasePending.value = false
                        if (!purchase.isAcknowledged) {
                            acknowledgePurchase(purchase)
                        }
                        updateProStatus(true)
                    }
                    Purchase.PurchaseState.PENDING -> {
                        _isPurchasePending.value = true
                    }
                }
            }
        } else if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            // Jika Play Store mendeteksi item sudah dimiliki user, langsung sinkronkan ulang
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

    private fun updateProStatus(isProActive: Boolean) {
        _isPro.value = isProActive
        prefs.edit().putBoolean("cached_is_pro", isProActive).apply()
    }

    fun grantDeveloperProAccess() {
        if (!BuildConfig.DEBUG) return
        prefs.edit().putBoolean("dev_override_pro", true).apply()
        updateProStatus(true)
    }

    fun clearDeveloperProAccess() {
        prefs.edit().remove("dev_override_pro").apply()
        scope.launch(Dispatchers.IO) {
            refreshActivePurchases()
        }
    }

    fun endConnection() {
        isConnecting = false
        billingClient.endConnection()
    }
}