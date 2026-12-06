package com.dqw.nakamonrec

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import com.dqw.nakamonrec.databinding.ActivityMainBinding
import com.google.gson.Gson
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.UpdateAvailability
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private var isResetRequested = false
    private lateinit var binding: ActivityMainBinding
    private var pendingCalibrationFileName: String? = null
    private var calibrationSelectorDialog: AlertDialog? = null
    private val dataManager by lazy { BattleDataManager(this) }

    private val serviceStopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                MediaCaptureService.ACTION_SERVICE_STOPPED -> updateUI(false)
                // REC 中に戦績が保存された (分割画面で横に表示しているとき勝率・試合数を追従させる。26.12.1)
                MediaCaptureService.ACTION_HISTORY_UPDATED -> updateUI(MediaCaptureService.isRunning)
            }
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            Handler(Looper.getMainLooper()).postDelayed({
                startCaptureService(result.resultCode, result.data!!, isResetRequested)
            }, 200)
        }
    }

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            val fileName = pendingCalibrationFileName ?: return@let
            if (importImageForCalibration(it, fileName)) {
                showTopToast(getString(R.string.msg_imported))
                calibrationSelectorDialog?.dismiss()
                showCalibrationSelectorDialog() 
            } else {
                showTopToast(getString(R.string.msg_import_failed))
            }
        }
    }

    // CSVインポート用ランチャー
    private val pickCsvLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importHistoryFromCsv(it) }
    }

    // 自動エクスポートの格納先フォルダ選択 (SAF)。永続権限を取って保存し、ON なら即 1 回書き出す。
    // 「ON にしようとしたがフォルダ未設定」から来た場合は、フォルダが決まった時点で ON にする
    private var enableAutoExportAfterFolderPick = false
    private val openTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val wantEnable = enableAutoExportAfterFolderPick
        enableAutoExportAfterFolderPick = false
        if (uri != null) {
            AutoExportManager.setFolderUri(this, uri)
            if (wantEnable) AutoExportManager.setEnabled(this, true)
            if (AutoExportManager.isEnabled(this)) runAutoExportNow()
        }
        // フォルダ名・ON/OFF の表示を更新するため、開いていた設定ダイアログを作り直す
        if (calibrationSelectorDialog?.isShowing == true) {
            calibrationSelectorDialog?.dismiss()
            showCalibrationSelectorDialog()
        }
    }

    /** 自動エクスポートを今すぐ 1 回実行する (ON 直後 / フォルダ・形式の変更直後)。IO は別スレッド */
    private fun runAutoExportNow() {
        val fileName = getCurrentFileName()
        thread {
            val dm = BattleDataManager(this).apply { loadHistory(fileName) }
            val ok = AutoExportManager.exportNow(this, dm)
            runOnUiThread {
                if (ok) {
                    showTopToast("自動エクスポート: 「$fileName」を書き出しました", true)
                } else {
                    val reason = AutoExportManager.consumeFailureMessage(this) ?: ""
                    showTopToast("自動エクスポートに失敗したため OFF にしました\n$reason", true)
                    if (calibrationSelectorDialog?.isShowing == true) {
                        calibrationSelectorDialog?.dismiss()
                        showCalibrationSelectorDialog()
                    }
                }
            }
        }
    }

    private val createDocumentLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        uri?.let {
            csvContentToSave?.let { content ->
                try {
                    contentResolver.openOutputStream(it)?.use { outputStream ->
                        outputStream.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                        outputStream.write(content.toByteArray())
                    }
                    showTopToast("CSVファイルに保存しました", true)
                } catch (e: Exception) {
                    showTopToast("保存に失敗しました: ${e.message}", true)
                }
            }
        }
    }
    private var csvContentToSave: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WideScreenLayout.apply(binding.root) // 横に広い画面ではスマホ相当の幅で中央に (26.12.1)

        var currentVersionName = ""
        try {
            val pInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            currentVersionName = pInfo.versionName ?: "1.0.0"
            binding.textVersion.text = getString(R.string.app_version, currentVersionName)
        } catch (_: Exception) {
            binding.textVersion.text = getString(R.string.ver_unknown)
        }

        binding.textVersion.setOnLongClickListener {
            showDeveloperMenu(currentVersionName)
            true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        // OpenCV の初期化は NakamonApplication.onCreate で済んでいる (26.11.1)

        binding.btnToggleService.setOnClickListener {
            if (MediaCaptureService.isRunning) {
                stopCaptureService(); updateUI(false)
            } else {
                isResetRequested = false
                val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                captureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        binding.btnShowHistory.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        binding.cardCurrentFile.setOnClickListener { showFileSelectorDialog() }
        binding.btnResetHistory.setOnClickListener { showResetHistoryConfirmDialog(getCurrentFileName()) }
        binding.btnReadme.setOnClickListener { showReadmeDialog() }
        binding.btnCalibrate.setOnClickListener { showCalibrationSelectorDialog() }

        updateUI(MediaCaptureService.isRunning)
        checkForUpdates(isManual = false)

        startTitleAnimation()
    }

    private fun startTitleAnimation() {
        binding.arcTitle.animationProgress = 0.0f
        val offset = 100f * resources.displayMetrics.density
        binding.arcTitle.translationY = offset
        binding.arcTitle.alpha = 0f

        val delay = 400L // 起動後の待機時間

        // 進捗（アーチの回転）
        ObjectAnimator.ofFloat(binding.arcTitle, "animationProgress", 0.0f, 1.0f).apply {
            duration = 1200
            startDelay = delay
            interpolator = OvershootInterpolator(0.8f)
            start()
        }

        // 移動
        ObjectAnimator.ofFloat(binding.arcTitle, "translationY", offset, 0f).apply {
            duration = 1000
            startDelay = delay
            interpolator = DecelerateInterpolator()
            start()
        }

        // フェードイン
        ObjectAnimator.ofFloat(binding.arcTitle, "alpha", 0f, 1f).apply {
            duration = 800
            startDelay = delay
            start()
        }
    }

    private fun checkForUpdates(isManual: Boolean) {
        // Play In-App Update API で更新有無を確認する。GitHub Releases チェックは
        // ストア一本化 (2026-08-15, 案B: GitHub APK 配布は廃止) に伴い撤去した。
        // Play 外インストール (旧 GitHub APK 等) では更新なし/失敗扱いになるため、
        // 手動チェック時のみ結果をトーストで通知する。
        val manager = AppUpdateManagerFactory.create(this)
        manager.appUpdateInfo
            .addOnSuccessListener { info ->
                if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
                    // Play からは versionCode しか取れない (versionName は不可)。
                    // 抑止キーも versionCode 文字列で持つ
                    val availableVersion = info.availableVersionCode().toString()
                    // 自動チェック時のみ「このバージョンを抑止」フラグを尊重する。
                    // 手動 (デバッグメニューから) のときは常にダイアログを出す。
                    if (isManual || getSuppressedUpdateVersion() != availableVersion) {
                        showUpdateDialog(availableVersion)
                    }
                } else if (isManual) {
                    showTopToast(getString(R.string.msg_latest_version))
                }
            }
            .addOnFailureListener {
                if (isManual) showTopToast(getString(R.string.msg_update_failed))
            }
    }

    private fun showUpdateDialog(suppressKey: String) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
        }
        val messageView = TextView(this).apply {
            text = getString(R.string.msg_update_desc)
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
        }
        val checkbox = android.widget.CheckBox(this).apply {
            text = "このバージョンの通知は今後表示しない"
            textSize = 12f
            setTextColor(android.graphics.Color.LTGRAY)
            val mt = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = mt }
        }
        container.addView(messageView)
        container.addView(checkbox)

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(getString(R.string.msg_update_available))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_update)) { _, _ ->
                if (checkbox.isChecked) saveSuppressedUpdateVersion(suppressKey)
                openPlayStorePage()
            }
            .setNegativeButton(getString(R.string.btn_later)) { _, _ ->
                if (checkbox.isChecked) saveSuppressedUpdateVersion(suppressKey)
            }
            .show()
    }

    // debug ビルドは packageName に ".debug" が付き Play に存在しないため、掲載 ID の定数を使う
    private fun openPlayStorePage() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, "market://details?id=${AboutActivity.PLAY_PACKAGE_ID}".toUri()))
        } catch (_: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, AboutActivity.PLAY_STORE_WEB_URL.toUri()))
        }
    }

    private fun saveSuppressedUpdateVersion(tagName: String) {
        getSharedPreferences("NakamonPrefs", MODE_PRIVATE).edit()
            .putString("suppressed_update_version", tagName).apply()
    }

    private fun getSuppressedUpdateVersion(): String? {
        return getSharedPreferences("NakamonPrefs", MODE_PRIVATE).getString("suppressed_update_version", null)
    }

    private fun clearSuppressedUpdateVersion() {
        getSharedPreferences("NakamonPrefs", MODE_PRIVATE).edit()
            .remove("suppressed_update_version").apply()
    }

    private fun showFileSelectorDialog() {
        val files = filesDir.listFiles { file -> file.extension == "json" && file.name != "monsters.json" }
        val fileNames = files?.map { it.nameWithoutExtension }?.sortedWith(FileNameOrder.byName)?.toTypedArray() ?: arrayOf()
        
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("ファイルを選択")
            .setView(root)
            .create()

        // ダイアログ背景は常にダーク (#252525) なので、文字色は端末のライト/ダーク設定に依らず白に固定する
        // (simple_list_item_1 やボタンの既定色はアプリテーマ由来で、ライトモードでは黒くなり見えなくなる。ビーフ指摘 2026-11-03)
        if (fileNames.isNotEmpty()) {
            val listView = android.widget.ListView(this).apply {
                adapter = object : android.widget.ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_list_item_1, fileNames) {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val v = super.getView(position, convertView, parent)
                        (v as? TextView)?.setTextColor(Color.WHITE)
                        return v
                    }
                }
                // ファイルが多い場合に備えて高さを調整（重み付け）
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                setOnItemClickListener { _, _, idx, _ ->
                    dialog.dismiss()
                    showFileActionDialog(fileNames[idx])
                }
            }
            root.addView(listView)
        } else {
            val emptyText = TextView(this).apply {
                text = "保存されたファイルがありません。"
                setPadding(50, 50, 50, 50)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            root.addView(emptyText)
        }

        // カスタムボタンエリア (4つのボタンを横並び)
        val buttonBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 8)
        }
        val btnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        
        fun createBtn(label: String, onClick: () -> Unit) = android.widget.Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 10f
            setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE)  // 他ダイアログのボタン (NakamonRec.Dialog.Button) と同じ白。ライトモード対策
            setOnClickListener { onClick() }
        }

        buttonBar.addView(createBtn(getString(R.string.btn_new_file)) { dialog.dismiss(); showCreateFileDialog() }, btnParams)
        buttonBar.addView(createBtn(getString(R.string.btn_merge_files)) { dialog.dismiss(); showMergeSelectorDialog() }, btnParams)
        buttonBar.addView(createBtn(getString(R.string.btn_import_csv_short)) { dialog.dismiss(); pickCsvLauncher.launch("text/*") }, btnParams)
        buttonBar.addView(createBtn(getString(R.string.btn_close)) { dialog.dismiss() }, btnParams)
        
        root.addView(buttonBar)
        dialog.show()
    }

    private fun showMergeSelectorDialog() {
        val files = filesDir.listFiles { file -> file.extension == "json" && file.name != "monsters.json" }
        val fileNames = files?.map { it.nameWithoutExtension }?.sortedWith(FileNameOrder.byName)?.toTypedArray() ?: arrayOf()
        if (fileNames.isEmpty()) {
            showTopToast("マージできるファイルがありません")
            return
        }

        val checkedItems = BooleanArray(fileNames.size) { false }
        val selectedFiles = mutableListOf<String>()

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.title_merge_files)
            .setMultiChoiceItems(fileNames, checkedItems) { _, which, isChecked ->
                if (isChecked) selectedFiles.add(fileNames[which])
                else selectedFiles.remove(fileNames[which])
            }
            .setPositiveButton(R.string.btn_execute_merge) { _, _ ->
                if (selectedFiles.size < 2) {
                    showTopToast(getString(R.string.msg_select_two_files))
                } else {
                    showMergeNameDialog(selectedFiles)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showMergeNameDialog(selectedFiles: List<String>) {
        val editText = EditText(this).apply {
            setText("merged_${SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())}")
            selectAll()
        }
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.label_merge_new_name)
            .setView(editText)
            .setPositiveButton("実行") { _, _ ->
                val newName = editText.text.toString()
                if (isValidFileName(newName)) {
                    performMerge(selectedFiles, newName)
                } else {
                    showTopToast("ファイル名が無効です")
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun performMerge(selectedFiles: List<String>, newName: String) {
        thread {
            try {
                // 戦績・GP 記録とも timestamp 重複はスキップ (iOS FileMergeView と同方式に統一、26.10.1)
                val allRecords = mutableListOf<BattleRecord>()
                val seenTimestamps = HashSet<String>()
                val allGP = mutableListOf<GrandPrixRecord>()
                val seenGPTimestamps = HashSet<String>()
                val gson = Gson()
                selectedFiles.forEach { fileName ->
                    val file = File(filesDir, "$fileName.json")
                    if (file.exists()) {
                        val json = file.readText()
                        val history = gson.fromJson(json, BattleHistory::class.java)
                        history.records.forEach { if (seenTimestamps.add(it.timestamp)) allRecords.add(it) }
                        // GP 記録もマージ対象 (26.9.1 までは records しか集めず GP が消えていた)。
                        // 複数大会の合流はユーザー意図として許容し、大会間ギャップを含む 1 本の時系列になる
                        history.grandPrixRecords?.forEach { if (seenGPTimestamps.add(it.timestamp)) allGP.add(it) }
                    }
                }

                // 時系列（timestamp）でソート
                allRecords.sortBy { it.timestamp }
                allGP.sortBy { it.timestamp }

                val newHistory = BattleHistory(
                    totalWins = allRecords.count { it.result == "WIN" },
                    totalLosses = allRecords.count { it.result == "LOSE" },
                    records = allRecords.toMutableList(),
                    grandPrixRecords = if (allGP.isEmpty()) null else allGP.toMutableList()
                )

                val newFile = File(filesDir, "$newName.json")
                newFile.writeText(gson.toJson(newHistory))

                Handler(Looper.getMainLooper()).post {
                    showTopToast(getString(R.string.msg_merge_success, newName, allRecords.size), true)
                    saveCurrentFileName(newName)
                    refreshServiceAndUI()
                }
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    showTopToast(getString(R.string.msg_merge_failed, e.message ?: "Unknown"))
                }
            }
        }
    }

    private fun importHistoryFromCsv(uri: Uri) {
        try {
            var csvFileName = "imported_record"
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst()) csvFileName = cursor.getString(nameIndex).substringBeforeLast(".")
            }
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return
            // ヘッダ行探索方式 (iOS と同一)。旧実装の drop(5) 固定オフセットは撤去 (26.10.1)。
            // 戦績と GP 記録の両方を読み、どちらか 1 件でもあれば取り込む
            val decoded = CsvSupport.decodeAll(content)
            if (decoded.records.isEmpty() && decoded.grandPrixRecords.isEmpty()) {
                showTopToast("CSV から戦績を 1 件も読み取れませんでした", true); return
            }

            val dm = dataManager.apply { currentFileName = csvFileName; resetHistory() }
            decoded.records.forEach { r ->
                dm.normalizeNames(r)   // CSV 内の略称 (旧名) を正式名称へ
                dm.history.records.add(r)
                if (r.result == "WIN") dm.history.totalWins++ else dm.history.totalLosses++
            }
            if (decoded.grandPrixRecords.isNotEmpty()) {
                dm.history.grandPrixRecords = decoded.grandPrixRecords.toMutableList()
            }
            dm.saveHistory(); saveCurrentFileName(csvFileName); refreshServiceAndUI()
            val gpNote = if (decoded.grandPrixRecords.isEmpty()) "" else " (グランプリ記録 ${decoded.grandPrixRecords.size} 件を含む)"
            showTopToast("「$csvFileName.json」として${decoded.records.size}件をインポートしました$gpNote", true)
        } catch (e: Exception) { showTopToast("インポートに失敗しました: ${e.message}", true) }
    }

    private fun showFileActionDialog(fileName: String) {
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog).setTitle("ファイル操作: $fileName")
            .setItems(arrayOf("このファイルを使用する", "名前を変更する", "削除する", "CSVにエクスポート")) { _, idx ->
                when (idx) {
                    0 -> { saveCurrentFileName(fileName); showTopToast(getString(R.string.file_switched_toast, fileName)); refreshServiceAndUI() }
                    1 -> showRenameDialog(fileName); 2 -> showDeleteConfirmDialog(fileName); 3 -> exportHistoryToCsv(fileName)
                }
            }.show()
    }

    private fun exportHistoryToCsv(fileName: String) {
        val dm = dataManager.apply { loadHistory(fileName) }
        // フォーマットは CsvSupport に集約 (GP セクション対応、26.10.1)
        csvContentToSave = CsvSupport.encode(dm.history); createDocumentLauncher.launch("${fileName}_${SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())}.csv")
    }

    private fun showCalibrationSelectorDialog() {
        val titles = arrayOf("パーティ選択画面", "VS画面", "勝利画面", "敗北画面"); val fileNames = arrayOf("base_party.png", "base_vs.png", "base_win.png", "base_lose.png"); val modes = arrayOf("party", "vs", "win", "lose")
        val container = LinearLayout(this).apply { 
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 20)
            setBackgroundColor(0xFF222222.toInt()) // 背景をダークに固定
        }

        // キャプチャー画面の校正 見出し
        container.addView(TextView(this).apply { 
            text = "キャプチャー画面の校正"
            setPadding(0, 10, 0, 20) 
            textSize = 18f 
            setTextColor(Color.WHITE) 
            setTypeface(null, Typeface.BOLD) 
        })

        for (i in titles.indices) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 10, 0, 10); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setBackgroundResource(android.R.drawable.list_selector_background) }
            val thumb = ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(120, 120); scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF333333.toInt())
                val file = File(filesDir, fileNames[i]); if (file.exists()) setImageBitmap(BitmapFactory.decodeFile(file.absolutePath)) else setImageResource(android.R.drawable.ic_menu_gallery)
            }
            row.addView(thumb); row.addView(TextView(this).apply { text = titles[i]; setPadding(20, 0, 0, 0); textSize = 16f; setTextColor(0xFFFFFFFF.toInt()) })
            row.setOnClickListener {
                AlertDialog.Builder(this@MainActivity, R.style.Theme_NakamonRec_Dialog).setTitle(titles[i]).setItems(arrayOf("画像をインポート", "画像を削除", "校正を開始")) { _, idx ->
                    when (idx) {
                        0 -> {
                            pendingCalibrationFileName = fileNames[i]
                            if (modes[i] == "party") {
                                // パーティ選択のみ、ピッカーを開く前に注意ダイアログを必ず挟む。
                                // フォーカスなしスクショのインポートが「パーティ選択が認識しない」
                                // 問い合わせの最頻出原因で、README の注意書きだけでは読まれないため (2026-08-14)。
                                // 文字だけでは読まれないため、正しいスクショ (水色枠付き) の見本画像を添える (2026-10-30)
                                val dp = resources.displayMetrics.density
                                val noticeView = LinearLayout(this@MainActivity).apply {
                                    orientation = LinearLayout.VERTICAL
                                    setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), 0)
                                    addView(ImageView(this@MainActivity).apply {
                                        setImageResource(R.drawable.party_import_sample)
                                        adjustViewBounds = true
                                        scaleType = ImageView.ScaleType.FIT_CENTER
                                    })
                                    addView(TextView(this@MainActivity).apply {
                                        text = "見本: パーティを選択して水色の枠が付いた状態"
                                        textSize = 12f
                                        setTextColor(0xFFF07A72.toInt())
                                        setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
                                    })
                                    addView(TextView(this@MainActivity).apply {
                                        text = "パーティ1〜3のどれかを選択した状態 (フォーカスの水色枠が付いた状態) で、一覧をスクロールせずに撮ったスクリーンショットを使ってください。\n選択していないスクショではパーティを正常に識別できません。"
                                        textSize = 14f
                                        setTextColor(0xFFFFFFFF.toInt())
                                    })
                                }
                                AlertDialog.Builder(this@MainActivity, R.style.Theme_NakamonRec_Dialog)
                                    .setTitle("インポート前の確認")
                                    .setView(noticeView)
                                    .setPositiveButton("画像を選ぶ") { _, _ -> pickImageLauncher.launch("image/*") }
                                    .setNegativeButton("キャンセル", null)
                                    .show()
                            } else {
                                pickImageLauncher.launch("image/*")
                            }
                        }
                        1 -> { if (File(filesDir, fileNames[i]).exists()) showDeleteImageConfirmDialog(fileNames[i]) }
                        2 -> { if (File(filesDir, fileNames[i]).exists()) startActivity(Intent(this@MainActivity, CalibrationActivity::class.java).apply { putExtra("EXTRA_MODE", modes[i]); putExtra("EXTRA_FILE_NAME", fileNames[i]) }) else showTopToast("先に画像をインポートしてください") }
                    }
                }.show()
            }
            container.addView(row)
        }

        // 解析モード設定の見出し
        container.addView(TextView(this).apply { 
            text = "モンスター識別の解析モード設定"
            setPadding(0, 40, 0, 20) 
            textSize = 18f 
            setTextColor(Color.WHITE) 
            setTypeface(null, Typeface.BOLD) 
        })
        
        // iOS の UserSettingsSheet と同じ Toggle (Switch) パターン:
        //   1 行目: 軽負荷モード切替 Switch
        //   2 行目: 対象モンスター (N 体) 一覧編集 (チェブロン付き行)
        val recIsActive = MediaCaptureService.isRunning

        // === Row 1: 軽負荷モード Switch ===
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 20)
        }
        val modeIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(120, 120)
            setImageResource(android.R.drawable.ic_lock_power_off)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(if (dataManager.analysisMode == "light") Color.parseColor("#F09199") else Color.GRAY)
        }
        val modeTextContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val modeStatusText = TextView(this).apply {
            text = "軽負荷モード (指定モンスターのみ)"
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        modeTextContainer.addView(modeStatusText)
        val modeSwitch = androidx.appcompat.widget.SwitchCompat(this).apply {
            isChecked = dataManager.analysisMode == "light"
            isEnabled = !recIsActive
        }
        modeRow.addView(modeIcon)
        modeRow.addView(modeTextContainer)
        modeRow.addView(modeSwitch)

        // === Row 2: 対象モンスター一覧 (Picker) ===
        val pickerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 20)
            isClickable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
        }
        val pickerIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(120, 120)
            setImageResource(android.R.drawable.ic_menu_manage)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(Color.GRAY)
        }
        val pickerLabel = TextView(this).apply {
            text = "対象モンスター (${dataManager.lightModeMonsters.size} 体)"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(20, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pickerChevron = TextView(this).apply {
            text = "›"
            textSize = 24f
            setTextColor(Color.GRAY)
            setPadding(0, 0, 10, 0)
        }
        pickerRow.addView(pickerIcon)
        pickerRow.addView(pickerLabel)
        pickerRow.addView(pickerChevron)
        pickerRow.setOnClickListener {
            if (recIsActive) {
                android.widget.Toast.makeText(
                    this,
                    "REC 中は解析モードを変更できません。\nREC を停止してから変更してください。",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } else {
                showMonsterFilterDialog()
            }
        }

        // Switch change handler (REC active ガード)
        modeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (recIsActive) return@setOnCheckedChangeListener
            dataManager.analysisMode = if (isChecked) "light" else "normal"
            dataManager.saveAnalysisSettings()
            modeIcon.setColorFilter(if (isChecked) Color.parseColor("#F09199") else Color.GRAY)
            // 軽負荷 ON 時は対象モンスター行 (下の Picker) からユーザーが手動で開く
            // iOS と挙動を揃えるため、自動でフィルタダイアログは開かない
        }

        // REC 中表示: 両行をグレーアウト + 注意文
        if (recIsActive) {
            modeRow.alpha = 0.4f
            pickerRow.alpha = 0.4f
            val hintText = TextView(this).apply {
                text = "REC 中は解析モードを変更できません。REC を停止してから変更してください。"
                textSize = 12f
                setTextColor(Color.parseColor("#FF9090"))
                setPadding(0, 10, 0, 0)
            }
            container.addView(modeRow)
            container.addView(pickerRow)
            container.addView(hintText)
        } else {
            container.addView(modeRow)
            container.addView(pickerRow)
        }

        // === 選択パーティ逆引き (2026-11-09 設計) ===
        //   パーティ選択画面を識別できない端末 (タブレット等) 向け。ON なら味方 4 体の一致で過去の記録から
        //   パーティ番号を決める (PartyReverseLookup)。REC 中はグレーアウト (解析モードと同じ扱い)
        container.addView(TextView(this).apply {
            text = "パーティ識別"
            setPadding(0, 40, 0, 20)
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        val prlEnabled = PartyReverseLookup.isEnabled(this)
        val prlIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(120, 120)
            setImageResource(android.R.drawable.ic_popup_sync)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(if (prlEnabled) Color.parseColor("#F09199") else Color.GRAY)
        }
        val prlSwitch = androidx.appcompat.widget.SwitchCompat(this).apply {
            isChecked = prlEnabled
            isEnabled = !recIsActive
        }
        val prlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 20)
            addView(prlIcon)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(20, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MainActivity).apply { text = "選択パーティ逆引き"; textSize = 16f; setTextColor(Color.WHITE) })
                addView(TextView(this@MainActivity).apply {
                    text = "パーティ選択画面を識別できない端末向けの機能です。ON にすると、画面からの識別結果は使わず、味方 4 体が同じ並びの過去の記録 (選択中の戦績ファイル内、新しい順) からパーティ番号を決めます。見つからなければ P? になります。\n最初に P1〜P3 の戦闘を記録したら、手動でパーティ番号を割り当ててください。パーティを編集したときも、その都度割り当て直してください。"
                    textSize = 12f
                    setTextColor(Color.GRAY)
                })
            })
            addView(prlSwitch)
        }
        prlSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (recIsActive) return@setOnCheckedChangeListener
            PartyReverseLookup.setEnabled(this, isChecked)
            prlIcon.setColorFilter(if (isChecked) Color.parseColor("#F09199") else Color.GRAY)
        }
        container.addView(prlRow)
        if (recIsActive) {
            prlRow.alpha = 0.4f
            container.addView(TextView(this).apply {
                text = "REC 中は選択パーティ逆引きを変更できません。REC を停止してから変更してください。"
                textSize = 12f
                setTextColor(Color.parseColor("#FF9090"))
                setPadding(0, 10, 0, 0)
            })
        }

        // === 自動エクスポート (2026-11-02 設計) ===
        //   ON/OFF Switch / 格納先フォルダ / 格納形式 の 3 行。REC 中はグレーアウト (解析モードと同じ扱い)。
        //   ON のあいだ、戦績が保存されるたびに格納先へ 〇〇.csv / 〇〇.html を上書きする (AutoExportManager)
        container.addView(TextView(this).apply {
            text = "自動エクスポート"
            setPadding(0, 40, 0, 20)
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        val aeEnabled = AutoExportManager.isEnabled(this)
        val aeFolderName = AutoExportManager.folderDisplayName(this)
        val aeFormat = AutoExportManager.format(this)
        val aeOnColor = Color.parseColor("#F09199")

        // Row 1: ON/OFF
        val aeIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(120, 120)
            setImageResource(android.R.drawable.ic_menu_save)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(if (aeEnabled) aeOnColor else Color.GRAY)
        }
        val aeSwitch = androidx.appcompat.widget.SwitchCompat(this).apply {
            isChecked = aeEnabled
            isEnabled = !recIsActive
        }
        val aeSwitchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 20)
            addView(aeIcon)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(20, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MainActivity).apply { text = "自動エクスポート"; textSize = 16f; setTextColor(Color.WHITE) })
                addView(TextView(this@MainActivity).apply {
                    text = "戦績が記録されるたびに、選択中のファイル名 (〇〇.csv / 〇〇.html) で格納先に上書き保存します"
                    textSize = 12f
                    setTextColor(Color.GRAY)
                })
            })
            addView(aeSwitch)
        }

        // Row 2: 格納先フォルダ
        val aeFolderRow = buildSettingRow(
            android.R.drawable.ic_menu_agenda,
            "格納先フォルダ",
            aeFolderName ?: "未設定 (タップして選択)"
        ) {
            if (recIsActive) {
                showTopToast("REC 中は自動エクスポートの設定を変更できません")
            } else {
                openTreeLauncher.launch(AutoExportManager.folderUri(this))
            }
        }

        // Row 3: 格納形式
        val aeFormatRow = buildSettingRow(
            android.R.drawable.ic_menu_sort_by_size,
            "格納形式",
            aeFormat.label
        ) {
            if (recIsActive) {
                showTopToast("REC 中は自動エクスポートの設定を変更できません")
            } else {
                val formats = AutoExportManager.Format.entries
                AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                    .setTitle("格納形式")
                    .setSingleChoiceItems(formats.map { it.label }.toTypedArray(), formats.indexOf(aeFormat)) { d, which ->
                        AutoExportManager.setFormat(this, formats[which])
                        d.dismiss()
                        if (AutoExportManager.isEnabled(this)) runAutoExportNow()
                        calibrationSelectorDialog?.dismiss()
                        showCalibrationSelectorDialog()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }

        val aeStatus = TextView(this).apply {
            text = "最終書き出し: ${AutoExportManager.lastExportAt(this@MainActivity) ?: "なし"}"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(140, 0, 0, 10)
        }

        aeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (recIsActive) return@setOnCheckedChangeListener
            if (isChecked) {
                if (AutoExportManager.folderUri(this) == null) {
                    // フォルダ未設定: 選んでもらい、決まった時点で ON にする (キャンセルなら OFF のまま)
                    enableAutoExportAfterFolderPick = true
                    aeSwitch.isChecked = false
                    openTreeLauncher.launch(null)
                } else {
                    AutoExportManager.setEnabled(this, true)
                    aeIcon.setColorFilter(aeOnColor)
                    runAutoExportNow()
                }
            } else {
                AutoExportManager.setEnabled(this, false)
                aeIcon.setColorFilter(Color.GRAY)
            }
        }

        container.addView(aeSwitchRow)
        container.addView(aeFolderRow)
        container.addView(aeFormatRow)
        container.addView(aeStatus)
        if (recIsActive) {
            aeSwitchRow.alpha = 0.4f
            aeFolderRow.alpha = 0.4f
            aeFormatRow.alpha = 0.4f
            container.addView(TextView(this).apply {
                text = "REC 中は自動エクスポートの設定を変更できません。REC を停止してから変更してください。"
                textSize = 12f
                setTextColor(Color.parseColor("#FF9090"))
                setPadding(0, 10, 0, 0)
            })
        }

        // 項目が増えて (自動エクスポート追加、2026-11-02) 小さい画面では下が見切れるため、全体をスクロール可能にする
        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            setBackgroundColor(0xFF222222.toInt())
            addView(container)
        }
        calibrationSelectorDialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog).setTitle("ユーザー設定").setView(scroller).setNegativeButton("閉じる", null).show()
    }

    /** ユーザー設定ダイアログの「アイコン + タイトル + 補足 + ›」の 1 行 (対象モンスター行と同じ見た目) */
    private fun buildSettingRow(iconRes: Int, title: String, subtitle: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 20)
            isClickable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            addView(ImageView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(120, 120)
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setColorFilter(Color.GRAY)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(20, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MainActivity).apply { text = title; textSize = 16f; setTextColor(Color.WHITE) })
                addView(TextView(this@MainActivity).apply { text = subtitle; textSize = 12f; setTextColor(Color.GRAY) })
            })
            addView(TextView(this@MainActivity).apply {
                text = "›"
                textSize = 24f
                setTextColor(Color.GRAY)
                setPadding(0, 0, 10, 0)
            })
            setOnClickListener { onClick() }
        }
    }

    private fun showMonsterFilterDialog() {
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
            setBackgroundColor(0xFF222222.toInt()) // 背景をダークに固定
        }

        val countText = TextView(this).apply {
            text = "選択モンスター数：${dataManager.lightModeMonsters.size}体"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            setPadding(20, 0, 0, 10)
        }
        rootLayout.addView(countText)

        val grid = GridView(this).apply {
            numColumns = 4
            horizontalSpacing = 10
            verticalSpacing = 10
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rootLayout.addView(grid)
        
        val monsters = dataManager.monsterMaster
        val adapter = object : BaseAdapter() {
            override fun getCount() = monsters.size
            override fun getItem(p0: Int): MonsterData = monsters[p0]
            override fun getItemId(p0: Int) = p0.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val monster = getItem(position)
                // GridView の列幅で正方形になる FrameLayout (戦績画面のサムネと統一)
                val frame = object : FrameLayout(this@MainActivity) {
                    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                        super.onMeasure(widthSpec, widthSpec)
                    }
                }
                val img = ImageView(this@MainActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    // 他のサムネと統一: 正方形 + CENTER_CROP + 6dp 角丸
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    alpha = if (dataManager.lightModeMonsters.contains(monster.name)) 1.0f else 0.3f
                    val cornerRadiusPx = 6 * resources.displayMetrics.density
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                        }
                    }
                    clipToOutline = true
                    try {
                        assets.open("templates/${monster.fileName}").use { setImageBitmap(BitmapFactory.decodeStream(it)) }
                    } catch (_: Exception) {}
                }
                frame.addView(img)
                
                if (dataManager.lightModeMonsters.contains(monster.name)) {
                    val check = TextView(this@MainActivity).apply {
                        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { 
                            gravity = Gravity.BOTTOM or Gravity.END
                            setMargins(0, 0, 4, 4)
                        }
                        text = "✅"
                        textSize = 20f
                    }
                    frame.addView(check)
                }

                frame.setOnClickListener {
                    if (dataManager.lightModeMonsters.contains(monster.name)) {
                        dataManager.lightModeMonsters.remove(monster.name)
                    } else {
                        dataManager.lightModeMonsters.add(monster.name)
                    }
                    countText.text = "選択モンスター数：${dataManager.lightModeMonsters.size}体"
                    dataManager.saveAnalysisSettings()
                    notifyDataSetChanged()
                }
                return frame
            }
        }
        grid.adapter = adapter
        
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("軽負荷モード: 解析対象の選択")
            .setView(rootLayout)
            .setNeutralButton("デフォルト") { _, _ ->
                try {
                    val targetJson = assets.open("target_monsters.json").bufferedReader().use { it.readText() }
                    val defaultTargets = Gson().fromJson(targetJson, Array<MonsterData>::class.java)
                    dataManager.lightModeMonsters.clear()
                    dataManager.lightModeMonsters.addAll(defaultTargets.map { it.name })
                    dataManager.saveAnalysisSettings()
                    showMonsterFilterDialog() // ダイアログを再描画
                } catch (e: Exception) {
                    showTopToast("デフォルト値の読み込みに失敗しました")
                }
            }
            .setPositiveButton("確定", null)
            .show()
    }

    private fun showDeleteConfirmDialog(fileName: String) {
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog).setTitle("ファイルの削除").setMessage("「$fileName」を削除しますか？")
            .setPositiveButton("削除") { _, _ -> if (File(filesDir, "$fileName.json").delete()) { showTopToast("削除しました"); if (getCurrentFileName() == fileName) saveCurrentFileName("default_record"); refreshServiceAndUI() } }.setNegativeButton("キャンセル", null).show()
    }

    private fun showResetHistoryConfirmDialog(fileName: String) {
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog).setTitle("データのクリア").setMessage("「$fileName」の戦績データをすべて削除しますか？")
            .setPositiveButton("クリア") { _, _ -> val dm = dataManager; dm.loadHistory(fileName); dm.resetHistory(); if (MediaCaptureService.isRunning) startService(Intent(this, MediaCaptureService::class.java).apply { action = MediaCaptureService.ACTION_RELOAD_HISTORY }); showTopToast("データをクリアしました"); updateUI(MediaCaptureService.isRunning) }.setNegativeButton("キャンセル", null).show()
    }

    private fun refreshServiceAndUI() {
        updateUI(MediaCaptureService.isRunning); if (MediaCaptureService.isRunning) startService(Intent(this, MediaCaptureService::class.java).apply { action = MediaCaptureService.ACTION_RELOAD_HISTORY })
    }

    private fun showDeleteImageConfirmDialog(fileName: String) {
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog).setTitle("画像を削除").setMessage("この画像を削除しますか？").setPositiveButton("削除") { _, _ -> if (File(filesDir, fileName).delete()) { showTopToast("削除しました"); calibrationSelectorDialog?.dismiss(); showCalibrationSelectorDialog() } }.setNegativeButton("キャンセル", null).show()
    }

    private fun importImageForCalibration(uri: Uri, destFileName: String): Boolean {
        return try { contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(File(filesDir, destFileName)).use { output -> input.copyTo(output) } }; true } catch (_: Exception) { false }
    }

    // About 画面 (旧 Readme ダイアログ)。iOS HelpView と同じカード構成の AboutActivity に移行 (26.10.1)
    private fun showReadmeDialog() { startActivity(Intent(this, AboutActivity::class.java)) }

    override fun onStart() { super.onStart(); ContextCompat.registerReceiver(this, serviceStopReceiver, IntentFilter(MediaCaptureService.ACTION_SERVICE_STOPPED).apply { addAction(MediaCaptureService.ACTION_HISTORY_UPDATED) }, ContextCompat.RECEIVER_NOT_EXPORTED); updateUI(MediaCaptureService.isRunning) }
    override fun onStop() { super.onStop(); unregisterReceiver(serviceStopReceiver) }
    private fun startCaptureService(resultCode: Int, data: Intent, reset: Boolean) { val serviceIntent = Intent(this, MediaCaptureService::class.java).apply { putExtra("RESULT_CODE", resultCode); putExtra("DATA", data); putExtra("RESET_STATS", reset) }; ContextCompat.startForegroundService(this, serviceIntent); updateUI(true) }
    private fun stopCaptureService() { stopService(Intent(this, MediaCaptureService::class.java)); updateUI(false) }
    override fun onResume() {
        super.onResume()
        updateUI(MediaCaptureService.isRunning)
        // グランプリモードの ON/OFF を弧文字 (NAKAMON ⇔ MONSTER / GRANDPRIX) に反映。設定画面から戻ったときも更新される
        binding.arcTitle.grandPrixMode = GrandPrixMode.isEnabled(this)
        // 自動エクスポートが REC 中に失敗して OFF になっていたら、理由を 1 回だけ知らせる
        AutoExportManager.consumeFailureMessage(this)?.let { reason ->
            AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                .setTitle("自動エクスポートを OFF にしました")
                .setMessage("格納先への書き出しに失敗しました。\n$reason\n\n格納先フォルダの権限やフォルダの有無を確認し、ユーザー設定から再度 ON にしてください。")
                .setPositiveButton("OK", null)
                .show()
        }
        // 戦績ファイルが壊れていて読めず、退避して空で開いたら 1 回だけ知らせる (26.12.1)
        BattleDataManager.consumeBrokenFileNotice()?.let { name ->
            AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                .setTitle("戦績ファイルを読み込めませんでした")
                .setMessage("「$name」のデータが壊れていたため、別名で退避して空の状態で開きました。")
                .setPositiveButton("OK", null)
                .show()
        }
    }
    private fun generateDefaultFileName(): String = "record_${SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).format(Date())}"

    private var pulseAnimation: ObjectAnimator? = null
    private fun updateUI(isRunning: Boolean) {
        if (isRunning) { binding.btnToggleService.apply { text = getString(R.string.btn_stop); backgroundTintList = ColorStateList.valueOf("#90D7EC".toColorInt()); strokeColor = ColorStateList.valueOf("#CCFFFFFF".toColorInt()) }; binding.cardCurrentFile.apply { strokeWidth = (2f * resources.displayMetrics.density).toInt(); strokeColor = "#90D7EC".toColorInt() }; startPulseAnimation() }
        else { binding.btnToggleService.apply { text = getString(R.string.btn_rec); backgroundTintList = ColorStateList.valueOf("#F09199".toColorInt()); strokeColor = ColorStateList.valueOf("#CCFFFFFF".toColorInt()) }; binding.cardCurrentFile.apply { strokeWidth = (1f * resources.displayMetrics.density).toInt(); strokeColor = "#444444".toColorInt() }; stopPulseAnimation() }
        val currentName = getCurrentFileName(); binding.textCurrentFile.text = getString(R.string.file_name_ext_format, currentName)
        val stats = dataManager.apply { loadHistory(currentName) }.getStatistics()
        binding.valTotalRateMain.text = RateFormat.percent(stats.winRate); binding.valTotalCountMain.text = getString(R.string.label_matches_format, stats.totalWins + stats.totalLosses)
        // W は recCoral 系 (REC ボタン色)、L は sideEnemy 系 (STOP ボタン色) で色分けして
        // 数字を見なくても勝敗バランスが分かるようにする (iOS 版と挙動を揃える)
        val winText = "${stats.totalWins}W"
        val loseText = "${stats.totalLosses}L"
        val combined = "$winText - $loseText"
        val span = android.text.SpannableString(combined)
        span.setSpan(android.text.style.ForegroundColorSpan("#F09199".toColorInt()),
                     0, winText.length,
                     android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(android.text.style.ForegroundColorSpan("#90D7EC".toColorInt()),
                     combined.length - loseText.length, combined.length,
                     android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        binding.valTotalWinLoseMain.text = span
    }

    private fun startPulseAnimation() { if (pulseAnimation != null) return; pulseAnimation = ObjectAnimator.ofPropertyValuesHolder(binding.btnToggleService, PropertyValuesHolder.ofFloat("scaleX", 1.0f, 1.05f), PropertyValuesHolder.ofFloat("scaleY", 1.0f, 1.05f)).apply { duration = 800; repeatCount = ObjectAnimator.INFINITE; repeatMode = ObjectAnimator.REVERSE; start() } }
    private fun stopPulseAnimation() { pulseAnimation?.cancel(); pulseAnimation = null; binding.btnToggleService.apply { scaleX = 1.0f; scaleY = 1.0f } }
    private fun getCurrentFileName(): String = getSharedPreferences("NakamonPrefs", MODE_PRIVATE).getString("last_file_name", "default_record") ?: "default_record"
    private fun saveCurrentFileName(name: String) = getSharedPreferences("NakamonPrefs", MODE_PRIVATE).edit { putString("last_file_name", name) }
    private fun isValidFileName(name: String): Boolean = name.isNotEmpty() && name.none { it in charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|', '.') }

    private fun showCreateFileDialog() {
        val editText = EditText(this).apply {
            setText(generateDefaultFileName())
            selectAll()
        }
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("新規ファイル名を入力")
            .setView(editText)
            .setPositiveButton("作成") { _, _ ->
                val newName = editText.text.toString()
                if (isValidFileName(newName)) {
                    val file = File(filesDir, "$newName.json")
                    if (file.exists()) {
                        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                            .setTitle("ファイルが既に存在します")
                            .setMessage("「$newName」は既に存在します。上書きして戦績をリセットしますか？")
                            .setPositiveButton("上書き") { _, _ ->
                                createNewFile(newName)
                            }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    } else {
                        createNewFile(newName)
                    }
                } else {
                    showTopToast("ファイル名が無効です")
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun createNewFile(name: String) {
        dataManager.apply {
            currentFileName = name
            resetHistory()
        }
        saveCurrentFileName(name)
        refreshServiceAndUI()
        showTopToast("「$name」を作成しました")
    }

    private fun showRenameDialog(oldName: String) {
        val editText = EditText(this).apply { setText(oldName); selectAll() }
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("新しい名前を入力")
            .setView(editText)
            .setPositiveButton("変更") { _, _ ->
                val newName = editText.text.toString()
                if (isValidFileName(newName) && newName != oldName) {
                    val newFile = File(filesDir, "$newName.json")
                    if (newFile.exists()) {
                        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                            .setTitle("ファイルが既に存在します")
                            .setMessage("「$newName」は既に存在します。上書き（既存のデータを消去して置換）しますか？")
                            .setPositiveButton("上書き") { _, _ ->
                                performRename(oldName, newName)
                            }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    } else {
                        performRename(oldName, newName)
                    }
                } else if (newName != oldName) {
                    showTopToast("ファイル名が無効です")
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun performRename(oldName: String, newName: String) {
        val oldFile = File(filesDir, "$oldName.json")
        val newFile = File(filesDir, "$newName.json")
        
        // 上書きの場合は先に削除
        if (newFile.exists()) {
            newFile.delete()
        }
        
        if (oldFile.renameTo(newFile)) {
            if (getCurrentFileName() == oldName) {
                saveCurrentFileName(newName)
            }
            showTopToast("名前を変更しました")
            refreshServiceAndUI()
        } else {
            showTopToast("変更に失敗しました")
        }
    }

    private fun showDeveloperMenu(currentVersion: String) {
        val suppressedVersion = getSuppressedUpdateVersion()
        val reEnableLabel = if (suppressedVersion != null) {
            "アップデート通知を再有効化 (build $suppressedVersion を抑止中)"
        } else {
            "アップデート通知を再有効化 (抑止なし)"
        }
        val options = arrayOf(
            "直近の解析ログ",
            "アプリのアップデートを確認",
            reEnableLabel,
            "マッチング閾値を調整"
        )
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("デバッグメニュー")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showFlightLog()
                    1 -> {
                        showTopToast(getString(R.string.msg_checking_update))
                        checkForUpdates(isManual = true)
                    }
                    2 -> {
                        if (suppressedVersion != null) {
                            clearSuppressedUpdateVersion()
                            showTopToast("アップデート通知を再有効化しました")
                        } else {
                            showTopToast("現在抑止されている通知はありません")
                        }
                    }
                    3 -> showThresholdAdjustDialog()
                }
            }
            .show()
    }

    /**
     * マッチング閾値 (VS / WIN / LOSE) を 0.4〜0.8 の範囲で調整するダイアログ。
     * 設定保存時に SharedPreferences に永続化 + 起動中サービスに ACTION_RELOAD_SETTINGS を送信。
     */
    private fun showThresholdAdjustDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val min = BattleAnalyzer.THRESHOLD_MIN
        val max = BattleAnalyzer.THRESHOLD_MAX
        val step = 0.05
        val steps = ((max - min) / step).toInt() // 8 (0.40〜0.80 を 0.05 刻み)

        fun toValue(progress: Int): Double = (min + progress * step).let {
            // floating-point 誤差吸収
            Math.round(it * 100) / 100.0
        }
        fun toProgress(value: Double): Int = ((value - min) / step).toInt().coerceIn(0, steps)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
        }

        val intro = TextView(this).apply {
            text = "VS / WIN / LOSE 検知の閾値を調整します ($min ～ $max)。\n値を上げると誤検知が減りますが、本来の検知も逃しやすくなります。"
            textSize = 11f
            setTextColor(android.graphics.Color.LTGRAY)
        }
        container.addView(intro)

        data class Row(val label: String, val initial: Double) {
            lateinit var valueLabel: TextView
            lateinit var seekBar: SeekBar
            var value: Double = initial
        }

        val rows = listOf(
            Row("VS 検知", dataManager.vsThreshold),
            Row("WIN 検知", dataManager.winThreshold),
            Row("LOSE 検知", dataManager.loseThreshold)
        )

        rows.forEach { row ->
            val labelRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                val mt = (16 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = mt }
            }
            val labelText = TextView(this).apply {
                text = row.label
                textSize = 13f
                setTextColor(android.graphics.Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueLabel = TextView(this).apply {
                text = String.format(Locale.US, "%.2f", row.initial)
                textSize = 13f
                setTextColor(android.graphics.Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            }
            row.valueLabel = valueLabel
            labelRow.addView(labelText)
            labelRow.addView(valueLabel)
            container.addView(labelRow)

            val seek = SeekBar(this).apply {
                this.max = steps
                progress = toProgress(row.initial)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        val v = toValue(p)
                        row.value = v
                        row.valueLabel.text = String.format(Locale.US, "%.2f", v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            row.seekBar = seek
            container.addView(seek)
        }

        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("マッチング閾値を調整")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                dataManager.saveThresholds(rows[0].value, rows[1].value, rows[2].value)
                if (MediaCaptureService.isRunning) {
                    val intent = Intent(this, MediaCaptureService::class.java).apply {
                        action = MediaCaptureService.ACTION_RELOAD_SETTINGS
                    }
                    startService(intent)
                }
                showTopToast(String.format(
                    Locale.US,
                    "閾値を保存: VS=%.2f WIN=%.2f LOSE=%.2f",
                    rows[0].value, rows[1].value, rows[2].value
                ))
            }
            .setNeutralButton("デフォルトに戻す", null) // OnShowListener で動作上書き
            .setNegativeButton(getString(R.string.btn_close), null)
            .create()

        dialog.setOnShowListener {
            // Neutral ボタンはタップしても dismiss させず、SeekBar をデフォルトに戻すだけ
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val defaults = listOf(
                    BattleAnalyzer.DEFAULT_VS_THRESHOLD,
                    BattleAnalyzer.DEFAULT_WIN_THRESHOLD,
                    BattleAnalyzer.DEFAULT_LOSE_THRESHOLD
                )
                rows.zip(defaults).forEach { (row, def) ->
                    row.value = def
                    row.seekBar.progress = toProgress(def)
                    row.valueLabel.text = String.format(Locale.US, "%.2f", def)
                }
            }
        }
        dialog.show()
    }

    private fun showFlightLog() {
        val latestLog = dataManager.readFlightLog()
        val previousLog = dataManager.readPreviousFlightLog()
        
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            setBackgroundColor(android.graphics.Color.parseColor("#111111"))
        }

        fun addSection(title: String, body: String) {
            val titleView = android.widget.TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(android.graphics.Color.WHITE)
                setPadding(0, 20, 0, 10)
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val bodyView = android.widget.TextView(this).apply {
                text = body
                textSize = 11f
                setPadding(20, 20, 20, 20)
                setBackgroundColor(android.graphics.Color.parseColor("#222222"))
                setTextColor(android.graphics.Color.LTGRAY)
                typeface = android.graphics.Typeface.MONOSPACE
            }
            container.addView(titleView)
            container.addView(bodyView)
        }

        addSection("📋 最新のログ", latestLog)
        if (previousLog != null) {
            addSection("🗂 前回のログ", previousLog)
        }

        val scrollView = android.widget.ScrollView(this).apply {
            addView(container)
        }

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("解析ログ")
            .setView(scrollView)
            .setPositiveButton("閉じる", null)
            .setNeutralButton("クリア") { _, _ ->
                dataManager.clearFlightLog()
            }
            .show()
    }

    private fun showTopToast(message: String, isLong: Boolean = false) {
        val duration = if (isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        val toast = Toast.makeText(this, message, duration)
        // 上部に表示 (ステータスバーを避けるため yOffset を 200程度に設定)
        toast.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, 200)
        toast.show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
