package com.dqw.nakamonrec

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.gson.Gson
import java.util.Locale
import androidx.core.graphics.createBitmap

private const val ANALYSIS_INTERVAL_MS = 500L
private const val IDLE_CHECK_INTERVAL_MS = 5 * 60 * 1000L      // 5 分毎にチェック
private const val IDLE_WARNING_THRESHOLD_MS = 30 * 60 * 1000L  // 最後の確定から 30 分でアラート
class MediaCaptureService : Service() {
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null
    
    private lateinit var dataManager: BattleDataManager
    private lateinit var analyzer: BattleAnalyzer
    private enum class State { IDLE, IN_BATTLE, AWAITING_RATING }
    private var currentState = State.IDLE

    // グランプリ: 大会 VS で始まった戦闘か (二段ゲート1段目)、および WIN/LOSE 後の
    // レーティング画面待ちの情報。GrandPrixMode OFF ではこれらは使われず挙動不変。
    //
    // 待機 (State.AWAITING_RATING) の終了条件はユーザー操作起点の 3 つだけ (26.10.2 ビーフ合意、タイムアウトは持たない):
    //   (a) レーティング画面を読めた → 記録して IDLE
    //   (b) 次戦の VS を検知した → 未取得レコードを残して IN_BATTLE
    //   (c) STOP (onDestroy) → 未取得レコードを残して終了
    // 待機中も次戦の探索 (パーティ選択/VS) は止めない。時間ベースの打ち切りは根拠のある値が定まらない
    // (20 秒 → 120 秒 → 300 秒と迷走した) ため撤去し、読めないまま別画面へ進むケースは誤読防止の
    // 形式ゲート/一致率条件に委ねる。パーティ選択検知による打ち切りも遷移フレームの誤検知
    // (敗北 1 秒後に SELECT 0.701) で誤爆したため撤去した。iOS NakamonCaptureEngine と同じ。
    private var sessionStartedTournament = false
    private var grandPrixTimestamp = ""
    private var grandPrixResult = ""
    private var grandPrixAttempts = 0                                 // 読み取りを試したフレーム数 (診断用)
    private val grandPrixFailures = HashMap<String, Int>()            // 失敗分類ごとの件数
    // 記録済みの値 (現在レーティングが読めた時点で保存したもの)。null = まだ読めていない。
    // 保存後もレーティング画面が見えている間は読み続け、欠けている必要レーティング・ランク帯だけを埋める (iOS と同じ)
    private var grandPrixRecorded: GrandPrixRecord? = null
    private var lastAnalysisTime = 0L
    private var lastBitmapUpdateTime = 0L
    private var latestBitmap: Bitmap? = null

    // 戦闘開始時にキャプチャされた情報を一時保持し、
    // モンスター解析と勝敗検知のどちらが先に来ても良いように管理する
    private var sessionPartyIndex = -1
    private var sessionPartyScores: List<Double> = emptyList()
    private var sessionVsScore: Double = 0.0
    
    private var lastDetectedPartyIndex = -1
    private var lastDetectedPartyScores: List<Double> = emptyList()
    
    private var currentSessionId = 0L
    private var lastActiveRecord: BattleRecord? = null
    private val burstImages = mutableListOf<Bitmap>()
    private var isCapturingBurst = false

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val IDLE_WARNING_NOTIFICATION_ID = 1002
        private const val CHANNEL_ID = "capture_channel"
        private const val IDLE_WARNING_CHANNEL_ID = "idle_warning_channel"
        const val ACTION_SERVICE_STOPPED = "com.dqw.nakamonrec.ACTION_SERVICE_STOPPED"
        const val ACTION_RELOAD_SETTINGS = "com.dqw.nakamonrec.ACTION_RELOAD_SETTINGS"
        const val ACTION_RELOAD_HISTORY = "com.dqw.nakamonrec.ACTION_RELOAD_HISTORY"
        const val ACTION_STOP_FROM_NOTIFICATION = "com.dqw.nakamonrec.ACTION_STOP_FROM_NOTIFICATION"
        // REC 中に戦績を保存した (分割画面などで表示中のメイン・戦績画面が読み直す。26.12.1)
        const val ACTION_HISTORY_UPDATED = "com.dqw.nakamonrec.ACTION_HISTORY_UPDATED"
        var isRunning = false
    }

    // REC 放置警告タイマー (POCO F7 ユーザー要望、2026-06-05)
    private var lastConfirmedAt: Long = 0L
    private var lastWarnedAt: Long = 0L
    private val idleCheckHandler = Handler(Looper.getMainLooper())
    private val idleCheckRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (now - lastConfirmedAt > IDLE_WARNING_THRESHOLD_MS &&
                now - lastWarnedAt > IDLE_WARNING_THRESHOLD_MS) {
                showIdleWarning()
                lastWarnedAt = now
            }
            idleCheckHandler.postDelayed(this, IDLE_CHECK_INTERVAL_MS)
        }
    }

    // 通知アクション「停止する」用 BroadcastReceiver
    private val stopFromNotificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_STOP_FROM_NOTIFICATION) {
                dataManager.appendFlightLog("通知アクションから REC 停止")
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        dataManager = BattleDataManager(this)
        dataManager.onHistorySaved = { sendBroadcast(Intent(ACTION_HISTORY_UPDATED).setPackage(packageName)) }
        dataManager.appendFlightLog("Service起動")
        
        analyzer = BattleAnalyzer(dataManager.monsterMaster)
        analyzer.dataManager = dataManager
        analyzer.loadTemplates(this)

        // ユーザー設定の閾値を反映 (デフォルトと異なる場合のみログ)
        applyThresholdsAndLog()

        val modeLabel = if (dataManager.analysisMode == "light") "軽負荷" else "通常"
        dataManager.appendFlightLog("テンプレート読み込み完了 (${modeLabel}モード, モンスター${dataManager.monsterMaster.size}体)")

        // cold start 対策: matchTemplate/JIT を warmup する。
        // ユーザーが REC ボタン押下 → DQW に切替 → 対戦じゅんびまで進む間に完了する。
        analyzer.warmupMatchPipeline()
        dataManager.appendFlightLog("matchTemplate warmup 完了 (初戦の cold-start 対策)")

        captureThread = HandlerThread("CaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        analysisThread = HandlerThread("AnalysisThread").apply { start() }
        analysisHandler = Handler(analysisThread!!.looper)

        createNotificationChannel()

        // REC 放置タイマー開始 (起動時刻を初期 lastConfirmedAt として 30 分後から監視)
        lastConfirmedAt = System.currentTimeMillis()
        idleCheckHandler.postDelayed(idleCheckRunnable, IDLE_CHECK_INTERVAL_MS)

        // 通知アクション「停止する」を受け取る BroadcastReceiver 登録
        val filter = IntentFilter(ACTION_STOP_FROM_NOTIFICATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopFromNotificationReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stopFromNotificationReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RELOAD_SETTINGS -> {
                reloadCalibrationData()
                // 閾値設定の更新を反映 (SharedPreferences から再読み込み)
                val prefs = getSharedPreferences("analysis_prefs", MODE_PRIVATE)
                dataManager.vsThreshold = prefs.getFloat("vs_threshold", BattleAnalyzer.DEFAULT_VS_THRESHOLD.toFloat()).toDouble()
                    .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
                dataManager.winThreshold = prefs.getFloat("win_threshold", BattleAnalyzer.DEFAULT_WIN_THRESHOLD.toFloat()).toDouble()
                    .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
                dataManager.loseThreshold = prefs.getFloat("lose_threshold", BattleAnalyzer.DEFAULT_LOSE_THRESHOLD.toFloat()).toDouble()
                    .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
                applyThresholdsAndLog()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_HISTORY -> {
                val prefs = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
                val currentFile = prefs.getString("last_file_name", "default_record") ?: "default_record"
                dataManager.loadHistory(currentFile)
                updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses, "戦績データを更新しました")
                return START_NOT_STICKY
            }
        }

        val bootNotif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("起動中...")
            .build()
        
        // 26.12.1: 画面共有の許可が OS に有効と見なされないと SecurityException で落ちていた
        // (Vitals 26.11.2: startForeground の validateForegroundServiceType / createVirtualDisplay の再利用・期限切れ、各 1 件)。
        // 原因操作は特定できていないので、落とさずに REC を止めて押し直してもらう
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, bootNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, bootNotif)
            }
        } catch (e: SecurityException) {
            abortStartOnPermissionError("startForeground", e)
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
        val lastFile = prefs.getString("last_file_name", "default_record") ?: "default_record"
        dataManager.loadHistory(lastFile)
        reloadCalibrationData()

        updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses, "待機中 ($lastFile)")

        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (data != null) {
            val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
            val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            try {
                mediaProjection = mpManager.getMediaProjection(resultCode, data)
                setupVirtualDisplay()
            } catch (e: SecurityException) {
                abortStartOnPermissionError("createVirtualDisplay", e)
            }
        }

        return START_NOT_STICKY
    }

    /** 画面共有の許可エラーで REC を開始できなかったとき。後片付け (途中まで作った ImageReader 等) は onDestroy に任せる */
    private fun abortStartOnPermissionError(where: String, e: SecurityException) {
        dataManager.appendFlightLog("⚠️ 画面共有の許可エラーで REC 開始を中止 ($where): ${e.message?.take(120)}")
        Toast.makeText(this, "画面共有の許可が無効になりました。もう一度 REC を押してください", Toast.LENGTH_LONG).show()
        stopSelf()
    }

    private fun reloadCalibrationData() {
        val prefs = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
        val calJson = prefs.getString("calibration_data", null)
        if (calJson != null) {
            try {
                val calData = Gson().fromJson(calJson, CalibrationData::class.java)
                analyzer.calibrationData = calData
            } catch (e: Exception) {
                Log.e("CaptureService", "校正データのロード失敗: ${e.message}")
            }
        }
    }

    /**
     * dataManager 側の閾値を analyzer に反映。デフォルトと異なる値があれば flight log に明記し、
     * 後のサポート時に「ユーザーがいじったか」が一目で分かるようにする。
     */
    private fun applyThresholdsAndLog() {
        analyzer.applyThresholds(
            dataManager.vsThreshold,
            dataManager.winThreshold,
            dataManager.loseThreshold
        )
        val anyCustom =
            dataManager.vsThreshold != BattleAnalyzer.DEFAULT_VS_THRESHOLD ||
            dataManager.winThreshold != BattleAnalyzer.DEFAULT_WIN_THRESHOLD ||
            dataManager.loseThreshold != BattleAnalyzer.DEFAULT_LOSE_THRESHOLD
        if (anyCustom) {
            dataManager.appendFlightLog(
                String.format(
                    Locale.US,
                    "⚙ カスタム閾値適用 VS=%.2f WIN=%.2f LOSE=%.2f",
                    dataManager.vsThreshold, dataManager.winThreshold, dataManager.loseThreshold
                )
            )
        }
    }

    private fun setupVirtualDisplay() {
        // 仮想ディスプレイは「実画面寸法」で作る。resources.displayMetrics は
        // 3ボタンナビゲーション等でシステムバーを除いた高さを返すことがあり、
        // その場合 MediaProjection が実画面をアスペクト維持で縮小ミラーして
        // 左右に黒帯を付けるため、校正座標 (実画面スクショ基準) と本番フレームの
        // 水平座標が一致しなくなる (Galaxy 3ボタンナビ実例 2026-08-15: 縮小率 0.94、
        // 中央付近を不動点に外側スロットほど ROI が放射状にズレて識別失敗)。
        // ジェスチャーナビ端末では displayMetrics ≒ 実画面のため挙動は変わらない。
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
        val density = resources.displayMetrics.densityDpi

        val scale = width.toFloat() / 1080f
        dataManager.appendFlightLog(String.format(Locale.US, "校正完了 frame寸法=%dx%d scale=%.3f", width, height, scale))
        // VS 校正の実測倍率をこのフレーム幅へ換算させる (26.12.1)。フォルダブル等で幅基準と違う場合だけログに残す
        analyzer.frameWidth = width
        val cal = analyzer.calibrationData
        val measured = cal.vsMeasuredScale
        val shotW = cal.vsScreenshotWidth
        if (measured != null && shotW != null && shotW > 0) {
            val atFrame = measured.toDouble() * width / shotW
            if (analyzer.nonWidthBasedScale(atFrame, width) != null) {
                dataManager.appendFlightLog(String.format(Locale.US, "📐 実測倍率を使用 VS校正=%.3f (スクショ幅 %d) → フレーム換算 %.3f", measured, shotW, atFrame))
            }
        }
        // 校正スクショと取り込み画面の形 (縦横比) が違えば知らせる (26.12.1)。校正位置は画像に対する比率なので、
        // Fold の開閉・分割画面で「アプリだけ共有」・トリミングしたスクショでは位置がずれる。1% は縦横比の丸め誤差を除く幅
        val shotH = cal.vsScreenshotHeight
        if (shotW != null && shotH != null && shotW > 0 && shotH > 0 && width > 0 && height > 0) {
            val shotAspect = shotW.toDouble() / shotH
            val frameAspect = width.toDouble() / height
            if (kotlin.math.abs(frameAspect / shotAspect - 1.0) > 0.01) {
                dataManager.appendFlightLog(String.format(Locale.US, "⚠️ 画面の形が校正時と違う: 校正スクショ %dx%d / 取り込み %dx%d", shotW, shotH, width, height))
                Toast.makeText(this, getString(R.string.toast_aspect_mismatch), Toast.LENGTH_LONG).show()
            }
        }

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "NakamonCapture", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            
            val currentTime = System.currentTimeMillis()
            val minInterval = if (currentState == State.IN_BATTLE) 50L else 500L

            if (currentTime - lastBitmapUpdateTime >= minInterval) {
                val cleanBitmap = try {
                    processImageToBitmap(image)
                } catch (_: Exception) {
                    null
                }
                
                if (cleanBitmap != null) {
                    lastBitmapUpdateTime = currentTime
                    synchronized(this) {
                        latestBitmap?.recycle()
                        latestBitmap = cleanBitmap
                    }

                    if (currentTime - lastAnalysisTime >= ANALYSIS_INTERVAL_MS) {
                        lastAnalysisTime = currentTime
                        
                        val snapshot = synchronized(this) {
                            if (latestBitmap != null && !latestBitmap!!.isRecycled) {
                                Bitmap.createBitmap(latestBitmap!!)
                            } else null
                        }
                        
                        snapshot?.let { bmp ->
                            analysisHandler?.post {
                                try {
                                    when (currentState) {
                                        State.IDLE -> handleIdleState(bmp)
                                        State.IN_BATTLE -> handleBattleState(bmp)
                                        State.AWAITING_RATING -> handleAwaitingRating(bmp)
                                    }
                                } finally {
                                    bmp.recycle()
                                }
                            }
                        }
                    }
                }
            }
            image.close()
        }, captureHandler)
    }

    private fun processImageToBitmap(image: android.media.Image): Bitmap {
        val planes = image.planes[0]
        val buffer = planes.buffer
        val pixelStride = planes.pixelStride
        val rowStride = planes.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        
        return if (rowPadding == 0) {
            val bitmap = createBitmap(image.width, image.height)
            bitmap.copyPixelsFromBuffer(buffer)
            bitmap
        } else {
            val tempBitmap = createBitmap(image.width + rowPadding / pixelStride, image.height)
            tempBitmap.copyPixelsFromBuffer(buffer)
            val cleanBitmap = Bitmap.createBitmap(tempBitmap, 0, 0, image.width, image.height)
            tempBitmap.recycle()
            cleanBitmap
        }
    }

    private fun performFullAnalysis(sessionId: Long) {
        analysisHandler?.post {
            try {
                if (sessionId != currentSessionId) return@post

                val snapshots = synchronized(this) { burstImages.toList() }
                if (snapshots.isEmpty()) return@post

                val startTime = System.currentTimeMillis()
                dataManager.appendFlightLog("モンスター解析開始 (${snapshots.size}枚 × 8スロット, Top-K 最適化)")

                // Bitmap をそのまま analyzer に渡す。Mat 変換と per-ROI normalize は analyzer 内部で実施
                // (フレーム全体 normalize はテンプレと条件が合わなくなるため行わない)
                val allowed = if (dataManager.analysisMode == "light") dataManager.lightModeMonsters else null
                analyzer.performDeepAnalysisBatch(snapshots, allowed)

                val duration = System.currentTimeMillis() - startTime
                dataManager.appendFlightLog(String.format(Locale.US, "モンスター解析完了 (%.2fs)", duration / 1000.0))

                analyzer.getIdentificationSummary().forEach { line ->
                    dataManager.appendFlightLog(line)
                }

                // 解析結果をレコードに反映
                synchronized(this) {
                    lastActiveRecord?.let { record ->
                        val (my, enemy, scores) = analyzer.getCurrentResults()
                        record.myParty = my
                        record.enemyParty = enemy
                        record.myPartyScores = scores.first
                        record.enemyPartyScores = scores.second
                        if (PartyReverseLookup.isEnabled(this@MediaCaptureService)) {
                            record.partyIndex = resolvePartyByReverseLookup(my, record.partyIndex, exclude = record)
                        }
                        dataManager.updateRecord(record)
                        dataManager.appendFlightLog("📝 戦績レコードをモンスター解析結果で更新しました")
                    }
                }

                clearBurstImages()
                Log.i("Battle", "Deep analysis completed in ${duration}ms")

            } catch (e: Exception) {
                Log.e("Battle", "Batch analysis error: ${e.message}", e)
            }
        }
    }

    private fun startBurstCapture(sessionId: Long, onComplete: () -> Unit) {
        if (sessionId != currentSessionId) return
        isCapturingBurst = true
        
        var captureCount = 0
        val captureRunnable = object : Runnable {
            override fun run() {
                if (sessionId != currentSessionId) {
                    isCapturingBurst = false
                    return
                }

                if (captureCount >= 4) {
                    isCapturingBurst = false
                    onComplete()
                    return
                }
                
                synchronized(this@MediaCaptureService) {
                    latestBitmap?.let {
                        if (!it.isRecycled) {
                            burstImages.add(Bitmap.createBitmap(it))
                            captureCount++
                        }
                    }
                }
                captureHandler?.postDelayed(this, 150L)
            }
        }
        captureHandler?.post(captureRunnable)
    }

    private fun clearBurstImages() {
        synchronized(this) {
            burstImages.forEach { it.recycle() }
            burstImages.clear()
        }
    }

    private fun handleIdleState(bitmap: Bitmap) {
        val (detected, scores) = analyzer.detectSelectedParty(bitmap)

        if (detected != -1) {
            if (lastDetectedPartyIndex != detected) {
                dataManager.appendFlightLog("パーティ選択検知 P[${detected + 1}] Score ${String.format(Locale.US, "%.3f", scores[detected])}")
                // マッチングスコア詳細用に 3 枚セットで保存。パーティ変化時のみ実行することで
                // 画面遷移中のフェードフレームでの誤上書きを防ぐ（初回検知 or 心変わり時のみ）。
                // 切り出し範囲は detectSelectedParty の非対称探索窓 (上200/下100) と同期:
                // 「中心を上へ 50px ずらした ±150px 窓」で切り出す (スクロール時のヒット位置もサムネに写す)
                val (scrollShiftPx, vMargin, hMargin) = analyzer.partySearchWindow()
                analyzer.calibrationData.partySelectBoxes.forEachIndexed { i, config ->
                    val shifted = config.copy(centerY = config.centerY - scrollShiftPx / bitmap.height)
                    analyzer.saveRoi(bitmap, shifted, "party_p$i", vMargin, hMargin)
                }
            }
            lastDetectedPartyIndex = detected
            lastDetectedPartyScores = scores
        }

        val vsKind = analyzer.detectVsTemplate(bitmap)
        if (vsKind != null) {
            // 前戦のレーティング待機が残っていれば、次戦開始で打ち切る (前戦のログに残してから rotate)
            endGrandPrixWaitUnread("次の戦闘開始により待機終了")
            dataManager.rotateFlightLog()

            // 大会 VS で始まったか (二段ゲート1段目)。custom は大会用校正時のみ大会扱い。
            sessionStartedTournament = when (vsKind) {
                BattleAnalyzer.VsTemplateKind.MG -> true
                BattleAnalyzer.VsTemplateKind.CUSTOM -> GrandPrixMode.isEnabled(this)
                BattleAnalyzer.VsTemplateKind.FM -> false
            }

            // 現在の検知情報をセッションに固定する
            sessionPartyIndex = lastDetectedPartyIndex
            sessionPartyScores = lastDetectedPartyScores
            
            if (sessionPartyIndex >= 0) {
                dataManager.appendFlightLog("パーティ P[${sessionPartyIndex + 1}] で戦闘開始")
            } else {
                dataManager.appendFlightLog("パーティ未検知で戦闘開始")
            }
            
            val vsScore = analyzer.detectVsScore(bitmap, analyzer.calibrationData.vsBox)
            dataManager.appendFlightLog("VS検知 Score ${String.format(Locale.US, "%.3f", vsScore)} → バースト開始")
            
            sessionVsScore = vsScore
            analysisHandler?.removeCallbacksAndMessages(null)
            currentSessionId = System.currentTimeMillis()
            currentState = State.IN_BATTLE
            analyzer.resetIdentification()
            // 前の戦闘のモンスター切り出し画像を消す (この戦闘で切り出せなかった枠に古い画像が残り、
            // マッチングスコア詳細で別の戦闘のモンスターが表示されていた。26.12.1)
            analyzer.clearMonsterRois()
            lastActiveRecord = null // レコードの器をクリア
            
            clearBurstImages()
            synchronized(this) {
                burstImages.add(Bitmap.createBitmap(bitmap))
            }

            startBurstCapture(currentSessionId) {
                performFullAnalysis(currentSessionId)
            }

            val partyName = if (sessionPartyIndex != -1) "P${sessionPartyIndex + 1}" else "?"
            updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses, "戦闘開始 ($partyName)")
        }
    }

    private fun handleBattleState(bitmap: Bitmap) {
        val result = analyzer.checkBattleResult(bitmap)
        if (result != null) {
            val resultScore = if (result == "WIN") analyzer.detectWinScore(bitmap, analyzer.calibrationData.winBox)
                              else analyzer.detectLoseScore(bitmap, analyzer.calibrationData.loseBox)

            val emoji = if (result == "WIN") "🏆" else "💀"
            val label = if (result == "WIN") "勝利" else "敗北"
            dataManager.appendFlightLog("$emoji ${label}検知 Score ${String.format(Locale.US, "%.3f", resultScore)}")

            finalizeBattle(result, sessionVsScore, resultScore)
        }
    }

    /**
     * 選択パーティ逆引きで番号を決め、飛行記録に 1 行残す。[before] は書き換える前の値 (記録時は画面からの検知値、
     * 解析完了時の更新では記録時に決めた値)。[exclude] は判定対象のレコード自身 (記録前なら null)
     */
    private fun resolvePartyByReverseLookup(myParty: List<String>, before: Int, exclude: BattleRecord?): Int {
        val match = dataManager.reverseLookupParty(myParty, exclude)
        val ts = match.matchedTimestamp
        if (ts != null) {
            dataManager.appendFlightLog(String.format(Locale.US, "🔁 パーティ逆引き: P%d (%s の記録と一致、変更前 P[%d])",
                match.partyIndex + 1, ts, before + 1))
        } else if (myParty.contains("?")) {
            dataManager.appendFlightLog(String.format(Locale.US, "🔁 パーティ逆引き: 味方に未識別 (?) を含む → P? (変更前 P[%d])", before + 1))
        } else {
            dataManager.appendFlightLog(String.format(Locale.US, "🔁 パーティ逆引き: 一致なし → P? (変更前 P[%d])", before + 1))
        }
        return match.partyIndex
    }

    private fun finalizeBattle(result: String, vsScore: Double, resultScore: Double) {
        synchronized(this) {
            // すでにレコードが作成済みの場合は重複させない
            if (lastActiveRecord != null) return
            
            val (myParty, enemyParty, scores) = analyzer.getCurrentResults()
            // 選択パーティ逆引き (ON のときだけ): 画面からの検知結果に関わらず、味方 4 体の一致で決めた番号を使う。
            // 解析が未完了で味方に "?" が残っていれば一旦 P? とし、解析完了時の更新で引き直す
            val partyIndex = if (PartyReverseLookup.isEnabled(this)) {
                resolvePartyByReverseLookup(myParty, sessionPartyIndex, exclude = null)
            } else sessionPartyIndex
            lastActiveRecord = dataManager.addRecord(
                result, myParty, enemyParty, partyIndex,
                vsScore, scores.first, scores.second, resultScore,
                sessionPartyScores
            )

            dataManager.appendFlightLog(String.format(Locale.US, "📝 戦績記録: %s P[%d] 味方=%s vs 敵=%s",
                result, partyIndex + 1, myParty.joinToString(","), enemyParty.joinToString(",")))

            // グランプリ二段ゲート: モード ON かつ大会 VS で始まった戦闘なら
            // レーティング画面待ちへ。それ以外は従来どおり IDLE に戻る。
            val startTournament = sessionStartedTournament
            val recordTs = lastActiveRecord?.timestamp

            // 次回識別のためにセッション情報をクリア
            sessionPartyIndex = -1
            sessionPartyScores = emptyList()
            sessionVsScore = 0.0
            sessionStartedTournament = false

            if (GrandPrixMode.isEnabled(this) && startTournament && recordTs != null) {
                grandPrixTimestamp = recordTs
                grandPrixResult = result
                grandPrixAttempts = 0
                grandPrixRecorded = null
                grandPrixFailures.clear()
                currentState = State.AWAITING_RATING
                dataManager.appendFlightLog("グランプリ: レーティング画面を待機中…")
            } else {
                currentState = State.IDLE
            }

            // REC 放置タイマーのリセット (確定があった時点で「最近活動あり」とみなす)
            lastConfirmedAt = System.currentTimeMillis()
            lastWarnedAt = 0L

            updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses, "戦闘終了")
        }
    }

    /**
     * レーティングを読めないまま待機を終える (次戦の VS 検知 / STOP)。
     * 26.10.2: 「日時 + 勝敗だけの未取得レコード」を残す。グラフ・サマリには載らず、テキスト一覧で
     * 「未取得」と出るので手動補完しやすい。あわせて待機中の失敗分類の集計をログに残す。
     * @param notify 通知を更新するか (STOP 経路 = onDestroy では通知を触らない)
     */
    private fun endGrandPrixWaitUnread(reason: String, notify: Boolean = true) {
        if (currentState != State.AWAITING_RATING) return
        currentState = State.IDLE
        // 記録済み (欠けている項目を埋めている途中) なら未取得レコードは足さない
        if (grandPrixRecorded != null) { grandPrixRecorded = null; return }
        val summary = grandPrixFailures.entries.sortedByDescending { it.value }
            .joinToString(" / ") { "${it.key}×${it.value}" }
        val lastDiag = RatingPanelReader.lastDiagnostic
        dataManager.appendFlightLog("グランプリ: $reason — レーティング未取得として記録 (試行${grandPrixAttempts}フレーム" +
            (if (summary.isEmpty()) "" else ": $summary") + ")" +
            (if (lastDiag.isEmpty()) "" else " 直近: $lastDiag"))
        dataManager.appendGrandPrix(GrandPrixRecord.unread(grandPrixTimestamp, grandPrixResult))
        // A 方針の通知: 値は出さず「検知はしたが未取得」だけ伝える (手動補完の促し)
        if (notify) updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses, "🎖 GP戦を検知 (レーティング未取得)")
    }

    /**
     * グランプリ: WIN/LOSE 後に呼ぶ。レーティング画面 (勝敗ロゴの下にタップで出現) を
     * RatingPanelReader で読み、成功したら GrandPrixRecord を保存して IDLE に戻る。
     * 読めない間は次戦の VS 検知か STOP まで待ち続ける (タイムアウトなし)。GrandPrixMode OFF / 通常戦ではこの状態に入らない。
     */
    private fun handleAwaitingRating(bitmap: Bitmap) {
        grandPrixRecorded?.let { fillMissingGrandPrixFields(it, bitmap); return }
        val reading = RatingPanelReader.read(this, bitmap)
        if (reading == null) {
            // 失敗分類を集計 (待機終了時にまとめてログへ)
            grandPrixAttempts++
            val cat = RatingPanelReader.lastFailureCategory.ifEmpty { "不明" }
            grandPrixFailures[cat] = (grandPrixFailures[cat] ?: 0) + 1
            // 待機中も次の戦闘のパーティ選択/VS 探索は止めない (26.10.2)。26.10.1 までは待機中に
            // idle 探索を呼ばなかったため、せっかちなユーザーが 20 秒以内に次戦へ進むとパーティや
            // 戦闘開始を取りこぼしていた。VS 検知 (= 次戦開始) 時は handleIdleState 側で IN_BATTLE に遷移し、
            // 待機は自然に終了する (ログは handleIdleState で残す)。
            handleIdleState(bitmap)
            return
        }
        // 妥当性: レーティングは概ね数百〜数千。範囲外は誤読とみなし待機継続。
        if (reading.currentRating < 100 || reading.currentRating > 99_999) return
        // 同一フレームのエンブレム文字帯からランク帯を識別 (失敗時は null = 記録は続行)。
        // 行オフセットを渡し、パネルがずれている端末でもエンブレム帯を追従させる
        val rankTier = RankTierReader.read(this, bitmap, reading.rowOffsetY)
        synchronized(this) {
            if (currentState != State.AWAITING_RATING) return
            val record = GrandPrixRecord(
                timestamp = grandPrixTimestamp,
                result = grandPrixResult,
                currentRating = reading.currentRating,
                neededRating = reading.neededRating,
                rankTier = rankTier
            )
            dataManager.appendGrandPrix(record)
            // 必要レーティング・ランク帯はパネル内で現在レーティングより遅れて表示されることがあり、
            // 最初のフレームで確定すると両方まとめて欠けていた (S10 実績: ボーダー欠けの 87% がランク帯も欠け、
            // ランク帯が読めた戦ではボーダー 95%)。欠けがあれば画面が見えている間は読み続けて埋める
            if (record.neededRating == null || rankTier == null) {
                grandPrixRecorded = record
            } else {
                currentState = State.IDLE
            }
        }
        val borderStr = reading.borderRating?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
        val neededStr = reading.neededRating?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
        val offsetStr = if (reading.rowOffsetY == 0) "" else String.format(Locale.US, " (行Δ%+dpx)", reading.rowOffsetY)
        val tierDiag = if (rankTier == null) " ランク診断: ${RankTierReader.lastDiagnostic}" else ""
        dataManager.appendFlightLog(String.format(Locale.US, "🎖 グランプリ記録 現在%.1f 必要%s ボーダー%s ランク%s%s%s",
            reading.currentRating, neededStr, borderStr, rankTier ?: "—", offsetStr, tierDiag))
        // A 方針: レーティング値のみの記録確認通知
        updateNotification(dataManager.history.totalWins, dataManager.history.totalLosses,
            String.format(Locale.US, "🎖 GP記録 %.1f", reading.currentRating))
    }

    /**
     * 記録済みのグランプリ記録に、後から読めた必要レーティング・ランク帯を埋める (埋まった項目は上書きしない)。
     * レーティング画面が読めなくなった (画面が切り替わった) か、両方そろった時点で待機を終える。
     * 時間で打ち切らない (次戦の VS 検知・STOP でも endGrandPrixWaitUnread 経由で終わる)。iOS と同じ
     */
    private fun fillMissingGrandPrixFields(rec: GrandPrixRecord, bitmap: Bitmap) {
        val reading = RatingPanelReader.read(this, bitmap)
        if (reading == null) {
            synchronized(this) {
                if (currentState != State.AWAITING_RATING) return
                grandPrixRecorded = null
                currentState = State.IDLE
            }
            dataManager.appendFlightLog("グランプリ: レーティング画面が閉じたため補完を終了 (必要${if (rec.neededRating == null) "—" else "済"} ランク${rec.rankTier ?: "—"})")
            // 画面が切り替わった = 次戦の準備に入った可能性があるので、このフレームも通常の探索に回す
            handleIdleState(bitmap)
            return
        }
        var updated = rec
        if (updated.neededRating == null && reading.neededRating != null) updated = updated.copy(neededRating = reading.neededRating)
        if (updated.rankTier == null) {
            RankTierReader.read(this, bitmap, reading.rowOffsetY)?.let { updated = updated.copy(rankTier = it) }
        }
        if (updated == rec) return
        synchronized(this) {
            if (currentState != State.AWAITING_RATING) return
            dataManager.updateGrandPrix(updated)
            if (updated.neededRating != null && updated.rankTier != null) {
                grandPrixRecorded = null
                currentState = State.IDLE
            } else {
                grandPrixRecorded = updated
            }
        }
        dataManager.appendFlightLog(String.format(Locale.US, "🎖 グランプリ補完 必要%s ランク%s",
            updated.neededRating?.let { String.format(Locale.US, "%.1f", it) } ?: "—", updated.rankTier ?: "—"))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Capture Service", NotificationManager.IMPORTANCE_HIGH)
            )
            manager.createNotificationChannel(
                NotificationChannel(IDLE_WARNING_CHANNEL_ID, "REC 放置警告", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    /**
     * REC を ON にしたまま長時間バトル確定がない場合に出す警告通知。
     * - 別チャネル ("REC 放置警告") なので foreground 通知とは独立して表示できる
     * - 「停止する」アクションタップで `stopFromNotificationReceiver` 経由で stopSelf()
     */
    private fun showIdleWarning() {
        val minutes = IDLE_WARNING_THRESHOLD_MS / 60000
        dataManager.appendFlightLog("⚠ REC 放置警告通知を表示 (${minutes} 分バトル確定なし)")

        val tapIntent = Intent(this, MainActivity::class.java)
        val tapPi = PendingIntent.getActivity(
            this, 0, tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(ACTION_STOP_FROM_NOTIFICATION).apply { setPackage(packageName) }
        val stopPi = PendingIntent.getBroadcast(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, IDLE_WARNING_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("REC 中ですよ！")
            .setContentText("最後のバトル確定から${minutes}分以上経過しています。")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tapPi)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_media_pause, "停止する", stopPi)
            .build()

        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(IDLE_WARNING_NOTIFICATION_ID, notification)
    }

    private fun buildMyNotification(win: Int, lose: Int, status: String): Notification {
        val total = win + lose
        val winRate = if (total > 0) (win.toDouble() / total * 100) else 0.0
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(status)
            .setContentText("${win}W - ${lose}L (${RateFormat.percent(winRate)})")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(win: Int, lose: Int, status: String) {
        val notification = buildMyNotification(win, lose, status)
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        // グランプリ: レーティング画面を読めないまま STOP されたら未取得レコードを残す
        // (最終戦は次戦の VS が来ないため、ここで書かないとレコード自体が残らない)。通知は触らない
        endGrandPrixWaitUnread("STOP により待機終了", notify = false)
        isRunning = false
        currentSessionId = 0
        idleCheckHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(stopFromNotificationReceiver) } catch (_: Exception) {}
        // 停止時に放置警告通知が残っていれば消す
        (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(IDLE_WARNING_NOTIFICATION_ID)
        sendBroadcast(Intent(ACTION_SERVICE_STOPPED))

        // 26.11.1: 解放の順序とスレッドを揃える (Vitals: libc __memcpy SIGSEGV 4 件 + リスナーラムダ 2 件)。
        // 旧実装はメインスレッドで imageReader.close() していたため、キャプチャスレッドが
        // processImageToBitmap → copyPixelsFromBuffer でフレームをコピーしている最中にバッファが
        // unmap され (ImageReader.close 後の Plane バッファ読み出しは仕様上「動作未定義」)、memcpy で落ちた。
        // STOP タップだけでなく、端末側が画面共有を切ったとき (MediaProjection.Callback.onStop → stopSelf)
        // も同じ経路を通るので、REC 中に「勝手に落ちた」ように見える。
        //
        //  1. リスナーを外して新しいフレームの配信を止める (即時)
        //  2. VirtualDisplay / ImageReader / 最新フレームの解放はキャプチャスレッドに post し、
        //     進行中のフレーム変換が終わってから同じスレッド上で閉じる
        //  3. バースト画像とテンプレの解放は解析スレッドに post し、進行中の解析の後ろに並べる
        //  quitSafely は post 済みのメッセージを処理してから終了するので、解放は必ず実行される
        imageReader?.setOnImageAvailableListener(null, null)
        val reader = imageReader
        val display = virtualDisplay
        imageReader = null
        virtualDisplay = null
        val releaseCapture = {
            display?.release()
            reader?.close()
            synchronized(this) {
                latestBitmap?.recycle()
                latestBitmap = null
            }
        }
        val ch = captureHandler
        if (ch != null) {
            ch.removeCallbacksAndMessages(null) // バースト取得の postDelayed などを取り消す
            ch.post { releaseCapture() }
            captureThread?.quitSafely()
        } else {
            releaseCapture()
        }
        mediaProjection?.stop()

        val releaseAnalysis = {
            clearBurstImages()
            if (::analyzer.isInitialized) analyzer.releaseTemplates()
        }
        val ah = analysisHandler
        if (ah != null) {
            ah.post { releaseAnalysis() }
            analysisThread?.quitSafely()
        } else {
            releaseAnalysis()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
