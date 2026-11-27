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
import com.indodevstudio.lensdrop.databinding.SheetSettingsBinding
import com.indodevstudio.lensdrop.utils.ThemeManager
import java.io.File

class SettingsBottomSheet(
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

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}