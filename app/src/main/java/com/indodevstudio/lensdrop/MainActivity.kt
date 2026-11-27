package com.indodevstudio.lensdrop

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import coil.load
import coil.transform.CircleCropTransformation
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.common.api.ApiException
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.indodevstudio.lensdrop.databinding.ActivityMainBinding
import com.indodevstudio.lensdrop.models.CameraMediaItem
import com.indodevstudio.lensdrop.services.*
import com.indodevstudio.lensdrop.ui.MediaGridAdapter
import com.indodevstudio.lensdrop.ui.PhotoEditorBottomSheet
import com.indodevstudio.lensdrop.ui.SettingsBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val sources = mutableListOf<ICameraSource>()
    private val allMediaItems = mutableListOf<CameraMediaItem>()
    private val visibleMediaItems = mutableListOf<CameraMediaItem>()
    private lateinit var mediaAdapter: MediaGridAdapter

    private lateinit var sorterService: MediaSorterService
    private val editorService = PhotoEditorService()
    private lateinit var driveService: GoogleDriveSyncService
    private var suppressSpinnerSelection = false

    // Simpan lokasi hasil sortir terakhir untuk tombol "Result" / "Hasil"
    private var lastLocalSortedRelPath: String = "Pictures/LensDrop"
    private var lastDriveSortedFolderId: String? = null

    companion object {
        private const val ACTION_USB_PERMISSION = "com.indodevstudio.lensdrop.USB_PERMISSION"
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

        setupAppVersionBadge()
        setupListeners()
        refreshSourceSpinner()
        updateGoogleAuthUi(driveService.getSignedInAccount())
        scanUsbCameras()
    }

    private fun setupListeners() {
        binding.btnScanCamera.setOnClickListener { scanUsbCameras() }
        binding.btnPickFolder.setOnClickListener { openFolderLauncher.launch(null) }
        binding.btnEmptyFolder.setOnClickListener { openFolderLauncher.launch(null) }
        binding.btnEmptyWifi.setOnClickListener { showWifiCameraDialog() }
        binding.btnStartProcess.setOnClickListener { startBatchExport() }

        binding.btnSettings.setOnClickListener {
            SettingsBottomSheet(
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
                            updateGoogleAuthUi(null)
                        }
                    }
                    .show()
            }
        }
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
        binding.txtStatus?.text =
            getString(R.string.status_selected_count, selectedCount, allMediaItems.size)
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
        val inputIp = EditText(this).apply {
            hint = getString(R.string.dialog_wifi_hint)
            setText("192.168.1.2")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_wifi_title))
            .setMessage(getString(R.string.dialog_wifi_msg))
            .setView(inputIp)
            .setPositiveButton(getString(R.string.btn_connect)) { _, _ ->
                val ip = inputIp.text.toString().trim()
                if (ip.isNotEmpty()) {
                    val wifiSource = WifiPtpIpCameraSource(ip)
                    sources.removeAll { it.connectionType == "Wi-Fi" }
                    sources.add(wifiSource)
                    selectSourceInSpinner(sources.lastIndex)
                    loadMediaFromSource(wifiSource)
                }
            }
            .setNeutralButton(getString(R.string.btn_auto_scan_wifi)) { _, _ ->
                lifecycleScope.launch {
                    binding.txtStatus?.text = getString(R.string.status_searching_wifi)
                    val ips = WifiPtpIpCameraSource.discoverCamerasOnWifi()
                    if (ips.isEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_wifi_not_detected),
                            Toast.LENGTH_SHORT
                        ).show()
                        binding.txtStatus?.text = getString(R.string.status_wifi_not_found)
                    } else {
                        val wifiSource = WifiPtpIpCameraSource(ips.first())
                        sources.removeAll { it.connectionType == "Wi-Fi" }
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
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_read_media_failed, e.message ?: ""),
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

    private fun openPhotoEditor(item: CameraMediaItem, position: Int) {
        val activeSource = getActiveSource() ?: return
        val isVideo = item.mediaType.equals("Video", ignoreCase = true)

        lifecycleScope.launch {
            binding.txtStatus?.text = if (isVideo) {
                getString(R.string.status_preparing_video, item.fileName)
            } else {
                getString(R.string.status_preparing_photo, item.fileName)
            }

            try {
                // Untuk video dari Folder Lokal (content://), bisa langsung diputar tanpa menyalin ke cache
                if (isVideo && item.id.startsWith("content://")) {
                    updateSelectedCountStatus()
                    showVideoPreviewDialog(item.fileName, Uri.parse(item.id))
                    return@launch
                }

                val localPath = item.localCachedPath ?: run {
                    val stagingDir = File(cacheDir, "LensDrop_Staging")
                    val downloaded = activeSource.downloadFile(item, stagingDir)
                    item.localCachedPath = downloaded.absolutePath
                    mediaAdapter.notifyItemChanged(position)
                    downloaded.absolutePath
                }

                updateSelectedCountStatus()

                if (isVideo) {
                    showVideoPreviewDialog(item.fileName, Uri.fromFile(File(localPath)))
                } else {
                    PhotoEditorBottomSheet(item, localPath) { updatedSettings ->
                        item.editSettings = updatedSettings
                        mediaAdapter.notifyItemChanged(position)
                    }.show(supportFragmentManager, "PhotoEditorBottomSheet")
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_preview_failed, e.message ?: ""),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showVideoPreviewDialog(title: String, videoUri: Uri) {
        val isDeviceLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val density = resources.displayMetrics.density

        // Batas area video agar Judul, ControlsBar (48dp), dan Tombol Tutup selalu muat di layar
        val maxVideoWidth = if (isDeviceLandscape) (screenW * 0.65f).toInt() else (screenW * 0.84f).toInt()
        val maxVideoHeight = if (isDeviceLandscape) (screenH * 0.42f).toInt() else (screenH * 0.48f).toInt()

        val handler = Handler(Looper.getMainLooper())
        var rawVideoW = 0
        var rawVideoH = 0

        // Baca dimensi asli termasuk orientasi rotasi video (90/270 derajat)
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

        // Custom VideoView yang menjaga aspek rasio asli video tanpa mendorong controlsBar keluar layar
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

        // Bar Kontrol Play/Pause & SeekBar dengan tinggi eksplisit (48dp) agar tidak pernah terpotong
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
        val selected = allMediaItems.filter { it.isSelected }
        if (selected.isEmpty()) {
            Toast.makeText(this, getString(R.string.toast_no_file_selected), Toast.LENGTH_SHORT).show()
            return
        }

        val activeSource = getActiveSource()
        if (activeSource == null) {
            Toast.makeText(this, getString(R.string.toast_select_source_first), Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnStartProcess.isEnabled = false
        binding.btnOpenSortedFolder.visibility = View.GONE
        binding.progressTransfer.progress = 0
        lastDriveSortedFolderId = null

        lifecycleScope.launch {
            val stagingDir = File(cacheDir, "LensDrop_Staging").apply { mkdirs() }
            var done = 0

            for (item in selected) {
                val visibleIdx = visibleMediaItems.indexOf(item)
                try {
                    binding.txtStatus?.text = getString(
                        R.string.status_batch_fetching,
                        done + 1,
                        selected.size,
                        item.fileName
                    )
                    var workingFile = if (item.localCachedPath != null) {
                        File(item.localCachedPath!!)
                    } else {
                        activeSource.downloadFile(item, stagingDir)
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
                            groupModel = binding.chipGroupModel.isChecked,
                            customEvent = "",
                            renameTimestamp = false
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
                } catch (e: Exception) {
                    item.status = getString(R.string.media_status_failed, e.message ?: "")
                }

                if (visibleIdx >= 0) mediaAdapter.notifyItemChanged(visibleIdx)
                done++
                binding.progressTransfer.progress = (done * 100) / selected.size
            }

            binding.txtStatus?.text = getString(R.string.status_batch_done, done, lastLocalSortedRelPath)
            binding.btnOpenSortedFolder.visibility = View.VISIBLE
            binding.btnStartProcess.isEnabled = true
        }
    }

    private fun updateGoogleAuthUi(account: GoogleSignInAccount?) {
        val savedFolder = driveService.getSelectedDriveFolder()
        binding.btnSelectDriveFolder?.text = if (savedFolder != null) {
            getString(R.string.chip_drive_folder, savedFolder.name)
        } else {
            getString(R.string.chip_drive_default)
        }

        if (account != null) {
            binding.btnGoogleAuth.text =
                account.displayName?.substringBefore(" ") ?: getString(R.string.status_connected)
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
            pkgInfo.versionName ?: "0.2.0"
        } catch (_: Exception) {
            "0.2.0"
        }
        binding.txtAppVersion.text = "v$versionName"
    }

    private fun openDriveFolderPicker() {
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
        val inputName = EditText(this).apply {
            hint = getString(R.string.dialog_create_drive_hint)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_create_drive_title))
            .setView(inputName)
            .setPositiveButton(getString(R.string.btn_create_and_select)) { _, _ ->
                val name = inputName.text.toString().trim()
                if (name.isNotEmpty()) {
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
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun showOpenSortedResultDialog() {
        val options = mutableListOf(getString(R.string.result_opt_local, lastLocalSortedRelPath))
        if (!lastDriveSortedFolderId.isNullOrBlank()) {
            options.add(getString(R.string.result_opt_drive))
        }

        if (options.size == 1) {
            openLocalSortedFolder(lastLocalSortedRelPath)
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.dialog_open_result_title))
                .setItems(options.toTypedArray()) { _, which ->
                    if (which == 0) {
                        openLocalSortedFolder(lastLocalSortedRelPath)
                    } else {
                        openGoogleDriveFolder(lastDriveSortedFolderId!!)
                    }
                }
                .setNegativeButton(getString(R.string.btn_close), null)
                .show()
        }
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

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        sources.forEach { it.disconnect() }
    }

    private fun ensureDefaultEnglishLocale() {
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        if (currentLocales.isEmpty) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }
    }
}