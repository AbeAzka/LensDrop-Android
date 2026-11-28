package com.indodevstudio.lensdrop.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.indodevstudio.lensdrop.R
import com.indodevstudio.lensdrop.billing.BillingManager
import com.indodevstudio.lensdrop.databinding.SheetSettingsBinding
import com.indodevstudio.lensdrop.utils.ThemeManager
import java.io.File

class SettingsBottomSheet(
    private val billingManager: BillingManager,
    private val onConnectWifiClicked: () -> Unit,
    private val onCacheCleared: () -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: SheetSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Sisipkan kartu Pro tepat di bawah drag handle (atau di paling atas jika tanpa drag handle)
        val rootGroup = binding.root as? ViewGroup
        val targetLinear = if (rootGroup is android.widget.LinearLayout) {
            rootGroup
        } else {
            rootGroup?.getChildAt(0) as? ViewGroup ?: rootGroup
        }

        targetLinear?.let { container ->
            val firstChild = container.getChildAt(0)
            val hasDragHandle = firstChild is com.google.android.material.bottomsheet.BottomSheetDragHandleView ||
                    (firstChild != null && firstChild !is ViewGroup && firstChild.layoutParams?.height in 1..(40 * resources.displayMetrics.density).toInt())

            val insertIndex = if (hasDragHandle) 1 else 0
            container.addView(createProBannerCard(), insertIndex)
        }

        // Tandai tombol tema yang sedang aktif
        val currentMode = ThemeManager.getSavedTheme(requireContext())
        val checkedButtonId = when (currentMode) {
            "light" -> R.id.btnThemeLight
            "dark" -> R.id.btnThemeDark
            else -> R.id.btnThemeSystem
        }
        binding.toggleThemeGroup.check(checkedButtonId)

        // Listener pergantian tema
        binding.toggleThemeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selectedMode = when (checkedId) {
                R.id.btnThemeLight -> "light"
                R.id.btnThemeDark -> "dark"
                else -> "system"
            }
            if (selectedMode != ThemeManager.getSavedTheme(requireContext())) {
                ThemeManager.applyTheme(requireContext(), selectedMode)
                dismiss()
            }
        }

        // Hubungkan Kamera Wi-Fi (PTP/IP)
        binding.btnConnectWifiCamera.setOnClickListener {
            dismiss()
            onConnectWifiClicked()
        }

        // Bersihkan Cache Staging Sementara
        binding.btnClearCache.setOnClickListener {
            val stagingDir = File(requireContext().cacheDir, "LensDrop_Staging")
            val deletedCount = stagingDir.listFiles()?.size ?: 0
            stagingDir.deleteRecursively()

            Toast.makeText(
                requireContext(),
                getString(R.string.toast_cache_cleared, deletedCount),
                Toast.LENGTH_SHORT
            ).show()
            onCacheCleared()
        }

        // Bahasa Aplikasi (Default English)
        val activeLang = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        if (activeLang.startsWith("in") || activeLang.startsWith("id")) {
            binding.toggleLanguageGroup.check(R.id.btnLangIndonesian)
        } else {
            binding.toggleLanguageGroup.check(R.id.btnLangEnglish)
        }

        binding.toggleLanguageGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetTag = if (checkedId == R.id.btnLangIndonesian) "in" else "en"
            val currentTag = AppCompatDelegate.getApplicationLocales().toLanguageTags()

            if (!currentTag.startsWith(targetTag)) {
                dismiss()
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(targetTag))
            }
        }
    }

    private fun createProBannerCard(): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val isPro = billingManager.isPro.value

        val card = com.google.android.material.card.MaterialCardView(ctx).apply {
            setCardBackgroundColor(
                android.graphics.Color.parseColor(if (isPro) "#064E3B" else "#1E293B")
            )
            strokeColor = android.graphics.Color.parseColor(if (isPro) "#10B981" else "#00D2FF")
            strokeWidth = (1.5f * d).toInt()
            radius = 14 * d
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * d).toInt()
            }
        }

        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
        }

        val txtTitle = android.widget.TextView(ctx).apply {
            text = if (isPro) {
                getString(R.string.pro_badge_active_title) // "LensDrop Pro Active ✓"
            } else {
                getString(R.string.pro_badge_upgrade_title) // "Upgrade to LensDrop Pro"
            }
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
        }

        val txtDesc = android.widget.TextView(ctx).apply {
            text = if (isPro) {
                getString(R.string.pro_badge_active_desc) // "All Pro features & unlimited transfers unlocked"
            } else {
                getString(R.string.pro_badge_upgrade_desc) // "Unlock unlimited batch export, RAW support, EXIF sorting & more"
            }
            textSize = 12.5f
            setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
            setPadding(0, (4 * d).toInt(), 0, if (isPro) 0 else (10 * d).toInt())
        }

        container.addView(txtTitle)
        container.addView(txtDesc)

        if (!isPro) {
            val btnUpgrade = com.google.android.material.button.MaterialButton(ctx).apply {
                text = getString(R.string.btn_view_pro_plans) // "View Pro Plans"
                setBackgroundColor(android.graphics.Color.parseColor("#3B82F6"))
                setTextColor(android.graphics.Color.WHITE)
                cornerRadius = (10 * d).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    dismiss()
                    ProUpgradeBottomSheet(billingManager)
                        .show(parentFragmentManager, "ProUpgradeBottomSheet")
                }
            }
            container.addView(btnUpgrade)
        }

        card.addView(container)
        return card
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}