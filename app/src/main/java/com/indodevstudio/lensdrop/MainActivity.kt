package com.indodevstudio.lensdrop

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import coil.load
import coil.transform.CircleCropTransformation
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.common.api.ApiException
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.indodevstudio.lensdrop.billing.BillingManager
import com.indodevstudio.lensdrop.billing.ProFeatureConfig
import com.indodevstudio.lensdrop.databinding.ActivityMainBinding
import com.indodevstudio.lensdrop.models.CameraMediaItem
import com.indodevstudio.lensdrop.models.PhotoEditSettings
import com.indodevstudio.lensdrop.models.copyToTarget
import com.indodevstudio.lensdrop.services.*
import com.indodevstudio.lensdrop.ui.MediaGridAdapter
import com.indodevstudio.lensdrop.ui.PhotoEditorBottomSheet
import com.indodevstudio.lensdrop.ui.ProUpgradeBottomSheet
import com.indodevstudio.lensdrop.ui.SettingsBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val sources = mutableListOf<ICameraSource>()
    private val allMediaItems = mutableListOf<CameraMediaItem>()
    private val visibleMediaItems = mutableListOf<CameraMediaItem>()
    private lateinit var mediaAdapter: MediaGridAdapter

    private lateinit var billingManager: BillingManager
    private lateinit var sorterService: MediaSorterService
    private val editorService = PhotoEditorService()
    private lateinit var driveService: GoogleDriveSyncService
    private var suppressSpinnerSelection = false
    private var appVersionBaseText = "v0.3.0"

    // Simpan lokasi hasil sortir terakhir untuk tombol "Result" / "Hasil"
    private var lastLocalSortedRelPath: String = "Pictures/LensDrop"
    private var lastDriveSortedFolderId: String? = null

    companion object {
        private const val ACTION_USB_PERMISSION = "com.indodevstudio.lensdrop.USB_PERMISSION"
        private const val PREFS_PRO_OPTIONS = "lensdrop_pro_options"
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        treeUri ?: return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        attachLocalFolder(treeUri)
    }

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            // Ikat BillingManager ke akun baru agar status Pro menyesuaikan akun ini
            billingManager.setBoundAccount(account.email ?: account.id)
            updateGoogleAuthUi(account)
            Toast.makeText(
                this,
                getString(R.string.toast_signed_in_as, account.email ?: ""),
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.toast_google_signin_failed, e.message ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanUsbCameras()
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (granted && device != null) {
                        attachUsbCamera(device)
                    }
                }
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        ensureDefaultEnglishLocale()
        installSplashScreen()
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Spasi aman atas, bawah & notch
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom
            )
            windowInsets
        }

        sorterService = MediaSorterService(this)
        driveService = GoogleDriveSyncService(this)
        billingManager = BillingManager(this, lifecycleScope)

        // Setup Grid & Adapter RecyclerView
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        binding.rvMedia.layoutManager = GridLayoutManager(this, if (isLandscape) 3 else 2)
        mediaAdapter = MediaGridAdapter(
            items = visibleMediaItems,
            onSelectionChanged = { updateSelectedCountStatus() },
            onEditClicked = { item, pos -> openPhotoEditor(item, pos) }
        )
        binding.rvMedia.adapter = mediaAdapter

        // Register USB OTG Receiver
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        ensureNotificationPermission()
        setupAppVersionBadge()
        observeProStatus()
        setupListeners()

        // Sinkronkan akun awal ke BillingManager sebelum koneksi Play Billing dimulai
        val initialAccount = driveService.getSignedInAccount()
        billingManager.setBoundAccount(initialAccount?.email ?: initialAccount?.id)
        billingManager.startConnection()

        refreshSourceSpinner()
        updateGoogleAuthUi(initialAccount)
        scanUsbCameras()
    }

    /**
     * Pantau perubahan status Pro secara real-time (termasuk setelah transaksi Google Play selesai)
     */
    private fun observeProStatus() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                billingManager.isPro.collect { isPro ->
                    updateProBadgeUi(isPro)
                    // Jika status kembali ke Basic/Free, pastikan chip sortir Pro dimatikan
                    if (!isPro && binding.chipGroupModel.isChecked) {
                        binding.chipGroupModel.isChecked = false
                    }
                }
            }
        }
    }

    private fun updateProBadgeUi(isPro: Boolean) {
        if (isPro) {
            binding.txtAppVersion.text = "$appVersionBaseText • PRO"
            binding.txtAppVersion.setTextColor(Color.parseColor("#00D2FF"))
        } else {
            binding.txtAppVersion.text = appVersionBaseText
            binding.txtAppVersion.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    fun showPaywall(reason: String? = null) {
        val isLoggedIn = driveService.getSignedInAccount() != null
        ProUpgradeBottomSheet(
            billingManager = billingManager,
            triggerFeatureReason = reason,
            isUserLoggedIn = isLoggedIn,
            onRequireLogin = {
                googleSignInLauncher.launch(driveService.getSignInIntent())
            }
        ).show(supportFragmentManager, "ProUpgradeBottomSheet")
    }

    private fun setupListeners() {
        binding.txtAppVersion.setOnClickListener {
            if (!billingManager.isPro.value) {
                showPaywall()
            } else {
                showProWorkflowOptionsDialog()
            }
        }

        binding.btnScanCamera.setOnClickListener { scanUsbCameras() }
        binding.btnPickFolder.setOnClickListener { openFolderLauncher.launch(null) }
        binding.btnEmptyFolder.setOnClickListener { openFolderLauncher.launch(null) }
        binding.btnEmptyWifi.setOnClickListener { showWifiCameraDialog() }
        binding.btnStartProcess.setOnClickListener { startBatchExport() }

        // Gate langsung saat user mengetuk chip Sortir Model Kamera / EXIF (Fitur Pro)
        binding.chipGroupModel.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isChecked && !billingManager.isPro.value) {
                buttonView.isChecked = false
                showPaywall(getString(R.string.pro_gate_advanced_sort))
            }
        }

        // Long-press pada chip Sortir Model Kamera untuk mengatur Template Folder, Watermark & Auto-Sync (Fitur Pro)
        binding.chipGroupModel.setOnLongClickListener {
            if (!billingManager.isPro.value) {
                showPaywall(getString(R.string.pro_gate_advanced_sort))
            } else {
                showProWorkflowOptionsDialog()
            }
            true
        }

        // Long-press pada chip Sync Drive untuk mengaktifkan Auto-Sync langsung saat kamera terdeteksi (Fitur Pro)
        binding.chipSyncDrive.setOnLongClickListener {
            if (!billingManager.isPro.value) {
                showPaywall(getString(R.string.pro_gate_drive_hierarchy))
            } else {
                showProWorkflowOptionsDialog()
            }
            true
        }

        binding.btnSettings.setOnClickListener {
            SettingsBottomSheet(
                billingManager = billingManager,
                onConnectWifiClicked = { showWifiCameraDialog() },
                onCacheCleared = {
                    allMediaItems.forEach { it.localCachedPath = null }
                }
            ).show(supportFragmentManager, "SettingsBottomSheet")
        }

        binding.btnSelectDriveFolder?.setOnClickListener {
            openDriveFolderPicker()
        }

        binding.btnOpenSortedFolder.setOnClickListener {
            showOpenSortedResultDialog()
        }

        binding.edtSearchMedia.doAfterTextChanged {
            applyMediaFilter()
        }

        binding.btnToggleSelectAll.setOnClickListener {
            if (visibleMediaItems.isEmpty()) return@setOnClickListener
            val anyUnselected = visibleMediaItems.any { !it.isSelected }
            visibleMediaItems.forEach { it.isSelected = anyUnselected }
            mediaAdapter.notifyDataSetChanged()
            updateSelectedCountStatus()
        }

        binding.spnSources.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerSelection) return
                sources.getOrNull(position)?.let { loadMediaFromSource(it) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.imgGoogleAvatar.setOnClickListener {
            binding.btnGoogleAuth.performClick()
        }

        binding.btnGoogleAuth.setOnClickListener {
            val current = driveService.getSignedInAccount()
            if (current == null) {
                googleSignInLauncher.launch(driveService.getSignInIntent())
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.dialog_drive_account_title))
                    .setMessage(
                        getString(
                            R.string.dialog_drive_account_msg,
                            current.displayName ?: "",
                            current.email ?: ""
                        )
                    )
                    .setPositiveButton(getString(R.string.btn_close), null)
                    .setNegativeButton(getString(R.string.btn_logout)) { _, _ ->
                        lifecycleScope.launch {
                            driveService.signOut()
                            // Reset status Pro ke false segera saat logout
                            billingManager.setBoundAccount(null)
                            updateGoogleAuthUi(null)
                        }
                    }
                    .show()
            }
        }
    }

    /**
     * Dialog khusus Pro untuk mengatur:
     * - Template Folder Event Kustom
     * - Auto-Rename Timestamp EXIF
     * - Watermark Studio Otomatis
     * - Auto-Sync Google Drive saat kamera terhubung
     */
    private fun showProWorkflowOptionsDialog() {
        val d = resources.displayMetrics.density
        val horizontalPadding = (24 * d).toInt()
        val topPadding = (12 * d).toInt()
        val cornerRadius = 12f * d

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, topPadding, horizontalPadding, (4 * d).toInt())
        }

        fun createMaterialInput(
            hintText: String,
            initialText: String,
            helper: String? = null,
            marginTopDp: Int = 0
        ): Pair<com.google.android.material.textfield.TextInputLayout, com.google.android.material.textfield.TextInputEditText> {
            val til = com.google.android.material.textfield.TextInputLayout(
                this,
                null,
                com.google.android.material.R.attr.textInputOutlinedStyle
            ).apply {
                hint = hintText
                helperText = helper
                endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_CLEAR_TEXT
                setBoxCornerRadii(cornerRadius, cornerRadius, cornerRadius, cornerRadius)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (marginTopDp * d).toInt()
                }
            }

            val edt = com.google.android.material.textfield.TextInputEditText(til.context).apply {
                setText(initialText)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
                maxLines = 1
                isSingleLine = true
            }
            til.addView(edt)
            return til to edt
        }

        val (tilEvent, edtEvent) = createMaterialInput(
            hintText = "Custom Event Folder",
            initialText = getSavedCustomEventTemplate(),
            helper = "e.g. Wedding_John, Bromo_Trip",
            marginTopDp = 0
        )

        val (tilWatermark, edtWatermark) = createMaterialInput(
            hintText = "Studio Watermark Text",
            initialText = getSavedStudioWatermark(),
            helper = "e.g. Shot by Indodev Studio",
            marginTopDp = 12
        )

        val chkTimestamp = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
            text = "Auto-rename file with EXIF timestamp"
            isChecked = isAutoRenameTimestampEnabled()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * d).toInt()
            }
        }

        val chkAutoSyncDrive = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
            text = "Auto-sync new camera shots to Google Drive"
            isChecked = isAutoDriveSyncEnabled()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * d).toInt()
            }
        }

        container.addView(tilEvent)
        container.addView(tilWatermark)
        container.addView(chkTimestamp)
        container.addView(chkAutoSyncDrive)

        MaterialAlertDialogBuilder(this)
            .setTitle("LensDrop Pro Workflow")
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE).edit()
                    .putString("custom_event_template", edtEvent.text?.toString()?.trim().orEmpty())
                    .putString("studio_watermark_text", edtWatermark.text?.toString()?.trim().orEmpty())
                    .putBoolean("auto_rename_timestamp", chkTimestamp.isChecked)
                    .putBoolean("auto_drive_sync", chkAutoSyncDrive.isChecked)
                    .apply()
                Toast.makeText(this, "Pro workflow settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun applyMediaFilter() {
        val query = binding.edtSearchMedia.text?.toString()?.trim().orEmpty()
        visibleMediaItems.clear()
        if (query.isEmpty()) {
            visibleMediaItems.addAll(allMediaItems)
        } else {
            visibleMediaItems.addAll(
                allMediaItems.filter { it.fileName.contains(query, ignoreCase = true) }
            )
        }
        mediaAdapter.notifyDataSetChanged()

        binding.emptyStateContainer.visibility =
            if (allMediaItems.isEmpty()) View.VISIBLE else View.GONE
        updateSelectedCountStatus()
    }

    private fun updateSelectedCountStatus() {
        val selectedCount = allMediaItems.count { it.isSelected }
        val isPro = billingManager.isPro.value

        binding.txtStatus?.text = if (!isPro && selectedCount > ProFeatureConfig.FREE_MAX_BATCH_FILES) {
            "${getString(R.string.status_selected_count, selectedCount, allMediaItems.size)} (Free limit: ${ProFeatureConfig.FREE_MAX_BATCH_FILES})"
        } else {
            getString(R.string.status_selected_count, selectedCount, allMediaItems.size)
        }

        val allSelected = visibleMediaItems.isNotEmpty() && visibleMediaItems.all { it.isSelected }
        binding.btnToggleSelectAll.text =
            getString(if (allSelected) R.string.btn_deselect_all else R.string.btn_select_all)
    }

    private fun scanUsbCameras() {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val cameraDevices = usbManager.deviceList.values.filter { dev ->
            (0 until dev.interfaceCount).any { idx -> dev.getInterface(idx).interfaceClass == 6 }
        }

        if (cameraDevices.isEmpty()) {
            if (allMediaItems.isEmpty()) {
                binding.txtStatus?.text = getString(R.string.status_usb_not_found)
            }
            return
        }

        for (device in cameraDevices) {
            if (usbManager.hasPermission(device)) {
                attachUsbCamera(device)
            } else {
                val permissionIntent = Intent(ACTION_USB_PERMISSION).apply {
                    setPackage(packageName)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
                val pi = PendingIntent.getBroadcast(this, 0, permissionIntent, flags)
                usbManager.requestPermission(device, pi)
            }
        }
    }

    private fun attachUsbCamera(device: UsbDevice) {
        val camSource = UsbMtpCameraSource(this, device)
        sources.removeAll { it.connectionType == "USB" }
        sources.add(camSource)
        selectSourceInSpinner(sources.lastIndex)
        loadMediaFromSource(camSource)
    }

    private fun attachLocalFolder(treeUri: Uri) {
        val localSource = LocalFolderSource(this, treeUri, includeSubfolders = true)
        sources.removeAll { it.connectionType == "Local" }
        sources.add(localSource)
        selectSourceInSpinner(sources.lastIndex)
        loadMediaFromSource(localSource)
    }

    private fun showWifiCameraDialog() {
        val isPro = billingManager.isPro.value
        val activeWifiCount = sources.count { it.connectionType == "Wi-Fi" }
        if (!isPro && activeWifiCount >= 1) {
            showPaywall(getString(R.string.pro_gate_multi_camera))
            return
        }

        val d = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (12 * d).toInt(), (20 * d).toInt(), (4 * d).toInt())
        }

        val inputProfileName = EditText(this).apply {
            hint = if (isPro) "Camera Profile Name (e.g. Canon R6 / Sony A7IV)" else "Camera Profile Name (Pro)"
            isEnabled = isPro
        }

        val inputIp = EditText(this).apply {
            hint = getString(R.string.dialog_wifi_hint)
            setText("192.168.1.2")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
        }

        container.addView(inputProfileName)
        container.addView(inputIp)

        val savedProfiles = getSavedCameraProfiles()
        if (isPro && savedProfiles.isNotEmpty()) {
            val txtSavedLabel = TextView(this).apply {
                text = "Saved Camera Profiles (Tap to select):"
                textSize = 12f
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(0, (12 * d).toInt(), 0, (4 * d).toInt())
            }
            container.addView(txtSavedLabel)

            savedProfiles.forEach { (name, ip) ->
                val txtProfile = TextView(this).apply {
                    text = "• $name ($ip)"
                    textSize = 13.5f
                    setPadding((8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
                    setOnClickListener {
                        inputProfileName.setText(name)
                        inputIp.setText(ip)
                    }
                }
                container.addView(txtProfile)
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_wifi_title))
            .setMessage(getString(R.string.dialog_wifi_msg))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_connect)) { _, _ ->
                val ip = inputIp.text.toString().trim()
                val profileName = inputProfileName.text.toString().trim()
                if (ip.isNotEmpty()) {
                    if (isPro && profileName.isNotEmpty()) {
                        saveCameraProfile(profileName, ip)
                    }
                    // Tutup socket Wi-Fi lama agar port 15740 Canon tidak bentrok
                    sources.filter { it.connectionType == "Wi-Fi" && (!isPro || it.displayName.contains(ip)) }
                        .forEach { it.disconnect() }

                    if (!isPro) {
                        sources.removeAll { it.connectionType == "Wi-Fi" }
                    } else {
                        sources.removeAll { it.connectionType == "Wi-Fi" && it.displayName.contains(ip) }
                    }

                    val wifiSource = WifiPtpIpCameraSource(this, ip)
                    sources.add(wifiSource)
                    selectSourceInSpinner(sources.lastIndex)
                    loadMediaFromSource(wifiSource)
                }
            }
            .setNeutralButton(getString(R.string.btn_auto_scan_wifi)) { _, _ ->
                lifecycleScope.launch {
                    binding.txtStatus?.text = getString(R.string.status_searching_wifi)
                    val ips = WifiPtpIpCameraSource.discoverCamerasOnWifi(this@MainActivity)
                    if (ips.isEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_wifi_not_detected),
                            Toast.LENGTH_SHORT
                        ).show()
                        binding.txtStatus?.text = getString(R.string.status_wifi_not_found)
                    } else {
                        val targetIp = ips.first()
                        sources.filter { it.connectionType == "Wi-Fi" && (!isPro || it.displayName.contains(targetIp)) }
                            .forEach { it.disconnect() }

                        if (!isPro) {
                            sources.removeAll { it.connectionType == "Wi-Fi" }
                        } else {
                            sources.removeAll { it.connectionType == "Wi-Fi" && it.displayName.contains(targetIp) }
                        }

                        val wifiSource = WifiPtpIpCameraSource(this@MainActivity, targetIp)
                        sources.add(wifiSource)
                        selectSourceInSpinner(sources.lastIndex)
                        loadMediaFromSource(wifiSource)
                    }
                }
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun loadMediaFromSource(source: ICameraSource) {
        lifecycleScope.launch {
            binding.txtStatus?.text = getString(R.string.status_scanning_source, source.displayName)
            try {
                val scanned = source.scanMedia()
                allMediaItems.clear()
                allMediaItems.addAll(scanned)
                applyMediaFilter()

                // Auto-Sync Google Drive Pro: otomatis ekspor & unggah saat media kamera ditemukan
                if (billingManager.isPro.value &&
                    isAutoDriveSyncEnabled() &&
                    binding.chipSyncDrive.isChecked &&
                    driveService.getSignedInAccount() != null &&
                    allMediaItems.isNotEmpty()
                ) {
                    allMediaItems.forEach { it.isSelected = true }
                    mediaAdapter.notifyDataSetChanged()
                    updateSelectedCountStatus()
                    startBatchExport()
                }
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_read_media_failed, detail),
                    Toast.LENGTH_LONG
                ).show()
                binding.txtStatus?.text = getString(R.string.status_scan_failed)
            }
        }
    }

    private fun refreshSourceSpinner() {
        val names = if (sources.isEmpty()) {
            listOf(getString(R.string.spinner_no_source))
        } else {
            sources.map { it.displayName }
        }
        binding.spnSources.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
    }

    private fun selectSourceInSpinner(index: Int) {
        suppressSpinnerSelection = true
        refreshSourceSpinner()
        if (index in sources.indices) {
            binding.spnSources.setSelection(index)
        }
        suppressSpinnerSelection = false
    }

    private fun getActiveSource(): ICameraSource? {
        val pos = binding.spnSources.selectedItemPosition
        return sources.getOrNull(pos) ?: sources.firstOrNull()
    }

    private fun isFullMediaCached(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val file = File(path)
        // Abaikan file thumbnail kecil dari folder wifi_camera_thumbs
        if (file.parentFile?.name == "wifi_camera_thumbs") return false
        return file.exists() && file.length() > 0L
    }

    private fun openPhotoEditor(item: CameraMediaItem, position: Int) {
        val activeSource = getActiveSource() ?: return
        val isVideo = item.mediaType.equals("Video", ignoreCase = true)

        // Dukungan Penuh File RAW hanya untuk Pro
        if (!billingManager.isPro.value && ProFeatureConfig.isRawFile(item.fileName)) {
            showPaywall(getString(R.string.pro_gate_raw_support))
            return
        }

        lifecycleScope.launch {
            binding.txtStatus?.text = if (isVideo) {
                getString(R.string.status_preparing_video, item.fileName)
            } else {
                getString(R.string.status_preparing_photo, item.fileName)
            }

            try {
                // Untuk video dari Folder Lokal (content://), bisa langsung diputar
                if (isVideo && item.id.startsWith("content://")) {
                    updateSelectedCountStatus()
                    if (!isFinishing && !isDestroyed) {
                        showVideoPreviewDialog(item.fileName, Uri.parse(item.id))
                    }
                    return@launch
                }

                // Pastikan yang dimuat adalah FILE ASLI penuh, bukan file thumbnail kecil Wi-Fi
                val localPath = if (isFullMediaCached(item.localCachedPath)) {
                    item.localCachedPath!!
                } else {
                    val stagingDir = File(cacheDir, "LensDrop_Staging").apply { mkdirs() }
                    val downloaded = activeSource.downloadFile(item, stagingDir)
                    item.localCachedPath = downloaded.absolutePath
                    mediaAdapter.notifyItemChanged(position)
                    downloaded.absolutePath
                }

                val targetFile = File(localPath)
                if (!targetFile.exists() || targetFile.length() == 0L) {
                    throw IllegalStateException("File media kosong atau gagal diunduh dari kamera.")
                }

                updateSelectedCountStatus()
                if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return@launch

                if (isVideo) {
                    showVideoPreviewDialog(item.fileName, Uri.fromFile(targetFile))
                } else {
                    val selectedEditableCount = allMediaItems.count {
                        it.isSelected &&
                                !it.mediaType.equals("Video", ignoreCase = true) &&
                                !ProFeatureConfig.isRawFile(it.fileName)
                    }

                    PhotoEditorBottomSheet(
                        mediaItem = item,
                        sourceFilePath = localPath,
                        selectedEditableCount = selectedEditableCount,
                        isPro = billingManager.isPro.value,
                        onSaved = { updatedSettings ->
                            item.editSettings = updatedSettings
                            mediaAdapter.notifyItemChanged(position)
                            updateSelectedCountStatus()
                        },
                        onApplyToAllSelected = { sourceSettings, includeOrientation ->
                            applyBatchEditToSelected(sourceSettings, includeOrientation)
                        }
                    ).show(supportFragmentManager, "PhotoEditorBottomSheet")
                }
            } catch (e: Exception) {
                updateSelectedCountStatus()
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_preview_failed, detail),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showVideoPreviewDialog(title: String, videoUri: Uri) {
        val isDeviceLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val density = resources.displayMetrics.density

        val maxVideoWidth = if (isDeviceLandscape) (screenW * 0.65f).toInt() else (screenW * 0.84f).toInt()
        val maxVideoHeight = if (isDeviceLandscape) (screenH * 0.42f).toInt() else (screenH * 0.48f).toInt()

        val handler = Handler(Looper.getMainLooper())
        var rawVideoW = 0
        var rawVideoH = 0

        try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(this, videoUri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            retriever.release()

            if (rot == 90 || rot == 270) {
                rawVideoW = h
                rawVideoH = w
            } else {
                rawVideoW = w
                rawVideoH = h
            }
        } catch (_: Exception) {
        }

        val videoView = object : VideoView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (rawVideoW > 0 && rawVideoH > 0) {
                    val aspect = rawVideoW.toFloat() / rawVideoH.toFloat()
                    var targetW = maxVideoWidth
                    var targetH = (targetW / aspect).toInt()

                    if (targetH > maxVideoHeight) {
                        targetH = maxVideoHeight
                        targetW = (targetH * aspect).toInt()
                    }
                    setMeasuredDimension(targetW.coerceAtLeast(1), targetH.coerceAtLeast(1))
                } else {
                    setMeasuredDimension(maxVideoWidth, maxVideoHeight)
                }
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setVideoURI(videoUri)
        }

        val scrollWrapper = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        videoContainer.addView(videoView)

        val barHeightPx = (48 * density).toInt()
        val controlsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#18181B"))
            setPadding((12 * density).toInt(), 0, (16 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                barHeightPx
            )
        }

        val btnPlayPause = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_media_pause)
            setColorFilter(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = getString(R.string.cd_video_preview)
            layoutParams = LinearLayout.LayoutParams((40 * density).toInt(), (40 * density).toInt())
        }

        val txtTime = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11.5f
            text = "00:00 / 00:00"
            setPadding((6 * density).toInt(), 0, (10 * density).toInt(), 0)
        }

        val seekBar = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }

        controlsBar.addView(btnPlayPause)
        controlsBar.addView(txtTime)
        controlsBar.addView(seekBar)

        rootLayout.addView(videoContainer)
        rootLayout.addView(controlsBar)
        scrollWrapper.addView(rootLayout)

        var isSeeking = false
        val updateProgressRunnable = object : Runnable {
            override fun run() {
                if (videoView.isPlaying && !isSeeking) {
                    val pos = videoView.currentPosition
                    val dur = videoView.duration.coerceAtLeast(1)
                    seekBar.max = dur
                    seekBar.progress = pos
                    txtTime.text = "${formatVideoTime(pos)} / ${formatVideoTime(dur)}"
                }
                handler.postDelayed(this, 250L)
            }
        }

        btnPlayPause.setOnClickListener {
            if (videoView.isPlaying) {
                videoView.pause()
                btnPlayPause.setImageResource(android.R.drawable.ic_media_play)
            } else {
                videoView.start()
                btnPlayPause.setImageResource(android.R.drawable.ic_media_pause)
            }
        }

        videoView.setOnClickListener {
            btnPlayPause.performClick()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    txtTime.text = "${formatVideoTime(progress)} / ${formatVideoTime(videoView.duration)}"
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                sb?.let { videoView.seekTo(it.progress) }
            }
        })

        videoView.setOnPreparedListener { mp ->
            mp.isLooping = true
            if (rawVideoW == 0 || rawVideoH == 0) {
                rawVideoW = mp.videoWidth
                rawVideoH = mp.videoHeight
            }
            videoView.requestLayout()

            seekBar.max = videoView.duration
            txtTime.text = "00:00 / ${formatVideoTime(videoView.duration)}"
            videoView.start()
            btnPlayPause.setImageResource(android.R.drawable.ic_media_pause)
            handler.post(updateProgressRunnable)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(scrollWrapper)
            .setPositiveButton(getString(R.string.btn_close)) { d, _ ->
                handler.removeCallbacks(updateProgressRunnable)
                videoView.stopPlayback()
                d.dismiss()
            }
            .setOnDismissListener {
                handler.removeCallbacks(updateProgressRunnable)
                videoView.stopPlayback()
            }
            .create()

        dialog.show()

        if (isDeviceLandscape) {
            dialog.window?.setLayout(
                (screenW * 0.72f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun formatVideoTime(millis: Int): String {
        val totalSeconds = (millis / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun startBatchExport() {
        ensureNotificationPermission()

        val selected = allMediaItems.filter { it.isSelected }
        if (selected.isEmpty()) {
            Toast.makeText(this, getString(R.string.toast_no_file_selected), Toast.LENGTH_SHORT).show()
            return
        }

        val isPro = billingManager.isPro.value

        // 1. Transfer & Batch Unlimited (Basic maks 15 file; Pro unlimited)
        if (!isPro && selected.size > ProFeatureConfig.FREE_MAX_BATCH_FILES) {
            showPaywall(getString(R.string.pro_gate_batch_limit, ProFeatureConfig.FREE_MAX_BATCH_FILES))
            return
        }

        // 2. Dukungan Penuh File RAW (.CR2, .CR3, .ARW, .NEF, .DNG)
        val hasRaw = selected.any { ProFeatureConfig.isRawFile(it.fileName) }
        if (!isPro && hasRaw) {
            showPaywall(getString(R.string.pro_gate_raw_support))
            return
        }

        // 3. Sortir Otomatis Model Kamera / EXIF
        if (!isPro && binding.chipGroupModel.isChecked) {
            binding.chipGroupModel.isChecked = false
            showPaywall(getString(R.string.pro_gate_advanced_sort))
            return
        }

        // 4. Batch Edit (Basic maks 10 foto; Pro unlimited)
        val editedCount = selected.count { it.hasPendingEdits && it.editSettings != null }
        if (!isPro && editedCount > ProFeatureConfig.FREE_MAX_BATCH_EDIT_FILES) {
            showPaywall(
                getString(
                    R.string.pro_gate_batch_edit_limit,
                    ProFeatureConfig.FREE_MAX_BATCH_EDIT_FILES
                )
            )
            return
        }

        val activeSource = getActiveSource()
        if (activeSource == null) {
            Toast.makeText(this, getString(R.string.toast_select_source_first), Toast.LENGTH_SHORT).show()
            return
        }

        val customEventName = if (isPro) getSavedCustomEventTemplate() else ""
        val useTimestampRename = isPro && isAutoRenameTimestampEnabled()
        val studioWatermark = if (isPro) getSavedStudioWatermark() else ""

        binding.btnStartProcess.isEnabled = false
        binding.btnOpenSortedFolder.visibility = View.GONE
        binding.progressTransfer.progress = 0
        lastDriveSortedFolderId = null

        TransferForegroundService.resetCancelFlag()
        val sessionSig = TransferSessionManager.buildSessionSignature(selected.map { it.id })
        val completedIds = TransferSessionManager.getCompletedIdsForSession(this, sessionSig)

        TransferForegroundService.startOrUpdate(
            this,
            "Preparing ${selected.size} files...",
            0,
            selected.size
        )

        lifecycleScope.launch {
            var done = 0
            try {
                val stagingDir = File(cacheDir, "LensDrop_Staging").apply { mkdirs() }

                for (item in selected) {
                    if (TransferForegroundService.isCancelled.value) {
                        binding.txtStatus?.text = "Transfer cancelled ($done/${selected.size})"
                        break
                    }

                    val visibleIdx = visibleMediaItems.indexOf(item)

                    // Lewati file yang sudah berhasil ditransfer jika sesi sebelumnya terputus
                    if (completedIds.contains(item.id)) {
                        item.status = getString(R.string.media_status_saved)
                        if (visibleIdx >= 0) mediaAdapter.notifyItemChanged(visibleIdx)
                        done++
                        binding.progressTransfer.progress = (done * 100) / selected.size
                        continue
                    }

                    TransferForegroundService.startOrUpdate(
                        this@MainActivity,
                        "(${done + 1}/${selected.size}) ${item.fileName}",
                        done,
                        selected.size
                    )

                    try {
                        binding.txtStatus?.text = getString(
                            R.string.status_batch_fetching,
                            done + 1,
                            selected.size,
                            item.fileName
                        )
                        var workingFile = if (isFullMediaCached(item.localCachedPath)) {
                            File(item.localCachedPath!!)
                        } else {
                            val downloaded = activeSource.downloadFile(item, stagingDir)
                            item.localCachedPath = downloaded.absolutePath
                            downloaded
                        }

                        if (item.hasPendingEdits && item.editSettings != null) {
                            binding.txtStatus?.text = getString(
                                R.string.status_batch_rendering,
                                done + 1,
                                selected.size,
                                item.fileName
                            )
                            val editedFile = File(stagingDir, "edited_${item.fileName}")
                            withContext(Dispatchers.IO) {
                                editorService.applyEditsToFile(
                                    workingFile.absolutePath,
                                    editedFile,
                                    item.editSettings!!
                                )
                            }
                            workingFile = editedFile
                        }

                        // Terapkan Studio Watermark otomatis pada foto jika fitur Pro aktif dan teks watermark diisi
                        if (studioWatermark.isNotEmpty() &&
                            !item.mediaType.equals("Video", ignoreCase = true) &&
                            !ProFeatureConfig.isRawFile(item.fileName)
                        ) {
                            val watermarkedFile = File(stagingDir, "wm_${item.fileName}")
                            val applied = withContext(Dispatchers.IO) {
                                applyStudioWatermarkToImage(workingFile, watermarkedFile, studioWatermark)
                            }
                            if (applied) {
                                workingFile = watermarkedFile
                            }
                        }

                        binding.txtStatus?.text = getString(
                            R.string.status_batch_saving,
                            done + 1,
                            selected.size,
                            item.fileName
                        )
                        val sortResult = withContext(Dispatchers.IO) {
                            sorterService.sortAndSaveToGallery(
                                sourceFile = workingFile,
                                mediaType = item.mediaType,
                                separateType = binding.chipSeparateType.isChecked,
                                groupDate = binding.chipGroupDate.isChecked,
                                groupModel = isPro && binding.chipGroupModel.isChecked,
                                customEvent = customEventName,
                                renameTimestamp = useTimestampRename
                            )
                        }
                        lastLocalSortedRelPath = sortResult.relativeLocalPath

                        if (binding.chipSyncDrive.isChecked && driveService.getSignedInAccount() != null) {
                            binding.txtStatus?.text = getString(
                                R.string.status_batch_uploading,
                                done + 1,
                                selected.size,
                                item.fileName
                            )
                            val targetFolderId = driveService.ensureHierarchy(sortResult.relativeDriveHierarchy)
                            lastDriveSortedFolderId = targetFolderId
                            driveService.uploadFile(sortResult.savedFile, targetFolderId)
                            item.status = getString(R.string.media_status_saved_drive)
                        } else {
                            item.status = getString(R.string.media_status_saved)
                        }

                        TransferSessionManager.markItemCompleted(this@MainActivity, sessionSig, item.id)
                    } catch (e: Exception) {
                        item.status = getString(R.string.media_status_failed, e.message ?: "")
                    }

                    if (visibleIdx >= 0) mediaAdapter.notifyItemChanged(visibleIdx)
                    done++
                    binding.progressTransfer.progress = (done * 100) / selected.size
                }

                if (!TransferForegroundService.isCancelled.value && done == selected.size) {
                    TransferSessionManager.clearSession(this@MainActivity)
                    binding.txtStatus?.text = getString(R.string.status_batch_done, done, lastLocalSortedRelPath)
                }

                if (done > 0) {
                    binding.btnOpenSortedFolder.visibility = View.VISIBLE
                }

                val uploadedFolderId = lastDriveSortedFolderId
                if (!TransferForegroundService.isCancelled.value && !uploadedFolderId.isNullOrBlank()) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(getString(R.string.dialog_drive_upload_done_title))
                        .setMessage(getString(R.string.dialog_drive_upload_done_msg, done))
                        .setPositiveButton(getString(R.string.btn_show_qr)) { _, _ ->
                            generateAndShareDriveLink(uploadedFolderId, shareViaIntent = false, showQr = true)
                        }
                        .setNeutralButton(getString(R.string.btn_share_link)) { _, _ ->
                            generateAndShareDriveLink(uploadedFolderId, shareViaIntent = true)
                        }
                        .setNegativeButton(getString(R.string.btn_close), null)
                        .show()
                }
            } finally {
                TransferForegroundService.stop(this@MainActivity)
                binding.btnStartProcess.isEnabled = true
            }
        }
    }

    /**
     * Render teks watermark studio profesional di pojok kanan bawah gambar ekspor (khusus Pro)
     */
    private fun applyStudioWatermarkToImage(source: File, destination: File, watermarkText: String): Boolean {
        return try {
            val decoded = BitmapFactory.decodeFile(source.absolutePath) ?: return false
            val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true)
            if (mutable != decoded) decoded.recycle()

            val canvas = Canvas(mutable)
            val textSizePx = (mutable.width.coerceAtLeast(mutable.height) * 0.024f).coerceAtLeast(24f)
            val marginPx = textSizePx * 1.1f

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 255, 255, 255)
                textSize = textSizePx
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.RIGHT
                setShadowLayer(textSizePx * 0.2f, 2f, 2f, Color.argb(180, 0, 0, 0))
            }

            canvas.drawText(
                watermarkText,
                mutable.width - marginPx,
                mutable.height - marginPx,
                paint
            )

            FileOutputStream(destination).use { out ->
                val format = if (source.extension.equals("png", ignoreCase = true)) {
                    Bitmap.CompressFormat.PNG
                } else {
                    Bitmap.CompressFormat.JPEG
                }
                mutable.compress(format, 95, out)
            }
            mutable.recycle()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun getSavedCustomEventTemplate(): String {
        return getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .getString("custom_event_template", "")
            .orEmpty()
    }

    private fun getSavedStudioWatermark(): String {
        return getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .getString("studio_watermark_text", "")
            .orEmpty()
    }

    private fun isAutoRenameTimestampEnabled(): Boolean {
        return getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .getBoolean("auto_rename_timestamp", false)
    }

    private fun isAutoDriveSyncEnabled(): Boolean {
        return getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .getBoolean("auto_drive_sync", false)
    }

    private fun getSavedCameraProfiles(): List<Pair<String, String>> {
        val raw = getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .getString("saved_camera_profiles", "")
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(";").mapNotNull { entry ->
            val parts = entry.split("|")
            if (parts.size == 2) parts[0] to parts[1] else null
        }
    }

    private fun saveCameraProfile(name: String, ip: String) {
        val current = getSavedCameraProfiles()
            .filterNot { it.first.equals(name, ignoreCase = true) }
            .toMutableList()
        current.add(0, name to ip)
        val serialized = current.take(8).joinToString(";") { "${it.first}|${it.second}" }
        getSharedPreferences(PREFS_PRO_OPTIONS, Context.MODE_PRIVATE)
            .edit()
            .putString("saved_camera_profiles", serialized)
            .apply()
    }

    private fun updateGoogleAuthUi(account: GoogleSignInAccount?) {
        val savedFolder = driveService.getSelectedDriveFolder()
        binding.btnSelectDriveFolder?.text = if (savedFolder != null) {
            getString(R.string.chip_drive_folder, savedFolder.name)
        } else {
            getString(R.string.chip_drive_default)
        }

        if (account != null) {
            binding.btnGoogleAuth.visibility = View.GONE
            binding.txtSubtitle.text = getString(R.string.subtitle_studio)
            binding.imgGoogleAvatar.visibility = View.VISIBLE

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                binding.imgGoogleAvatar.tooltipText = account.email
            }
            if (account.photoUrl != null) {
                binding.imgGoogleAvatar.load(account.photoUrl) {
                    crossfade(true)
                    transformations(CircleCropTransformation())
                    placeholder(android.R.drawable.sym_def_app_icon)
                    error(android.R.drawable.sym_def_app_icon)
                }
            } else {
                binding.imgGoogleAvatar.setImageResource(android.R.drawable.sym_def_app_icon)
            }
        } else {
            binding.btnGoogleAuth.visibility = View.VISIBLE
            binding.btnGoogleAuth.text = getString(R.string.btn_login_drive)
            binding.txtSubtitle.text = getString(R.string.subtitle_studio)
            binding.imgGoogleAvatar.visibility = View.GONE
            binding.imgGoogleAvatar.setImageDrawable(null)
        }
    }

    private fun setupAppVersionBadge() {
        val versionName = try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pkgInfo.versionName ?: "0.3.0"
        } catch (_: Exception) {
            "0.3.0"
        }
        appVersionBaseText = "v$versionName"
        updateProBadgeUi(billingManager.isPro.value)
    }

    private fun openDriveFolderPicker() {
        // Auto-Sync & Hierarki Folder Google Drive Kustom (khusus Pro)
        if (!billingManager.isPro.value) {
            showPaywall(getString(R.string.pro_gate_drive_hierarchy))
            return
        }

        if (driveService.getSignedInAccount() == null) {
            Toast.makeText(this, getString(R.string.toast_login_drive_first), Toast.LENGTH_SHORT).show()
            googleSignInLauncher.launch(driveService.getSignInIntent())
            return
        }

        lifecycleScope.launch {
            binding.txtStatus?.text = getString(R.string.status_loading_drive_folders)
            try {
                val folders = driveService.listDriveFolders("root")
                updateSelectedCountStatus()

                val displayItems = mutableListOf(
                    getString(R.string.drive_opt_create_new),
                    getString(R.string.drive_opt_default)
                )
                displayItems.addAll(folders.map { it.name })

                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(getString(R.string.dialog_pick_drive_folder_title))
                    .setItems(displayItems.toTypedArray()) { _, which ->
                        when (which) {
                            0 -> showCreateDriveFolderDialog()
                            1 -> {
                                driveService.saveSelectedDriveFolder(null)
                                binding.btnSelectDriveFolder?.text = getString(R.string.chip_drive_default)
                                Toast.makeText(
                                    this@MainActivity,
                                    getString(R.string.toast_drive_folder_reset),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            else -> {
                                val chosen = folders[which - 2]
                                driveService.saveSelectedDriveFolder(chosen)
                                binding.btnSelectDriveFolder?.text =
                                    getString(R.string.chip_drive_folder, chosen.name)
                                Toast.makeText(
                                    this@MainActivity,
                                    getString(R.string.toast_drive_folder_selected, chosen.name),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton(getString(R.string.btn_cancel), null)
                    .show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_drive_folders_failed, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
                updateSelectedCountStatus()
            }
        }
    }

    private fun showCreateDriveFolderDialog() {
        val density = resources.displayMetrics.density
        val horizontalPadding = (24 * density).toInt()
        val topPadding = (12 * density).toInt()
        val cornerRadius = 12f * density

        val textInputLayout = com.google.android.material.textfield.TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = getString(R.string.dialog_create_drive_hint)
            endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_CLEAR_TEXT
            setStartIconDrawable(android.R.drawable.ic_menu_add)
            setBoxCornerRadii(cornerRadius, cornerRadius, cornerRadius, cornerRadius)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inputName = com.google.android.material.textfield.TextInputEditText(textInputLayout.context).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            maxLines = 1
            isSingleLine = true
        }
        textInputLayout.addView(inputName)

        val container = FrameLayout(this).apply {
            setPadding(horizontalPadding, topPadding, horizontalPadding, 0)
            addView(textInputLayout)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_create_drive_title))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_create_and_select), null)
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .create()

        dialog.setOnShowListener {
            inputName.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (textInputLayout.error != null) textInputLayout.error = null
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })

            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = inputName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    textInputLayout.error = getString(R.string.dialog_create_drive_hint)
                    return@setOnClickListener
                }

                dialog.dismiss()
                lifecycleScope.launch {
                    try {
                        binding.txtStatus?.text =
                            getString(R.string.status_creating_drive_folder, name)
                        val created = driveService.createFolder(name, "root")
                        driveService.saveSelectedDriveFolder(created)
                        binding.btnSelectDriveFolder?.text =
                            getString(R.string.chip_drive_folder, created.name)
                        updateSelectedCountStatus()
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_drive_folder_created, created.name),
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (e: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_drive_folder_create_failed, e.message ?: ""),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

            inputName.requestFocus()
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
        }

        dialog.show()
    }

    private fun showOpenSortedResultDialog() {
        val options = mutableListOf(getString(R.string.result_opt_local, lastLocalSortedRelPath))
        val driveFolderId = lastDriveSortedFolderId

        if (!driveFolderId.isNullOrBlank()) {
            options.add(getString(R.string.result_opt_drive))
            options.add(getString(R.string.result_opt_show_qr))
            options.add(getString(R.string.result_opt_copy_drive_link))
            options.add(getString(R.string.result_opt_share_drive_link))
        }

        if (options.size == 1) {
            openLocalSortedFolder(lastLocalSortedRelPath)
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.dialog_open_result_title))
                .setItems(options.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> openLocalSortedFolder(lastLocalSortedRelPath)
                        1 -> openGoogleDriveFolder(driveFolderId!!)
                        2 -> generateAndShareDriveLink(driveFolderId!!, shareViaIntent = false, showQr = true)
                        3 -> generateAndShareDriveLink(driveFolderId!!, shareViaIntent = false)
                        4 -> generateAndShareDriveLink(driveFolderId!!, shareViaIntent = true)
                    }
                }
                .setNegativeButton(getString(R.string.btn_close), null)
                .show()
        }
    }

    private fun generateAndShareDriveLink(
        folderId: String,
        shareViaIntent: Boolean,
        showQr: Boolean = false
    ) {
        lifecycleScope.launch {
            binding.txtStatus?.text = getString(R.string.status_generating_drive_link)
            try {
                val shareUrl = driveService.makeFolderShareableAndGetLink(folderId)
                updateSelectedCountStatus()

                // Tetap salin ke clipboard otomatis sebagai cadangan
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("LensDrop Drive Link", shareUrl))

                when {
                    showQr -> showDriveQrCodeDialog(shareUrl)
                    shareViaIntent -> {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "LensDrop Photo Gallery")
                            putExtra(Intent.EXTRA_TEXT, shareUrl)
                        }
                        startActivity(
                            Intent.createChooser(sendIntent, getString(R.string.chooser_share_drive_link))
                        )
                    }
                    else -> {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_drive_link_copied),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                updateSelectedCountStatus()
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_drive_link_failed, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showDriveQrCodeDialog(shareUrl: String) {
        val d = resources.displayMetrics.density
        val qrSizePx = (240 * d).toInt()
        val qrBitmap = com.indodevstudio.lensdrop.utils.QrCodeGenerator.generate(shareUrl, qrSizePx)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((24 * d).toInt(), (16 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
        }

        val cardWrapper = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 16f * d
            setCardBackgroundColor(Color.WHITE)
            cardElevation = 2f * d
            setContentPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())
        }

        val imgQr = android.widget.ImageView(this).apply {
            setImageBitmap(qrBitmap)
            layoutParams = ViewGroup.LayoutParams(qrSizePx, qrSizePx)
        }
        cardWrapper.addView(imgQr)

        val txtHint = TextView(this).apply {
            text = getString(R.string.dialog_drive_qr_hint)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, (12 * d).toInt(), 0, (4 * d).toInt())
        }

        val txtUrl = TextView(this).apply {
            text = shareUrl
            textSize = 11.5f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            maxLines = 2
        }

        container.addView(cardWrapper)
        container.addView(txtHint)
        container.addView(txtUrl)

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_drive_qr_title))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_share_link)) { _, _ ->
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "LensDrop Photo Gallery")
                    putExtra(Intent.EXTRA_TEXT, shareUrl)
                }
                startActivity(
                    Intent.createChooser(sendIntent, getString(R.string.chooser_share_drive_link))
                )
            }
            .setNeutralButton(getString(R.string.btn_copy_link)) { _, _ ->
                Toast.makeText(
                    this,
                    getString(R.string.toast_drive_link_copied),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(getString(R.string.btn_close), null)
            .show()
    }

    private fun openLocalSortedFolder(relativePath: String) {
        val encodedDocPath = Uri.encode(relativePath)
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/document/primary:$encodedDocPath")

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(treeUri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val galleryIntent = Intent(Intent.ACTION_VIEW).apply {
                    type = "image/*"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(galleryIntent)
                Toast.makeText(
                    this,
                    getString(R.string.toast_saved_at, relativePath),
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.toast_folder_location, relativePath),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openGoogleDriveFolder(folderId: String) {
        val driveUri = Uri.parse("https://drive.google.com/drive/folders/$folderId")
        val intent = Intent(Intent.ACTION_VIEW, driveUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.toast_no_drive_app), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        val currentAccount = driveService.getSignedInAccount()
        billingManager.setBoundAccount(currentAccount?.email ?: currentAccount?.id)
        billingManager.startConnection()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        val activeSources = sources.toList()
        Thread {
            activeSources.forEach {
                try {
                    it.disconnect()
                } catch (_: Exception) {
                }
            }
        }.start()
        billingManager.endConnection()
    }

    fun applyBatchEditToSelected(
        sourceSettings: PhotoEditSettings,
        includeOrientation: Boolean
    ) {
        val targetPhotos = allMediaItems.filter { item ->
            item.isSelected &&
                    !item.mediaType.equals("Video", ignoreCase = true) &&
                    !ProFeatureConfig.isRawFile(item.fileName)
        }

        if (!billingManager.isPro.value && targetPhotos.size > ProFeatureConfig.FREE_MAX_BATCH_EDIT_FILES) {
            showPaywall(
                getString(
                    R.string.pro_gate_batch_edit_limit,
                    ProFeatureConfig.FREE_MAX_BATCH_EDIT_FILES
                )
            )
            return
        }

        for (item in targetPhotos) {
            item.editSettings = sourceSettings.copyToTarget(
                targetExisting = item.editSettings,
                includeOrientation = includeOrientation
            )
            val visibleIdx = visibleMediaItems.indexOf(item)
            if (visibleIdx >= 0) {
                mediaAdapter.notifyItemChanged(visibleIdx)
            }
        }

        updateSelectedCountStatus()
        Toast.makeText(
            this,
            getString(R.string.toast_batch_edit_applied, targetPhotos.size),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun ensureDefaultEnglishLocale() {
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        if (currentLocales.isEmpty) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}