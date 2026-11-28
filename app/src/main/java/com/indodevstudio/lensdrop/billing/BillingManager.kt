package com.indodevstudio.lensdrop.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class BillingManager(
    context: Context,
    private val scope: CoroutineScope
) : PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("lensdrop_billing_prefs", Context.MODE_PRIVATE)

    private val _isPro = MutableStateFlow(prefs.getBoolean("cached_is_pro", false))
    val isPro: StateFlow<Boolean> = _isPro.asStateFlow()

    private val _proProductDetails = MutableStateFlow<ProductDetails?>(null)
    val proProductDetails: StateFlow<ProductDetails?> = _proProductDetails.asStateFlow()

    private val _lifetimeProductDetails = MutableStateFlow<ProductDetails?>(null)
    val lifetimeProductDetails: StateFlow<ProductDetails?> = _lifetimeProductDetails.asStateFlow()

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

    fun startConnection() {
        if (billingClient.isReady) {
            queryProductsAndPurchases()
            return
        }
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryProductsAndPurchases()
                }
            }

            override fun onBillingServiceDisconnected() {
                // enableAutoServiceReconnection() menangani rekoneksi otomatis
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

    suspend fun refreshActivePurchases() {
        if (!billingClient.isReady) return

        val subsList = suspendCancellableCoroutine<List<Purchase>> { cont ->
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                cont.resume(if (result.responseCode == BillingClient.BillingResponseCode.OK) purchases else emptyList())
            }
        }

        val inappList = suspendCancellableCoroutine<List<Purchase>> { cont ->
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                cont.resume(if (result.responseCode == BillingClient.BillingResponseCode.OK) purchases else emptyList())
            }
        }

        val validSubs = subsList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.SUBSCRIPTION_ID_PRO)
        }
        val validLifetime = inappList.any {
            it.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    it.products.contains(ProFeatureConfig.INAPP_ID_LIFETIME)
        }

        val active = validSubs || validLifetime
        updateProStatus(active)

        (subsList + inappList)
            .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isAcknowledged }
            .forEach { purchase ->
                acknowledgePurchase(purchase)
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
                if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    if (!purchase.isAcknowledged) {
                        acknowledgePurchase(purchase)
                    }
                    updateProStatus(true)
                }
            }
        }
    }

    private fun acknowledgePurchase(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        billingClient.acknowledgePurchase(
            params,
            AcknowledgePurchaseResponseListener { _ -> }
        )
    }

    private fun updateProStatus(isProActive: Boolean) {
        _isPro.value = isProActive
        prefs.edit().putBoolean("cached_is_pro", isProActive).apply()
    }

    fun grantDeveloperProAccess() {
        updateProStatus(true)
    }

    fun endConnection() {
        billingClient.endConnection()
    }
}