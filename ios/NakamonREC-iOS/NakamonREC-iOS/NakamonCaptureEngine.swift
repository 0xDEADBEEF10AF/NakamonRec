import UIKit
import CoreMedia
import CoreImage
import OSLog
import NakamonREC_Shared

/// フレーム供給元。ログの文言と将来の経路別挙動の切り分けに使う
/// (nonisolated: ホストターゲットの既定 MainActor 分離だと Equatable 準拠まで MainActor になり、エンジンから比較できない)
nonisolated enum CaptureSource {
    /// iOS 26 以前: Broadcast Upload Extension (ReplayKit) が別プロセスで駆動
    case broadcastExtension
    /// iOS 27 以降: ホストアプリ内の ScreenCaptureKit SCStream が駆動
    case screenCaptureKit
}

/// エンジンの記録イベントを受け取る (ホスト側のローカル通知・放置警告タイマー用)。
/// Extension 経路では通知が出せないため nil のまま。配信スレッドから呼ばれる。
nonisolated protocol CaptureEngineEvents: AnyObject, Sendable {
    /// VS を検知して戦闘が始まった (partyIndex は 0..2、未検知なら -1)
    func engineDidStartBattle(partyIndex: Int)
    /// 通常戦の戦績レコードを保存した (REC 放置タイマーのリセット用)
    func engineDidFinalizeBattle(result: String)
    /// グランプリのレーティングを読んで記録した (A 方針: 値のみ通知)
    func engineDidRecordGrandPrix(rating: Double)
    /// グランプリ戦を検知したがレーティング未取得のまま次戦へ進んだ (STOP 時は呼ばれない)
    func engineDidRecordGrandPrixUnread()
}

/// 画面フレームからパーティ選択 / VS / モンスター / 勝敗 / GP レーティングを認識して戦績を保存する解析本体。
/// ReplayKit にも ScreenCaptureKit にも依存せず、CMSampleBuffer を受け取るだけ。
/// - Extension (NakamonBroadcastHandler) とホストアプリ (iOS 27 の ScreenCaptureKit 経路) の両ターゲットで
///   コンパイルされる (NakamonAnalyzerCore.cpp / NakamonWrapper.mm と同じ membership)。
/// - `nonisolated`: ホストターゲットの既定 MainActor 分離から外す。フレームは配信スレッド /
///   専用キューで届き、状態はそのスレッド上と analysisQueue (pendingLock で保護) で扱う設計のまま。
/// - `@unchecked Sendable`: analysisQueue へ `[weak self]` で渡すため。可変状態はフレーム配信スレッド上でのみ
///   更新し、スレッドをまたぐ pending だけ pendingLock で保護している (従来設計のまま)。
nonisolated final class NakamonCaptureEngine: @unchecked Sendable {

    private let logger = Logger(subsystem: "com.android.NakamonREC-iOS", category: "CaptureEngine")
    let source: CaptureSource
    /// 記録イベントの通知先 (ホストの SCK 経路のみ設定。start() 前に設定すること)
    weak var events: CaptureEngineEvents?

    init(source: CaptureSource) {
        self.source = source
    }

    private var lastProcessTime: TimeInterval = 0
    // 生存通知はタイマー駆動 (フレーム駆動だと ReplayKit が静止画面でフレーム配信を
    // 止めたときに途絶し、放送中なのに Host が「Extension 死亡」と誤判定してしまう)
    private var heartbeatTimer: DispatchSourceTimer?
    private let processInterval: TimeInterval = 0.5

    // バースト解析用
    private let burstCount = 5
    private var currentBurstImages: [UIImage] = []
    /// バースト収集の打ち切り。静止画面で供給元がフレームを止めると 5 枚揃わないため、この秒数で手持ちぶんで解析に進む
    private let burstTimeout: TimeInterval = 2.0

    // フレーム受け取りの逆圧制御 (2026-10-31)
    //
    // 供給元 (SCK の sampleHandlerQueue / ReplayKit のスレッド) からの呼び出しは即座に返す。受け入れ判定だけを
    // ロック下で行い、受け入れたフレームは UIImage へ変換 (自前メモリへコピー) して専用キュー frameQueue に渡す。
    // CMSampleBuffer (replayd の IOSurface) は呼び出しが返った時点で解放される。
    // 背景: 処理待ちフレームが溜まって IOSurface を抱え込み (purgeable 508MB 相当)、供給元の replayd が highwater で
    // 殺されて SCK が「接続が中断」で止まっていた (JetsamEvent 2026-10-30 23:01 / 10-31 04:30)。
    private let frameQueue = DispatchQueue(label: "com.android.NakamonREC-iOS.frames", qos: .userInitiated)
    private let gateLock = NSLock()
    private enum FrameRole { case scan, burst }
    private var gateScanBusy = false
    private var gateBurstCollecting = false
    private var gateBurstAccepted = 0
    /// メモリ圧迫の通知 (warning / critical)。ログに残し、照合用キャッシュを捨てる
    private var memoryPressureSource: DispatchSourceMemoryPressure?
    /// バーストの 2 枚目以降は直前の採用フレームから 150 ms 以上空ける (Android の 150 ms 固定と同じ、5 枚で約 0.6 秒幅)。
    /// 届いた順に詰めると SCK では 5 枚が 0.13〜0.3 秒に収まり、VS 早検知 (ロゴの出始め) のときに
    /// 5 枚ともカード出現前になって解析が長引いた (2026-10-31 03:29、67 秒)
    private let burstMinInterval: TimeInterval = 0.15
    private var lastBurstFrameTime: TimeInterval = 0
    private let analysisQueue = DispatchQueue(label: "com.android.NakamonREC-iOS.analysis", qos: .userInitiated)

    // 戦闘状態
    private var isBattleInProgress = false

    // グランプリ: WIN/LOSE 後にレーティング画面 (ユーザーのタップで出現) を待って読む状態。
    // GrandPrixMode.isEnabled のときだけ設定される (OFF の通常運用では常に nil = 挙動不変)。
    //
    // 待機の終了条件はユーザー操作起点の 3 つだけ (26.10.2 ビーフ合意、タイムアウトは持たない):
    //   (a) レーティング画面を読めた → 記録して終了
    //   (b) 次戦の VS を検知した → 未取得レコードを残して終了
    //   (c) STOP (broadcastFinished) → 未取得レコードを残して終了
    // 待機中も次戦の探索 (パーティ選択/VS) は止めない。時間ベースの打ち切りは根拠のある値が定まらない
    // (20 秒 → 120 秒 → 300 秒と迷走した) ため撤去し、読めないまま別画面へ進むケースは誤読防止の
    // 形式ゲート/一致率条件に委ねる。パーティ選択検知による打ち切りも遷移フレームの誤検知
    // (敗北 1 秒後に SELECT 0.701) で誤爆したため撤去した。
    private struct GrandPrixWait {
        let timestamp: String       // 対応する BattleRecord と揃える (pending.startedAt)
        let result: String          // "WIN" / "LOSE"
        var attempts = 0                       // 読み取りを試したフレーム数 (診断用)
        var failures: [String: Int] = [:]      // 失敗分類ごとの件数 (RatingPanelReader.lastFailureCategory)
        /// 記録済みの値 (現在レーティングが読めた時点で保存したもの)。nil = まだ読めていない。
        /// 保存後もレーティング画面が見えている間は読み続け、欠けている必要レーティング・ランク帯だけを埋める
        var recorded: GrandPrixRecord? = nil
    }
    private var grandPrixWait: GrandPrixWait?

    // テンプレートキャッシュ
    // VS は BASE 2 種 (FM=フレンドマッチング, MG=大会用) + カスタムテンプレ対応。
    // カスタムが存在すれば BASE を完全に置き換える。
    private var vsLogos: [UIImage] = []
    /// vsLogos と同じ index で「大会用 VS か」を示す。custom はグランプリモード時のみ大会用、
    /// VS_FM=通常、VS_MG=大会用。どのテンプレでマッチしたかで戦闘が大会戦かを判定する
    /// (二段ゲートの1段目。モードを切り忘れても通常戦の勝利画面を誤記録しない)。
    private var vsIsTournament: [Bool] = []
    // 校正スクショから切り出したカスタムテンプレか (26.12.1)。カスタムは 1080 幅基準に正規化してあるので
    // 実行時は「幅 / 1080」で戻し、同梱テンプレだけ VS 校正の実測倍率で拡大縮小する
    private var vsIsCustom: [Bool] = []
    private var selectIsCustom = false
    private var winIsCustom = false
    private var loseIsCustom = false
    private var winLogo: UIImage?
    private var loseLogo: UIImage?
    private var selectLogo: UIImage?
    private var monsterTemplates: [UIImage] = []
    private var monsterNames: [String] = []   // monsterTemplates と同じ index で対応する名前 "id001" 等
    /// 校正設定 (broadcastStarted 時に読み込み)
    private var calibrationConfig: CalibrationConfig = CalibrationDefaults.defaultConfig

    // モンスター 8 スロットの位置 + ROI サイズは CalibrationConfig.battlePrepMonsterROIs を使う。
    // インデックス 0..3 = myParty (画面下)、4..7 = enemy (画面上)
    private func isEnemySlot(_ slotIdx: Int) -> Bool { slotIdx >= 4 }

    private var didCalibrate = false

    // 直近検知済みのパーティインデックス (1〜3)。再ログを抑制するため
    private var lastDetectedPartyIndex: Int = -1
    /// 16:9 プロファイル適用ログの一回限り出力フラグ (サポート時の切り分け用)
    private var loggedAspectProfile = false
    // 直近のパーティ選択 3 box ぶんスコア (BattleRecord 用)
    private var lastPartySelectScores: [Double] = []

    // P? 診断: 0.7 未満のまま VS に至ったとき「探索中に最高スコアだったフレーム」の 3 窓画像を証拠として残す。
    // スコアそのものは上書きしない (遷移フレームのノイズで実測値を汚さない、という従来方針は維持)。
    // 候補画像は p{i}_cand.png に随時保存し、VS 検知時に未検知なら p{i}.png へ昇格、検知済みなら破棄する
    private struct PartyScanCandidate {
        var score: Double
        var index: Int
        var scores: [Double]
        var at: Date
    }
    private var partyScanCandidate: PartyScanCandidate?
    private var partyScanCount = 0
    private static let partyCandidateFloor = 0.2

    // 現在進行中の戦闘の集計中データ。WIN/LOSE 確定 + モンスター解析完了で finalize → JSON 保存
    private struct PendingBattle {
        var startedAt: Date
        var vsScore: Double
        var partyIndex: Int
        var partySelectScores: [Double]
        // モンスター解析が非同期で後から入る
        var myParty: [String]? = nil
        var enemyParty: [String]? = nil
        var myPartyScores: [Double]? = nil
        var enemyPartyScores: [Double]? = nil
        // 戦闘終了情報
        var result: String? = nil          // "WIN" / "LOSE"
        var resultScore: Double? = nil
        // 大会 VS で開始した戦闘か (グランプリ記録の二段ゲート1段目)
        var startedWithTournamentVS: Bool = false
    }
    private var pending: PendingBattle?
    private let pendingLock = NSLock()

    // テンプレ作成時のスクリーン基準幅 (Pixel 10 Pro: 1080)
    private let templateReferenceWidth: CGFloat = 1080

    /// pixelBuffer → CGImage 変換用 CIContext。毎フレーム alloc しないよう使い回す
    /// (Extension の 50MB メモリ制限対策: alloc/dealloc を減らして fragmentation を避ける)
    private let ciContext = CIContext(options: nil)

    /// start() 完了〜finish() の間だけ true。これより前に届いたフレームは捨てる。
    /// (SCK 経路で startCapture 直後のフレームが loadTemplates() と競合し、読み込み途中の
    /// テンプレ配列で校正・キャッシュしてしまう事故の防御。Extension 経路は ReplayKit が順序を保証する)
    private var isStarted = false

    // MARK: - 診断: 実行環境 (熱状態・低電力) と CPU 時間
    //
    // 解析の壁時計時間が 2 秒 → 40 秒と桁で揺れる事象 (2026-10-30、SCK 886px) の切り分け用。
    // 「CPU 時間 ≒ 壁時計」なら仕事が増えている (コード側)、「CPU 時間 ≪ 壁時計」なら OS に走らせてもらえていない
    // (熱・優先度・前面ゲームとの競合 = 環境側)。熱状態は体感で分からない段階 (fair/serious) でも OS は絞り始める。

    private static func thermalLabel() -> String {
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: return "nominal"
        case .fair: return "fair"
        case .serious: return "serious"
        case .critical: return "critical"
        @unknown default: return "?"
        }
    }

    /// 「熱=fair 低電力=off」の形。REC 開始時と解析完了時に添える
    private static func environmentSummary() -> String {
        "熱=\(thermalLabel()) 低電力=\(ProcessInfo.processInfo.isLowPowerModeEnabled ? "on" : "off")"
    }

    /// 呼び出しスレッドの累積 CPU 時間 (秒)。performDeepAnalysis は analysisQueue 上で同期的に走るので、
    /// 開始・終了で差を取ればその解析が実際に使った CPU 時間になる
    private static func threadCPUTime() -> Double {
        var ts = timespec()
        guard clock_gettime(CLOCK_THREAD_CPUTIME_ID, &ts) == 0 else { return 0 }
        return Double(ts.tv_sec) + Double(ts.tv_nsec) / 1_000_000_000
    }

    /// キャプチャ開始時に 1 回呼ぶ (Extension: broadcastStarted / SCK: startCapture の前にフレームキュー上で)。
    /// フレームを渡し始める前に完了させること (loadTemplates はこの中で同期的に走る)。
    func start() {
        logger.log("NakamonREC Engine: Starting...")
        BattleLogger.rotate()
        BattleLogger.append(source == .broadcastExtension ? "Extension起動" : "ホスト内キャプチャ起動 (ScreenCaptureKit)")
        BattleLogger.append("環境: \(Self.environmentSummary()) \(Self.memorySummary())")
        BroadcastStatus.setActive(true)
        startHeartbeat()
        startMemoryPressureMonitor()
        loadTemplates()
        isStarted = true
    }

    // MARK: - メモリ診断 (2026-10-31)

    /// 「メモリ 使用=188MB 利用可能=1200MB」の形。phys_footprint は Jetsam の判定に使われる値
    private static func memorySummary() -> String {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let kr = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        let used = kr == KERN_SUCCESS ? Int(info.phys_footprint / 1_048_576) : -1
        let avail = Int(os_proc_available_memory() / 1_048_576)
        return "メモリ 使用=\(used)MB 利用可能=\(avail)MB"
    }

    private func startMemoryPressureMonitor() {
        let src = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: frameQueue)
        src.setEventHandler { [weak self] in
            guard self != nil else { return }
            let level = src.data.contains(.critical) ? "critical" : "warning"
            BattleLogger.append("⚠ メモリ圧迫 (\(level)) \(Self.memorySummary())")
            // 照合用のフレーム Mat を捨てる (次のフレームで作り直される)。バーストや解析中のフレームは結果に必要なので残す
            NakamonWrapper.clearScanSceneMat()
        }
        src.resume()
        memoryPressureSource = src
    }

    /// 生存通知タイマー (2秒間隔)。broadcastFinished を呼べずに Extension が死んだ場合、
    /// タイマーも止まる → Host がハートビート途絶を検知して STOP 表示残留を自動修復する。
    /// フレーム駆動ではなくタイマー駆動なのは、ReplayKit が静止画面でフレーム配信を
    /// 止めても放送自体は継続しているため (フレーム駆動だと放送中に誤って REC 表示に戻る)。
    private func startHeartbeat() {
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue(label: "nakamon.heartbeat"))
        timer.schedule(deadline: .now(), repeating: 2.0)
        var beats = 0
        timer.setEventHandler {
            BroadcastStatus.beat()
            beats += 1
            // 60 秒ごとにメモリ使用量を残す (戦闘を重ねて増え続ける = 解放漏れ、の切り分け用)
            if beats % 30 == 0 { BattleLogger.append(Self.memorySummary()) }
        }
        timer.resume()
        heartbeatTimer = timer
    }

    private func loadTemplates() {
        // 校正設定をロード (ROI 位置)
        calibrationConfig = CalibrationStore.load()

        // VS: カスタム (もし校正済なら) + BASE FM + BASE MG を全部ロード。
        // ランタイムは全てを試して max スコアを採用するので、普段用 VS_FM で校正済みでも
        // 大会用 VS_MG が映ったときに BASE MG にフォールバックして検出できる
        // (Android `BattleAnalyzer.isVsDetected()` と同じ多段検出パターン)。
        var vsList: [UIImage] = []
        var vsTournamentFlags: [Bool] = []
        var vsCustomFlags: [Bool] = []
        if let custom = loadCustomTemplate(.vs) {
            vsList.append(custom)
            vsCustomFlags.append(true)
            // custom が大会用 VS で校正されている場合のみ大会用扱い (Phase 3 が GrandPrixMode で管理)
            vsTournamentFlags.append(GrandPrixMode.isEnabled)
            logger.log("✅ VS custom テンプレをロード")
            BattleLogger.append("✅ VS custom テンプレを使用 (FM/MG にもフォールバック)")
        }
        if let fm = loadBaseTemplate("VS_FM") {
            vsList.append(fm)
            vsCustomFlags.append(false)
            vsTournamentFlags.append(false)
            logger.log("✅ VS_FM.png loaded")
        } else {
            BattleLogger.append("❌ VS_FM.png ロード失敗")
        }
        if let mg = loadBaseTemplate("VS_MG") {
            vsList.append(mg)
            vsCustomFlags.append(false)
            vsTournamentFlags.append(true)
            logger.log("✅ VS_MG.png loaded")
        } else {
            BattleLogger.append("⚠️ VS_MG.png 未配置 (大会用)")
        }
        vsLogos = vsList
        vsIsTournament = vsTournamentFlags
        vsIsCustom = vsCustomFlags
        selectIsCustom = false
        winIsCustom = false
        loseIsCustom = false

        // SELECT (カスタム優先)
        if let custom = loadCustomTemplate(.select) {
            selectLogo = custom
            selectIsCustom = true
            logger.log("✅ SELECT custom テンプレを使用")
            BattleLogger.append("✅ SELECT custom テンプレを使用")
        } else if let base = loadBaseTemplate("SELECT") {
            selectLogo = base
            logger.log("✅ SELECT.png loaded")
        } else {
            logger.error("❌ SELECT.png NOT FOUND")
            BattleLogger.append("❌ SELECT.png ロード失敗")
        }

        // WIN (カスタム優先)
        if let custom = loadCustomTemplate(.win) {
            winLogo = custom
            winIsCustom = true
            logger.log("✅ WIN custom テンプレを使用")
            BattleLogger.append("✅ WIN custom テンプレを使用")
        } else if let base = loadBaseTemplate("WIN") {
            winLogo = base
            logger.log("✅ WIN.png loaded")
        } else {
            BattleLogger.append("❌ WIN.png ロード失敗")
        }

        // LOSE (カスタム優先)
        if let custom = loadCustomTemplate(.lose) {
            loseLogo = custom
            loseIsCustom = true
            logger.log("✅ LOSE custom テンプレを使用")
            BattleLogger.append("✅ LOSE custom テンプレを使用")
        } else if let base = loadBaseTemplate("LOSE") {
            loseLogo = base
            logger.log("✅ LOSE.png loaded")
        } else {
            BattleLogger.append("❌ LOSE.png ロード失敗")
        }
        // monsters.json (シェアパッケージ) と LightLoadConfig からマッチング対象 ID 集合を決定
        let effectiveIDs = LightLoadConfig.effectiveMonsterIDs()
        let modeLabel = LightLoadConfig.mode == .light ? "軽負荷" : "通常"
        for entry in MonsterCatalog.all where effectiveIDs.contains(entry.id) {
            if let path = Bundle.main.path(forResource: entry.id, ofType: "png", inDirectory: "templates"),
               let img = UIImage(contentsOfFile: path) {
                monsterTemplates.append(img)
                monsterNames.append(entry.id)
            }
        }
        logger.log("Loaded \(self.monsterTemplates.count) monster templates (\(modeLabel))")
        BattleLogger.append("テンプレート読み込み完了 (\(modeLabel)モード, モンスター\(monsterTemplates.count)体)")
    }

    /// templates フォルダから BASE テンプレを読み込むヘルパー
    private func loadBaseTemplate(_ name: String) -> UIImage? {
        guard let path = Bundle.main.path(forResource: name, ofType: "png", inDirectory: "templates") else {
            return nil
        }
        return UIImage(contentsOfFile: path)
    }

    /// カスタムテンプレを App Group から読み込むヘルパー
    private func loadCustomTemplate(_ kind: CustomTemplateKind) -> UIImage? {
        guard let data = CustomTemplateStore.read(kind) else { return nil }
        return UIImage(data: data)
    }

    /// 初回フレーム到着時、フレーム幅に合わせて全テンプレートを1回だけリサイズする
    private func calibrateTemplates(forFrameWidth frameWidth: CGFloat, frameHeight: CGFloat) {
        let scale = frameWidth / templateReferenceWidth
        logger.log("Calibrating templates: frameWidth=\(Int(frameWidth)), scale=\(scale, format: .fixed(precision: 3))")
        BattleLogger.append(String(format: "校正完了 frame幅=%d scale=%.3f", Int(frameWidth), scale))
        // 26.12.1: 同梱テンプレ (モンスター・ベースの VS/SELECT/WIN/LOSE) は VS 校正の実測倍率で拡大縮小する。
        // iPad などでは「幅 / 1080」(1.32) と実際の表示倍率 (1.02) が違い、モンスターを識別できなかった。
        // iPhone は実測値が幅基準と 5% 以内なので nil → 従来どおり
        let measured = calibrationConfig.measuredScale(forFrameWidth: Double(frameWidth)).map { CGFloat($0) }
        let bundledScale = measured ?? scale
        if let measured {
            BattleLogger.append(String(format: "📐 実測倍率を使用 %.3f (幅基準 %.3f)", measured, scale))
        }
        // 校正スクショと取り込み画面の形 (縦横比) が違えば記録する。校正位置は画像に対する比率なので
        // 画面の形が変わると位置がずれる (Android と同じ 1%: 縦横比の丸め誤差を除く幅)
        if let shotW = calibrationConfig.vsScreenshotWidth, let shotH = calibrationConfig.vsScreenshotHeight,
           shotW > 0, shotH > 0, frameWidth > 0, frameHeight > 0 {
            let shotAspect = shotW / shotH
            let frameAspect = Double(frameWidth / frameHeight)
            if abs(frameAspect / shotAspect - 1.0) > 0.01 {
                BattleLogger.append(String(format: "⚠️ 画面の形が校正時と違う: 校正スクショ %.0fx%.0f / 取り込み %.0fx%.0f",
                                           shotW, shotH, Double(frameWidth), Double(frameHeight)))
            }
        }
        // ユーザーがカスタム閾値を設定している場合は記録 (サポート時の切り分け補助)
        if DetectionThresholdsConfig.isCustomized {
            BattleLogger.append(String(format: "⚙ カスタム閾値適用 VS=%.2f WIN=%.2f LOSE=%.2f",
                                       DetectionThresholdsConfig.vsThreshold,
                                       DetectionThresholdsConfig.winThreshold,
                                       DetectionThresholdsConfig.loseThreshold))
        }

        vsLogos = vsLogos.enumerated().map { i, img in
            resizeImage(img, scale: (i < vsIsCustom.count && vsIsCustom[i]) ? scale : bundledScale)
        }
        winLogo = winLogo.map { resizeImage($0, scale: winIsCustom ? scale : bundledScale) }
        loseLogo = loseLogo.map { resizeImage($0, scale: loseIsCustom ? scale : bundledScale) }
        selectLogo = selectLogo.map { resizeImage($0, scale: selectIsCustom ? scale : bundledScale) }
        monsterTemplates = monsterTemplates.map { resizeImage($0, scale: bundledScale) }

        // C++ 側にもモンスターテンプレを cv::Mat で 1 回だけ変換してキャッシュ
        // (Android と統一: runtime は単一スケール。SE3 のような特殊端末は将来 TODO ③ の詳細校正で個別救済)
        NakamonWrapper.cacheMonsterTemplates(monsterTemplates)
        // ロゴ (VS/SELECT/WIN/LOSE) も cv::Mat でキャッシュ。毎フレーム走査でテンプレを変換し直さないため
        // (低速コア対策 2026-10-31。VS/WIN/LOSE は 1/4 縮小版も持ち、粗→精の 2 段で照合する)
        for (i, vs) in vsLogos.enumerated() { NakamonWrapper.cacheLogoTemplate(vs, forKey: "vs\(i)") }
        if let select = selectLogo { NakamonWrapper.cacheLogoTemplate(select, forKey: "select") }
        if let win = winLogo { NakamonWrapper.cacheLogoTemplate(win, forKey: "win") }
        if let lose = loseLogo { NakamonWrapper.cacheLogoTemplate(lose, forKey: "lose") }
        BattleLogger.append("モンスターテンプレ cv::Mat キャッシュ完了")
    }

    // MARK: - フレーム受け取り

    /// 受け入れ判定 (供給元スレッドで呼ばれる。ロック下、重い処理はしない)
    private func admit(at now: TimeInterval) -> FrameRole? {
        gateLock.lock(); defer { gateLock.unlock() }
        if gateBurstCollecting {
            // バースト中: 直前の採用フレームから 150 ms 以上空いたものだけ採る (Android の 150 ms 固定と同じ)
            guard gateBurstAccepted < burstCount, now - lastBurstFrameTime >= burstMinInterval else { return nil }
            gateBurstAccepted += 1
            lastBurstFrameTime = now
            return .burst
        }
        // 通常走査: 0.5 秒間隔 かつ 前のフレームの処理が終わっていること (終わっていなければ捨てる = 溜め込まない)
        guard !gateScanBusy, now - lastProcessTime >= processInterval else { return nil }
        gateScanBusy = true
        lastProcessTime = now
        return .scan
    }

    private func setScanBusy(_ busy: Bool) {
        gateLock.lock(); gateScanBusy = busy; gateLock.unlock()
    }

    /// VS 検知フレームをバーストの 1 枚目として収集を開始する (frameQueue 上で呼ぶ)
    private func beginBurst(with scene: UIImage, at time: TimeInterval) {
        gateLock.lock()
        gateBurstCollecting = true
        gateBurstAccepted = 1
        lastBurstFrameTime = time
        gateLock.unlock()
        currentBurstImages.removeAll()
        currentBurstImages.append(scene)
        // 供給元がフレームを止めた場合の打ち切り (静止画面では SCK/RK ともフレームが来ないことがある)
        frameQueue.asyncAfter(deadline: .now() + burstTimeout) { [weak self] in
            guard let self else { return }
            self.gateLock.lock()
            let stillCollecting = self.gateBurstCollecting
            self.gateLock.unlock()
            if stillCollecting && !self.currentBurstImages.isEmpty {
                BattleLogger.append("バースト打ち切り: \(self.burstTimeout) 秒で \(self.currentBurstImages.count) 枚のみ → 解析へ")
                self.dispatchBurstAnalysis(at: CACurrentMediaTime())
            }
        }
    }

    /// 集めたバーストフレームを解析キューへ渡し、収集状態を解除する (frameQueue 上)
    private func dispatchBurstAnalysis(at now: TimeInterval) {
        gateLock.lock()
        gateBurstCollecting = false
        gateLock.unlock()
        let burst = BurstFrames(currentBurstImages)
        currentBurstImages.removeAll()
        // 診断: バースト 5 枚が何 ms に収まったか (供給元のフレームレート差の切り分け用)
        let spanMs = Int((now - lastProcessTime) * 1000)
        BattleLogger.append("バースト \(burst.frames.count) 枚取得 (VS 検知から \(spanMs) ms, 供給元=\(source == .screenCaptureKit ? "SCK" : "RK"))")
        analysisQueue.async { [weak self] in
            self?.performDeepAnalysis(burst: burst)
        }
    }

    /// 映像フレームを 1 枚渡す。配信スレッド (Extension) または SCStream のサンプルキュー (SCK) から呼ばれる。
    /// ここでは受け入れ判定と UIImage 変換だけを行い、即座に返す (CMSampleBuffer を手放す)。
    func process(_ sampleBuffer: CMSampleBuffer) {
        guard isStarted else { return }
        let now = CACurrentMediaTime()
        guard let role = admit(at: now) else { return }
        guard let image = sampleBufferToUIImage(sampleBuffer) else {
            if role == .scan { setScanBusy(false) }
            return
        }
        frameQueue.async { [weak self] in
            guard let self, self.isStarted else { return }
            switch role {
            case .burst:
                self.currentBurstImages.append(image)
                if self.currentBurstImages.count >= self.burstCount {
                    self.dispatchBurstAnalysis(at: now)
                }
            case .scan:
                self.handleScanFrame(image)
                self.setScanBusy(false)
            }
        }
    }

    /// 0.5 秒間隔で採用したフレームの走査本体 (frameQueue 上)
    private func handleScanFrame(_ uiImage: UIImage) {
        // 初回のみ、フレーム幅に合わせて全テンプレートをリサイズ
        if !didCalibrate {
            didCalibrate = true
            logger.log("Frame size: \(Int(uiImage.size.width))x\(Int(uiImage.size.height))")
            calibrateTemplates(forFrameWidth: uiImage.size.width, frameHeight: uiImage.size.height)
        }

        // グランプリ: WIN/LOSE 後のレーティング画面待ち (大会モード時のみ発生)。
        // 待機中も次の戦闘のパーティ選択/VS 探索は止めない (26.10.2)。26.10.1 までは待機中に
        // return していたため、せっかちなユーザーが 20 秒以内に次戦へ進むとパーティや戦闘開始を
        // 取りこぼしていた。VS 検知 (= 次戦開始) 時は scanForVS 側で待機を打ち切る。
        if grandPrixWait != nil {
            handleGrandPrixWait(uiImage)
        }

        // フレームを 1 回だけ cv::Mat 化し、このフレーム内の全ロゴ照合 (パーティ 3 窓 / VS / WIN / LOSE) で使い回す。
        // 以前は照合のたびにフレーム全体を変換していた (1 フレームあたり最大 6 回 × 6.8MB)。
        // 解析キュー側の prepareSceneMat とは別スロットなので同時実行しても衝突しない
        NakamonWrapper.prepareScanSceneMat(uiImage)
        defer { NakamonWrapper.clearScanSceneMat() }
        if !isBattleInProgress {
            scanForPartySelect(uiImage)
            scanForVS(uiImage)
        } else {
            checkBattleEnd(uiImage)
        }
    }

    // MARK: - Grand Prix レーティング画面待ち

    /// 大会モードで WIN/LOSE 検知後に呼ぶ。レーティング画面 (勝敗ロゴの下にタップで出現) を
    /// RatingPanelReader で読み、成功したら GrandPrixRecord を保存して待機終了。
    /// 読めない間は次戦の VS 検知か STOP まで待ち続ける (タイムアウトなし)。
    /// GrandPrixMode OFF ではそもそも grandPrixWait が設定されないため走らない。
    private func handleGrandPrixWait(_ scene: UIImage) {
        guard let wait = grandPrixWait else { return }
        guard let cg = scene.cgImage else { return }
        if let rec = wait.recorded {
            fillMissingGrandPrixFields(rec, scene: cg)
            return
        }
        guard let reading = RatingPanelReader.read(cg) else {
            // 失敗分類を集計 (待機終了時にまとめてログへ)
            grandPrixWait?.attempts += 1
            let cat = RatingPanelReader.lastFailureCategory.isEmpty ? "不明" : RatingPanelReader.lastFailureCategory
            grandPrixWait?.failures[cat, default: 0] += 1
            return
        }
        // 妥当性: レーティングは概ね数百〜数千。範囲外は誤読とみなし待機継続。
        guard reading.currentRating >= 100, reading.currentRating <= 99_999 else { return }
        // 同一フレームのエンブレム文字帯からランク帯を識別 (失敗時は nil = 記録は続行)。
        // 行オフセットを渡し、パネルがずれている端末でもエンブレム帯を追従させる
        let rankTier = RankTierReader.read(cg, rowOffsetY: reading.rowOffsetY)
        let record = GrandPrixRecord(timestamp: wait.timestamp,
                                     result: wait.result,
                                     currentRating: reading.currentRating,
                                     neededRating: reading.neededRating,
                                     rankTier: rankTier)
        BattleHistoryStore.shared.appendGrandPrix(record)
        // 必要レーティング・ランク帯はパネル内で現在レーティングより遅れて表示されることがあり、
        // 最初のフレームで確定すると両方まとめて欠けていた (S10 実績: ボーダー欠けの 87% がランク帯も欠け、
        // ランク帯が読めた戦ではボーダー 95%)。欠けがあれば画面が見えている間は読み続けて埋める
        if record.neededRating == nil || rankTier == nil {
            grandPrixWait?.recorded = record
        } else {
            grandPrixWait = nil
        }
        events?.engineDidRecordGrandPrix(rating: reading.currentRating)
        let tierDiag = rankTier == nil ? " ランク診断: \(RankTierReader.lastDiagnostic)" : ""
        BattleLogger.append(String(format: "🎖 グランプリ記録 現在%.1f 必要%@ ボーダー%@ ランク%@%@%@",
                                   reading.currentRating,
                                   reading.neededRating.map { String(format: "%.1f", $0) } ?? "—",
                                   reading.borderRating.map { String(format: "%.1f", $0) } ?? "—",
                                   rankTier ?? "—",
                                   reading.rowOffsetY == 0 ? "" : " (行Δ\(reading.rowOffsetY >= 0 ? "+" : "")\(reading.rowOffsetY)px)",
                                   tierDiag))
    }

    /// 記録済みのグランプリ記録に、後から読めた必要レーティング・ランク帯を埋める (埋まった項目は上書きしない)。
    /// レーティング画面が読めなくなった (画面が切り替わった) か、両方そろった時点で待機を終える。
    /// 時間で打ち切らない (次戦の VS 検知・STOP でも endGrandPrixWaitUnread 経由で終わる)
    private func fillMissingGrandPrixFields(_ rec: GrandPrixRecord, scene cg: CGImage) {
        guard let reading = RatingPanelReader.read(cg) else {
            grandPrixWait = nil
            BattleLogger.append("グランプリ: レーティング画面が閉じたため補完を終了 (必要\(rec.neededRating == nil ? "—" : "済") ランク\(rec.rankTier ?? "—"))")
            return
        }
        var updated = rec
        if updated.neededRating == nil, let n = reading.neededRating { updated.neededRating = n }
        if updated.rankTier == nil, let t = RankTierReader.read(cg, rowOffsetY: reading.rowOffsetY) { updated.rankTier = t }
        guard updated != rec else { return }
        BattleHistoryStore.shared.updateGrandPrix(updated)
        BattleLogger.append(String(format: "🎖 グランプリ補完 必要%@ ランク%@",
                                   updated.neededRating.map { String(format: "%.1f", $0) } ?? "—",
                                   updated.rankTier ?? "—"))
        if updated.neededRating != nil && updated.rankTier != nil {
            grandPrixWait = nil
        } else {
            grandPrixWait?.recorded = updated
        }
    }

    // MARK: - Party Selection (戦闘開始前のパーティ選択画面)

    /// Android `partySelectBoxes` (1080×2364 基準で x=850、y=1030/1430/1830) を見て
    /// SELECT.png がどのスロットにあるかを検知する。
    /// 直近検知済みインデックスと異なる時だけログ出力 (連続出力抑制)。
    private func scanForPartySelect(_ scene: UIImage) {
        guard let select = selectLogo else { return }
        let rois = calibrationConfig.partySelectROIs
        let w = scene.size.width
        let h = scene.size.height

        var bestScore: Double = 0
        var bestIndex: Int = -1
        var allScores: [Double] = []
        // スクロール吸収: 探索窓を上方向のみ拡張する。
        // パーティ選択リストのスクロールは「下を見るため内容が上へ動く」一方向で、
        // iPhone 15 実測では枠高の約半分 (~165px) 上へずれて旧 ±100px 窓を外れた (P? 事象)。
        // 対称拡張では隣パーティの窓と接触し誤記録リスクがあるため下側は最小限に留める。
        // - 標準 (19.5:9 以上): 上 = 保存マージン+100px / 下 = 保存マージン (@2364-ref)
        // - 16:9 (iPhone SE 系): 上 = 実測の最大スクロール量 0.169H / 下 = バウンスぶんのみ。
        //   可動域 < 行ピッチ のため帯域が互いに素になり、どのスクロール位置でも一意特定できる
        // performMatch は対称窓のみのため「中心を上へ (上-下)/2 ずらした対称窓」で渡す。
        let is16x9 = CalibrationDefaults.isWide16x9(width: Double(w), height: Double(h))
        if is16x9 && !loggedAspectProfile {
            loggedAspectProfile = true
            BattleLogger.append("16:9 プロファイル適用 (パーティ判定を帯域窓に切替)")
        }
        for (i, roi) in rois.enumerated() {
            let (upRatio, downRatio) = partyWindowRatios(roi: roi, is16x9: is16x9)
            let cx = Int32(w * roi.centerXRatio)
            let cy = Int32(h * (roi.centerYRatio - (upRatio - downRatio) / 2))
            let hMargin = Int32(w * roi.searchHMarginRatio)
            let vMargin = Int32(h * (upRatio + downRatio) / 2)
            // SELECT は小さいので原寸のまま (フレーム変換だけ共有)
            let score = NakamonWrapper.matchLogoInScanScene(key: "select",
                                                            centerX: cx,
                                                            centerY: cy,
                                                            verticalMargin: vMargin,
                                                            horizontalMargin: hMargin,
                                                            coarse: false)
            allScores.append(score)
            if score > bestScore {
                bestScore = score
                bestIndex = i
            }
        }
        partyScanCount += 1

        // 確信検知時のみキャプチャ。遷移フレーム (全 box が低スコア) の値で
        // 上書きしないことで、後続の VS 検知時に正しいパーティ識別スコアが残る。
        if bestScore >= 0.7 {
            lastPartySelectScores = allScores
        } else if lastDetectedPartyIndex < 0,
                  bestScore >= Self.partyCandidateFloor,
                  bestScore > (partyScanCandidate?.score ?? 0) {
            // P? 診断: まだ未検知で、これまでの最高を更新したフレームだけ候補画像を保存 (スコアは記録しない)
            partyScanCandidate = PartyScanCandidate(score: bestScore, index: bestIndex,
                                                    scores: allScores, at: Date())
            saveMatchingScorePartySnapshots(scene: scene, select: select, rois: rois,
                                            scores: nil, fileSuffix: "_cand")
        }

        if bestScore >= 0.7 && bestIndex != lastDetectedPartyIndex {
            lastDetectedPartyIndex = bestIndex
            let partyNumber = bestIndex + 1
            logger.log("Party P[\(partyNumber)] selected (Score: \(bestScore, format: .fixed(precision: 3)))")
            BattleLogger.append(String(format: "パーティ選択検知 P[%d] Score %.3f", partyNumber, bestScore))

            // マッチングスコア詳細用に p0/p1/p2 の ROI を保存し直す
            saveMatchingScorePartySnapshots(scene: scene, select: select,
                                            rois: rois, scores: allScores)
        }
    }

    /// パーティ選択の探索窓 (上・下、フレーム高さに対する比率)。
    /// 26.12.1: 全体探索で校正した端末 (行間隔あり) は、スクロールで角が上へ動く範囲を覆う帯にする
    /// (16:9 帯域窓の一般化。上 0.90 / 下 0.05 × 行間隔、Android と同値)
    private func partyWindowRatios(roi: CalibrationROI, is16x9: Bool) -> (up: Double, down: Double) {
        if let pitch = calibrationConfig.partyRowPitchRatio, pitch > 0 {
            return (pitch * CalibrationDefaults.partyBandUp, pitch * CalibrationDefaults.partyBandDown)
        }
        if is16x9 {
            return (CalibrationDefaults.partyScrollAllowanceVRatio16x9, CalibrationDefaults.partyDownMarginVRatio16x9)
        }
        return (roi.searchVMarginRatio + CalibrationDefaults.partyScrollAllowanceVRatio, roi.searchVMarginRatio)
    }

    /// パーティ選択 3 box ぶんの ROI を p0/p1/p2.png として書き出し、metadata の partyScores を更新する。
    /// - fileSuffix: "_cand" を渡すと p0_cand.png 等に書く (P? 診断の候補画像)。scores が nil なら metadata は触らない
    private func saveMatchingScorePartySnapshots(scene: UIImage,
                                                 select: UIImage,
                                                 rois: [CalibrationROI],
                                                 scores: [Double]?,
                                                 fileSuffix: String = "") {
        let w = scene.size.width
        let h = scene.size.height
        // 切り出し範囲は scanForPartySelect の非対称探索窓と同期:
        // スクロール時のヒット位置もサムネに写るよう、同じ「上方向シフト窓」で保存
        let is16x9 = CalibrationDefaults.isWide16x9(width: Double(w), height: Double(h))
        for (i, roi) in rois.enumerated() {
            let (upRatio, downRatio) = partyWindowRatios(roi: roi, is16x9: is16x9)
            let path = MatchingScoreSnapshot.path(forFile: "p\(i)\(fileSuffix).png")
            let cx = Int32(w * roi.centerXRatio)
            let cy = Int32(h * (roi.centerYRatio - (upRatio - downRatio) / 2))
            let hMargin = Int32(w * roi.searchHMarginRatio)
            let vMargin = Int32(h * (upRatio + downRatio) / 2)
            // 走査用に変換済みのフレームから切り出す (従来は 3 窓ぶんフレーム全体を変換し直していた)
            if let path {
                _ = NakamonWrapper.saveLogoRegionFromScanScene(key: "select",
                                                               centerX: cx, centerY: cy,
                                                               verticalMargin: vMargin, horizontalMargin: hMargin,
                                                               savePath: path)
            }
        }
        if let scores {
            MatchingScoreSnapshot.updateMetadata { meta in
                meta.partyScores = scores
            }
        }
    }

    /// P? 診断の後始末 (VS 検知時に呼ぶ)。未検知なら候補画像 p{i}_cand.png を p{i}.png へ昇格して 1 行ログ、
    /// 検知済みなら候補を捨てる。どちらの場合も次戦に向けて候補と走査回数をリセットする
    private func resolvePartyScanCandidate(detected: Bool) {
        defer {
            partyScanCandidate = nil
            partyScanCount = 0
        }
        let fm = FileManager.default
        for i in 0..<3 {
            guard let cand = MatchingScoreSnapshot.url(forFile: "p\(i)_cand.png") else { continue }
            if !detected, partyScanCandidate != nil, fm.fileExists(atPath: cand.path),
               let dest = MatchingScoreSnapshot.url(forFile: "p\(i).png") {
                try? fm.removeItem(at: dest)
                try? fm.moveItem(at: cand, to: dest)
            } else {
                try? fm.removeItem(at: cand)
            }
        }
        guard !detected else { return }
        if let c = partyScanCandidate {
            let hhmmss = BattleTimestampFormatter.formatter.string(from: c.at).suffix(8)
            BattleLogger.append(String(format: "パーティ未検知 (探索中の最高 P%d %.3f @%@, 走査 %d 回, 切り出しを保存)",
                                       c.index + 1, c.score, String(hhmmss), partyScanCount))
        } else {
            BattleLogger.append("パーティ未検知 (探索中に \(String(format: "%.1f", Self.partyCandidateFloor)) 以上のフレームなし, 走査 \(partyScanCount) 回)")
        }
    }

    // MARK: - VS Logo (戦闘開始)

    private func scanForVS(_ scene: UIImage) {
        guard !vsLogos.isEmpty else { return }
        let roi = calibrationConfig.battlePrepVSROI
        let cx = Int32(scene.size.width * roi.centerXRatio)
        let cy = Int32(scene.size.height * roi.centerYRatio)
        let hMargin = Int32(scene.size.width * roi.searchHMarginRatio)
        let vMargin = Int32(scene.size.height * roi.searchVMarginRatio)
        // VS_FM + VS_MG (or 単一カスタム) のうち最高スコアを採用。
        // どの index が勝ったかで大会戦かを判定する (vsIsTournament)。
        var score: Double = 0
        var bestIdx: Int = 0
        for i in vsLogos.indices {
            // 粗 (1/4) → 精 (周辺のみ原寸) の 2 段照合。大きなロゴの毎フレーム照合を 1/100 以下に
            let s = NakamonWrapper.matchLogoInScanScene(key: "vs\(i)",
                                                        centerX: cx,
                                                        centerY: cy,
                                                        verticalMargin: vMargin,
                                                        horizontalMargin: hMargin,
                                                        coarse: true)
            if s > score { score = s; bestIdx = i }
        }
        let bestVS: UIImage = vsLogos[bestIdx]
        let startedTournament = bestIdx < vsIsTournament.count ? vsIsTournament[bestIdx] : false
        // VS 検知閾値はユーザー可変 (DetectionThresholdsConfig, デフォルト 0.5、範囲 0.4〜0.8)
        if score > DetectionThresholdsConfig.vsThreshold {
            logger.log("✅ VS Logo Found! (Score: \(score, format: .fixed(precision: 3))). Starting burst...")
            // 前戦のレーティング待機が残っていれば、次戦開始で打ち切る (前戦のログに残してから rotate)
            endGrandPrixWaitUnread(reason: "次の戦闘開始により待機終了")
            BattleLogger.rotate()
            if lastDetectedPartyIndex >= 0 {
                BattleLogger.append(String(format: "パーティ P[%d] で戦闘開始", lastDetectedPartyIndex + 1))
            }
            // P? 診断: 未検知なら候補画像を p0〜p2 に昇格して理由を 1 行残す (clearBattleArtifacts より前に行う)
            resolvePartyScanCandidate(detected: lastDetectedPartyIndex >= 0)
            BattleLogger.append(String(format: "VS検知 Score %.3f → バースト開始", score))
            isBattleInProgress = true
            events?.engineDidStartBattle(partyIndex: lastDetectedPartyIndex)
            beginBurst(with: scene, at: lastProcessTime)   // 検知フレームの時刻 (この後 150 ms 空けて 2 枚目を採る)

            let startedAt = Date()

            // BattleRecord 用に進行中バトルを初期化
            pendingLock.lock()
            pending = PendingBattle(startedAt: startedAt,
                                    vsScore: score,
                                    partyIndex: lastDetectedPartyIndex,
                                    partySelectScores: lastPartySelectScores)
            pending?.startedWithTournamentVS = startedTournament
            pendingLock.unlock()

            // マッチングスコア詳細: 古い vs/slot/result サムネをクリアし、新しい vs.png を保存
            MatchingScoreSnapshot.clearBattleArtifacts()
            let vsPath = MatchingScoreSnapshot.path(forFile: "vs.png")
            // 走査用に変換済みのフレームから切り出す (フレームの再変換・再照合をしない)
            if let vsPath {
                _ = NakamonWrapper.saveLogoRegionFromScanScene(key: "vs\(bestIdx)",
                                                               centerX: cx, centerY: cy,
                                                               verticalMargin: vMargin, horizontalMargin: hMargin,
                                                               savePath: vsPath)
            }
            let ts = BattleTimestampFormatter.formatter.string(from: startedAt)
            MatchingScoreSnapshot.updateMetadata { meta in
                meta.battleTimestamp = ts
                meta.vsScore = score
                meta.partyScores = self.lastPartySelectScores.isEmpty ? meta.partyScores : self.lastPartySelectScores
                // 戦闘ごとにリセット
                meta.myPartyScores = nil
                meta.enemyPartyScores = nil
                meta.myPartyNames = nil
                meta.enemyPartyNames = nil
                meta.resultLabel = nil
                meta.resultScore = nil
            }

            // 次の戦闘でも検知ログが出るようリセット。スコア配列も空に戻す
            // (戻さないと、2 戦目以降で P? になったレコードに前戦のスコアがそのまま載る)
            lastDetectedPartyIndex = -1
            lastPartySelectScores = []
        } else if score > 0.1 {
            logger.log("🔎 Scanning... VS Score: \(score, format: .fixed(precision: 3))")
        }
    }

    // MARK: - Monster Identification (バースト解析)

    /// バックグラウンドキューで実行される重い解析処理
    /// 8 スロット (myParty 0..3 + enemy 4..7) × 127 テンプレート × 5 フレームを per-slot 逐次で識別
    /// メモリ対策: フレームを 1 枚ずつ pop して処理し、autoreleasepool で中間バッファを即解放
    ///
    /// 高速化: Top-K テンプレ追跡
    ///   - Frame 1: 全テンプレ走査して各スロットの上位 10 件をキャッシュ
    ///   - Frame 2-5: Top-10 サブセットのみ評価 (4 倍以上の高速化を狙う)
    ///   - フォールバック: Frame 1 で max < 0.7 のスロットは Top-K の信頼性が低いため全テンプレ走査を続ける
    ///     (識別閾値 0.7 未満は "?" 扱いになるため、ここを fallback 閾値に合わせる。
    ///      0.5〜0.7 のグレーゾーンでは「磁石テンプレ」が Top-K を埋め、正解テンプレが
    ///      ランク外に押し出されるケースが実機で確認されたため。)
    /// バーストフレームの入れ物。解析しながら 1 枚ずつ取り出して解放する (5 枚 ≒ 34MB を最後まで抱えない)
    final class BurstFrames: @unchecked Sendable {
        var frames: [UIImage]
        init(_ frames: [UIImage]) { self.frames = frames }
    }

    private func performDeepAnalysis(burst: BurstFrames) {
        let startedAt = Date()
        let cpuStart = Self.threadCPUTime()
        let inputCount = burst.frames.count
        let frameSize = burst.frames.first?.size ?? .zero
        logger.log("👾 Performing Deep Analysis on \(inputCount) frames (8 slots, Top-K)...")
        BattleLogger.append("モンスター解析開始 (\(inputCount)枚 × 8スロット, Top-K 最適化) \(Self.memorySummary())")

        // スロットごとの最良結果 (5 フレーム横断で最高スコアを残す)
        struct SlotBest { var score: Double = 0; var index: Int = -1 }
        let slotROIs = calibrationConfig.battlePrepMonsterROIs
        var perSlot = Array(repeating: SlotBest(), count: slotROIs.count)

        let topK: Int32 = 10
        let fallbackThreshold: Double = 0.7
        var slotTopKIndices: [[NSNumber]] = Array(repeating: [], count: slotROIs.count)
        var slotFallback: [Bool] = Array(repeating: false, count: slotROIs.count)
        // 診断ログ用: Frame 1 の Top-K 候補と各スコアを保持 (グレーゾーン解析用)
        var slotTopKDiag: [[(index: Int, score: Double)]] = Array(repeating: [], count: slotROIs.count)

        // 診断: 解析内訳 (どこに時間が使われたか。2026-10-30 「同じ 886px で 2 秒 ↔ 17 秒」の切り分け用)
        var frameTimes: [Double] = []          // フレームごとの壁時計 (s)
        var prepareTime: Double = 0            // UIImage → cv::Mat 変換の合計 (s)
        var snapshotTime: Double = 0           // slot_<i>.png 保存の合計 (s)
        var snapshotCount = 0
        var frame1Max: [Double] = []           // Frame 1 の各スロット最大スコア

        var isFirstFrame = true
        while !burst.frames.isEmpty {
            autoreleasepool {
                let frameStart = CACurrentMediaTime()
                let frame = burst.frames.removeFirst()   // 取り出した時点で入れ物側の参照が消え、処理後に解放される
                let w = frame.size.width
                let h = frame.size.height
                // Phase 2.1: UIImage → cv::Mat 変換を 1 フレーム = 1 回に集約
                // (8 スロット × 5 フレーム = 40 回 → 5 回。Android 同等にする)
                let prepStart = CACurrentMediaTime()
                NakamonWrapper.prepareSceneMat(frame)
                prepareTime += CACurrentMediaTime() - prepStart
                for (slotIdx, roi) in slotROIs.enumerated() {
                    let cx = Int32(w * roi.centerXRatio)
                    let cy = Int32(h * roi.centerYRatio)
                    let rw = Int32(w * (roi.widthRatio + 2 * roi.searchHMarginRatio))
                    let rh = Int32(h * (roi.heightRatio + 2 * roi.searchVMarginRatio))

                    // 低速コア対策 (2026-10-31): 原寸の全テンプレ走査は背景アプリで 1 スロット列 14 秒かかるため廃止。
                    //  - Top-K 未確定 (slotFallback=true): 1/2 縮小テンプレで全モンスターから Top-K を粗選抜 → 原寸は Top-K だけ照合。
                    //    原寸で 0.7 以上が出たらその Top-K を固定し、以降のフレームは Top-K 照合のみ。
                    //    出なければ (VS 早検知でカードがまだ映っていない等) 次のフレームでも粗選抜からやり直す。
                    //  - Top-K 確定済み: 固定した Top-K を原寸で照合
                    // 旧方式 (Frame1 で原寸全走査、0.7 未満なら以降も原寸全走査) は VS 早検知時に 67 秒かかった (2026-10-31 03:29)
                    var bestScore: Double = 0
                    var bestIndex: Int = -1
                    if isFirstFrame { slotFallback[slotIdx] = true }
                    if slotFallback[slotIdx] {
                        let coarse = NakamonWrapper.topKMonstersCoarseInPreparedScene(centerX: cx,
                                                                                       centerY: cy,
                                                                                       width: rw,
                                                                                       height: rh,
                                                                                       topK: topK)
                        if !coarse.isEmpty {
                            let indices = coarse.map { NSNumber(value: $0.index) }
                            let fine = NakamonWrapper.bestMonsterInPreparedScene(centerX: cx,
                                                                                 centerY: cy,
                                                                                 width: rw,
                                                                                 height: rh,
                                                                                 templateIndices: indices)
                            bestScore = fine.score
                            bestIndex = fine.index
                            if isFirstFrame || fine.score >= fallbackThreshold {
                                slotTopKIndices[slotIdx] = indices
                                slotTopKDiag[slotIdx] = coarse.map { (index: $0.index, score: $0.score) }
                            }
                            if fine.score >= fallbackThreshold {
                                slotFallback[slotIdx] = false   // Top-K 確定
                            }
                        }
                    } else {
                        let r = NakamonWrapper.bestMonsterInPreparedScene(centerX: cx,
                                                                           centerY: cy,
                                                                           width: rw,
                                                                           height: rh,
                                                                           templateIndices: slotTopKIndices[slotIdx])
                        bestScore = r.score
                        bestIndex = r.index
                    }
                    if isFirstFrame { frame1Max.append(bestScore) }

                    if bestScore > perSlot[slotIdx].score {
                        perSlot[slotIdx].score = bestScore
                        perSlot[slotIdx].index = bestIndex
                        // 新ベスト → このフレームの ROI を slot_<i>.png として上書き保存
                        // (最終的に最高スコアフレームのスナップショットが残る)
                        if let path = MatchingScoreSnapshot.path(forFile: "slot_\(slotIdx).png") {
                            let snapStart = CACurrentMediaTime()
                            saveSlotSnapshot(frame: frame,
                                             centerX: Int(cx), centerY: Int(cy),
                                             width: Int(rw), height: Int(rh),
                                             toPath: path)
                            snapshotTime += CACurrentMediaTime() - snapStart
                            snapshotCount += 1
                        }
                    }
                }
                isFirstFrame = false
                frameTimes.append(CACurrentMediaTime() - frameStart)
            }
        }
        // Phase 2.1: scene Mat キャッシュを解放 (Broadcast Extension 50MB 制限への配慮)
        NakamonWrapper.clearPreparedSceneMat()

        let elapsed = Date().timeIntervalSince(startedAt)
        let cpuElapsed = Self.threadCPUTime() - cpuStart
        logger.log("👾 Deep analysis done in \(elapsed, format: .fixed(precision: 2))s (cpu \(cpuElapsed, format: .fixed(precision: 2))s)")
        BattleLogger.append(String(format: "モンスター解析完了 (%.2fs, CPU %.2fs, %@, %@)", elapsed, cpuElapsed, Self.environmentSummary(), Self.memorySummary()))
        // 内訳: Frame1 の各スロット最大 / 最後まで Top-K を確定できなかったスロット数 / フレームごとの所要 / 変換と保存の合計
        let f1 = frame1Max.map { String(format: "%.2f", $0) }.joined(separator: " ")
        let ft = frameTimes.map { String(format: "%.1f", $0) }.joined(separator: "/")
        // 照合窓とテンプレの実寸 (px)。校正データの余白が変わっていれば窓が変わり、照合 1 回のコストが面積ぶん変わる
        let fw = frameSize.width
        let fh = frameSize.height
        var winW = 0, winH = 0
        if let roi0 = slotROIs.first {
            winW = Int(fw * CGFloat(roi0.widthRatio + 2 * roi0.searchHMarginRatio))
            winH = Int(fh * CGFloat(roi0.heightRatio + 2 * roi0.searchVMarginRatio))
        }
        let tplW = Int(monsterTemplates.first?.size.width ?? 0)
        let tplH = Int(monsterTemplates.first?.size.height ?? 0)
        BattleLogger.append(String(format: "解析内訳: Frame1最大 [%@], フォールバック %d/%d, フレーム別 %@s, 変換 %.2fs, 切り出し保存 %d回 %.2fs, テンプレ %d体 %dx%dpx, 窓 %dx%dpx (%@)",
                                   f1, slotFallback.filter { $0 }.count, slotFallback.count, ft,
                                   prepareTime, snapshotCount, snapshotTime, monsterTemplates.count, tplW, tplH,
                                   winW, winH, source == .screenCaptureKit ? "SCK" : "RK"))

        // 結果を 8 行で書き出す + pending に格納
        var myParty: [String] = []
        var enemyParty: [String] = []
        var myPartyScores: [Double] = []
        var enemyPartyScores: [Double] = []
        for (slotIdx, best) in perSlot.enumerated() {
            let isEnemy = isEnemySlot(slotIdx)
            let side = isEnemy ? "敵"  : "味方"
            let withinSide = isEnemy ? slotIdx - 4 : slotIdx
            // スコアが 0.7 未満の場合は識別失敗扱い ("?") で保存
            let name: String
            if best.index >= 0 && best.index < monsterNames.count && best.score >= 0.7 {
                name = monsterNames[best.index]
            } else {
                name = "?"
            }
            if isEnemy {
                enemyParty.append(name)
                enemyPartyScores.append(best.score)
            } else {
                myParty.append(name)
                myPartyScores.append(best.score)
            }
            let marker = best.score >= 0.7 ? "✅" : "❓"
            BattleLogger.append(String(format: "%@ %@[%d] %@ Score %.3f",
                                       marker, side, withinSide, name, best.score))
            // 診断ログ: グレーゾーン (0.5 <= best < 0.7) のスロットのみ Frame 1 Top-K を吐く
            if best.score >= 0.5 && best.score < 0.7 {
                let detail = slotTopKDiag[slotIdx].enumerated().map { (rank, t) -> String in
                    let nm = (t.index >= 0 && t.index < monsterNames.count) ? monsterNames[t.index] : "?"
                    return String(format: "#%d:%@(%.2f)", rank + 1, nm, t.score)
                }.joined(separator: " ")
                let fb = slotFallback[slotIdx] ? " [fallback使用]" : ""
                BattleLogger.append("🔍 \(side)[\(withinSide)] Frame1 Top-K\(fb): \(detail)")
            }
        }

        // pending に格納し、戦闘終了が既に来ていれば finalize
        pendingLock.lock()
        pending?.myParty = myParty
        pending?.enemyParty = enemyParty
        pending?.myPartyScores = myPartyScores
        pending?.enemyPartyScores = enemyPartyScores
        let readyToFinalize = pending?.result != nil && pending?.myParty != nil
        pendingLock.unlock()

        // マッチングスコア詳細メタデータ更新
        MatchingScoreSnapshot.updateMetadata { meta in
            meta.myPartyNames = myParty
            meta.enemyPartyNames = enemyParty
            meta.myPartyScores = myPartyScores
            meta.enemyPartyScores = enemyPartyScores
        }

        if readyToFinalize {
            finalizePendingBattle()
        }
    }

    // MARK: - WIN / LOSE (戦闘終了)

    private func checkBattleEnd(_ scene: UIImage) {
        if let win = winLogo {
            let roi = calibrationConfig.winROI
            let cx = Int32(scene.size.width * roi.centerXRatio)
            let cy = Int32(scene.size.height * roi.centerYRatio)
            let hMargin = Int32(scene.size.width * roi.searchHMarginRatio)
            let vMargin = Int32(scene.size.height * roi.searchVMarginRatio)
            let score = NakamonWrapper.matchLogoInScanScene(key: "win",
                                                            centerX: cx,
                                                            centerY: cy,
                                                            verticalMargin: vMargin,
                                                            horizontalMargin: hMargin,
                                                            coarse: true)
            if score > DetectionThresholdsConfig.winThreshold {
                logger.log("🏆 Battle Won! (Score: \(score, format: .fixed(precision: 3)))")
                BattleLogger.append(String(format: "🏆 勝利検知 Score %.3f", score))
                isBattleInProgress = false
                saveResultSnapshot(scene: scene, template: win, label: "WIN", score: score,
                                   cx: cx, cy: cy, hMargin: hMargin, vMargin: vMargin)
                startGrandPrixWaitIfNeeded(result: "WIN")
                recordBattleResult(result: "WIN", score: score)
                return
            }
        }

        if let lose = loseLogo {
            let roi = calibrationConfig.loseROI
            let cx = Int32(scene.size.width * roi.centerXRatio)
            let cy = Int32(scene.size.height * roi.centerYRatio)
            let hMargin = Int32(scene.size.width * roi.searchHMarginRatio)
            let vMargin = Int32(scene.size.height * roi.searchVMarginRatio)
            let score = NakamonWrapper.matchLogoInScanScene(key: "lose",
                                                            centerX: cx,
                                                            centerY: cy,
                                                            verticalMargin: vMargin,
                                                            horizontalMargin: hMargin,
                                                            coarse: true)
            if score > DetectionThresholdsConfig.loseThreshold {
                logger.log("💀 Battle Lost... (Score: \(score, format: .fixed(precision: 3)))")
                BattleLogger.append(String(format: "💀 敗北検知 Score %.3f", score))
                isBattleInProgress = false
                saveResultSnapshot(scene: scene, template: lose, label: "LOSE", score: score,
                                   cx: cx, cy: cy, hMargin: hMargin, vMargin: vMargin)
                startGrandPrixWaitIfNeeded(result: "LOSE")
                recordBattleResult(result: "LOSE", score: score)
            }
        }
    }

    /// 大会モード時のみ、WIN/LOSE 検知直後にレーティング画面待ちを開始する。
    /// timestamp は対応する BattleRecord と揃えるため pending.startedAt から取得
    /// (recordBattleResult が pending を finalize/クリアする前に呼ぶこと)。
    /// レーティングを読めないまま待機を終える (タイムアウト / 次戦のパーティ選択・VS 検知)。
    /// 26.10.2: 「日時 + 勝敗だけの未取得レコード」を残す。グラフ・サマリには載らず、テキスト一覧で
    /// 「未取得」と出るので手動補完しやすい。あわせて待機中の失敗分類の集計をログに残す
    /// (例: 試行23フレーム: 箱なし×15 / アンカー未検出×6 / 桁一致率不足×2)。
    private func endGrandPrixWaitUnread(reason: String) {
        guard let wait = grandPrixWait else { return }
        grandPrixWait = nil
        // 記録済み (欠けている項目を埋めている途中) なら未取得レコードは足さない
        if wait.recorded != nil { return }
        let summary = wait.failures.sorted { $0.value > $1.value }
            .map { "\($0.key)×\($0.value)" }.joined(separator: " / ")
        let lastDiag = RatingPanelReader.lastDiagnostic
        BattleLogger.append("グランプリ: \(reason) — レーティング未取得として記録 (試行\(wait.attempts)フレーム"
                            + (summary.isEmpty ? "" : ": \(summary)") + ")"
                            + (lastDiag.isEmpty ? "" : " 直近: \(lastDiag)"))
        BattleHistoryStore.shared.appendGrandPrix(GrandPrixRecord.unread(timestamp: wait.timestamp, result: wait.result))
        // STOP 起点 (finish() は先に isStarted=false にしている) では通知しない (Android の notify=false と同じ)
        if isStarted {
            events?.engineDidRecordGrandPrixUnread()
        }
    }

    private func startGrandPrixWaitIfNeeded(result: String) {
        guard GrandPrixMode.isEnabled else { return }
        pendingLock.lock()
        let startedAt = pending?.startedAt
        let startedTournament = pending?.startedWithTournamentVS ?? false
        pendingLock.unlock()
        // 二段ゲート1段目: 大会 VS で始まった戦闘のみ。通常戦 (VS_FM 一致) は
        // モードを切り忘れても勝利画面のダメージ数値を誤記録しない。
        guard startedTournament, let startedAt else { return }
        let ts = BattleTimestampFormatter.formatter.string(from: startedAt)
        grandPrixWait = GrandPrixWait(timestamp: ts, result: result)
        BattleLogger.append("グランプリ: レーティング画面を待機中…")
    }

    /// マッチングスコア詳細用に WIN/LOSE 検知時の ROI を result.png として保存し metadata 更新
    private func saveResultSnapshot(scene: UIImage, template: UIImage, label: String, score: Double,
                                    cx: Int32, cy: Int32, hMargin: Int32, vMargin: Int32) {
        let path = MatchingScoreSnapshot.path(forFile: "result.png")
        if let path {
            _ = NakamonWrapper.saveLogoRegionFromScanScene(key: label == "WIN" ? "win" : "lose",
                                                           centerX: cx, centerY: cy,
                                                           verticalMargin: vMargin, horizontalMargin: hMargin,
                                                           savePath: path)
        }
        MatchingScoreSnapshot.updateMetadata { meta in
            meta.resultLabel = label
            meta.resultScore = score
        }
    }

    // MARK: - BattleRecord finalization

    private func recordBattleResult(result: String, score: Double) {
        pendingLock.lock()
        pending?.result = result
        pending?.resultScore = score
        let readyToFinalize = pending?.myParty != nil
        pendingLock.unlock()
        if readyToFinalize {
            finalizePendingBattle()
        }
    }

    /// pending を BattleRecord に変換して JSON に永続化。完了後 pending をクリア
    private func finalizePendingBattle() {
        pendingLock.lock()
        guard let p = pending,
              let myParty = p.myParty,
              let enemyParty = p.enemyParty,
              let result = p.result,
              let resultScore = p.resultScore else {
            pendingLock.unlock()
            return
        }
        pending = nil
        pendingLock.unlock()

        // 選択パーティ逆引き (ON のときだけ): 画面からの検知結果に関わらず、味方 4 体の一致で決めた番号を使う
        var partyIndex = p.partyIndex
        if PartyReverseLookup.isEnabled {
            let match = PartyReverseLookup.lookup(myParty: myParty,
                                                  in: BattleHistoryStore.shared.loadActive().records)
            partyIndex = match.partyIndex
            if let ts = match.matchedTimestamp {
                BattleLogger.append(String(format: "🔁 パーティ逆引き: P%d (%@ の記録と一致、変更前 P[%d])",
                                           partyIndex + 1, ts, p.partyIndex + 1))
            } else if myParty.contains("?") {
                BattleLogger.append(String(format: "🔁 パーティ逆引き: 味方に未識別 (?) を含む → P? (変更前 P[%d])", p.partyIndex + 1))
            } else {
                BattleLogger.append(String(format: "🔁 パーティ逆引き: 一致なし → P? (変更前 P[%d])", p.partyIndex + 1))
            }
        }

        let record = BattleRecord(
            timestamp: BattleTimestampFormatter.formatter.string(from: p.startedAt),
            result: result,
            partyIndex: partyIndex,
            myParty: myParty,
            enemyParty: enemyParty,
            vsScore: p.vsScore,
            myPartyScores: p.myPartyScores,
            enemyPartyScores: p.enemyPartyScores,
            resultScore: resultScore,
            partySelectScores: p.partySelectScores
        )
        BattleHistoryStore.shared.append(record)
        // Host メイン画面のサマリ即時更新用シグナル
        BroadcastStatus.lastRecordTimestamp = record.timestamp
        events?.engineDidFinalizeBattle(result: result)
        BattleLogger.append(String(format: "📝 戦績記録: %@ P[%d] 味方=%@ vs 敵=%@",
                                   result,
                                   partyIndex + 1,
                                   myParty.joined(separator: ","),
                                   enemyParty.joined(separator: ",")))
    }

    // MARK: - Helpers

    /// frame の指定 ROI を切り出して PNG として書き出す。
    /// NakamonWrapper.bestMonsterAndSave と同じ crop ロジックを Swift で再現することで
    /// matchTemplate の二度実行を回避する (新ベスト発見時の保存だけにコストを集中)
    private func saveSlotSnapshot(frame: UIImage,
                                  centerX: Int, centerY: Int,
                                  width: Int, height: Int,
                                  toPath path: String) {
        guard let cgImage = frame.cgImage else { return }
        let imgW = cgImage.width
        let imgH = cgImage.height
        let w = min(width, imgW)
        let h = min(height, imgH)
        let left = max(0, min(centerX - w / 2, imgW - w))
        let top  = max(0, min(centerY - h / 2, imgH - h))
        let rect = CGRect(x: left, y: top, width: w, height: h)
        autoreleasepool {
            guard let cropped = cgImage.cropping(to: rect) else { return }
            if let data = UIImage(cgImage: cropped).pngData() {
                try? data.write(to: URL(fileURLWithPath: path), options: .atomic)
            }
        }
    }

    private func sampleBufferToUIImage(_ sampleBuffer: CMSampleBuffer) -> UIImage? {
        // autoreleasepool で中間 CIImage/CGImage を即解放し、Extension 50MB 制限への蓄積を防ぐ
        autoreleasepool {
            guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return nil }
            let ciImage = CIImage(cvPixelBuffer: pixelBuffer)
            guard let cgImage = ciContext.createCGImage(ciImage, from: ciImage.extent) else {
                return nil
            }
            return UIImage(cgImage: cgImage)
        }
    }

    private func resizeImage(_ image: UIImage, scale: CGFloat) -> UIImage {
        let newSize = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        return resizeImage(image, targetSize: newSize)
    }

    private func resizeImage(_ image: UIImage, targetSize: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        let renderer = UIGraphicsImageRenderer(size: targetSize, format: format)
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: targetSize))
        }
    }

    func pause() {
        logger.log("NakamonREC: Broadcast Paused")
        BattleLogger.append("ブロードキャスト一時停止")
    }

    func resume() {
        logger.log("NakamonREC: Broadcast Resumed")
        BattleLogger.append("ブロードキャスト再開")
    }

    /// キャプチャ終了時に 1 回呼ぶ (Extension: broadcastFinished / SCK: STOP またはストリーム停止)
    func finish() {
        guard isStarted else { return }   // start() 前の失敗 (startCapture エラー等) では何もしない
        isStarted = false                 // 以降に届くフレームは process() の入口で捨てる
        memoryPressureSource?.cancel()
        memoryPressureSource = nil
        // 状態の後始末は走査中のフレームと競合しないよう frameQueue 上で行う
        frameQueue.sync { [self] in finishOnFrameQueue() }
    }

    private func finishOnFrameQueue() {
        gateLock.lock()
        gateBurstCollecting = false
        gateScanBusy = false
        gateLock.unlock()
        logger.log("NakamonREC: Broadcast Finished")
        BattleLogger.append(source == .broadcastExtension ? "ブロードキャスト終了" : "ホスト内キャプチャ終了")
        heartbeatTimer?.cancel()
        heartbeatTimer = nil
        BroadcastStatus.setActive(false)
        // グランプリ: レーティング画面を読めないまま STOP されたら未取得レコードを残す
        // (最終戦は次戦の VS が来ないため、ここで書かないとレコード自体が残らない)
        endGrandPrixWaitUnread(reason: "STOP により待機終了")
        // 進行中バトルの扱い:
        //  - 勝敗 (WIN/LOSE) を検知済みでモンスター解析だけが未完 → 捨てずに「?」で記録する
        //    (SCK ストリームが解析中に切断された実例 2026-10-30 21:39。4 秒後に解析が終わっても受け皿が無く結果が消えた。
        //     iPhone 17 ユーザーの「放送終了 → 進行中バトル破棄」も同じ経路。レコードが残れば切り出し画像を開く手がかりにもなる)
        //  - 勝敗を検知していない → Android 同様に破棄
        pendingLock.lock()
        if var p = pending, p.result != nil {
            if p.myParty == nil {
                p.myParty = Array(repeating: "?", count: 4)
                p.enemyParty = Array(repeating: "?", count: 4)
            }
            pending = p
            pendingLock.unlock()
            BattleLogger.append("⚠️ キャプチャ停止: 勝敗は検知済みのため、モンスター解析未完のまま「?」で記録")
            finalizePendingBattle()
        } else {
            if pending != nil {
                BattleLogger.append("⚠️ 進行中バトルを破棄 (WIN/LOSE 未検知のためレコード化せず)")
                pending = nil
            }
            pendingLock.unlock()
        }
        isBattleInProgress = false
        currentBurstImages.removeAll()
    }
}
