package com.indodevstudio.lensdrop.billing

object ProFeatureConfig {
    const val FREE_MAX_BATCH_FILES = 15

    // Subscription & Product IDs di Google Play Console
    const val SUBSCRIPTION_ID_PRO = "lensdrop_pro_sub"
    const val BASE_PLAN_MONTHLY = "pro-monthly"
    const val BASE_PLAN_YEARLY = "pro-yearly"
    const val BASE_PLAN_SEMIANNUAL = "pro-semiannual"
    const val INAPP_ID_LIFETIME = "lensdrop_pro_lifetime"
    const val PURCHASE_OPTION_LIFETIME = "buy-lifetime"

    const val FREE_MAX_BATCH_EDIT_FILES = 10

    val RAW_EXTENSIONS = setOf("cr2", "cr3", "arw", "nef", "dng", "orf", "raf", "rw2")

    fun isRawFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in RAW_EXTENSIONS
    }
}