package com.indodevstudio.lensdrop.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.indodevstudio.lensdrop.R
import com.indodevstudio.lensdrop.billing.BillingManager
import com.indodevstudio.lensdrop.billing.ProFeatureConfig

class ProUpgradeBottomSheet(
    private val billingManager: BillingManager,
    private val triggerFeatureReason: String? = null,
    private val isUserLoggedIn: Boolean = true,
    private val onRequireLogin: (() -> Unit)? = null
) : BottomSheetDialogFragment() {

    override fun onStart() {
        super.onStart()
        val bottomSheetDialog = dialog as? BottomSheetDialog
        bottomSheetDialog?.behavior?.apply {
            isDraggable = true
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density

        // Wrapper utama dengan sudut atas membulat & drag handle di atas ScrollView
        val outerWrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(
                    24 * d, 24 * d, // top-left
                    24 * d, 24 * d, // top-right
                    0f, 0f,         // bottom-right
                    0f, 0f          // bottom-left
                )
            }
        }

        // Area Drag Handle (Tetap di atas agar mudah di-drag ke bawah)
        val dragHandleContainer = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (28 * d).toInt()
            )
            setPadding(0, (10 * d).toInt(), 0, (6 * d).toInt())
        }

        val dragPill = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                (42 * d).toInt(),
                (4 * d).toInt(),
                Gravity.CENTER
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#475569"))
                cornerRadius = 999f
            }
        }
        dragHandleContainer.addView(dragPill)
        outerWrapper.addView(dragHandleContainer)

        val scroll = ScrollView(ctx).apply {
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (28 * d).toInt())
        }

        // Header Badge
        val txtTitle = TextView(ctx).apply {
            text = getString(R.string.pro_paywall_title)
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        root.addView(txtTitle)

        if (!triggerFeatureReason.isNullOrBlank()) {
            val txtReason = TextView(ctx).apply {
                text = triggerFeatureReason
                textSize = 13f
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
            }
            root.addView(txtReason)
        }

        val txtSubtitle = TextView(ctx).apply {
            text = getString(R.string.pro_paywall_subtitle)
            textSize = 13.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, (4 * d).toInt(), 0, (16 * d).toInt())
        }
        root.addView(txtSubtitle)

        // 6 Fitur Utama Pro
        val benefits = listOf(
            R.string.pro_feat_batch_title to R.string.pro_feat_batch_desc,
            R.string.pro_feat_raw_title to R.string.pro_feat_raw_desc,
            R.string.pro_feat_sort_title to R.string.pro_feat_sort_desc,
            R.string.pro_feat_editor_title to R.string.pro_feat_editor_desc,
            R.string.pro_feat_drive_title to R.string.pro_feat_drive_desc,
            R.string.pro_feat_camera_title to R.string.pro_feat_camera_desc
        )

        benefits.forEach { (titleRes, descRes) ->
            val card = MaterialCardView(ctx).apply {
                setCardBackgroundColor(Color.parseColor("#1E293B"))
                radius = 12 * d
                strokeWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * d).toInt() }
            }
            val inner = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            }
            inner.addView(TextView(ctx).apply {
                text = "✓  ${getString(titleRes)}"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#00D2FF"))
            })
            inner.addView(TextView(ctx).apply {
                text = getString(descRes)
                textSize = 12.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, (3 * d).toInt(), 0, 0)
            })
            card.addView(inner)
            root.addView(card)
        }

        // Ambil harga dari Google Play (fallback ke harga default jika offline/belum terhubung)
        val offers = billingManager.proProductDetails.value?.subscriptionOfferDetails.orEmpty()
        val yearlyOffer = offers.firstOrNull { it.basePlanId == ProFeatureConfig.BASE_PLAN_YEARLY }
        val semiOffer = offers.firstOrNull { it.basePlanId == ProFeatureConfig.BASE_PLAN_SEMIANNUAL }
        val monthlyOffer = offers.firstOrNull { it.basePlanId == ProFeatureConfig.BASE_PLAN_MONTHLY }

        val yearlyPrice = yearlyOffer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice ?: "Rp 199.000/thn"
        val semiPrice = semiOffer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice ?: "Rp 119.000/6 bln"
        val monthlyPrice = monthlyOffer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice ?: "Rp 29.000/bln"

        // Ambil harga Lifetime (One-Time Product: buy-lifetime)
        val lifetimeDetails = billingManager.lifetimeProductDetails.value
        val lifetimeOffer = lifetimeDetails?.oneTimePurchaseOfferDetailsList
            ?.firstOrNull { it.purchaseOptionId == ProFeatureConfig.PURCHASE_OPTION_LIFETIME }
            ?: lifetimeDetails?.oneTimePurchaseOfferDetailsList?.firstOrNull()
        val lifetimePrice = lifetimeOffer?.formattedPrice ?: "Rp 499.000"

        // Tombol Paket Tahunan (Highlight Utama)
        val btnYearly = MaterialButton(ctx).apply {
            text = getString(R.string.pro_plan_yearly_btn, yearlyPrice)
            setBackgroundColor(Color.parseColor("#3B82F6"))
            setTextColor(Color.WHITE)
            cornerRadius = (12 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (54 * d).toInt()
            ).apply {
                topMargin = (8 * d).toInt()
                bottomMargin = (8 * d).toInt()
            }
            setOnClickListener {

                if (!isUserLoggedIn) {
                    Toast.makeText(
                        ctx,
                        getString(R.string.toast_login_before_pro),
                        Toast.LENGTH_SHORT
                    ).show()
                    dismiss()
                    onRequireLogin?.invoke()
                    return@setOnClickListener
                }

                val token = yearlyOffer?.offerToken
                if (token != null) {
                    billingManager.launchSubscriptionFlow(requireActivity(), token)
                    dismiss()
                } else {
                    Toast.makeText(ctx, getString(R.string.toast_billing_not_ready), Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnYearly)

        // Tombol Paket 6 Bulan (Studio Pass)
        val btnSemi = MaterialButton(ctx).apply {
            text = getString(R.string.pro_plan_semiannual_btn, semiPrice)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.WHITE)
            cornerRadius = (12 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener {
                if (!isUserLoggedIn) {
                    Toast.makeText(
                        ctx,
                        getString(R.string.toast_login_before_pro),
                        Toast.LENGTH_SHORT
                    ).show()
                    dismiss()
                    onRequireLogin?.invoke()
                    return@setOnClickListener
                }
                val token = semiOffer?.offerToken
                if (token != null) {
                    billingManager.launchSubscriptionFlow(requireActivity(), token)
                    dismiss()
                } else {
                    Toast.makeText(ctx, getString(R.string.toast_billing_not_ready), Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnSemi)

        // Tombol Paket Bulanan
        val btnMonthly = MaterialButton(ctx).apply {
            text = getString(R.string.pro_plan_monthly_btn, monthlyPrice)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.parseColor("#CBD5E1"))
            cornerRadius = (12 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener {
                if (!isUserLoggedIn) {
                    Toast.makeText(
                        ctx,
                        getString(R.string.toast_login_before_pro),
                        Toast.LENGTH_SHORT
                    ).show()
                    dismiss()
                    onRequireLogin?.invoke()
                    return@setOnClickListener
                }
                val token = monthlyOffer?.offerToken
                if (token != null) {
                    billingManager.launchSubscriptionFlow(requireActivity(), token)
                    dismiss()
                } else {
                    Toast.makeText(ctx, getString(R.string.toast_billing_not_ready), Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnMonthly)

        // Tombol Paket Lifetime (Sekali Bayar)
        val btnLifetime = MaterialButton(ctx).apply {
            text = getString(R.string.pro_plan_lifetime_btn, lifetimePrice)
            setBackgroundColor(Color.parseColor("#0F766E"))
            setTextColor(Color.WHITE)
            cornerRadius = (12 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * d).toInt()
            )
            setOnClickListener {
                if (!isUserLoggedIn) {
                    Toast.makeText(
                        ctx,
                        getString(R.string.toast_login_before_pro),
                        Toast.LENGTH_SHORT
                    ).show()
                    dismiss()
                    onRequireLogin?.invoke()
                    return@setOnClickListener
                }
                if (billingManager.launchLifetimeFlow(requireActivity())) {
                    dismiss()
                } else {
                    Toast.makeText(ctx, getString(R.string.toast_billing_not_ready), Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnLifetime)

        scroll.addView(root)
        outerWrapper.addView(scroll)
        return outerWrapper
    }
}