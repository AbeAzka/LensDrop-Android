package com.indodevstudio.lensdrop.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.indodevstudio.lensdrop.R
import com.indodevstudio.lensdrop.billing.ProFeatureConfig
import com.indodevstudio.lensdrop.databinding.SheetPhotoEditorBinding
import com.indodevstudio.lensdrop.models.CameraMediaItem
import com.indodevstudio.lensdrop.models.PhotoEditSettings
import com.indodevstudio.lensdrop.services.PhotoEditorService
import com.indodevstudio.lensdrop.utils.CustomPhotoPreset
import com.indodevstudio.lensdrop.utils.PresetStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

class PhotoEditorBottomSheet(
    private val mediaItem: CameraMediaItem,
    private val sourceFilePath: String,
    private val selectedEditableCount: Int = 1,
    private val isPro: Boolean = false,
    private val onSaved: (PhotoEditSettings) -> Unit,
    private val onApplyToAllSelected: ((PhotoEditSettings, Boolean) -> Unit)? = null
) : BottomSheetDialogFragment() {

    private var _binding: SheetPhotoEditorBinding? = null
    private val binding get() = _binding!!

    private val editorService = PhotoEditorService()
    private val currentSettings: PhotoEditSettings =
        mediaItem.editSettings?.copy() ?: PhotoEditSettings()

    private val customChipMap = mutableMapOf<Int, CustomPhotoPreset>()
    private var chipSavePresetId: Int = View.NO_ID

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
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val sourceFile = File(sourceFilePath)
        if (!sourceFile.exists() || sourceFile.length() == 0L) {
            Toast.makeText(
                requireContext(),
                getString(R.string.toast_preview_failed, "File tidak ditemukan"),
                Toast.LENGTH_SHORT
            ).show()
            dismissAllowingStateLoss()
            return
        }

        binding.txtEditorTitle.text = getString(R.string.editor_title_fmt, mediaItem.fileName)
        injectBatchActionButton()
        rebuildCustomPresetChips()
        syncUiFromSettings()
        refreshPreview()
        setupListeners()
    }

    private fun injectBatchActionButton() {
        if (selectedEditableCount <= 1 || onApplyToAllSelected == null) return

        val saveBtn = binding.btnApplyEdit
        val d = resources.displayMetrics.density
        val overFreeLimit = !isPro && selectedEditableCount > ProFeatureConfig.FREE_MAX_BATCH_EDIT_FILES

        val btnBatchApply = MaterialButton(requireContext()).apply {
            text = if (overFreeLimit) {
                "${getString(R.string.btn_apply_all)} ($selectedEditableCount • PRO)"
            } else {
                "${getString(R.string.btn_apply_all)} ($selectedEditableCount)"
            }
            cornerRadius = (10 * d).toInt()
            backgroundTintList = ColorStateList.valueOf(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorSecondaryContainer
                )
            )
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSecondaryContainer
                )
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * d).toInt()
            }
            setOnClickListener {
                if (overFreeLimit) {
                    onApplyToAllSelected.invoke(currentSettings.copy(), false)
                    dismissAllowingStateLoss()
                } else {
                    confirmApplyToAllSelected(selectedEditableCount) { includeOrientation ->
                        onSaved.invoke(currentSettings.copy())
                        onApplyToAllSelected.invoke(currentSettings.copy(), includeOrientation)
                        dismissAllowingStateLoss()
                    }
                }
            }
        }

        val immediateParent = saveBtn.parent as? ViewGroup ?: return

        // Kasus 1: tombol Save berada di dalam LinearLayout vertikal -> langsung sisipkan tepat di atas tombol Save
        if (immediateParent is LinearLayout && immediateParent.orientation == LinearLayout.VERTICAL) {
            val saveIdx = immediateParent.indexOfChild(saveBtn)
            if (saveIdx >= 0) {
                immediateParent.addView(btnBatchApply, saveIdx)
            }
            return
        }

        // Kasus 2: tombol Save berada di dalam baris horizontal (misal Cancel | Save)
        // Bungkus baris tombol tersebut dalam LinearLayout vertikal agar tombol Apply to All berada tepat di atasnya
        val outerParent = immediateParent.parent as? ViewGroup ?: return
        val rowIndex = outerParent.indexOfChild(immediateParent)
        if (rowIndex < 0) return

        val savedRowLp = immediateParent.layoutParams
        outerParent.removeView(immediateParent)

        val verticalWrapper = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = savedRowLp
        }
        immediateParent.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

        verticalWrapper.addView(btnBatchApply)
        verticalWrapper.addView(immediateParent)
        outerParent.addView(verticalWrapper, rowIndex)
    }

    private fun rebuildCustomPresetChips() {
        customChipMap.keys.forEach { id ->
            binding.chipGroupPresets.findViewById<View>(id)?.let {
                binding.chipGroupPresets.removeView(it)
            }
        }
        customChipMap.clear()

        if (chipSavePresetId != View.NO_ID) {
            binding.chipGroupPresets.findViewById<View>(chipSavePresetId)?.let {
                binding.chipGroupPresets.removeView(it)
            }
        }

        val savedPresets = PresetStorageManager.getCustomPresets(requireContext())
        for (preset in savedPresets) {
            val chipId = View.generateViewId()
            val chip = Chip(
                requireContext(),
                null,
                com.google.android.material.R.attr.chipStyle
            ).apply {
                id = chipId
                text = preset.name
                isCheckable = true
                setOnLongClickListener {
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(preset.name)
                        .setMessage("Delete this custom preset?")
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            PresetStorageManager.deleteCustomPreset(requireContext(), preset.id)
                            if (currentSettings.presetName == preset.name) {
                                currentSettings.presetName = "Custom"
                            }
                            rebuildCustomPresetChips()
                            syncUiFromSettings()
                        }
                        .setNegativeButton(getString(R.string.btn_cancel), null)
                        .show()
                    true
                }
            }
            customChipMap[chipId] = preset
            binding.chipGroupPresets.addView(chip)
        }

        chipSavePresetId = View.generateViewId()
        val saveChip = Chip(
            requireContext(),
            null,
            com.google.android.material.R.attr.chipStyle
        ).apply {
            id = chipSavePresetId
            text = "+ ${getString(R.string.btn_save)}"
            isCheckable = false
            setOnClickListener {
                showSaveCustomPresetDialog(currentSettings) { saved ->
                    currentSettings.presetName = saved.name
                    rebuildCustomPresetChips()
                    syncUiFromSettings()
                    Toast.makeText(requireContext(), "Preset \"${saved.name}\" saved", Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.chipGroupPresets.addView(saveChip)
    }

    private fun setupListeners() {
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

        binding.chipGroupPresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isUpdatingUi) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener

            val customPreset = customChipMap[checkedId]
            if (customPreset != null) {
                currentSettings.jpegQuality = customPreset.jpegQuality
                applyPreset(
                    customPreset.name,
                    customPreset.brightness,
                    customPreset.contrast,
                    customPreset.saturation
                )
                return@setOnCheckedStateChangeListener
            }

            when (checkedId) {
                R.id.chipPresetOriginal -> applyPreset("Original", 0f, 1.0f, 1.0f)
                R.id.chipPresetVivid -> applyPreset("Vivid", 0.04f, 1.15f, 1.35f)
                R.id.chipPresetBw -> applyPreset("B&W Classic", 0.02f, 1.25f, 0.0f)
                R.id.chipPresetCinematic -> applyPreset("Cinematic", -0.05f, 1.20f, 0.82f)
                R.id.chipPresetBright -> applyPreset("Bright Pop", 0.14f, 1.08f, 1.15f)
            }
        }

        binding.sliderBrightness.addOnChangeListener { _, value, fromUser ->
            binding.txtValBrightness.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.brightness = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        binding.sliderContrast.addOnChangeListener { _, value, fromUser ->
            binding.txtValContrast.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.contrast = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        binding.sliderSaturation.addOnChangeListener { _, value, fromUser ->
            binding.txtValSaturation.text = "${(value * 100).roundToInt()}%"
            if (fromUser) {
                currentSettings.saturation = value
                currentSettings.presetName = "Custom"
                refreshPreview()
            }
        }

        binding.sliderQuality.addOnChangeListener { _, value, fromUser ->
            val q = value.roundToInt()
            binding.txtValQuality.text = "$q%"
            if (fromUser) {
                currentSettings.jpegQuality = q
            }
        }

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

        binding.btnApplyEdit.setOnClickListener {
            onSaved(currentSettings.copy())
            dismissAllowingStateLoss()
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

    /**
     * Set nilai Slider secara aman menyesuaikan stepSize agar tidak memicu IllegalStateException.
     */
    private fun com.google.android.material.slider.Slider.setSafeValue(raw: Float) {
        val clamped = raw.coerceIn(valueFrom, valueTo)
        val step = stepSize
        value = if (step > 0f) {
            val steps = ((clamped - valueFrom) / step).roundToInt()
            (valueFrom + steps * step).coerceIn(valueFrom, valueTo)
        } else {
            clamped
        }
    }

    private fun syncUiFromSettings() {
        isUpdatingUi = true
        binding.sliderBrightness.setSafeValue(currentSettings.brightness)
        binding.sliderContrast.setSafeValue(currentSettings.contrast)
        binding.sliderSaturation.setSafeValue(currentSettings.saturation)
        binding.sliderQuality.setSafeValue(currentSettings.jpegQuality.toFloat())

        binding.txtValBrightness.text = "${(currentSettings.brightness * 100).roundToInt()}%"
        binding.txtValContrast.text = "${(currentSettings.contrast * 100).roundToInt()}%"
        binding.txtValSaturation.text = "${(currentSettings.saturation * 100).roundToInt()}%"
        binding.txtValQuality.text = "${currentSettings.jpegQuality}%"

        val matchingCustomChipId = customChipMap.entries
            .firstOrNull { it.value.name == currentSettings.presetName }
            ?.key

        val presetChipId = matchingCustomChipId ?: when (currentSettings.presetName) {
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
                delay(40L)
                val bmp = withContext(Dispatchers.IO) {
                    editorService.renderPreview(sourceFilePath, currentSettings, maxDim = 960)
                }
                _binding?.imgEditorPreview?.setImageBitmap(bmp)
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                context?.let {
                    Toast.makeText(
                        it,
                        it.getString(R.string.toast_preview_failed, e.message ?: e.javaClass.simpleName),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showSaveCustomPresetDialog(
        currentSettings: PhotoEditSettings,
        onPresetSaved: (CustomPhotoPreset) -> Unit
    ) {
        val d = resources.displayMetrics.density
        val cornerRadius = 12f * d

        val til = com.google.android.material.textfield.TextInputLayout(
            requireContext(),
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = getString(R.string.hint_preset_name)
            endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_CLEAR_TEXT
            setBoxCornerRadii(cornerRadius, cornerRadius, cornerRadius, cornerRadius)
        }

        val edt = com.google.android.material.textfield.TextInputEditText(til.context).apply {
            maxLines = 1
            isSingleLine = true
        }
        til.addView(edt)

        val container = android.widget.FrameLayout(requireContext()).apply {
            setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), 0)
            addView(til)
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.dialog_save_preset_title))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_save), null)
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = edt.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    til.error = getString(R.string.hint_preset_name)
                    return@setOnClickListener
                }
                val saved = PresetStorageManager.saveCustomPreset(requireContext(), name, currentSettings)
                onPresetSaved(saved)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun confirmApplyToAllSelected(
        selectedEditableCount: Int,
        onConfirmBatch: (includeOrientation: Boolean) -> Unit
    ) {
        val d = resources.displayMetrics.density
        val chkOrientation = com.google.android.material.checkbox.MaterialCheckBox(requireContext()).apply {
            text = getString(R.string.chk_include_orientation)
            isChecked = false
        }

        val container = android.widget.FrameLayout(requireContext()).apply {
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0)
            addView(chkOrientation)
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.dialog_batch_edit_title))
            .setMessage(getString(R.string.dialog_batch_edit_msg, selectedEditableCount))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_apply_all)) { _, _ ->
                onConfirmBatch(chkOrientation.isChecked)
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        previewJob?.cancel()
        _binding = null
    }
}