package com.dqw.nakamonrec

import androidx.appcompat.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import androidx.core.graphics.toColorInt
import androidx.core.widget.TextViewCompat
import android.util.TypedValue
import androidx.recyclerview.widget.LinearLayoutManager
import com.dqw.nakamonrec.databinding.ActivityHistoryBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {
    private lateinit var binding: ActivityHistoryBinding
    private lateinit var dataManager: BattleDataManager
    private var filterPartyIndex: Int = -1 // -1: All, 0: P1, 1: P2, 2: P3
    private var filterMyPartyComposition: List<String>? = null // 特定のモンスター組成フィルタ
    private var filterResult: String? = null // null: All, "WIN", "LOSE"
    private val filterEnemyMonsters = mutableListOf<String>()
    private val filterMyMonsters = mutableListOf<String>()
    // 除外条件: このモンスターを「含まない」レコードだけ表示 (iOS と同一仕様)
    private val excludedEnemyMonsters = mutableListOf<String>()
    private val excludedMyMonsters = mutableListOf<String>()
    // タイムフィルタ (2026-11-17): この範囲の timestamp ("yyyy-MM-dd HH:mm:ss"、文字列比較 = 時刻順) のレコードだけ。null = 指定なし。
    // 戦績画面の一覧・上部カード・パーティカード・グラフ・集計の入口 (timeFiltered) で絞り、他の条件と AND になる
    private var filterTimeRange: ClosedRange<String>? = null
    private var isFilterMode = false
    
    private lateinit var historyAdapter: BattleHistoryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WideScreenLayout.apply(binding.root) // 横に広い画面ではスマホ相当の幅で中央に (26.12.1)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.title_history)

        val prefs = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
        val currentFile = prefs.getString("last_file_name", "default_record") ?: "default_record"

        dataManager = BattleDataManager(this)
        dataManager.loadHistory(currentFile)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnAnalyze.setOnClickListener { showAnalysisDialog() }

        binding.btnModeToggle.text = ""
        binding.btnModeToggle.setIconResource(android.R.drawable.ic_menu_edit)
        binding.btnModeToggle.setOnClickListener { toggleMode() }

        binding.btnClearFilter.setOnClickListener {
            filterEnemyMonsters.clear()
            filterMyMonsters.clear()
            excludedEnemyMonsters.clear()
            excludedMyMonsters.clear()
            filterResult = null
            filterTimeRange = null
            updateFilterStatusUI()
            setupUI()
        }

        binding.cardTotal.setOnClickListener { setFilter(-1) }
        binding.cardP1.setOnClickListener { setFilter(0) }
        binding.cardP2.setOnClickListener { setFilter(1) }
        binding.cardP3.setOnClickListener { setFilter(2) }

        binding.cardP1.setOnLongClickListener { showPartyCompositionHistoryDialog(0); true }
        binding.cardP2.setOnLongClickListener { showPartyCompositionHistoryDialog(1); true }
        binding.cardP3.setOnLongClickListener { showPartyCompositionHistoryDialog(2); true }

        initRecyclerView()
        setupUI()
    }

    private fun initRecyclerView() {
        binding.winRateGraph.visibleCount = 20 // 20戦分を表示
        binding.winRateGraph.isDynamicScale = true // ダイナミックスケールを有効化
        historyAdapter = BattleHistoryAdapter(
            mutableListOf(),
            dataManager.monsterMaster,
            onLongClick = { rec ->
                // Adapter から渡されたレコード実体を、全件リスト上の実インデックスに引き直す。
                // 識別子は DiffUtil と同じ timestamp。見つからなければ何もしない (別レコードを触らない)。
                val realIndex = dataManager.history.records.indexOfFirst { it.timestamp == rec.timestamp }
                if (realIndex >= 0) showEditRecordDialog(realIndex)
            },
            onResultClick = { tappedResult ->
                // iOS と同じ動作: タップした WIN/LOSE をフィルタに「追加」のみ。
                // 同じ結果を再タップしても解除しない (上書きはする = WIN→LOSE は切替可)。
                // 解除はフィルタ条件欄の WIN/LOSE タップ or CLEAR ボタンで行う。
                if (filterResult != tappedResult) {
                    filterResult = tappedResult
                    updateFilterStatusUI()
                    setupUI()
                }
            },
            onMonsterClick = { name, isEnemy ->
                addMonsterFilter(name, isEnemy)
            },
            onTimestampClick = { showTimeFilterDialog() }
        )
        binding.recyclerViewHistory.apply {
            val lm = LinearLayoutManager(this@HistoryActivity)
            lm.reverseLayout = true
            lm.stackFromEnd = true
            layoutManager = lm
            adapter = historyAdapter
        }
    }

    private fun toggleMode() {
        isFilterMode = !isFilterMode
        historyAdapter.isFilterMode = isFilterMode
        
        // アイコンの意味を反転 (Edit Mode = Pencil, Filter Mode = Search)
        if (isFilterMode) {
            binding.btnModeToggle.setIconResource(android.R.drawable.ic_menu_sort_by_size)
        } else {
            binding.btnModeToggle.setIconResource(android.R.drawable.ic_menu_edit)
            // 編集モードに戻る際に組成フィルタなどもクリア
            filterMyPartyComposition = null
            updateFilterStatusUI()
        }
        setupUI()
    }

    /**
     * レコード上のモンスタータップの巡回: 未設定→含む→除く→含む→…
     * (解除はフィルタ条件行のチップ側で行う。iOS と同一仕様)
     */
    private fun addMonsterFilter(name: String, isEnemy: Boolean) {
        val required = if (isEnemy) filterEnemyMonsters else filterMyMonsters
        val excluded = if (isEnemy) excludedEnemyMonsters else excludedMyMonsters
        when {
            required.contains(name) -> { required.remove(name); excluded.add(name) }
            excluded.contains(name) -> { excluded.remove(name); required.add(name) }
            required.size >= 4 -> return
            else -> required.add(name)
        }
        updateFilterStatusUI()
        setupUI()
    }

    /** TIME だけを掛けたレコード (一覧・カード・グラフ・集計の入口。他の条件はこの後に AND で掛かる) */
    private fun timeFiltered(records: List<BattleRecord>): List<BattleRecord> {
        val r = filterTimeRange ?: return records
        return records.filter { it.timestamp in r }
    }

    /** タイムフィルタの範囲指定ダイアログ。グラフは他のフィルタに関係なくファイル全体を描く */
    private fun showTimeFilterDialog() {
        val gpRecords = dataManager.loadGrandPrixRecords()
        // 縦軸の種類は虫眼鏡メニューのグランプリ集計の有効/グレーアウトと同じ判定 (showAnalysisDialog の gpAvailable)
        val useGrandPrix = GrandPrixMode.isEnabled(this) || gpRecords.isNotEmpty()
        TimeFilterDialog.show(this, dataManager.history.records.toList(), gpRecords, useGrandPrix, filterTimeRange) { range ->
            filterTimeRange = range
            updateFilterStatusUI()
            setupUI()
        }
    }

    private fun updateFilterStatusUI() {
        if (filterEnemyMonsters.isEmpty() && filterMyMonsters.isEmpty() &&
            excludedEnemyMonsters.isEmpty() && excludedMyMonsters.isEmpty() && filterResult == null &&
            filterTimeRange == null) {
            binding.layoutFilterStatus.visibility = View.GONE
            historyAdapter.filterMyMonsters = listOf()
            historyAdapter.filterEnemyMonsters = listOf()
            historyAdapter.notifyItemRangeChanged(0, historyAdapter.itemCount)
            return
        }
        binding.layoutFilterStatus.visibility = View.VISIBLE
        binding.chipGroupFilters.removeAllViews()
        
        filterResult?.let { result ->
            val color = if (result == "WIN") "#F09199".toColorInt() else "#90D7EC".toColorInt()
            addFilterChip(if (result == "WIN") "WIN" else "LOSE", color) {
                filterResult = null
                updateFilterStatusUI()
                setupUI()
            }
        }

        if (filterTimeRange != null) {
            // タップでタイムフィルタだけ解除 (CLEAR は全条件を解除)
            addFilterChip("TIME", "#8E8E93".toColorInt()) {
                filterTimeRange = null
                updateFilterStatusUI()
                setupUI()
            }
        }

        filterMyMonsters.forEach { name -> addMonsterFilterChip(name, false, excluded = false) }
        filterEnemyMonsters.forEach { name -> addMonsterFilterChip(name, true, excluded = false) }
        excludedMyMonsters.forEach { name -> addMonsterFilterChip(name, false, excluded = true) }
        excludedEnemyMonsters.forEach { name -> addMonsterFilterChip(name, true, excluded = true) }
        
        historyAdapter.filterMyMonsters = filterMyMonsters.toList()
        historyAdapter.filterEnemyMonsters = filterEnemyMonsters.toList()
        historyAdapter.notifyItemRangeChanged(0, historyAdapter.itemCount)
    }

    private fun addFilterChip(labelText: String, colorInt: Int, onClose: () -> Unit) {
        val chip = com.google.android.material.chip.Chip(this).apply {
            text = labelText
            isCloseIconVisible = false
            setTextColor(Color.WHITE)
            chipBackgroundColor = ColorStateList.valueOf(colorInt)
            setChipStrokeWidthResource(R.dimen.none)
            textSize = 10f
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = 24f * resources.displayMetrics.density
            chipStartPadding = 8f
            chipEndPadding = 8f
            
            // 親(LinearLayout)の垂直中央に配置
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
                setMargins((4 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt(), 0)
            }

            setOnClickListener { onClose() }
        }
        binding.chipGroupFilters.addView(chip)
    }

    /**
     * モンスターフィルタチップ。excluded (除く条件) は半透明+赤スラッシュで区別。
     * タップ: 含む→除くへ切替 / 除く→解除 (iOS と同一の3段階巡回)。
     */
    private fun addMonsterFilterChip(name: String, isEnemy: Boolean, excluded: Boolean) {
        val iconSize = resources.getDimensionPixelSize(R.dimen.battle_history_icon_size)
        val density = resources.displayMetrics.density
        
        // Chipの代わりにFrameLayoutでアイコンと枠線を構成
        val container = FrameLayout(this).apply {
            // 親(LinearLayout)の垂直中央に配置
            val params = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER_VERTICAL
                setMargins((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            }
            layoutParams = params
            
            val bg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 4 * density
                setColor(Color.TRANSPARENT)
            }
            background = bg
            clipToOutline = true
        }

        val imageView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            
            val monsterData = dataManager.monsterMaster.find { it.name == name }
            if (monsterData != null) {
                try {
                    assets.open("templates/${monsterData.fileName}").use {
                        setImageBitmap(BitmapFactory.decodeStream(it))
                    }
                } catch (_: Exception) {
                    setImageResource(android.R.drawable.ic_menu_help)
                }
            }
        }

        // 枠線（縁取り）。除く条件は薄めにする
        val baseStroke = if (isEnemy) "#90D7EC".toColorInt() else "#F09199".toColorInt()
        val strokeColor = if (excluded) (baseStroke and 0x00FFFFFF) or (0x80 shl 24) else baseStroke
        val border = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            val gd = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 4 * density
                setStroke((2 * density).toInt(), strokeColor)
            }
            background = gd
        }

        container.addView(imageView)
        container.addView(border)

        if (excluded) {
            imageView.alpha = 0.45f
            // 赤スラッシュのオーバーレイ (左下→右上)
            val slash = object : View(this) {
                private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.RED
                    strokeWidth = 2.5f * density
                    strokeCap = android.graphics.Paint.Cap.ROUND
                }
                override fun onDraw(canvas: android.graphics.Canvas) {
                    super.onDraw(canvas)
                    canvas.drawLine(width * 0.15f, height * 0.85f,
                                    width * 0.85f, height * 0.15f, paint)
                }
            }.apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            container.addView(slash)
        }

        container.setOnClickListener {
            val required = if (isEnemy) filterEnemyMonsters else filterMyMonsters
            val excludedList = if (isEnemy) excludedEnemyMonsters else excludedMyMonsters
            if (excluded) {
                excludedList.remove(name)          // 除く → 解除
            } else {
                required.remove(name)              // 含む → 除く
                excludedList.add(name)
            }
            updateFilterStatusUI()
            setupUI()
        }

        binding.chipGroupFilters.addView(container)
    }


    /**
     * iOS と同じ W-L 表示: W はピンク (#F09199)、L は水色 (#90D7EC) に色分け。
     */
    private fun buildWinLoseSpan(wins: Int, losses: Int): android.text.SpannableString {
        val winText = "${wins}W"
        val loseText = "${losses}L"
        val combined = "$winText - $loseText"
        val span = android.text.SpannableString(combined)
        span.setSpan(android.text.style.ForegroundColorSpan("#F09199".toColorInt()),
                     0, winText.length,
                     android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(android.text.style.ForegroundColorSpan("#90D7EC".toColorInt()),
                     combined.length - loseText.length, combined.length,
                     android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return span
    }

    private fun setFilter(index: Int) {
        if (filterPartyIndex == index && filterMyPartyComposition == null) {
            filterPartyIndex = -1
        } else {
            filterPartyIndex = index
            filterMyPartyComposition = null
        }
        val transition = AutoTransition().apply { duration = 250 }
        TransitionManager.beginDelayedTransition(binding.root as ViewGroup, transition)
        setupUI()
    }

    private fun getFilteredRecords(allRecords: List<BattleRecord>): List<BattleRecord> {
        return allRecords.filter { record ->
            val matchParty = filterPartyIndex == -1 || record.partyIndex == filterPartyIndex
            val matchComposition = filterMyPartyComposition == null || record.myParty == filterMyPartyComposition
            val matchResult = filterResult == null || record.result == filterResult
            
            val matchEnemy = if (filterEnemyMonsters.isEmpty()) true else {
                filterEnemyMonsters.all { fName -> record.enemyParty.contains(fName) }
            }
            val matchMy = if (filterMyMonsters.isEmpty()) true else {
                filterMyMonsters.all { fName -> record.myParty.contains(fName) }
            }
            // 除外条件: 1体でも含まれていたら不一致
            val matchExcluded = excludedEnemyMonsters.none { record.enemyParty.contains(it) } &&
                excludedMyMonsters.none { record.myParty.contains(it) }

            matchParty && matchComposition && matchResult && matchEnemy && matchMy && matchExcluded
        }
    }

    private fun setupUI() {
        val allRecords = timeFiltered(dataManager.history.records)
        
        // 統計表示用の計算（トップカード用：パーティ選択フィルタを除外し、検索/勝敗フィルタのみ適用）
        val topStatsRecords = allRecords.filter { record ->
            val matchResult = filterResult == null || record.result == filterResult
            val matchEnemy = if (filterEnemyMonsters.isEmpty()) true else {
                filterEnemyMonsters.all { fName -> record.enemyParty.contains(fName) }
            }
            val matchMy = if (filterMyMonsters.isEmpty()) true else {
                filterMyMonsters.all { fName -> record.myParty.contains(fName) }
            }
            val matchExcluded = excludedEnemyMonsters.none { record.enemyParty.contains(it) } &&
                excludedMyMonsters.none { record.myParty.contains(it) }
            matchResult && matchEnemy && matchMy && matchExcluded
        }
        
        val wins = topStatsRecords.count { it.result == "WIN" }
        val losses = topStatsRecords.count { it.result == "LOSE" }
        val totalCount = wins + losses
        val rate = if (totalCount > 0) (wins.toDouble() / totalCount * 100.0) else 0.0

        if (isFilterMode) {
            binding.textTotalLabel.text = getString(R.string.label_filter_win_rate)
        } else {
            binding.textTotalLabel.text = getString(R.string.label_total_win_rate)
        }
        
        binding.valTotalRate.text = RateFormat.percent(rate)
        binding.valTotalCount.text = getString(R.string.label_matches_format, totalCount)
        binding.valTotalWinLose.text = buildWinLoseSpan(wins, losses)

        val globalStats = dataManager.getStatistics()
        for (i in 0..2) {
            val partyRecords = allRecords.filter { it.partyIndex == i }
            
            val (wins, losses, rate) = if (isFilterMode) {
                // パーティ別統計も同様に勝敗フィルタを除外
                val stats = partyRecords.filter { record ->
                    val matchEnemy = filterEnemyMonsters.isEmpty() || filterEnemyMonsters.all { it in record.enemyParty }
                    val matchMyFilter = filterMyMonsters.isEmpty() || filterMyMonsters.all { it in record.myParty }
                    // 組成フィルタが設定されているパーティカードなら適用
                    val matchComp = if (filterPartyIndex == i && filterMyPartyComposition != null) {
                        record.myParty == filterMyPartyComposition
                    } else true
                    
                    matchEnemy && matchMyFilter && matchComp
                }
                val w = stats.count { it.result == "WIN" }
                val l = stats.count { it.result == "LOSE" }
                val t = w + l
                val r = if (t > 0) (w.toDouble() / t * 100.0) else 0.0
                Triple(w, l, r)
            } else {
                // フィルタモードでない場合でも組成フィルタがかかっている場合はその統計を出す
                val baseStats = if (filterPartyIndex == i && filterMyPartyComposition != null) {
                    partyRecords.filter { it.myParty == filterMyPartyComposition }
                } else partyRecords
                
                val w = baseStats.count { it.result == "WIN" }
                val l = baseStats.count { it.result == "LOSE" }
                val t = w + l
                val r = if (t > 0) (w.toDouble() / t * 100.0) else 0.0
                Triple(w, l, r)
            }

            val rateStr = RateFormat.percent(rate)
            val winLoseStr: CharSequence = buildWinLoseSpan(wins, losses)
            
            // 使用率の計算 (組成フィルタ時はその組成の使用率)
            val usageRate = if (filterPartyIndex == i && filterMyPartyComposition != null) {
                val compCount = partyRecords.count { it.myParty == filterMyPartyComposition }
                if (allRecords.isNotEmpty()) (compCount.toDouble() / allRecords.size * 100.0) else 0.0
            } else {
                globalStats.partyStats.find { it.index == i }?.usageRate ?: 0.0
            }
            val usageRateStr = getString(R.string.label_usage_short_format, RateFormat.percent(usageRate))

            val latestRecord = allRecords.lastOrNull { it.partyIndex == i }
            val myParty = if (filterPartyIndex == i && filterMyPartyComposition != null) {
                filterMyPartyComposition!!
            } else {
                latestRecord?.myParty ?: listOf("", "", "", "")
            }

            when (i) {
                0 -> {
                    binding.valP1Rate.text = rateStr
                    binding.valP1Usage.text = usageRateStr
                    binding.valP1WinLoseShort.text = winLoseStr
                    updatePartyIcons(myParty, listOf(binding.imgP1M1, binding.imgP1M2, binding.imgP1M3, binding.imgP1M4))
                }
                1 -> {
                    binding.valP2Rate.text = rateStr
                    binding.valP2Usage.text = usageRateStr
                    binding.valP2WinLoseShort.text = winLoseStr
                    updatePartyIcons(myParty, listOf(binding.imgP2M1, binding.imgP2M2, binding.imgP2M3, binding.imgP2M4))
                }
                2 -> {
                    binding.valP3Rate.text = rateStr
                    binding.valP3Usage.text = usageRateStr
                    binding.valP3WinLoseShort.text = winLoseStr
                    updatePartyIcons(myParty, listOf(binding.imgP3M1, binding.imgP3M2, binding.imgP3M3, binding.imgP3M4))
                }
            }
        }

        val filteredRecordsForList = getFilteredRecords(allRecords)
        updateTrendsGraph(filteredRecordsForList)
        historyAdapter.updateData(filteredRecordsForList)
        
        // フィルタ解除時やデータ更新時、最新のレコード（リストの最後）へスクロール
        if (filteredRecordsForList.isNotEmpty()) {
            binding.recyclerViewHistory.scrollToPosition(filteredRecordsForList.size - 1)
        }

        updateCardSelectionUI()
    }

    private fun updateTrendsGraph(targetRecords: List<BattleRecord>) {
        if (targetRecords.size < 2) {
            binding.winRateGraph.visibility = View.INVISIBLE
            return
        }
        binding.winRateGraph.visibility = View.VISIBLE
        val dataPoints = mutableListOf<WinRateGraphView.PointData>()
        val windowSize = 20
        targetRecords.forEachIndexed { i, _ ->
            val start = (i - windowSize + 1).coerceAtLeast(0)
            val subList = targetRecords.subList(start, i + 1)
            val wins = subList.count { it.result == "WIN" }
            val rate = (wins.toDouble() / subList.size) * 100.0
            // タップ時に表示する情報を label に格納: "〇%：〇Matches" (〇番目の試合)
            val label = String.format(Locale.US, "%s：%dMatches", RateFormat.percent(rate), i + 1)
            dataPoints.add(WinRateGraphView.PointData(rate, label))
        }
        binding.winRateGraph.setData(dataPoints)
    }

    private fun showPartyCompositionHistoryDialog(partyIndex: Int) {
        val allRecords = dataManager.history.records
        val partyRecords = allRecords.filter { it.partyIndex == partyIndex }
        
        data class CompositionItem(
            val members: List<String>,
            val count: Int,
            val winRate: Double,
            val isTotal: Boolean
        )

        // 最新の構成を取得（総合戦績表示用）
        val latestComp = partyRecords.maxByOrNull { it.timestamp }?.myParty ?: listOf("", "", "", "")
        val winsAll = partyRecords.count { it.result == "WIN" }
        val rateAll = if (partyRecords.isNotEmpty()) (winsAll.toDouble() / partyRecords.size * 100.0) else 0.0

        // ユニークな組成を抽出
        val compositions = mutableListOf<CompositionItem>()
        
        // 1. 最上部に総合戦績を追加
        compositions.add(CompositionItem(latestComp, partyRecords.size, rateAll, true))

        // 2. 個別の組成を抽出して追加
        val grouped = partyRecords.groupBy { it.myParty }
            .map { (members, records) ->
                val wins = records.count { it.result == "WIN" }
                val rate = if (records.isNotEmpty()) (wins.toDouble() / records.size * 100.0) else 0.0
                CompositionItem(members, records.size, rate, false)
            }.sortedByDescending { it.count }
        
        compositions.addAll(grouped)

        if (partyRecords.isEmpty()) {
            showTopToast("履歴がありません")
            return
        }

        val listView = ListView(this).apply {
            divider = null
            setPadding(16, 16, 16, 16)
        }

        val adapter = object : BaseAdapter() {
            override fun getCount() = compositions.size
            override fun getItem(position: Int) = compositions[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = compositions[position]
                val itemRoot = LinearLayout(this@HistoryActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val p = (12 * resources.displayMetrics.density).toInt()
                    setPadding(p, p, p, p)
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(android.R.drawable.list_selector_background)
                }

                // モンスターアイコン
                val iconsLayout = LinearLayout(this@HistoryActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val iconSize = (32 * resources.displayMetrics.density).toInt()
                item.members.forEach { name ->
                    val iv = ImageView(this@HistoryActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = 4 }
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        dataManager.monsterMaster.find { it.name == name }?.let { monster ->
                            try { assets.open("templates/${monster.fileName}").use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
                            catch(_:Exception) { setImageResource(android.R.drawable.ic_menu_help) }
                        } ?: setImageResource(android.R.drawable.ic_menu_help)
                    }
                    iconsLayout.addView(iv)
                }
                itemRoot.addView(iconsLayout)

                // 統計情報
                val statsText = TextView(this@HistoryActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 16 }
                    val label = if (item.isTotal) " (Total)" else ""
                    text = String.format(Locale.US, "%d Matches (%s)%s", item.count, RateFormat.percent(item.winRate), label)
                    setTextColor(if (item.isTotal) "#90D7EC".toColorInt() else Color.WHITE)
                    textSize = 14f
                    setTypeface(null, if (item.isTotal) Typeface.BOLD else Typeface.NORMAL)
                }
                itemRoot.addView(statsText)

                return itemRoot
            }
        }

        listView.adapter = adapter
        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("P${partyIndex + 1} 過去の編成")
            .setView(listView)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val selected = compositions[position]
            if (selected.isTotal) {
                // 総合戦績を選択した場合
                filterPartyIndex = partyIndex
                filterMyPartyComposition = null
                // フィルタバーの味方モンスターもクリア (除外条件も矛盾防止でクリア)
                filterMyMonsters.clear()
                excludedMyMonsters.clear()
            } else {
                // 特定の組成を選択した場合
                filterPartyIndex = partyIndex
                filterMyPartyComposition = selected.members

                // フィルタモードに強制移行
                if (!isFilterMode) {
                    toggleMode()
                }

                // フィルタ欄（味方モンスター）をこの組成で更新 (除外条件は矛盾するのでクリア)
                filterMyMonsters.clear()
                excludedMyMonsters.clear()
                filterMyMonsters.addAll(selected.members.filter { it.isNotEmpty() && it != "?" })
            }
            
            updateFilterStatusUI()
            setupUI()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun updateCardSelectionUI() {
        setCardStyle(binding.cardTotal, filterPartyIndex == -1)
        setCardStyle(binding.cardP1, filterPartyIndex == 0)
        setCardStyle(binding.cardP2, filterPartyIndex == 1)
        setCardStyle(binding.cardP3, filterPartyIndex == 2)
    }

    private fun setCardStyle(card: MaterialCardView, isSelected: Boolean) {
        val density = resources.displayMetrics.density
        if (isSelected) {
            card.strokeWidth = (3f * density).toInt()
            card.strokeColor = "#AAAAAA".toColorInt()
            card.animate().scaleX(1.05f).scaleY(1.05f).setDuration(200).start()
            card.cardElevation = 12f * density
        } else {
            card.strokeWidth = 0
            card.animate().scaleX(1.0f).scaleY(1.0f).setDuration(200).start()
            card.cardElevation = 4f * density
        }
    }

    private fun updatePartyIcons(partyNames: List<String>, imageViews: List<ImageView>) {
        imageViews.forEachIndexed { i, imageView ->
            // 角丸クリップ (一度設定すれば再利用される)
            applyRoundedCorners(imageView)
            val monsterName = partyNames.getOrNull(i) ?: ""
            val monsterData = dataManager.monsterMaster.find { it.name == monsterName }
            if (monsterData != null) {
                try {
                    assets.open("templates/${monsterData.fileName}").use {
                        imageView.setImageBitmap(BitmapFactory.decodeStream(it))
                        imageView.visibility = View.VISIBLE
                    }
                } catch (_: Exception) {
                    imageView.setImageResource(android.R.drawable.ic_menu_help)
                    imageView.visibility = View.VISIBLE
                }
            } else {
                imageView.setImageDrawable(null)
                imageView.visibility = View.INVISIBLE
            }
        }
    }

    /**
     * ImageView に 6dp 角丸クリップを適用 (iOS の RoundedRectangle(cornerRadius: 6) と同じ見た目)。
     * outlineProvider + clipToOutline は冪等なので何度呼んでも安全。
     */
    private fun applyRoundedCorners(imageView: ImageView) {
        val cornerRadiusPx = 6 * resources.displayMetrics.density
        imageView.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        imageView.clipToOutline = true
    }

    private fun showAnalysisDialog() {
        val items = arrayOf("パーティ集計", "モンスター集計", "グランプリ集計")
        // グランプリ集計は「①校正でグランプリモード or ②GP 記録が 1 件以上」のときだけ有効。
        // どちらも満たさなければグレーアウト (GP を使わないユーザーに空画面を見せない)。
        val gpAvailable = GrandPrixMode.isEnabled(this) ||
            dataManager.loadGrandPrixRecords().isNotEmpty()
        val adapter = object : android.widget.ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, items
        ) {
            override fun isEnabled(position: Int) = position != 2 || gpAvailable
            override fun getView(position: Int, convertView: android.view.View?,
                                 parent: android.view.ViewGroup): android.view.View {
                val v = super.getView(position, convertView, parent) as android.widget.TextView
                v.setTextColor(if (isEnabled(position)) android.graphics.Color.WHITE
                               else "#666666".toColorInt())
                return v
            }
        }
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("集計メニュー")
            .setAdapter(adapter) { _, which ->
                when (which) {
                    0 -> showPartyAnalysisDialog()
                    1 -> showMonsterRankingDialog()
                    2 -> showGrandPrixDialog()
                }
            }
            .show()
    }

    /**
     * グランプリ集計: 最高レーティング (目立つ) + グラフ(既定) / テキスト一覧 の切替表示。
     * テキスト一覧はレコードを長押しで手動編集 (OCR 誤認の訂正、iOS と同じ作法)。「1 ファイル = 1 グランプリ」前提。
     */
    private fun showGrandPrixDialog() {
        if (dataManager.loadGrandPrixRecords().isEmpty()) {
            AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                .setTitle("グランプリ集計")
                .setMessage("グランプリの記録がありません。\n\n大会用VS画面で校正 (右上に GRAND PRIX MODE と表示) し、大会中に記録すると、ここにレーティング推移が表示されます。")
                .setPositiveButton("閉じる", null)
                .setNeutralButton("手動で追加") { _, _ ->
                    val nowTs = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())
                    showGrandPrixAddDialog(nowTs) { showGrandPrixDialog() }
                }
                .show()
            return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // 現在の記録 (時系列昇順)。編集後に再取得して再描画する。
        fun currentRecords() = dataManager.loadGrandPrixRecords().sortedBy { it.timestamp }

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        // 現在レーティング | 最高レーティング (メイン画面と同じ独立カード2枚)。
        // 数値の左にそのレコードのランク帯エンブレム (現在=最新 / 最高=最高値のレコード)。
        // 数値は 1 行固定。カード幅に収まらない (エンブレム + 6 桁、文字サイズ拡大端末など) ときだけ 14sp まで
        // 自動縮小する (26.11.2 までは 2 行に折り返していた、GP 本番フィードバック 2026-11-15)
        fun ratingValueView(color: Int) = android.widget.TextView(this).apply {
            setTextColor(color); textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            gravity = android.view.Gravity.CENTER
            layoutParams = android.widget.LinearLayout.LayoutParams(0, dp(36), 1f)
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 14, 26, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        val curRatingView = ratingValueView(android.graphics.Color.WHITE)
        val maxRatingView = ratingValueView("#F09199".toColorInt())
        fun emblemView() = android.widget.ImageView(this).apply {
            adjustViewBounds = true
            visibility = View.GONE
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
            ).apply { marginEnd = dp(6) }
        }
        val curEmblemView = emblemView()
        val maxEmblemView = emblemView()
        fun summaryCard(label: String, emblem: android.widget.ImageView, value: android.widget.TextView) =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor("#333333".toColorInt())
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), 0, dp(4), 0)
                }
                addView(android.widget.TextView(this@HistoryActivity).apply {
                    text = label; setTextColor("#888888".toColorInt()); textSize = 11f
                })
                addView(android.widget.LinearLayout(this@HistoryActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    // 数値側は残り幅いっぱい (自動縮小の基準幅を確定させるため MATCH_PARENT)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                    addView(emblem)
                    addView(value)
                })
            }
        root.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(summaryCard("現在レーティング", curEmblemView, curRatingView))
            addView(summaryCard("最高レーティング", maxEmblemView, maxRatingView))
        })

        // 差し替えるコンテンツ領域 (グラフ or テキスト)。サマリカードと密着しないよう上に余白
        val contentFrame = android.widget.FrameLayout(this)
        root.addView(contentFrame, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(360)
        ).apply { topMargin = dp(8) })

        var showList = false
        fun bindEmblem(iv: android.widget.ImageView, tier: String?) {
            val resId = GrandPrixRecord.rankEmblemAsset(tier)
                ?.let { resources.getIdentifier(it, "drawable", packageName) } ?: 0
            if (resId != 0) { iv.setImageResource(resId); iv.visibility = View.VISIBLE }
            else iv.visibility = View.GONE
        }
        fun rebuild() {
            val records = currentRecords()
            // サマリはレーティングが読めているレコードだけ (未取得レコードは対象外)
            val readable = records.filter { !it.isUnread }
            val maxRec = readable.maxByOrNull { it.currentRating }
            maxRatingView.text = maxRec?.let { String.format(Locale.US, "%.1f", it.currentRating) } ?: "—"
            bindEmblem(maxEmblemView, maxRec?.rankTier)
            val curRec = readable.lastOrNull()
            curRatingView.text = curRec?.let { String.format(Locale.US, "%.1f", it.currentRating) } ?: "—"
            bindEmblem(curEmblemView, curRec?.rankTier)
            contentFrame.removeAllViews()
            if (showList) {
                // 行を長押しで編集メニュー (メイン戦績の長押し編集と同じ作法)
                contentFrame.addView(buildGrandPrixList(records) { rec ->
                    showGrandPrixRecordMenu(rec) { rebuild() }
                })
            } else {
                contentFrame.addView(buildGrandPrixGraph(records))
            }
        }
        rebuild()

        // グラフ/テキスト 切替は「閉じる」と同じボタン列 (neutral) に置く。
        // dismiss させず切り替えるため show() 後にリスナーを差し替える。
        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("グランプリ集計")
            .setView(root)
            .setPositiveButton("閉じる", null)
            .setNeutralButton("テキスト表示", null)
            .create()
        dialog.setOnShowListener {
            val nb = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            nb.setOnClickListener {
                showList = !showList
                nb.text = if (showList) "グラフ表示" else "テキスト表示"
                rebuild()
            }
        }
        dialog.show()
    }

    /** グラフ表示 (凡例 + レーティング推移グラフ)。全記録=最大5日ぶんを一度に表示。 */
    private fun buildGrandPrixGraph(records: List<GrandPrixRecord>): android.view.View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val sdfIn = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sdfOut = SimpleDateFormat("M/d HH:mm", Locale.US)  // 例: 8/23 18:00
        // 未取得レコード (lowConfidence) はプロットしない。戦闘番号 (battleLabel) は全レコード中の位置で
        // テキスト一覧の「戦」と一致させる (プロットの等間隔は崩さない)
        val points = records.mapIndexedNotNull { idx, r ->
            if (r.isUnread) return@mapIndexedNotNull null
            val date = try { sdfIn.parse(r.timestamp) } catch (_: Exception) { null }
            val label = date?.let { sdfOut.format(it) } ?: r.timestamp.takeLast(5)
            GrandPrixGraphView.RatingPoint(r.currentRating, r.borderRating, label, r.rankTier, date?.time ?: 0L,
                battleLabel = "${idx + 1}")
        }
        // 常に大会全体を表示する (26.11.2 までの「直近50戦」ズームは、50 戦程度では推移の面白みがないため
        // 2026-11-16 ビーフ判断で撤去。1000 戦規模の大会全体の推移を思い出として見せる。iOS と統一)
        val graph = GrandPrixGraphView(this)
        fun toggleTextView() = android.widget.TextView(this).apply {
            textSize = 12f
            setTextColor("#F09199".toColorInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        // 横軸の切替 (既定 = 戦闘数、タップで日時軸と反転。表示は現在の軸。iOS と統一)
        val axisBtn = toggleTextView().apply { text = "横軸: 戦闘数" }
        axisBtn.setOnClickListener {
            graph.timeAxis = !graph.timeAxis
            axisBtn.text = if (graph.timeAxis) "横軸: 日時" else "横軸: 戦闘数"
        }

        // 選択点の詳細 (iOS の情報枠と統一): エンブレム + R/B + 日時 をグラフ上部に固定表示
        val selEmblem = android.widget.ImageView(this).apply {
            adjustViewBounds = true
            visibility = View.GONE
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(20)
            ).apply { marginEnd = dp(6) }
        }
        val selText = android.widget.TextView(this).apply { textSize = 13f }
        fun showSelection(p: GrandPrixGraphView.RatingPoint?) {
            // 選択なしのときは最新点を表示 (iOS と同じ既定)
            val sel = p ?: points.lastOrNull()
            if (sel == null) { selEmblem.visibility = View.GONE; selText.text = ""; return }
            val resId = GrandPrixRecord.rankEmblemAsset(sel.rankTier)
                ?.let { resources.getIdentifier(it, "drawable", packageName) } ?: 0
            if (resId != 0) { selEmblem.setImageResource(resId); selEmblem.visibility = View.VISIBLE }
            else selEmblem.visibility = View.GONE
            val r = String.format(Locale.US, "R:%.1f", sel.rating)
            val b = sel.border?.let { String.format(Locale.US, "B:%.1f", it) } ?: "B:—"
            val s = android.text.SpannableString("$r  $b  ${sel.dateLabel}")
            fun span(color: Int, from: Int, to: Int) = s.setSpan(
                android.text.style.ForegroundColorSpan(color), from, to,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            span("#F09199".toColorInt(), 0, r.length)
            span("#90D7EC".toColorInt(), r.length + 2, r.length + 2 + b.length)
            span("#888888".toColorInt(), r.length + 2 + b.length, s.length)
            selText.text = s
        }
        graph.onSelectionChanged = { p -> showSelection(p) }
        graph.visibleCount = points.size.coerceAtLeast(2)
        graph.setData(points)
        showSelection(points.lastOrNull())

        // 凡例+情報枠+グラフをまとめて角丸カードに (iOS の chartCard と統一)
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor("#333333".toColorInt())
                cornerRadius = dp(12).toFloat()
            }
        }
        col.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            addView(selEmblem)
            addView(selText)
        })
        // カードの余白+凡例+情報枠ぶんを差し引いて contentFrame (360dp) に収める
        col.addView(graph, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(265)
        ))
        // 凡例 + 横軸トグルはグラフ (横軸ラベル) の下 (iOS と統一)
        col.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            addView(android.widget.TextView(this@HistoryActivity).apply { text = "● 自分"; textSize = 12f; setTextColor("#F09199".toColorInt()) })
            addView(android.widget.TextView(this@HistoryActivity).apply {
                text = "   ● ボーダー"; textSize = 12f; setTextColor("#90D7EC".toColorInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(axisBtn)
        })
        return col
    }

    /** ランク帯のエンブレムサムネイル。未設定/対象外なら null。
     *  (色バッジ版は GrandPrixRecord.rankBadge に定義が残っており差し戻し可) */
    private fun rankBadgeView(tier: String?): android.view.View? {
        val asset = GrandPrixRecord.rankEmblemAsset(tier) ?: return null
        val resId = resources.getIdentifier(asset, "drawable", packageName)
        if (resId == 0) return null
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return android.widget.ImageView(this).apply {
            setImageResource(resId)
            adjustViewBounds = true
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(24)
            )
        }
    }

    /** テキスト一覧: 日時 / 戦 / レーティング / 変動 / ボーダー。行を長押しで onRowLongClick。 */
    private fun buildGrandPrixList(records: List<GrandPrixRecord>,
                                   onRowLongClick: (GrandPrixRecord) -> Unit): android.view.View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val sdfIn = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        // 日時はメイン戦績と同じ 2 行表示 (2026.08.29 / 22:05)
        val sdfDate = SimpleDateFormat("yyyy.MM.dd", Locale.US)
        val sdfTime = SimpleDateFormat("HH:mm", Locale.US)
        // 変動 = 直前の「読めている」レコードとの差 (時系列)。未取得レコードは飛ばす
        val deltas = HashMap<String, Double>()
        var prevReadable: GrandPrixRecord? = null
        for (r in records) {
            if (r.isUnread) continue
            prevReadable?.let { deltas[r.timestamp] = r.currentRating - it.currentRating }
            prevReadable = r
        }

        fun cell(text: String, color: Int, size: Float, weight: Float, gravityRight: Boolean, bold: Boolean = false): android.widget.TextView =
            android.widget.TextView(this).apply {
                this.text = text; setTextColor(color); textSize = size
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = if (gravityRight) android.view.Gravity.END else android.view.Gravity.START
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            }

        // タイトル行はスクロール領域の外 (上) に置いて固定表示する
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        // ヘッダ (固定)
        container.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            addView(cell("日時", "#888888".toColorInt(), 11f, 1.6f, false))
            addView(cell("ランク", "#888888".toColorInt(), 11f, 1.0f, false))
            addView(cell("戦", "#888888".toColorInt(), 11f, 1.0f, true))  // 大会中は4桁になり得る
            addView(cell("レーティング", "#888888".toColorInt(), 11f, 1.8f, true))
            addView(cell("変動", "#888888".toColorInt(), 11f, 1.1f, true))
            addView(cell("ボーダー", "#888888".toColorInt(), 11f, 1.3f, true))
        })

        // 新しい順に並べる。戦闘数は時系列の連番。
        // RecyclerView で見えている行だけを作る (26.11.2 までは ScrollView に全行を並べており、
        // 1773 件で約 1 万 8 千個の View を一度に作ってテキスト表示への切替がもたついていた、2026-11-16 ビーフ指摘)
        fun fillRow(row: android.widget.LinearLayout, revIdx: Int) {
            val r = records[records.size - 1 - revIdx]
            val chronoIdx = records.size - 1 - revIdx
            val battleNo = chronoIdx + 1
            val parsed = try { sdfIn.parse(r.timestamp) } catch (_: Exception) { null }
            val dateStr = parsed?.let { sdfDate.format(it) } ?: r.timestamp.take(10)
            val timeStr = parsed?.let { sdfTime.format(it) } ?: r.timestamp.takeLast(8).take(5)
            val delta = deltas[r.timestamp]
            val deltaStr = delta?.let { String.format(Locale.US, "%+.1f", it) } ?: "—"
            val deltaColor = if (delta == null) "#888888".toColorInt() else if (delta >= 0) "#F09199".toColorInt() else "#90D7EC".toColorInt()
            val borderStr = r.borderRating?.let { String.format(Locale.US, "%.1f", it) } ?: "—"

            // ランク列: 色バッジを左寄せで表示 (未設定なら空)
            val rankCell = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1.0f)
                rankBadgeView(r.rankTier)?.let { addView(it) }
            }
            // 日時セル (2行: 日付 / 時刻)
            val timeCell = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f)
                addView(android.widget.TextView(this@HistoryActivity).apply {
                    text = dateStr; setTextColor(android.graphics.Color.WHITE); textSize = 10f
                })
                addView(android.widget.TextView(this@HistoryActivity).apply {
                    text = timeStr; setTextColor(android.graphics.Color.WHITE); textSize = 10f
                })
            }
            // メイン戦績と同じ「1 レコード = 1 カード」形式 (枠は onCreateViewHolder で作成済み、中身だけ詰め直す)
            row.apply {
                removeAllViews()
                addView(timeCell)
                addView(rankCell)
                addView(cell("$battleNo", "#888888".toColorInt(), 12f, 1.0f, true))
                // レーティング未取得 (待機タイムアウト等) は値の代わりに「未取得」。長押し → 編集で補完できる
                if (r.isUnread) addView(cell("未取得", "#FFB74D".toColorInt(), 11f, 1.8f, true, bold = true))
                else addView(cell(String.format(Locale.US, "%.1f", r.currentRating), android.graphics.Color.WHITE, 14f, 1.8f, true, bold = true))
                addView(cell(deltaStr, deltaColor, 12f, 1.1f, true))
                addView(cell(borderStr, "#90D7EC".toColorInt(), 12f, 1.3f, true))
                setOnLongClickListener { onRowLongClick(r); true }
            }
        }

        val recycler = androidx.recyclerview.widget.RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@HistoryActivity)
            adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
                override fun getItemCount() = records.size
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
                    val row = android.widget.LinearLayout(this@HistoryActivity).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor("#333333".toColorInt())
                            cornerRadius = dp(8).toFloat()
                        }
                        layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(2), 0, dp(2)) }
                        isLongClickable = true
                    }
                    return object : androidx.recyclerview.widget.RecyclerView.ViewHolder(row) {}
                }
                override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
                    fillRow(holder.itemView as android.widget.LinearLayout, position)
                }
            }
        }
        // レコード部分だけスクロール (ヘッダは container 直下で固定)
        container.addView(recycler,
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        return container
    }

    /** 行の長押しで出す操作メニュー (メイン戦績の長押し編集と同じ作法)。
     *  編集 (日時/レーティング/ボーダー/ランク帯を一括) / 削除 / 次に追加 の 3 択。onDone で再描画。 */
    private fun showGrandPrixRecordMenu(record: GrandPrixRecord, onDone: () -> Unit) {
        val items = arrayOf(
            "このレコードを編集",
            "このレコードを削除",
            "このレコードの次にスコアを追加"
        )
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("グランプリ記録")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showGrandPrixFormDialog(
                        title = "グランプリ記録の編集",
                        initialTs = record.timestamp,
                        initialRating = if (record.isUnread) "" else String.format(Locale.US, "%.1f", record.currentRating),
                        initialBorder = record.borderRating?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                        initialTier = record.rankTier
                    ) { ts, rating, needed, tier ->
                        mutateHistory {
                            dataManager.updateGrandPrix(record.timestamp, record.copy(
                                timestamp = ts, currentRating = rating, neededRating = needed, rankTier = tier,
                                lowConfidence = false))   // 値を入れたら「未取得」解除
                        }
                        onDone()
                    }
                    1 -> AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
                        .setMessage("このレコードを削除しますか?")
                        .setPositiveButton("削除") { _, _ -> mutateHistory { dataManager.deleteGrandPrix(record.timestamp) }; onDone() }
                        .setNegativeButton("キャンセル", null)
                        .show()
                    2 -> {
                        // この記録の 1 秒後を初期日時に、ランク帯を引き継いで追加
                        val tsFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        val base = try { tsFormat.parse(record.timestamp)?.time ?: System.currentTimeMillis() }
                                   catch (_: Exception) { System.currentTimeMillis() }
                        showGrandPrixAddDialog(tsFormat.format(java.util.Date(base + 1000)), record.rankTier, onDone)
                    }
                }
            }
            .show()
    }

    /** 記録漏れの手動追加 (日時・レーティング・ボーダー・ランク帯)。勝敗は WIN 既定。 */
    private fun showGrandPrixAddDialog(initialTs: String, initialTier: String? = null, onDone: () -> Unit) {
        showGrandPrixFormDialog(
            title = "グランプリ記録の追加",
            initialTs = initialTs, initialRating = "", initialBorder = "", initialTier = initialTier
        ) { ts, rating, needed, tier ->
            mutateHistory {
                dataManager.appendGrandPrix(GrandPrixRecord(timestamp = ts, result = "WIN",
                    currentRating = rating, neededRating = needed, rankTier = tier))
            }
            onDone()
        }
    }

    /**
     * 戦績ファイルを手動で変更するときの共通手順 (26.10.2 修正):
     * 1. ディスクから読み直す — REC 中にキャプチャサービスが追記した記録を、この画面の古いメモリ上の
     *    履歴で上書きして消さないため。
     * 2. 変更を適用して保存する。
     * 3. キャプチャサービスへ ACTION_RELOAD_HISTORY を送る — サービス側のメモリ上の履歴が古いままだと、
     *    次の戦闘記録時にファイル全体を上書きして手動の変更が消える (26.10.1 まで GP 記録の
     *    追加/編集/削除でこの通知が漏れており、REC 中に編集した GP 記録が次の戦闘で消えていた)。
     * 戦績レコードの編集 (updateAndSave 等) は従来から 3 を行っていたため、GP 側を同じ作法に揃えた。
     */
    private fun mutateHistory(block: () -> Unit) {
        dataManager.loadHistory(dataManager.currentFileName)
        block()
        notifyServiceHistoryChanged()
    }

    /** 保存後にキャプチャサービスへ再読込を指示 (REC 中のみ) */
    private fun notifyServiceHistoryChanged() {
        if (MediaCaptureService.isRunning) {
            startService(Intent(this, MediaCaptureService::class.java).apply {
                action = MediaCaptureService.ACTION_RELOAD_HISTORY
            })
        }
    }

    /**
     * グランプリ記録の入力フォーム (編集/追加 共用)。
     * 日時・レーティング・ボーダー・ランク帯を一度に編集できる (iOS の GrandPrixFormSheet と対応)。
     * onSave(ts, rating, needed(=ボーダー-レーティング, なし=null), rankTier(未設定=null))
     */
    private fun showGrandPrixFormDialog(title: String, initialTs: String, initialRating: String,
                                        initialBorder: String, initialTier: String?,
                                        onSave: (String, Double, Double?, String?) -> Unit) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val tsFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        fun label(text: String) = android.widget.TextView(this).apply {
            this.text = text; setTextColor("#888888".toColorInt()); textSize = 12f
        }

        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        // 日時はテキスト入力ではなく、タップで日付→時刻ピッカーを連結して選ぶ (iOS のリール入力に相当)
        // 秒は initialTs のものを維持する
        val pickedCal = java.util.Calendar.getInstance().apply {
            time = (try { tsFormat.parse(initialTs) } catch (_: Exception) { null }) ?: java.util.Date()
        }
        col.addView(label("日時 (タップして選択)"))
        val tsEdit = android.widget.EditText(this).apply {
            setText(tsFormat.format(pickedCal.time))
            isFocusable = false
            isClickable = true
        }
        tsEdit.setOnClickListener {
            android.app.DatePickerDialog(this, { _, y, m, d ->
                pickedCal.set(java.util.Calendar.YEAR, y)
                pickedCal.set(java.util.Calendar.MONTH, m)
                pickedCal.set(java.util.Calendar.DAY_OF_MONTH, d)
                android.app.TimePickerDialog(this, { _, hh, mm ->
                    pickedCal.set(java.util.Calendar.HOUR_OF_DAY, hh)
                    pickedCal.set(java.util.Calendar.MINUTE, mm)
                    tsEdit.setText(tsFormat.format(pickedCal.time))
                }, pickedCal.get(java.util.Calendar.HOUR_OF_DAY),
                   pickedCal.get(java.util.Calendar.MINUTE), true).show()
            }, pickedCal.get(java.util.Calendar.YEAR),
               pickedCal.get(java.util.Calendar.MONTH),
               pickedCal.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
        col.addView(tsEdit)
        col.addView(label("レーティング"))
        val ratingEdit = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "例 2208.1"
            setText(initialRating)
        }
        col.addView(ratingEdit)
        col.addView(label("ボーダー (空欄=なし)"))
        val borderEdit = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(initialBorder)
        }
        col.addView(borderEdit)
        col.addView(label("ランク帯"))
        val tierOptions = listOf("未設定") + GrandPrixRecord.rankTiers
        val tierSpinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@HistoryActivity,
                android.R.layout.simple_spinner_dropdown_item, tierOptions)
            setSelection(initialTier?.let { GrandPrixRecord.rankTiers.indexOf(it) + 1 } ?: 0)
        }
        col.addView(tierSpinner)

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(title)
            .setView(android.widget.ScrollView(this).apply { addView(col) })
            .setPositiveButton("保存") { _, _ ->
                val rating = ratingEdit.text.toString().toDoubleOrNull()
                if (rating == null) { Toast.makeText(this, "レーティングが不正です", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                val ts = tsEdit.text.toString().trim()
                val parsed = try { tsFormat.parse(ts) } catch (_: Exception) { null }
                if (parsed == null) { Toast.makeText(this, "日時の形式が不正です (yyyy-MM-dd HH:mm:ss)", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                val needed = borderEdit.text.toString().toDoubleOrNull()?.let { it - rating }
                val tier = (tierSpinner.selectedItemPosition - 1)
                    .let { if (it < 0) null else GrandPrixRecord.rankTiers[it] }
                onSave(ts, rating, needed, tier)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showPartyAnalysisDialog() {
        val allRecords = timeFiltered(dataManager.history.records)
        if (allRecords.isEmpty()) return

        // 日次グラフの表示/非表示 (シンプルビュー)。モンスター集計と共通キーで永続化
        // (iOS の @AppStorage "showStatsTrendGraphs" と対応する設定)
        val prefsStats = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
        val showTrendGraphs = prefsStats.getBoolean("show_stats_trend_graphs", false)

        val sdfInput = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val sdfDisplay = SimpleDateFormat("MM/dd", Locale.US)

        data class PartyStats(
            var partyIndices: MutableSet<Int> = mutableSetOf(), // 元のパーティ番号（0-2）
            val members: List<String>,
            var wins: Int = 0,
            var losses: Int = 0,
            var lastUsed: Long = 0,
            var lastUsedIndex: Int = -1, // 最も新しく使われたパーティ番号
            var isLatest: Boolean = false,
            var isTotal: Boolean = false, // 総合集計行か
            var historyRates: List<WinRateGraphView.PointData> = emptyList()
        ) {
            val total get() = wins + losses
            val winRate get() = if (total > 0) (wins.toDouble() / total * 100.0) else 0.0
            val sortedMembers get() = members.filter { it.isNotEmpty() && it != "?" }.sorted()
        }

        fun getDailyRates(records: List<BattleRecord>): List<WinRateGraphView.PointData> {
            val grouped = records.groupBy {
                try { sdfDate.format(sdfInput.parse(it.timestamp)!!) } catch (_: Exception) { it.timestamp.take(10) }
            }
            return grouped.entries.sortedBy { it.key }.map { (dateStr, dayRecords) ->
                val wins = dayRecords.count { it.result == "WIN" }
                val rate = (wins.toDouble() / dayRecords.size) * 100.0
                val dateLabel = try { sdfDisplay.format(sdfDate.parse(dateStr)!!) } catch (_: Exception) { dateStr.takeLast(5) }
                // タップ時に表示する情報を label に格納。X軸表示用の日付はここでは含めず、ツールチップ用として構成
                val tooltipLabel = String.format(Locale.US, "%s：%dMatches (%s)", RateFormat.percent(rate), dayRecords.size, dateLabel)
                WinRateGraphView.PointData(rate, tooltipLabel)
            }
        }

        // キーを「ソート済みのモンスター名のリスト」にすることで、並び順が違ってもマージする
        val statsMap = mutableMapOf<List<String>, PartyStats>()
        val totalStats = PartyStats(members = emptyList(), isTotal = true)
        
        val latestMembersByIndex = mutableMapOf<Int, List<String>>()
        for (i in 0..2) {
            allRecords.filter { it.partyIndex == i }.maxByOrNull { it.timestamp }?.let {
                latestMembersByIndex[i] = it.myParty.filter { it.isNotEmpty() && it != "?" }.sorted()
            }
        }

        allRecords.forEach { record ->
            if (record.result == "WIN") totalStats.wins++ else totalStats.losses++
            val sortedMembers = record.myParty.filter { it.isNotEmpty() && it != "?" }.sorted()
            val stats = statsMap.getOrPut(sortedMembers) { PartyStats(members = record.myParty) }
            if (record.partyIndex != -1) {
                stats.partyIndices.add(record.partyIndex)
            }
            if (record.result == "WIN") stats.wins++ else stats.losses++
            val time = try { sdfInput.parse(record.timestamp)?.time ?: 0L } catch(_: Exception) { 0L }
            if (time > stats.lastUsed) {
                stats.lastUsed = time
                stats.lastUsedIndex = record.partyIndex
            }
        }

        totalStats.historyRates = getDailyRates(allRecords)
        statsMap.forEach { (sortedKey, stats) ->
            val partyRecords = allRecords.filter { it.myParty.filter { m -> m.isNotEmpty() && m != "?" }.sorted() == sortedKey }
            stats.historyRates = getDailyRates(partyRecords)
            
            // 最新のパーティ構成に含まれているかチェック
            for (i in 0..2) {
                if (latestMembersByIndex[i] == sortedKey) {
                    stats.isLatest = true
                    stats.partyIndices.add(i)
                }
            }
        }

        val displayList = mutableListOf<PartyStats>().apply {
            add(totalStats)
            // 最新の構成を優先して並べる
            for (i in 0..2) {
                statsMap.values.find { it.isLatest && latestMembersByIndex[i] == it.sortedMembers }?.let { 
                    if (!contains(it)) add(it) 
                }
            }
            addAll(statsMap.values.filter { !it.isLatest }.sortedByDescending { it.lastUsed })
        }

        val listView = ListView(this).apply {
            divider = null
            setPadding(16, 16, 16, 16)
            clipToPadding = false
        }
        
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = displayList.size
            override fun getItem(position: Int) = displayList[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val stats = displayList[position]
                val card = MaterialCardView(this@HistoryActivity).apply {
                    layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(0, 8, 0, 8)
                    }
                    radius = 12f * resources.displayMetrics.density
                    cardElevation = 4f * resources.displayMetrics.density
                    setCardBackgroundColor("#252525".toColorInt())
                    strokeWidth = 0
                    
                    val density = resources.displayMetrics.density
                    val contentPad = (12 * density).toInt()

                    val titleText = if (stats.isTotal) {
                        "TOTAL"
                    } else {
                        // メインとなるパーティ（最後、または最新の利用スロット）
                        val mainIdx = stats.lastUsedIndex
                        // その他の利用履歴スロットを昇順で抽出
                        val otherIndices = stats.partyIndices.filter { it != mainIdx && it >= 0 }.sorted()

                        val sb = StringBuilder(if (mainIdx != -1) "P${mainIdx + 1}" else "P?")
                        if (otherIndices.isNotEmpty()) {
                            sb.append(",")
                            sb.append(otherIndices.map { it + 1 }.joinToString(","))
                        }
                        sb.append(if (stats.isLatest) "(最新)" else "(過去)")
                        sb.toString()
                    }
                    // (過去) カードのラベルは iOS 版 (PartyStatsView) と同じくグレー
                    val labelColor = if (!stats.isTotal && !stats.isLatest) Color.GRAY else Color.WHITE
                    val title = TextView(context).apply {
                        text = titleText
                        setTextColor(labelColor)
                        textSize = 14f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    }
                    val rateColor = if (stats.winRate >= 50.0) "#F09199".toColorInt() else "#90D7EC".toColorInt()
                    val matchesStr = getString(R.string.label_matches_format, stats.total)
                    val wlStr = getString(R.string.label_win_lose_format, stats.wins, stats.losses)
                    val useStr = if (stats.isTotal) null else {
                        val usageRate = (stats.total.toDouble() / allRecords.size * 100.0)
                        "Use:${RateFormat.percent(usageRate)}"
                    }

                    fun buildIconsLayout(iconDp: Int, topPad: Int): LinearLayout {
                        val iconsLayout = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            setPadding(0, topPad, 0, 0)
                        }
                        val iconSize = (iconDp * density).toInt()
                        stats.members.forEach { name ->
                            val iv = ImageView(context).apply {
                                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = 4 }
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                dataManager.monsterMaster.find { it.name == name }?.let { monster ->
                                    try { assets.open("templates/${monster.fileName}").use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
                                    catch(_:Exception) { setImageResource(android.R.drawable.ic_menu_help) }
                                } ?: setImageResource(android.R.drawable.ic_menu_help)
                            }
                            applyRoundedCorners(iv)
                            iconsLayout.addView(iv)
                        }
                        return iconsLayout
                    }

                    if (showTrendGraphs) {
                        val horizontalRoot = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            setPadding(contentPad, contentPad, contentPad, contentPad)
                            gravity = Gravity.CENTER_VERTICAL
                        }

                        // 左側コンテンツ (テキストとアイコン)
                        val leftContent = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams((124 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                        }

                        // タイトルと勝率
                        val titleRow = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        }
                        val spacer = View(context).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                        }
                        val rateText = TextView(context).apply {
                            text = RateFormat.percent(stats.winRate)
                            setTextColor(rateColor)
                            textSize = 15f
                            setTypeface(null, android.graphics.Typeface.BOLD)
                        }
                        titleRow.addView(title)
                        titleRow.addView(spacer)
                        titleRow.addView(rateText)
                        leftContent.addView(titleRow)

                        // 対戦数・使用率 (2行に分割、フォーマット統一)
                        val subInfo = TextView(context).apply {
                            text = if (useStr == null) "${matchesStr}\n${wlStr}" else "${matchesStr}\n${wlStr}(${useStr})"
                            setTextColor(Color.LTGRAY)
                            textSize = 11f
                            setPadding(0, 2, 0, 0)
                        }
                        leftContent.addView(subInfo)

                        // モンスターアイコン
                        if (!stats.partyIndices.contains(-1)) {
                            leftContent.addView(buildIconsLayout(28, 8))
                        }
                        horizontalRoot.addView(leftContent)

                        // 右側：勝率推移グラフ
                        val graphContainer = FrameLayout(context).apply {
                            layoutParams = LinearLayout.LayoutParams(0, (80 * density).toInt(), 1f).apply {
                                marginStart = 16
                            }
                            val graph = WinRateGraphView(context).apply {
                                visibleCount = 7 // 日別データは1週間分程度を表示
                                setData(stats.historyRates)
                            }
                            addView(graph)
                        }
                        horizontalRoot.addView(graphContainer)

                        addView(horizontalRoot)
                    } else {
                        // シンプルビュー: モンスター集計と同じメトリクス2列+列ヘッダの形式。
                        // 1列目 ラベル (番号/状態の2行)、2列目 サムネ、3-4列目 使用率/勝率
                        // (iOS PartyStatsView.simpleRowContent と同一構成)
                        val simpleRoot = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            setPadding(contentPad, contentPad, contentPad, contentPad)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        // 「P1,2(過去)」等を「P1,2」+「(過去)」の2行に分割
                        val labelParts = titleText.split("(", limit = 2)
                        val labelCol = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams((52 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                            addView(TextView(context).apply {
                                text = labelParts[0]
                                setTextColor(labelColor)
                                textSize = 13f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            })
                            if (labelParts.size == 2) {
                                addView(TextView(context).apply {
                                    text = "(" + labelParts[1]
                                    setTextColor(labelColor)
                                    textSize = 10f
                                })
                            }
                        }
                        simpleRoot.addView(labelCol)
                        if (!stats.partyIndices.contains(-1)) {
                            simpleRoot.addView(buildIconsLayout(36, 0))
                        }
                        val simpleSpacer = View(context).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                        }
                        simpleRoot.addView(simpleSpacer)

                        fun metricColumn(value: String, sub: String, valueColor: Int) = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams((62 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginStart = (6 * density).toInt()
                            }
                            addView(TextView(context).apply {
                                text = value
                                setTextColor(valueColor)
                                textSize = 17f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                                gravity = Gravity.END
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            })
                            addView(TextView(context).apply {
                                text = sub
                                setTextColor(Color.GRAY)
                                textSize = 9f
                                gravity = Gravity.END
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            })
                        }
                        // TOTAL の使用率は定義上 100%
                        val useValue = if (stats.isTotal) RateFormat.percent(100.0)
                                       else RateFormat.percent(stats.total.toDouble() / allRecords.size * 100.0)
                        simpleRoot.addView(metricColumn(useValue, "${stats.total}回", Color.WHITE))
                        simpleRoot.addView(metricColumn(RateFormat.percent(stats.winRate), "${stats.wins}W-${stats.losses}L", rateColor))

                        addView(simpleRoot)
                    }
                }
                return card
            }
        }

        // 列タイトル行 (シンプルビュー時のみ、TOTAL カードの上に1回だけ表示)。
        // カード内右端のメトリクス列 (62dp ×2、間隔 6dp) と横位置を揃える:
        // 右余白 = listView の padding 16px + カード内 padding 12dp
        val dialogContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (!showTrendGraphs) {
                val d = resources.displayMetrics.density
                fun headerLabel(label: String, marginStartDp: Int) = TextView(this@HistoryActivity).apply {
                    text = label
                    setTextColor(Color.GRAY)
                    textSize = 10f
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams((62 * d).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = (marginStartDp * d).toInt()
                    }
                }
                addView(LinearLayout(this@HistoryActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, (6 * d).toInt(), 16 + (12 * d).toInt(), 0)
                    addView(headerLabel("使用率", 0))
                    addView(headerLabel("勝率", 6))
                })
            }
            addView(listView)
        }

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("パーティ集計")
            .setView(dialogContent)
            .setPositiveButton("閉じる", null)
            .setNegativeButton(if (showTrendGraphs) "グラフ非表示" else "グラフ表示") { _, _ ->
                // 設定を反転して開き直す (カードは構築済みのため再生成が必要)
                prefsStats.edit().putBoolean("show_stats_trend_graphs", !showTrendGraphs).apply()
                showPartyAnalysisDialog()
            }
            .show()
    }

    private fun showMonsterRankingDialog() {
        val allRecords = timeFiltered(dataManager.history.records)
        val filteredRecords = getFilteredRecords(allRecords)
        if (filteredRecords.isEmpty()) return

        val density = resources.displayMetrics.density

        // 日別推移グラフの表示/非表示 (シンプルビュー)。パーティ集計と共通キーで永続化。
        // グラフボタンで切替時は refreshList() で再構築するため var で持つ
        val prefsStats = getSharedPreferences("NakamonPrefs", MODE_PRIVATE)
        var showTrendGraphs = prefsStats.getBoolean("show_stats_trend_graphs", false)

        val sdfInput = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val sdfDisplay = SimpleDateFormat("MM/dd", Locale.US)

        // 日別の全対戦数を計算（出現率の分母用）
        val dailyTotalMatches = allRecords.groupBy {
            try { sdfDate.format(sdfInput.parse(it.timestamp)!!) } catch (_: Exception) { it.timestamp.take(10) }
        }.mapValues { it.value.size }

        // ===== モンスター単体ランキング =====
        val appearanceCount = mutableMapOf<String, Int>()
        val winAgainstCount = mutableMapOf<String, Int>()
        filteredRecords.forEach { record ->
            record.enemyParty.filter { it.isNotEmpty() && it != "?" }.distinct().forEach { name ->
                appearanceCount[name] = appearanceCount.getOrDefault(name, 0) + 1
                if (record.result == "WIN") winAgainstCount[name] = winAgainstCount.getOrDefault(name, 0) + 1
            }
        }
        val totalCount = filteredRecords.size
        // 同率タイも決定的に並ぶよう、副キー → 名前/構成キーまで含めた比較器で順序付ける
        // (iOS MonsterStatsView.sortedRows / sortedPartyRows と同一規則)
        val monsterOrderByCount = compareByDescending<MonsterRankData> { it.count }
            .thenByDescending { it.winRate }.thenBy { it.name }
        val monsterOrderByRateAsc = compareBy<MonsterRankData> { it.winRate }
            .thenByDescending { it.count }.thenBy { it.name }
        val monsterOrderByRateDesc = compareByDescending<MonsterRankData> { it.winRate }
            .thenByDescending { it.count }.thenBy { it.name }
        val partyOrderByCount = compareByDescending<PartyRankData> { it.count }
            .thenByDescending { it.winRate }.thenBy { it.key.joinToString("_") }
        val partyOrderByRateAsc = compareBy<PartyRankData> { it.winRate }
            .thenByDescending { it.count }.thenBy { it.key.joinToString("_") }
        val partyOrderByRateDesc = compareByDescending<PartyRankData> { it.winRate }
            .thenByDescending { it.count }.thenBy { it.key.joinToString("_") }

        val monsterRankingList = appearanceCount.map { (name, count) ->
            val wins = winAgainstCount.getOrDefault(name, 0)
            val winRate = if (count > 0) (wins.toDouble() / count * 100) else 0.0
            val appearanceRate = (count.toDouble() / totalCount * 100)

            // 日別推移データの作成
            val monsterRecords = allRecords.filter { it.enemyParty.contains(name) }
            val dailyMonsterStats = monsterRecords.groupBy {
                try { sdfDate.format(sdfInput.parse(it.timestamp)!!) } catch (_: Exception) { it.timestamp.take(10) }
            }

            val historyData = dailyTotalMatches.keys.sorted().map { dateStr ->
                val dayRecords = dailyMonsterStats[dateStr] ?: emptyList()
                val dayTotalAll = dailyTotalMatches[dateStr] ?: 1

                val appearRate = (dayRecords.size.toDouble() / dayTotalAll * 100.0)
                val winCount = dayRecords.count { it.result == "WIN" }
                val dayWinRate = if (dayRecords.isNotEmpty()) (winCount.toDouble() / dayRecords.size * 100.0) else 0.0

                val displayDate = try { sdfDisplay.format(sdfDate.parse(dateStr)!!) } catch (_: Exception) { dateStr.takeLast(5) }
                MonsterStatsGraphView.DualPointData(dayWinRate, appearRate, displayDate)
            }

            MonsterRankData(name, count, appearanceRate, winRate, historyData)
        }.sortedWith(monsterOrderByCount).toMutableList()

        // ===== 敵パーティ構成ランキング (順序無視・4体識別必須) =====
        var qualifiedPartyBattles = 0
        val partyMap = mutableMapOf<List<String>, IntArray>() // [count, wins]
        filteredRecords.forEach { record ->
            val cleaned = record.enemyParty.filter { it.isNotEmpty() && it != "?" }
            if (cleaned.size != 4) return@forEach
            qualifiedPartyBattles++
            val key = cleaned.sorted()
            val entry = partyMap.getOrPut(key) { intArrayOf(0, 0) }
            entry[0]++
            if (record.result == "WIN") entry[1]++
        }
        val partyTotalDenominator = qualifiedPartyBattles.coerceAtLeast(1)
        val partyRankingList = partyMap.map { (key, entry) ->
            val count = entry[0]
            val wins = entry[1]
            val winRate = if (count > 0) (wins.toDouble() / count * 100) else 0.0
            val appearanceRate = (count.toDouble() / partyTotalDenominator * 100)
            PartyRankData(key, count, appearanceRate, winRate)
        }.sortedWith(partyOrderByCount).toMutableList()

        val listView = ListView(this).apply {
            divider = null
            setPadding(16, 16, 16, 16)
            clipToPadding = false
        }

        var currentMode = 0  // 0 = monster, 1 = party
        var sortMode = 0     // 0: 出現数(降), 1: 勝率(昇), 2: 勝率(降)

        fun buildMonsterCard(position: Int, data: MonsterRankData): View {
            return MaterialCardView(this@HistoryActivity).apply {
                layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, (3 * density).toInt(), 0, (3 * density).toInt())
                }
                radius = 8f * density
                cardElevation = 2f * density
                setCardBackgroundColor("#252525".toColorInt())
                strokeWidth = 0

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val ph = (10 * density).toInt()
                    val pv = (4 * density).toInt()
                    setPadding(ph, pv, ph, pv)
                    gravity = Gravity.CENTER_VERTICAL
                }

                val rankText = TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((32 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                    text = "${position + 1}"
                    setTextColor(Color.GRAY)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTypeface(null, Typeface.BOLD)
                }
                root.addView(rankText)

                val iconSize = (40 * density).toInt()
                val imageView = ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    dataManager.monsterMaster.find { it.name == data.name }?.let { monster ->
                        try { assets.open("templates/${monster.fileName}").use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
                        catch(_: Exception) { setImageResource(android.R.drawable.ic_menu_help) }
                    } ?: setImageResource(android.R.drawable.ic_menu_help)
                }
                applyRoundedCorners(imageView)
                root.addView(imageView)

                val winRateColor = when {
                    data.winRate >= 80.0 -> "#F09199".toColorInt()
                    data.winRate >= 50.0 -> Color.WHITE
                    else -> "#90D7EC".toColorInt()
                }
                val nameText = TextView(context).apply {
                    text = data.name
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                }

                if (showTrendGraphs) {
                    val infoLayout = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams((90 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = (8 * density).toInt()
                        }
                    }
                    val appearText = TextView(context).apply {
                        text = String.format(Locale.US, "出現:%d回(%s)", data.count, RateFormat.percent(data.appearanceRate))
                        setTextColor(Color.LTGRAY)
                        textSize = 10f
                    }
                    val winRateText = TextView(context).apply {
                        text = "勝率:" + RateFormat.percent(data.winRate)
                        setTextColor(winRateColor)
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                    }
                    infoLayout.addView(nameText)
                    infoLayout.addView(appearText)
                    infoLayout.addView(winRateText)
                    root.addView(infoLayout)

                    val graphContainer = FrameLayout(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, (60 * density).toInt(), 1f).apply {
                            marginStart = (4 * density).toInt()
                        }
                        val graph = MonsterStatsGraphView(context).apply {
                            setData(data.historyData)
                        }
                        addView(graph)
                    }
                    root.addView(graphContainer)
                } else {
                    // シンプルビュー: 名前を左に、右の空きスペースへ「出現率」「勝率」を
                    // 大きめ数字 (17sp) の2列で配置。列タイトルは simpleHeaderRow に1回だけ
                    // 表示し、% の下には実数 (回数 / W-L) を併記する
                    // (iOS MonsterStatsView.simpleMetric と同一構成)
                    nameText.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = (8 * density).toInt()
                    }
                    root.addView(nameText)

                    fun metricColumn(value: String, sub: String, valueColor: Int) = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams((62 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = (6 * density).toInt()
                        }
                        addView(TextView(context).apply {
                            text = value
                            setTextColor(valueColor)
                            textSize = 17f
                            setTypeface(null, Typeface.BOLD)
                            gravity = Gravity.END
                            maxLines = 1
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            // 文字サイズ拡大端末で「100.0%」が列幅 (62dp) を超えて隣列を押し出す崩れの対策 (26.11.1):
                            // 列幅に収まるよう 10〜17sp で自動縮小
                            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 10, 17, 1, TypedValue.COMPLEX_UNIT_SP)
                        })
                        addView(TextView(context).apply {
                            text = sub
                            setTextColor(Color.GRAY)
                            textSize = 9f
                            gravity = Gravity.END
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        })
                    }
                    // winRate = wins/count*100 なので実数を逆算 (丸め誤差なし)
                    val wins = Math.round(data.winRate * data.count / 100.0).toInt()
                    val losses = data.count - wins
                    root.addView(metricColumn(RateFormat.percent(data.appearanceRate), "${data.count}回", Color.WHITE))
                    root.addView(metricColumn(RateFormat.percent(data.winRate), "${wins}W-${losses}L", winRateColor))
                }

                addView(root)
            }
        }

        fun buildPartyCard(position: Int, data: PartyRankData): View {
            return MaterialCardView(this@HistoryActivity).apply {
                layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, (3 * density).toInt(), 0, (3 * density).toInt())
                }
                radius = 8f * density
                cardElevation = 2f * density
                setCardBackgroundColor("#252525".toColorInt())
                strokeWidth = 0

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val ph = (10 * density).toInt()
                    val pv = (6 * density).toInt()
                    setPadding(ph, pv, ph, pv)
                    gravity = Gravity.CENTER_VERTICAL
                }

                val rankText = TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((32 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                    text = "${position + 1}"
                    setTextColor(Color.GRAY)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTypeface(null, Typeface.BOLD)
                }
                root.addView(rankText)

                // サムネイル 4 枚のサイズは利用可能な幅から逆算する (上限 40dp、下限 26dp)。
                // 固定 40dp だと「順位 32 + 4 枚 × 44 + 指標 2 列 × 68 + 余白」≒ 364dp で、表示サイズを大きくした
                // 端末 (dp 幅 320〜360) では右端の勝率列が画面外へ押し出されて見切れていた (26.11.1、SNS 報告)
                val iconMargin = (4 * density).toInt()
                val dialogContentWidth = resources.displayMetrics.widthPixels - (64 * density).toInt()   // ダイアログ左右の余白ぶん
                val fixedWidth = (32 + 2 * (62 + 6) + 2 * 10 + 8) * density                            // 順位 + 指標 2 列 + 内側余白
                val iconSize = ((dialogContentWidth - fixedWidth) / 4f - iconMargin).toInt()
                    .coerceIn((26 * density).toInt(), (40 * density).toInt())
                val iconRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                // 壁モンスターを左側へ並べ替える (集計キーは順序無視のまま、表示順だけ変更)
                val displayOrder = data.key.sortedWith(Comparator { a, b ->
                    val aWall = dataManager.monsterMaster.find { it.name == a }?.isWall == true
                    val bWall = dataManager.monsterMaster.find { it.name == b }?.isWall == true
                    if (aWall != bWall) {
                        if (aWall) -1 else 1
                    } else {
                        a.compareTo(b)
                    }
                })
                displayOrder.forEach { name ->
                    val iv = ImageView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = iconMargin }
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        dataManager.monsterMaster.find { it.name == name }?.let { monster ->
                            try { assets.open("templates/${monster.fileName}").use { setImageBitmap(BitmapFactory.decodeStream(it)) } }
                            catch(_: Exception) { setImageResource(android.R.drawable.ic_menu_help) }
                        } ?: setImageResource(android.R.drawable.ic_menu_help)
                    }
                    applyRoundedCorners(iv)
                    iconRow.addView(iv)
                }
                root.addView(iconRow)

                val spacer = View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                }
                root.addView(spacer)

                // モンスタータブと同じメトリクス2列 (列タイトルは simpleHeaderRow が担う)。
                // パーティ行にはグラフがないためレイアウトは常時この形
                val winRateColor = when {
                    data.winRate >= 80.0 -> "#F09199".toColorInt()
                    data.winRate >= 50.0 -> Color.WHITE
                    else -> "#90D7EC".toColorInt()
                }
                fun metricColumn(value: String, sub: String, valueColor: Int) = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams((62 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = (6 * density).toInt()
                    }
                    addView(TextView(context).apply {
                        text = value
                        setTextColor(valueColor)
                        textSize = 17f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.END
                        maxLines = 1
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        // 列幅に収まるよう 10〜17sp で自動縮小 (モンスタータブの metricColumn と同じ、26.11.1)
                        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 10, 17, 1, TypedValue.COMPLEX_UNIT_SP)
                    })
                    addView(TextView(context).apply {
                        text = sub
                        setTextColor(Color.GRAY)
                        textSize = 9f
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    })
                }
                // winRate = wins/count*100 なので実数を逆算 (丸め誤差なし)
                val wins = Math.round(data.winRate * data.count / 100.0).toInt()
                val losses = data.count - wins
                root.addView(metricColumn(RateFormat.percent(data.appearanceRate), "${data.count}回", Color.WHITE))
                root.addView(metricColumn(RateFormat.percent(data.winRate), "${wins}W-${losses}L", winRateColor))

                addView(root)
            }
        }

        val emptyPartyView = TextView(this).apply {
            text = "4 体識別できた戦績がまだありません"
            setTextColor(Color.GRAY)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, (60 * density).toInt(), 0, (60 * density).toInt())
            visibility = View.GONE
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = if (currentMode == 0) monsterRankingList.size else partyRankingList.size
            override fun getItem(position: Int): Any = if (currentMode == 0) monsterRankingList[position] else partyRankingList[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                return if (currentMode == 0) buildMonsterCard(position, monsterRankingList[position])
                       else buildPartyCard(position, partyRankingList[position])
            }
        }
        listView.adapter = adapter

        fun updateTabStyle(tab: TextView, selected: Boolean) {
            if (selected) {
                tab.setTextColor("#F09199".toColorInt())
                tab.setTypeface(null, Typeface.BOLD)
            } else {
                tab.setTextColor(Color.GRAY)
                tab.setTypeface(null, Typeface.NORMAL)
            }
        }

        fun makeTab(label: String, isSelected: Boolean): TextView {
            return TextView(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                gravity = Gravity.CENTER
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
                textSize = 14f
                isClickable = true
                isFocusable = true
                updateTabStyle(this, isSelected)
            }
        }

        val monsterTab = makeTab("モンスター", true)
        val partyTab = makeTab("パーティ", false)

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), 0)
            addView(monsterTab)
            addView(partyTab)
        }

        // シンプルビューの列タイトル行 (モンスタータブのみ、1位カードの上に1回だけ表示)。
        // カード内右端のメトリクス列 (62dp ×2、間隔 6dp) と横位置を揃える:
        // 右余白 = listView の padding 16px + カード内 padding 10dp
        fun makeHeaderLabel(label: String, marginStartDp: Int) = TextView(this).apply {
            text = label
            setTextColor(Color.GRAY)
            textSize = 10f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams((62 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (marginStartDp * density).toInt()
            }
        }
        val simpleHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (6 * density).toInt(), 16 + (10 * density).toInt(), 0)
            addView(makeHeaderLabel("出現率", 0))
            addView(makeHeaderLabel("勝率", 6))
        }

        fun updateSimpleHeader() {
            // モンスタータブはシンプルビュー時のみ、パーティタブ (グラフなし) は常時表示。
            // ただしパーティタブが空 (emptyPartyView 表示中) のときは出さない
            val visible = if (currentMode == 1) partyRankingList.isNotEmpty() else !showTrendGraphs
            simpleHeaderRow.visibility = if (visible) View.VISIBLE else View.GONE
        }
        updateSimpleHeader()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabBar)
            addView(simpleHeaderRow)
            addView(listView)
            addView(emptyPartyView)
        }

        val titlePrefix = if (filterPartyIndex == -1) getString(R.string.analysis_label_all) else getString(R.string.analysis_label_party_format, filterPartyIndex + 1)

        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(getString(R.string.analysis_title_appearance_format, titlePrefix))
            .setView(container)
            .setPositiveButton(R.string.btn_close, null)
            .setNeutralButton("勝率の低い順", null)
            .setNegativeButton(if (showTrendGraphs) "グラフ非表示" else "グラフ表示", null)
            .create()

        fun titleSubject(): String = if (currentMode == 0) "敵モンスター" else "敵パーティ"

        fun updateTitle() {
            val base = "$titlePrefix: ${titleSubject()}出現率"
            dialog.setTitle(when (sortMode) {
                1 -> "勝率の低い順: $base"
                2 -> "勝率の高い順: $base"
                else -> base
            })
        }

        fun applySort() {
            if (currentMode == 0) {
                when (sortMode) {
                    0 -> monsterRankingList.sortWith(monsterOrderByCount)
                    1 -> monsterRankingList.sortWith(monsterOrderByRateAsc)
                    2 -> monsterRankingList.sortWith(monsterOrderByRateDesc)
                }
            } else {
                when (sortMode) {
                    0 -> partyRankingList.sortWith(partyOrderByCount)
                    1 -> partyRankingList.sortWith(partyOrderByRateAsc)
                    2 -> partyRankingList.sortWith(partyOrderByRateDesc)
                }
            }
        }

        fun refreshList() {
            val showEmpty = currentMode == 1 && partyRankingList.isEmpty()
            listView.visibility = if (showEmpty) View.GONE else View.VISIBLE
            emptyPartyView.visibility = if (showEmpty) View.VISIBLE else View.GONE
            adapter.notifyDataSetChanged()
        }

        fun selectTab(mode: Int) {
            if (currentMode == mode) return
            currentMode = mode
            updateTabStyle(monsterTab, currentMode == 0)
            updateTabStyle(partyTab, currentMode == 1)
            applySort()
            refreshList()
            updateTitle()
            updateSimpleHeader()
        }

        monsterTab.setOnClickListener { selectTab(0) }
        partyTab.setOnClickListener { selectTab(1) }

        dialog.setOnShowListener {
            val sortButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            sortButton.setOnClickListener {
                sortMode = (sortMode + 1) % 3
                when (sortMode) {
                    0 -> sortButton.text = "勝率の低い順"
                    1 -> sortButton.text = "勝率の高い順"
                    2 -> sortButton.text = "出現数の多い順"
                }
                applySort()
                refreshList()
                updateTitle()
            }
            // グラフ表示/非表示の切替 (ソートと同じく dismiss せずリスト再構築)
            val graphButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            graphButton.setOnClickListener {
                showTrendGraphs = !showTrendGraphs
                prefsStats.edit().putBoolean("show_stats_trend_graphs", showTrendGraphs).apply()
                graphButton.text = if (showTrendGraphs) "グラフ非表示" else "グラフ表示"
                refreshList()
                updateSimpleHeader()
            }
        }
        dialog.show()
    }

    data class MonsterRankData(
        val name: String,
        val count: Int,
        val appearanceRate: Double,
        val winRate: Double,
        val historyData: List<MonsterStatsGraphView.DualPointData> = emptyList()
    )

    /** 敵パーティ構成ランキング用 (順序無視・4体識別済み戦績のみ集計) */
    data class PartyRankData(
        val key: List<String>,         // 4 体ソート済み
        val count: Int,
        val appearanceRate: Double,
        val winRate: Double
    )

    private fun showEditRecordDialog(position: Int) {
        // 範囲外ガード (呼び出し元の index 解決が失敗した場合に別レコードを操作/クラッシュしない)
        val record = dataManager.history.records.getOrNull(position) ?: return
        val options = arrayOf(
            getString(R.string.edit_option_toggle_result, if (record.result == "WIN") "→LOSE" else "→WIN"),
            getString(R.string.edit_option_change_party, record.partyIndex + 1),
            getString(R.string.edit_option_change_monsters),
            getString(R.string.edit_option_delete),
            getString(R.string.edit_option_insert_after),
            "マッチングスコアを確認",
            if (record.memo.isNullOrBlank()) "メモを追加" else "メモを編集"
        )
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.edit_record_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleResult(position)
                    1 -> showPartyEditSelector(position)
                    2 -> showMonsterEditSelector(position)
                    3 -> deleteRecord(position)
                    4 -> insertRecordAfter(position)
                    5 -> showScoreDetailsDialog(position)
                    6 -> showMemoDialog(position)
                }
            }
            .show()
    }

    /**
     * レコードのメモ入力 (2026-11-02)。最大 BattleRecordMemo.MAX_LENGTH 文字、残数表示付き。
     * 「保存」で空にするか「削除」でメモを消す。保存は updateAndSave 経由 (REC 中の追記を消さない読み直し付き)
     */
    private fun showMemoDialog(position: Int) {
        val record = dataManager.history.records.getOrNull(position) ?: return
        val max = BattleRecordMemo.MAX_LENGTH
        val density = resources.displayMetrics.density
        val input = EditText(this).apply {
            setText(record.memo ?: "")
            setSelection(text.length)
            hint = "例：初手あまいいき"
            filters = arrayOf(android.text.InputFilter.LengthFilter(max))
            maxLines = 3
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val counter = TextView(this).apply {
            text = "${input.text.length}/$max"
            textSize = 12f
            setTextColor(Color.GRAY)
            gravity = Gravity.END
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { counter.text = "${s?.length ?: 0}/$max" }
        })
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * density).toInt()
            setPadding(p, (8 * density).toInt(), p, 0)
            addView(input)
            addView(counter)
        }
        val builder = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(if (record.memo.isNullOrBlank()) "メモを追加" else "メモを編集")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val text = input.text.toString().trim().take(max)
                updateAndSave(position, record.copy(memo = text.ifEmpty { null }))
            }
            .setNegativeButton("キャンセル", null)
        if (!record.memo.isNullOrBlank()) {
            builder.setNeutralButton("削除") { _, _ -> updateAndSave(position, record.copy(memo = null)) }
        }
        // キーボードを最初から出す (ビーフ指摘 2026-11-03)。show() の後に setSoftInputMode しても効かないため、
        // 表示前に ALWAYS_VISIBLE を指定し、念のため表示後に showSoftInput も呼ぶ
        val dialog = builder.create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
        input.post {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun showScoreDetailsDialog(position: Int) {
        val records = dataManager.history.records
        val record = records.getOrNull(position) ?: return
        val isLatest = (position == records.size - 1)
        
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
            setBackgroundColor(0xFF222222.toInt()) // 背景をダークに固定
        }

        fun createSectionTitle(text: String) = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 10, 0, 5)
            setTextColor(Color.LTGRAY)
        }

        fun createRoiImageView(label: String, score: Double, name: String = ""): View {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(5, 5, 5, 5)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams((60 * resources.displayMetrics.density).toInt(), (60 * resources.displayMetrics.density).toInt())
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF333333.toInt())
                
                if (isLatest) {
                    val file = File(filesDir, "last_roi_$label.png")
                    if (file.exists()) setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
                    else setImageResource(android.R.drawable.ic_menu_report_image)
                } else {
                    setImageResource(android.R.drawable.ic_menu_report_image)
                }
            }
            val scoreText = TextView(this).apply {
                text = String.format(Locale.US, "%.3f", score)
                textSize = 10f
                gravity = Gravity.CENTER
                setTextColor(if (score >= 0.7) Color.GREEN else if (score >= 0.4) Color.YELLOW else Color.RED)
            }
            container.addView(imageView)
            container.addView(scoreText)
            if (name.isNotEmpty()) {
                container.addView(TextView(this).apply {
                    text = name
                    textSize = 8f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setTextColor(Color.WHITE)
                })
            }
            return container
        }

        // --- パーティ ＆ VS ---
        root.addView(createSectionTitle("【基本判定】"))
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        
        // P1〜P3の3枚を並べて表示
        val partyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f)
        }
        repeat(3) { i ->
            partyContainer.addView(createRoiImageView("party_p$i", record.partySelectScores?.getOrNull(i) ?: 0.0, "P${i + 1}"))
        }
        topRow.addView(partyContainer)

        topRow.addView(createRoiImageView("vs", record.vsScore ?: 0.0, "VSロゴ"))
        root.addView(topRow)

        // --- 味方 ---
        root.addView(createSectionTitle("【味方パーティ】"))
        val myRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        record.myParty.forEachIndexed { i, name ->
            myRow.addView(createRoiImageView("monster_$i", record.myPartyScores?.getOrNull(i) ?: 0.0, name))
        }
        root.addView(myRow)

        // --- 敵 ---
        root.addView(createSectionTitle("【敵パーティ】"))
        val enemyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        record.enemyParty.forEachIndexed { i, name ->
            enemyRow.addView(createRoiImageView("monster_${i + 4}", record.enemyPartyScores?.getOrNull(i) ?: 0.0, name))
        }
        root.addView(enemyRow)

        // --- 勝敗 ---
        root.addView(createSectionTitle("【勝敗ロゴ】"))
        val resultRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        resultRow.addView(createRoiImageView("result", record.resultScore ?: 0.0, record.result))
        root.addView(resultRow)

        if (!isLatest) {
            root.addView(TextView(this).apply {
                text = "※画像表示は最新の記録のみ対応しています"
                textSize = 10f
                setPadding(0, 20, 0, 0)
                setTextColor(Color.GRAY)
            })
        }

        val scrollView = ScrollView(this).apply { addView(root) }

        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle("マッチングスコア詳細")
            .setView(scrollView)
            .setPositiveButton("閉じる", null)
            .show()
    }

    private fun showPartyEditSelector(recordPos: Int) {
        val parties = arrayOf(
            getString(R.string.label_party_name_format, 1),
            getString(R.string.label_party_name_format, 2),
            getString(R.string.label_party_name_format, 3)
        )
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.edit_party_title)
            .setItems(parties) { _, which ->
                val record = dataManager.history.records[recordPos]
                updateAndSave(recordPos, record.copy(partyIndex = which))
            }
            .show()
    }

    private fun showMonsterEditSelector(recordPos: Int) {
        val record = dataManager.history.records[recordPos]
        val scroll = HorizontalScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(10, 20, 10, 20)
            gravity = Gravity.CENTER
        }
        scroll.addView(container)
        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.edit_monster_title)
            .setView(scroll)
            .create()
        val allMonsters = record.myParty + record.enemyParty
        allMonsters.forEachIndexed { index, name ->
            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(100, 100).apply { setMargins(4, 0, 4, 0) }
                // 他のサムネと統一: 正方形 ROI を CENTER_CROP で埋める + 角丸
                scaleType = ImageView.ScaleType.CENTER_CROP
                val monsterData = dataManager.monsterMaster.find { it.name == name }
                if (monsterData != null) {
                    try {
                        assets.open("templates/${monsterData.fileName}").use {
                            setImageBitmap(BitmapFactory.decodeStream(it))
                        }
                    } catch (_: Exception) {
                        setImageResource(android.R.drawable.ic_menu_help)
                    }
                }
            }
            applyRoundedCorners(imageView)
            imageView.apply {
                setOnClickListener {
                    val isMyParty = index < 4
                    val monsterIndex = if (isMyParty) index else index - 4
                    showMonsterPicker { selectedName ->
                        val currentRecord = dataManager.history.records[recordPos]
                        val newMyParty = currentRecord.myParty.toMutableList()
                        val newEnemyParty = currentRecord.enemyParty.toMutableList()
                        if (isMyParty) newMyParty[monsterIndex] = selectedName
                        else newEnemyParty[monsterIndex] = selectedName
                        
                        val updatedRecord = currentRecord.copy(myParty = newMyParty, enemyParty = newEnemyParty)
                        updateAndSave(recordPos, updatedRecord)
                        
                        val monsterData = dataManager.monsterMaster.find { it.name == selectedName }
                        if (monsterData != null) {
                            try {
                                assets.open("templates/${monsterData.fileName}").use {
                                    setImageBitmap(BitmapFactory.decodeStream(it))
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
            if (index == 4) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(2, 60).apply { setMargins(10, 0, 10, 0) }
                    setBackgroundColor(Color.GRAY)
                }
                container.addView(divider)
            }
            container.addView(imageView)
        }
        dialog.show()
    }

    private fun showMonsterPicker(onSelected: (String) -> Unit) {
        val gridView = GridView(this).apply {
            numColumns = 4
            setPadding(20, 20, 20, 20)
            verticalSpacing = 24
            horizontalSpacing = 24
            adapter = object : BaseAdapter() {
                override fun getCount(): Int = dataManager.monsterMaster.size
                override fun getItem(position: Int): Any = dataManager.monsterMaster[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    // GridView の自動カラム幅で width が拡張されるため、onMeasure で width = height を
                    // 強制し、正方形セルにする (旧版はテンプレ縦長 (78x130) がそのまま見えていた)
                    val imageView = (convertView as? ImageView) ?: object : ImageView(this@HistoryActivity) {
                        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                            super.onMeasure(widthMeasureSpec, widthMeasureSpec)
                        }
                    }.apply {
                        layoutParams = android.widget.AbsListView.LayoutParams(
                            android.widget.AbsListView.LayoutParams.MATCH_PARENT,
                            android.widget.AbsListView.LayoutParams.WRAP_CONTENT
                        )
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setPadding(4, 4, 4, 4)
                    }
                    applyRoundedCorners(imageView)
                    val monster = dataManager.monsterMaster[position]
                    try {
                        assets.open("templates/${monster.fileName}").use {
                            imageView.setImageBitmap(BitmapFactory.decodeStream(it))
                        }
                    } catch (_: Exception) {
                        imageView.setImageResource(android.R.drawable.ic_menu_help)
                    }
                    return imageView
                }
            }
        }
        val dialog = AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.picker_monster_title)
            .setView(gridView)
            .create()
        gridView.setOnItemClickListener { _, _, position, _ ->
            onSelected(dataManager.monsterMaster[position].name)
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun updateAndSave(position: Int, newRecord: BattleRecord) {
        // 編集前にディスクから読み直す (REC 中にサービスが追記した記録を上書きで消さないため)。
        // サービスは末尾に追記するだけなので、既存レコードの position はそのまま有効
        dataManager.loadHistory(dataManager.currentFileName)
        if (position !in dataManager.history.records.indices) return
        dataManager.history.records[position] = newRecord
        dataManager.saveHistory()
        notifyServiceHistoryChanged()
        setupUI()
    }

    private fun toggleResult(position: Int) {
        val record = dataManager.history.records[position]
        val newResult = if (record.result == "WIN") "LOSE" else "WIN"
        if (newResult == "WIN") {
            dataManager.history.totalWins++; dataManager.history.totalLosses--
        } else {
            dataManager.history.totalWins--; dataManager.history.totalLosses++
        }
        updateAndSave(position, record.copy(result = newResult))
    }

    private fun deleteRecord(position: Int) {
        dataManager.loadHistory(dataManager.currentFileName)   // REC 中の追記を消さないよう読み直し
        val record = dataManager.history.records.getOrNull(position) ?: return
        if (record.result == "WIN") dataManager.history.totalWins-- else dataManager.history.totalLosses--
        dataManager.history.records.removeAt(position)
        dataManager.saveHistory()
        notifyServiceHistoryChanged()
        setupUI()
    }

    private fun insertRecordAfter(position: Int) {
        val parties = arrayOf(
            getString(R.string.label_party_name_format, 1),
            getString(R.string.label_party_name_format, 2),
            getString(R.string.label_party_name_format, 3)
        )
        AlertDialog.Builder(this, R.style.Theme_NakamonRec_Dialog)
            .setTitle(R.string.edit_party_title)
            .setItems(parties) { _, partyIndex ->
                val latestPartyForIndex = dataManager.history.records
                    .filter { it.partyIndex == partyIndex }
                    .maxByOrNull { it.timestamp }
                    ?.myParty ?: listOf("?", "?", "?", "?")

                val newRecord = BattleRecord(
                    timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
                    result = "WIN",
                    partyIndex = partyIndex,
                    myParty = latestPartyForIndex,
                    enemyParty = listOf("?", "?", "?", "?")
                )

                dataManager.loadHistory(dataManager.currentFileName)   // REC 中の追記を消さないよう読み直し
                val insertAt = (position + 1).coerceIn(0, dataManager.history.records.size)
                dataManager.history.records.add(insertAt, newRecord)
                dataManager.history.totalWins++
                dataManager.saveHistory()
                notifyServiceHistoryChanged()
                setupUI()
                binding.recyclerViewHistory.smoothScrollToPosition(position + 1)
                showEditRecordDialog(position + 1)
            }
            .show()
    }

    /**
     * REC 中にサービスが戦績を保存したら読み直す (分割画面で DQW の横に戦績を表示しているとき追従させる。26.12.1)。
     * 編集操作はどれも保存前にファイルを読み直し、レコードの位置 (サービスは末尾に追記するだけ) で書き換えるので、
     * ダイアログを開いている間に裏で読み直しても編集内容は失われない。一覧は DiffUtil 更新でスクロール位置を保つ
     */
    private val historyUpdatedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != MediaCaptureService.ACTION_HISTORY_UPDATED) return
            dataManager.loadHistory(dataManager.currentFileName)
            setupUI()
        }
    }

    override fun onStart() {
        super.onStart()
        androidx.core.content.ContextCompat.registerReceiver(
            this, historyUpdatedReceiver,
            android.content.IntentFilter(MediaCaptureService.ACTION_HISTORY_UPDATED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(historyUpdatedReceiver)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun showTopToast(message: String) {
        val toast = Toast.makeText(this, message, Toast.LENGTH_SHORT)
        toast.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, 200)
        toast.show()
    }
}
