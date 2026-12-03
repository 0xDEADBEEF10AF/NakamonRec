package com.dqw.nakamonrec

import android.content.Context
import androidx.core.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.JsonParseException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BattleDataManager(private val context: Context) {
    companion object {
        /** 戦績ファイルの書き込み・退避をプロセス内で直列化する (インスタンスの saveLock では別インスタンス同士を防げない) */
        private val fileWriteLock = Any()

        /** 読めずに退避した戦績ファイル名。メイン画面が 1 回だけ知らせて消す */
        @Volatile private var brokenFileNotice: String? = null

        fun consumeBrokenFileNotice(): String? = brokenFileNotice.also { brokenFileNotice = null }
    }

    private val gson = Gson()

    /** 戦績を保存するたびに呼ばれる (REC 中のサービスが、表示中の画面へ更新を知らせるのに使う。26.12.1) */
    var onHistorySaved: (() -> Unit)? = null

    // デフォルト名を統一
    var currentFileName: String = "default_record"
    var history: BattleHistory = BattleHistory()
    var monsterMaster: List<MonsterData> = emptyList()
    // 略称 (shortName) → 正式名称 (name)。履歴・軽負荷・CSV など読み出し側の正規化に使う
    private var aliasToName: Map<String, String> = emptyMap()
    var analysisMode: String = "normal" // "normal" or "light"
    val lightModeMonsters = mutableSetOf<String>() // 軽負荷モードの対象モンスター名

    // ユーザー可変の検知閾値 (デフォルト 0.4、許容範囲 0.4〜0.8)
    var vsThreshold: Double = BattleAnalyzer.DEFAULT_VS_THRESHOLD
    var winThreshold: Double = BattleAnalyzer.DEFAULT_WIN_THRESHOLD
    var loseThreshold: Double = BattleAnalyzer.DEFAULT_LOSE_THRESHOLD

    init {
        loadMasterData()
    }

    private fun loadMasterData() {
        // 解析モードと絞り込み設定の読み込み
        val prefs = context.getSharedPreferences("analysis_prefs", Context.MODE_PRIVATE)
        analysisMode = prefs.getString("mode", "normal") ?: "normal"
        
        lightModeMonsters.clear()
        if (prefs.contains("light_monsters")) {
            lightModeMonsters.addAll(prefs.getStringSet("light_monsters", emptySet()) ?: emptySet())
        }

        vsThreshold = prefs.getFloat("vs_threshold", BattleAnalyzer.DEFAULT_VS_THRESHOLD.toFloat()).toDouble()
            .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
        winThreshold = prefs.getFloat("win_threshold", BattleAnalyzer.DEFAULT_WIN_THRESHOLD.toFloat()).toDouble()
            .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
        loseThreshold = prefs.getFloat("lose_threshold", BattleAnalyzer.DEFAULT_LOSE_THRESHOLD.toFloat()).toDouble()
            .coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)

        try {
            // モンスターマスタの読み込み
            val json = context.assets.open("monsters.json").bufferedReader().use { it.readText() }
            monsterMaster = gson.fromJson(json, Array<MonsterData>::class.java).toList()
            aliasToName = monsterMaster.mapNotNull { m -> m.shortName?.let { it to m.name } }.toMap()
            // 保存済みの軽負荷リストに略称が残っていれば正式名称へ寄せる (書き戻しは次回の保存時)
            if (lightModeMonsters.isNotEmpty()) {
                val normalized = lightModeMonsters.map { canonicalName(it) }
                lightModeMonsters.clear()
                lightModeMonsters.addAll(normalized)
            }

            // 保存データが空（または未存在）の場合に target_monsters.json から初期値を読み込む
            if (lightModeMonsters.isEmpty()) {
                try {
                    val targetJson = context.assets.open("target_monsters.json").bufferedReader().use { it.readText() }
                    val defaultTargets = gson.fromJson(targetJson, Array<MonsterData>::class.java)
                    if (defaultTargets != null) {
                        lightModeMonsters.addAll(defaultTargets.map { canonicalName(it.name) })
                        // 初回起動時や、意図的に空にした場合でも「初期リスト」は一度保存する
                        saveAnalysisSettings()
                    }
                } catch (e: Exception) {
                    android.util.Log.e("DataManager", "Failed to load target_monsters.json: ${e.message}")
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 前提: name と shortName を合わせて重複なし (略称での逆引きが曖昧にならないため)。
        // デバッグビルドでは起動時に落として気づけるようにする (try の外に置き、上の catch に飲まれないようにする)
        val allNames = monsterMaster.map { it.name } + monsterMaster.mapNotNull { it.shortName }
        val dup = allNames.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
        if (dup.isNotEmpty()) {
            android.util.Log.e("DataManager", "monsters.json: name/shortName が重複しています: $dup")
            val isDebuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            check(!isDebuggable) { "monsters.json: name/shortName が重複しています: $dup" }
        }
    }

    /** 略称 (shortName) で保存された名前を正式名称 (name) に寄せる。該当がなければそのまま返す */
    fun canonicalName(name: String): String = aliasToName[name] ?: name

    /** 正式名称・略称のどちらに一致しても引き当てる (INPUT 側の照合) */
    fun findMonster(name: String): MonsterData? =
        monsterMaster.firstOrNull { it.name == name || it.shortName == name }

    /** レコード内のモンスター名を正式名称へ正規化する (履歴の読み込み・CSV 取り込みで使用) */
    fun normalizeNames(record: BattleRecord) {
        record.myParty = record.myParty.map { canonicalName(it) }
        record.enemyParty = record.enemyParty.map { canonicalName(it) }
    }

    fun addRecord(
        result: String,
        myParty: List<String>,
        enemyParty: List<String>,
        partyIndex: Int,
        vsScore: Double? = null,
        myPartyScores: List<Double>? = null,
        enemyPartyScores: List<Double>? = null,
        resultScore: Double? = null,
        partySelectScores: List<Double>? = null
    ): BattleRecord {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val record = BattleRecord(
            timestamp, result, partyIndex, myParty, enemyParty,
            vsScore, myPartyScores, enemyPartyScores, resultScore,
            partySelectScores
        )
        // グランプリ追記 (キャプチャスレッド) との read-modify-write 競合を防ぐ
        synchronized(saveLock) {
            if (result == "WIN") history.totalWins++ else history.totalLosses++
            history.records.add(record)
            saveHistory()
        }
        return record
    }

    fun updateRecord(record: BattleRecord) {
        // オブジェクト参照が同じなので history.records 内のデータも更新されているが
        // 明示的に保存を走らせる
        saveHistory()
    }

    // グランプリ記録 (通常戦績とは別系列 history.grandPrixRecords)。
    // グランプリ追記 (キャプチャスレッド) と戦績追記が同時に走り得るため saveLock で直列化。
    private val saveLock = Any()

    fun loadGrandPrixRecords(): List<GrandPrixRecord> =
        history.grandPrixRecords?.toList() ?: emptyList()

    fun appendGrandPrix(record: GrandPrixRecord) {
        synchronized(saveLock) {
            val list = history.grandPrixRecords ?: mutableListOf<GrandPrixRecord>().also {
                history.grandPrixRecords = it
            }
            list.add(record)
            saveHistory()
        }
    }

    fun updateGrandPrix(record: GrandPrixRecord) = updateGrandPrix(record.timestamp, record)

    /** 旧 timestamp を指定して 1 件更新 (日時 = id 自体を編集するケース用) */
    fun updateGrandPrix(oldTimestamp: String, record: GrandPrixRecord) {
        synchronized(saveLock) {
            val list = history.grandPrixRecords ?: return
            val idx = list.indexOfFirst { it.timestamp == oldTimestamp }
            if (idx >= 0) {
                list[idx] = record
                saveHistory()
            }
        }
    }

    fun deleteGrandPrix(timestamp: String) {
        synchronized(saveLock) {
            val list = history.grandPrixRecords ?: return
            if (list.removeAll { it.timestamp == timestamp }) {
                saveHistory()
            }
        }
    }

    fun loadHistory(fileName: String) {
        this.currentFileName = fileName
        val file = File(context.filesDir, "$fileName.json")
        if (!file.exists()) {
            history = BattleHistory()
            return
        }
        // 26.12.1: 壊れたファイル (書きかけで途切れた / 文法が崩れた) で起動のたびに落ちていた
        // (Vitals 26.11.2: Gson.fromJson の JsonSyntaxException 2 件、EOF と Malformed の両方)。
        // 落とさずに退避して空で始める。空ファイルは fromJson が null を返すので同じ扱い
        val loaded: BattleHistory? = try {
            Gson().fromJson(file.readText(), BattleHistory::class.java)
        } catch (e: JsonParseException) {
            appendFlightLog("⚠️ 戦績ファイル「$fileName」を読めません: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
            null
        }
        if (loaded == null) {
            quarantineBrokenFile(file, fileName)
            history = BattleHistory()
            return
        }
        history = loaded
        // 過去に略称で保存された名前 (例: ラプソーン) を正式名称 (暗黒神ラプソーン) に寄せる。
        // 読み出し側で吸収するだけでファイルは書き換えない (次に保存されるときは正式名称になる)
        history.records.forEach { normalizeNames(it) }
        // 保存済みのカウンターが古くても (下記 saveHistory のコメント参照)、読み込んだ時点で正しい値に戻す
        recomputeTotals()
    }

    /**
     * 読めない戦績ファイルを「○○.json.broken-日時」に退避する。そのまま空で保存すると上書きで
     * 中身が失われるため、先に名前を変えて残す (拡張子が json でなくなるのでファイル一覧・マージには出ない)。
     * サービスと画面が同時に退避しようとした場合、後の側はファイルが無いので何もしない
     */
    private fun quarantineBrokenFile(file: File, fileName: String) {
        synchronized(fileWriteLock) {
            if (!file.exists()) return
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dest = File(file.parentFile, "${file.name}.broken-$stamp")
            if (file.renameTo(dest)) {
                brokenFileNotice = fileName
                appendFlightLog("⚠️ 戦績ファイルを退避: ${dest.name}")
            }
        }
    }

    /**
     * 勝ち数・負け数をレコードから数え直す (iOS BattleHistory.recomputeTotals と同じ)。
     * 26.11.3 までは記録・編集・削除のたびに ++/-- で増減させていたが、勝敗の切り替え
     * (HistoryActivity.toggleResult) が増減の後にファイルを読み直していたため調整が捨てられ、
     * 通知の勝率 (= カウンター由来) が戦績画面 (= レコードを数える) とずれていた (ビーフ指摘 2026-11-15)。
     * 読み込み・保存のたびに数え直して、どの経路でもずれないようにする
     */
    private fun recomputeTotals() {
        history.totalWins = history.records.count { it.result == "WIN" }
        history.totalLosses = history.records.count { it.result == "LOSE" }
    }

    fun saveHistory() {
        recomputeTotals()
        val file = File(context.filesDir, "$currentFileName.json")
        val json = Gson().toJson(history)
        // 26.12.1: 一時ファイル (○○.json.new) に書き切ってから置き換える。直接上書きしていた頃は、
        // 書き込み途中でプロセスが終わると途切れたファイルが残り、次の起動で落ちていた。
        // サービスと画面は別インスタンスで同じファイルに書くので、書き込みはプロセス共通のロックで直列化する
        // (androidx の AtomicFile は全 API レベルで「.new に書いて rename」方式。android.util 版は
        //  API 29 以下だと書き込み中に本体を .bak へ移すため、素の readText と組み合わせられない)
        synchronized(fileWriteLock) {
            val atomic = AtomicFile(file)
            val out = atomic.startWrite()
            try {
                out.write(json.toByteArray(Charsets.UTF_8))
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
        }
        // 自動エクスポート (2026-11-02): ON なら保存のたびに利用者指定フォルダへ CSV/HTML を上書きする
        // (連続保存は 1 秒でまとめる。失敗しても保存自体には影響させない)
        AutoExportManager.onHistorySaved(context, this)
        onHistorySaved?.invoke()
    }

    /**
     * 選択パーティ逆引き: 現在の戦績ファイルから [myParty] と同じ並びのレコードを新しい順に探す。
     * [exclude] は判定対象のレコード自身 (解析完了時の更新では既に履歴に入っているため探索から外す)。
     * 名前は正式名称に寄せてから比べる (略称で保存された旧レコードとも一致させる)
     */
    fun reverseLookupParty(myParty: List<String>, exclude: BattleRecord? = null): PartyReverseLookup.Match =
        synchronized(saveLock) {
            PartyReverseLookup.lookup(
                myParty.map { canonicalName(it) },
                history.records.filter { it !== exclude }
            )
        }

    /** 書き出し用に履歴の深いコピーを返す (解析スレッドの追記と競合しないよう saveLock 下でコピー) */
    fun snapshotHistory(): BattleHistory = synchronized(saveLock) {
        gson.fromJson(gson.toJson(history), BattleHistory::class.java)
    }

    /**
     * フライトレコーダー（直近1戦のログ）をクリアする
     */
    fun clearFlightLog() {
        File(context.filesDir, "latest_battle.log").delete()
        File(context.filesDir, "previous_battle.log").delete()
    }

    /**
     * 戦闘開始時に呼ぶ: 直前ログを previous へ退避し、最新ログを空にする (iOS同期)
     */
    fun rotateFlightLog() {
        val latest = File(context.filesDir, "latest_battle.log")
        val previous = File(context.filesDir, "previous_battle.log")
        if (previous.exists()) previous.delete()
        if (latest.exists()) {
            latest.renameTo(previous)
        }
    }

    /**
     * フライトレコーダーに1行追記する (iOS同期フォーマット)
     */
    fun appendFlightLog(message: String) {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val timestamp = sdf.format(Date())
        val logLine = "$timestamp  $message\n" // iOSに合わせ2スペース
        try {
            context.openFileOutput("latest_battle.log", Context.MODE_APPEND).use {
                it.write(logLine.toByteArray())
            }
        } catch (_: Exception) {}
    }

    /**
     * フライトレコーダーの内容を読み込む
     */
    fun readFlightLog(): String {
        val file = File(context.filesDir, "latest_battle.log")
        if (!file.exists()) return "(まだログがありません)"
        return file.readText()
    }

    fun readPreviousFlightLog(): String? {
        val file = File(context.filesDir, "previous_battle.log")
        if (!file.exists()) return null
        return file.readText()
    }

    fun resetHistory() {
        history = BattleHistory()
        saveHistory()
    }

    fun getStatistics(): BattleStats {
        val records = history.records
        val totalWins = records.count { it.result == "WIN" }
        val totalLosses = records.count { it.result == "LOSE" }
        val totalCount = records.size
        val totalWinRate = if (totalCount > 0) (totalWins.toDouble() / totalCount) * 100 else 0.0

        val partyStats = (0..2).map { idx ->
            val pRecords = records.filter { it.partyIndex == idx }
            val pCount = pRecords.size
            val pWins = pRecords.count { it.result == "WIN" }
            val pLosses = pRecords.count { it.result == "LOSE" }
            val pWinRate = if (pCount > 0) (pWins.toDouble() / pCount) * 100 else 0.0
            val pUsageRate = if (totalCount > 0) (pCount.toDouble() / totalCount) * 100 else 0.0
            
            PartyStat(idx, pWins, pLosses, pWinRate, pUsageRate)
        }

        return BattleStats(totalWins, totalLosses, totalWinRate, partyStats)
    }

    fun saveAnalysisSettings() {
        val prefs = context.getSharedPreferences("analysis_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("mode", analysisMode)
            .putStringSet("light_monsters", lightModeMonsters)
            .apply()
    }

    fun saveThresholds(vs: Double, win: Double, lose: Double) {
        vsThreshold = vs.coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
        winThreshold = win.coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
        loseThreshold = lose.coerceIn(BattleAnalyzer.THRESHOLD_MIN, BattleAnalyzer.THRESHOLD_MAX)
        val prefs = context.getSharedPreferences("analysis_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putFloat("vs_threshold", vsThreshold.toFloat())
            .putFloat("win_threshold", winThreshold.toFloat())
            .putFloat("lose_threshold", loseThreshold.toFloat())
            .apply()
    }

    fun resetThresholds() {
        saveThresholds(
            BattleAnalyzer.DEFAULT_VS_THRESHOLD,
            BattleAnalyzer.DEFAULT_WIN_THRESHOLD,
            BattleAnalyzer.DEFAULT_LOSE_THRESHOLD
        )
    }
}
