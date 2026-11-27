package com.indodevstudio.lensdrop.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.indodevstudio.lensdrop.R
import com.indodevstudio.lensdrop.databinding.SheetPhotoEditorBinding
import com.indodevstudio.lensdrop.models.CameraMediaItem
import com.indodevstudio.lensdrop.models.PhotoEditSettings
import com.indodevstudio.lensdrop.services.PhotoEditorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

class PhotoEditorBottomSheet(
    private val mediaItem: CameraMediaItem,
    private val sourceFilePath: String,
    private val onSaved: (PhotoEditSettings) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: SheetPhotoEditorBinding? = null
    private val binding get() = _binding!!

    private val editorService = PhotoEditorService()
    private val currentSettings: PhotoEditSettings =
        mediaItem.editSettings?.copy() ?: PhotoEditSettings()

    private var previewJob: Job? = null
    private var isUpdatingUi = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetPhotoEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        // Buka BottomSheet langsung penuh agar kanvas pratinjau & slider terlihat lega
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.txtEditorTitle.text = getString(R.string.editor_title_fmt, mediaItem.fileName)
        syncUiFromSettings()
        refreshPreview()
        setupListeners()
    }

    private fun setupListeners() {
        // Transformasi Rotasi & Flip
        binding.btnRotateLeft.setOnClickListener {
            currentSettings.rotationDegrees = (currentSettings.rotationDegrees - 90 + 360) % 360
            refreshPreview()
        }

        binding.btnRotateRight.setOnClickListener {
            currentSettings.rotationDegrees = (currentSettings.rotationDegrees + 90) % 360
            refreshPreview()
        }

        binding.btnFlipHorizontal.setOnClickListener {
            currentSettings.flipHorizontal = !currentSettings.flipHorizontal
            refreshPreview()
        }

        // Preset Warna Cepat
        binding.chipGroupPresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isUpdatingUi) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener

            when (checkedId) {
                R.id.chipPresetOriginal -> applyPreset("Original", 0f, 1.0f, 1.0f)
                R.id.chipPresetVivid -> applyPreset("Vivid", 0.04f, 1.15f, 1.35f)
                R.id.chipPresetBw -> applyPreset("B&W Classic", 0.02f, 1.25f, 0.0f)
                R.id.chipPresetCinematic -> applyPreset("Cinematic", -0.05f, 1.20f, 0.82f)
                R.id.chipPresetBright -> applyPreset("Bright Pop", 0.14f, 1.08f, 1.15f)
            }
        }

        // Slider Brightness (-0.4 .. +0.4)
        binding.sliderBrightness.addOnChangeListener { _, value, fromUser ->
            binding.txtValBrightness.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.brightness = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        // Slider Contrast (0.6 .. 1.6)
        binding.sliderContrast.addOnChangeListener { _, value, fromUser ->
            binding.txtValContrast.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.contrast = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        // Slider Saturation (0.0 .. 1.8)
        binding.sliderSaturation.addOnChangeListener { _, value, fromUser ->
            binding.txtValSaturation.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.saturation = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        // Slider Kualitas JPEG (70 .. 100)
        binding.sliderQuality.addOnChangeListener { _, value, fromUser ->
            val q = value.roundToInt()
            binding.txtValQuality.text = "$q%"
            if (fromUser) {
                currentSettings.jpegQuality = q
            }
        }

        // Tombol Reset
        binding.btnResetEdit.setOnClickListener {
            currentSettings.rotationDegrees = 0
            currentSettings.flipHorizontal = false
            currentSettings.brightness = 0f
            currentSettings.contrast = 1.0f
            currentSettings.saturation = 1.0f
            currentSettings.jpegQuality = 95
            currentSettings.presetName = "Original"

            syncUiFromSettings()
            refreshPreview()
        }

        // Tombol Simpan Perubahan
        binding.btnApplyEdit.setOnClickListener {
            onSaved(currentSettings.copy())
            dismiss()
        }
    }

    private fun applyPreset(name: String, brightness: Float, contrast: Float, saturation: Float) {
        currentSettings.presetName = name
        currentSettings.brightness = brightness
        currentSettings.contrast = contrast
        currentSettings.saturation = saturation
        syncUiFromSettings()
        refreshPreview()
    }

    private fun syncUiFromSettings() {
        isUpdatingUi = true
        binding.sliderBrightness.value = currentSettings.brightness.coerceIn(-0.4f, 0.4f)
        binding.sliderContrast.value = currentSettings.contrast.coerceIn(0.6f, 1.6f)
        binding.sliderSaturation.value = currentSettings.saturation.coerceIn(0.0f, 1.8f)
        binding.sliderQuality.value = currentSettings.jpegQuality.coerceIn(70, 100).toFloat()

        binding.txtValBrightness.text = "${(currentSettings.brightness * 100).roundToInt()}%"
        binding.txtValContrast.text = "${(currentSettings.contrast * 100).roundToInt()}%"
        binding.txtValSaturation.text = "${(currentSettings.saturation * 100).roundToInt()}%"
        binding.txtValQuality.text = "${currentSettings.jpegQuality}%"

        val presetChipId = when (currentSettings.presetName) {
            "Vivid" -> R.id.chipPresetVivid
            "B&W Classic" -> R.id.chipPresetBw
            "Cinematic" -> R.id.chipPresetCinematic
            "Bright Pop" -> R.id.chipPresetBright
            else -> R.id.chipPresetOriginal
        }
        binding.chipGroupPresets.check(presetChipId)
        isUpdatingUi = false
    }

    private fun refreshPreview() {
        previewJob?.cancel()
        previewJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                delay(40L) // Tunggu 40ms saat jari berhenti menggeser slider
                val bmp = withContext(Dispatchers.IO) {
                    editorService.renderPreview(sourceFilePath, currentSettings, maxDim = 960)
                }
                _binding?.imgEditorPreview?.setImageBitmap(bmp)
            } catch (_: CancellationException) {
                // Abaikan: pembatalan normal karena slider digeser ke nilai baru
            } catch (e: Exception) {
                context?.let {
                    Toast.makeText(it, it.getString(R.string.toast_preview_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        previewJob?.cancel()
        _binding = null
    }
}