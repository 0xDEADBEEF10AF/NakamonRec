import SwiftUI
import NakamonREC_Shared

/// 校正画面 (1 つの画面ぶん)
/// インポート済みスクショに緑枠 ROI を重ね、自動校正でカスタムテンプレを生成する。
/// ドラッグ操作は廃止: 校正は「校正する」ボタン経由のみ。
/// 26.10.2: ボタンは「校正する / リセットする / 戻る」の 3 つ。自動校正の成功時に位置を即保存する
/// (旧「この位置で決定」の押し忘れで、テンプレートだけ新しく位置はデフォルトのまま、という
/// ちぐはぐな状態が Android 実機で発生した)。失敗時は退避したテンプレートを戻し、保存済みの校正には触れない。
struct CalibrationView: View {
    let screen: CalibrationScreen
    @Environment(\.dismiss) private var dismiss

    @State private var screenshotImage: UIImage? = nil
    @State private var rois: [CalibrationROI] = []
    @State private var scores: [Double] = []
    @State private var hasCustomTemplate: Bool = false
    @State private var isAutoCalibrating: Bool = false
    @State private var statusMessage: String? = nil
    /// VS 画面のカスタムテンプレが「大会用 VS」で作られている (= グランプリ記録モード ON) か
    @State private var isGrandPrixTemplate: Bool = false

    // 「校正する」の方式選択 (VS のみ) と「リセットする」の確認
    @State private var showMethodDialog: Bool = false
    @State private var showResetConfirm: Bool = false

    // 自動校正の失敗時に元へ戻すための退避 (開始時に beginAutoCal で保存)
    @State private var backupTemplate: Data? = nil
    @State private var backupHasCustom: Bool = false
    @State private var backupGrandPrix: Bool = false
    @State private var backupIsGrandPrixTemplate: Bool = false

    // 詳細校正 (VS画面のみ): 8 スロットに事前にモンスター ID を指定し、1-vs-1 マッチで校正する
    @State private var showDetailCalSheet: Bool = false
    @State private var detailCalSlotIds: [String?] = DetailCalibrationConfig.slotIds

    // 26.12.1: VS 校正で実測した拡大率 (スクショ上) と、パーティ選択を全体探索で校正したときの行間隔 (高さ比)。
    // 保存時に CalibrationConfig へ書く。nil = 未計測 / 従来の窓
    @State private var vsMeasuredScale: Double? = nil
    @State private var partyRowPitchRatio: Double? = nil

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let image = screenshotImage {
                GeometryReader { geo in
                    let layout = computeLayout(geometry: geo.size, image: image)
                    ZStack(alignment: .topLeading) {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .frame(width: geo.size.width, height: geo.size.height)

                        ForEach(rois.indices, id: \.self) { idx in
                            roiOverlay(idx: idx, layout: layout)
                        }
                    }
                    .frame(width: geo.size.width, height: geo.size.height)
                }
                .ignoresSafeArea()
            } else {
                ProgressView("読み込み中…")
                    .tint(.white)
                    .foregroundStyle(.white)
            }

            // Template ラベル (右上)
            VStack {
                HStack {
                    Text(screen.title)
                        .font(.caption.bold())
                        .foregroundStyle(.white)
                        .padding(.horizontal, 8).padding(.vertical, 4)
                        .background(Color.black.opacity(0.6))
                        .clipShape(RoundedRectangle(cornerRadius: 6))
                    Spacer()
                    VStack(alignment: .trailing, spacing: 4) {
                        Text("Template: \(hasCustomTemplate ? "CUSTOM" : "BASE")")
                            .font(.caption.bold())
                            .foregroundStyle(hasCustomTemplate ? Color.recCoral : .gray)
                            .padding(.horizontal, 8).padding(.vertical, 4)
                            .background(Color.black.opacity(0.6))
                            .clipShape(RoundedRectangle(cornerRadius: 6))
                        if isGrandPrixTemplate {
                            Text("GRAND PRIX MODE")
                                .font(.caption2.bold())
                                .foregroundStyle(Color.recCoral)
                                .padding(.horizontal, 8).padding(.vertical, 4)
                                .background(Color.black.opacity(0.6))
                                .clipShape(RoundedRectangle(cornerRadius: 6))
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.top, 8)
                Spacer()
            }

            // 進行中インジケータ
            if isAutoCalibrating {
                Color.black.opacity(0.5).ignoresSafeArea()
                VStack(spacing: 12) {
                    ProgressView().tint(.white).scaleEffect(1.5)
                    Text("自動校正中…")
                        .font(.callout)
                        .foregroundStyle(.white)
                }
            }
        }
        .safeAreaInset(edge: .bottom) { bottomBar }
        .onAppear(perform: load)
        .alert("お知らせ", isPresented: Binding(
            get: { statusMessage != nil },
            set: { if !$0 { statusMessage = nil } })) {
            Button("OK") { statusMessage = nil }
        } message: {
            Text(statusMessage ?? "")
        }
        .overlay {
            if showDetailCalSheet {
                DetailCalibrationSheet(
                    slotIds: $detailCalSlotIds,
                    onChange: { DetailCalibrationConfig.slotIds = detailCalSlotIds },
                    onStart: triggerDetailCalibration,
                    onClose: { showDetailCalSheet = false }
                )
                .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.2), value: showDetailCalSheet)
    }

    /// 詳細校正シートで「校正開始」が押された時に呼ばれる。シートは自動で閉じるので、
    /// ここでは即座に runBattlePrepDetailCal を起動する。
    private func triggerDetailCalibration() {
        guard let scene = screenshotImage else {
            statusMessage = "スクショが読み込めていません。"
            return
        }
        DetailCalibrationConfig.slotIds = detailCalSlotIds
        runBattlePrepDetailCal(scene: scene)
    }

    // MARK: - Bottom bar

    private var bottomBar: some View {
        HStack(spacing: 6) {
            // VS 画面だけ自動校正 / 詳細校正の方式選択を挟む。他画面は即自動校正
            Button("校正する") {
                if screen == .battlePrep { showMethodDialog = true } else { runAutoCalibration() }
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.recCoral)
            Button("リセットする") { showResetConfirm = true }
                .buttonStyle(.bordered)
                .tint(.gray)
            Spacer()
            Button("戻る") { dismiss() }
                .buttonStyle(.bordered)
                .tint(.gray)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(Color.black.opacity(0.85))
        .disabled(isAutoCalibrating)
        .confirmationDialog("校正方法を選択", isPresented: $showMethodDialog, titleVisibility: .visible) {
            Button("自動校正") { runAutoCalibration() }
            Button("詳細校正") { showDetailCalSheet = true }
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text("自動校正: スクリーンショットから VS ロゴとモンスターの位置を自動で検出します。通常はこちらで十分です。\n\n詳細校正: 8 体のモンスターを自分で指定し、そのテンプレートだけで位置を決めます。自動校正で位置がずれる端末向けです。")
        }
        .alert("校正をリセット", isPresented: $showResetConfirm) {
            Button("リセット", role: .destructive) { resetToDefault() }
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text(screen == .battlePrep
                 ? "校正をリセットしてデフォルト位置に戻します。グランプリモードも解除されます。"
                 : "校正をリセットしてデフォルト位置に戻します。")
        }
    }

    // MARK: - ROI overlay (display only, no drag)

    /// パーティ選択の実行時探索窓 (上/下マージン)。NakamonCaptureEngine.scanForPartySelect と
    /// 同一の定義で、薄緑表示・スコアテストの両方から使う。
    /// パーティ選択以外の画面では保存マージンの対称窓を返す
    private func partySearchMargins(roi: CalibrationROI) -> (up: Double, down: Double) {
        guard screen == .partySelect else {
            return (roi.searchVMarginRatio, roi.searchVMarginRatio)
        }
        // 全体探索で校正した端末は実行時と同じ帯域窓 (26.12.1)
        if let pitch = partyRowPitchRatio, pitch > 0 {
            return (pitch * CalibrationDefaults.partyBandUp, pitch * CalibrationDefaults.partyBandDown)
        }
        if is16x9Screenshot {
            return (CalibrationDefaults.partyScrollAllowanceVRatio16x9,
                    CalibrationDefaults.partyDownMarginVRatio16x9)
        }
        return (roi.searchVMarginRatio + CalibrationDefaults.partyScrollAllowanceVRatio,
                roi.searchVMarginRatio)
    }

    private func roiOverlay(idx: Int, layout: Layout) -> some View {
        let roi = rois[idx]
        let center = layout.point(forRatio: CGPoint(x: roi.centerXRatio, y: roi.centerYRatio))
        let templateSize = layout.size(forRatio: CGSize(width: roi.widthRatio, height: roi.heightRatio))
        // パーティ選択は実行時判定の窓が上方向へスクロール吸収分だけ非対称に広がるため、
        // 薄緑もそれに同期させる (プロファイルごとの上/下マージンを反映)
        let (upRatio, downRatio) = partySearchMargins(roi: roi)
        let searchCenter = layout.point(forRatio: CGPoint(x: roi.centerXRatio,
                                                          y: roi.centerYRatio - (upRatio - downRatio) / 2))
        let searchSize = layout.size(forRatio: CGSize(
            width: roi.widthRatio + 2 * roi.searchHMarginRatio,
            height: roi.heightRatio + upRatio + downRatio
        ))
        return ZStack {
            // 薄緑塗り (探索範囲)
            Rectangle()
                .fill(Color.green.opacity(0.18))
                .frame(width: searchSize.width, height: searchSize.height)
                .position(searchCenter)
            // 緑枠 (ROI 本体)
            Rectangle()
                .stroke(Color.green, lineWidth: 2)
                .frame(width: templateSize.width, height: templateSize.height)
                .position(center)
            // ラベル (スコアを計算しないスロットには付けない)
            if let text = labelText(idx) {
                Text(text)
                    .font(.caption2.bold().monospacedDigit())
                    .foregroundStyle(.white)
                    .padding(.horizontal, 5).padding(.vertical, 2)
                    .background(Color.black.opacity(0.7))
                    .clipShape(RoundedRectangle(cornerRadius: 4))
                    .position(labelPosition(center: center, searchCenter: searchCenter,
                                            searchSize: searchSize, layout: layout))
            }
        }
    }

    /// ラベル文字列「ラベル: スコア」。対戦じゅんびのモンスタースロット (8 枠) はスコアを計算しないため
    /// ラベル自体を出さない (枠と薄緑の探索範囲だけで位置は伝わる)
    private func labelText(_ idx: Int) -> String? {
        if screen == .battlePrep && idx >= 1 { return nil }
        return "\(roiLabel(idx)): \(scoreString(idx))"
    }

    /// ラベル位置。基本は探索窓の右隣。勝利/ざんねんロゴのように探索窓が画面幅のほとんどを占めると
    /// 右隣が画面外に出てスコアが読めなかったため、収まらない場合は探索窓の真上に置く
    private func labelPosition(center: CGPoint, searchCenter: CGPoint, searchSize: CGSize, layout: Layout) -> CGPoint {
        let rightX = center.x + searchSize.width / 2 + 30
        let labelHalfWidth: CGFloat = 40 // 「LOSE: 0.000」程度の半幅 (概算)
        if rightX + labelHalfWidth <= layout.imageRect.maxX {
            return CGPoint(x: rightX, y: center.y)
        }
        return CGPoint(x: center.x, y: searchCenter.y - searchSize.height / 2 - 12)
    }

    private func roiLabel(_ idx: Int) -> String {
        switch screen {
        case .partySelect: return "P\(idx + 1)"
        case .battlePrep:  return idx == 0 ? "VS" : "M\(idx)"
        case .win:         return "WIN"
        case .lose:        return "LOSE"
        }
    }

    private func scoreString(_ idx: Int) -> String {
        guard idx < scores.count else { return "—" }
        let s = scores[idx]
        return s < 0 ? "—" : String(format: "%.3f", s)
    }

    // MARK: - Layout helper

    private struct Layout {
        let imageRect: CGRect

        func point(forRatio r: CGPoint) -> CGPoint {
            CGPoint(x: imageRect.minX + imageRect.width * r.x,
                    y: imageRect.minY + imageRect.height * r.y)
        }
        func size(forRatio s: CGSize) -> CGSize {
            CGSize(width: imageRect.width * s.width,
                   height: imageRect.height * s.height)
        }
    }

    private func computeLayout(geometry: CGSize, image: UIImage) -> Layout {
        let imgAspect = image.size.width / image.size.height
        let containerAspect = geometry.width / geometry.height
        var rect: CGRect
        if imgAspect > containerAspect {
            let w = geometry.width
            let h = w / imgAspect
            rect = CGRect(x: 0, y: (geometry.height - h) / 2, width: w, height: h)
        } else {
            let h = geometry.height
            let w = h * imgAspect
            rect = CGRect(x: (geometry.width - w) / 2, y: 0, width: w, height: h)
        }
        return Layout(imageRect: rect)
    }

    // MARK: - Load / save / score

    private func load() {
        if let data = CalibrationScreenshotStore.read(screen),
           let img = UIImage(data: data) {
            screenshotImage = img
        }
        rois = roisFromConfig()
        let cfg = CalibrationStore.load()
        vsMeasuredScale = cfg.vsMeasuredScale
        partyRowPitchRatio = cfg.partyRowPitchRatio
        hasCustomTemplate = CustomTemplateStore.exists(customKind)
        // VS 画面のカスタムが大会用で作られている場合 (= グランプリモード) はラベル表示
        isGrandPrixTemplate = (customKind == .vs) && hasCustomTemplate && GrandPrixMode.isEnabled
        recomputeScores()
    }

    private var customKind: CustomTemplateKind {
        switch screen {
        case .partySelect: return .select
        case .battlePrep:  return .vs
        case .win:         return .win
        case .lose:        return .lose
        }
    }

    private func roisFromConfig() -> [CalibrationROI] {
        let cfg = CalibrationStore.load()
        switch screen {
        case .partySelect: return cfg.partySelectROIs
        case .battlePrep:  return [cfg.battlePrepVSROI] + cfg.battlePrepMonsterROIs
        case .win:         return [cfg.winROI]
        case .lose:        return [cfg.loseROI]
        }
    }

    private func resetToDefault() {
        switch screen {
        case .partySelect: rois = is16x9Screenshot ? CalibrationDefaults.partySelectROIs16x9
                                                   : CalibrationDefaults.partySelectROIs
        case .battlePrep:  rois = [CalibrationDefaults.battlePrepVSROI] + CalibrationDefaults.battlePrepMonsterROIs
        case .win:         rois = [CalibrationDefaults.winROI]
        case .lose:        rois = [CalibrationDefaults.loseROI]
        }
        if screen == .battlePrep { vsMeasuredScale = nil }
        if screen == .partySelect { partyRowPitchRatio = nil }
        // 既存カスタムテンプレも削除
        CustomTemplateStore.remove(customKind)
        hasCustomTemplate = false
        // VS をデフォルトに戻す = 大会用でなくなるためグランプリモード解除
        if screen == .battlePrep {
            GrandPrixMode.isEnabled = false
            isGrandPrixTemplate = false
        }
        // 即保存 (確認ダイアログを経由して呼ばれる)
        persistCalibration()
        recomputeScores()
        statusMessage = "デフォルト位置に戻しました。"
    }

    /// 表示中の ROI (= 自動校正の結果 or デフォルト) を現在の画面ぶんの校正データとして保存する。
    /// カスタムテンプレートは自動校正の成功時点で保存済みなので、ここでは位置だけを書く。
    /// 画面は閉じない (枠とスコアで結果を確認できる。「戻る」で閉じる)。
    private func persistCalibration() {
        var cfg = CalibrationStore.load()
        switch screen {
        case .partySelect:
            cfg.partySelectROIs = rois
            cfg.partyRowPitchRatio = partyRowPitchRatio
        case .battlePrep:
            if let first = rois.first { cfg.battlePrepVSROI = first }
            if rois.count > 1 { cfg.battlePrepMonsterROIs = Array(rois.dropFirst()) }
            // 実測倍率は校正スクショの寸法とセットで保存する (REC 中はフレームの解像度へ換算して使う)
            cfg.vsMeasuredScale = vsMeasuredScale
            cfg.vsScreenshotWidth = vsMeasuredScale == nil ? nil : screenshotImage.map { Double($0.size.width) }
            cfg.vsScreenshotHeight = vsMeasuredScale == nil ? nil : screenshotImage.map { Double($0.size.height) }
        case .win:  if let r = rois.first { cfg.winROI = r }
        case .lose: if let r = rois.first { cfg.loseROI = r }
        }
        CalibrationStore.save(cfg)
    }

    // MARK: - 自動校正の開始 / 成功 / 失敗の共通処理

    /// 自動校正の開始時に呼ぶ。自動校正は既存のカスタムテンプレートも候補に使うため、古い (不適切な)
    /// テンプレートの影響を受けないよう削除してから走らせる。失敗時に「前回の校正のまま」へ戻せるよう
    /// テンプレートの実体とフラグを退避しておく。
    private func beginAutoCal(kind: CustomTemplateKind) {
        isAutoCalibrating = true
        backupTemplate = CustomTemplateStore.read(kind)
        backupHasCustom = hasCustomTemplate
        backupGrandPrix = GrandPrixMode.isEnabled
        backupIsGrandPrixTemplate = isGrandPrixTemplate
        CustomTemplateStore.remove(kind)
        hasCustomTemplate = false
        if kind == .vs { isGrandPrixTemplate = false }
    }

    /// 成功時: 位置を即保存し、結果メッセージに保存した旨を添える
    private func completeAutoCal(message: String) {
        persistCalibration()
        backupTemplate = nil
        statusMessage = message + "\n校正を保存しました。"
    }

    /// 失敗時: 退避したテンプレートとフラグを戻す (保存済みの校正データには触れていない)
    private func failAutoCal(kind: CustomTemplateKind, reason: String) {
        if let data = backupTemplate { CustomTemplateStore.save(data, as: kind) }
        hasCustomTemplate = backupHasCustom
        if kind == .vs {
            GrandPrixMode.isEnabled = backupGrandPrix
            isGrandPrixTemplate = backupIsGrandPrixTemplate
        }
        backupTemplate = nil
        let hint = kind == .vs
            ? "別のスクリーンショットで試すか、「校正する」→「詳細校正」をお試しください。"
            : "別のスクリーンショットでお試しください。"
        statusMessage = reason + "\n前回の校正はそのまま残しています。" + hint
    }

    /// 現在の ROI 位置で BASE テンプレマッチを実行し、各 ROI のライブスコアを更新
    private func recomputeScores() {
        guard let scene = screenshotImage else {
            scores = Array(repeating: 0, count: rois.count)
            return
        }
        var newScores: [Double] = []
        let w = scene.size.width
        let h = scene.size.height
        for (idx, roi) in rois.enumerated() {
            // 対戦じゅんびのモンスタースロット (idx >= 1) は 126 体マッチが重いのでスキップ (— 表示)
            if screen == .battlePrep && idx >= 1 {
                newScores.append(-1)
                continue
            }
            // 16:9 の P3 は外挿位置 (未スクロール画像には写らない) のためスコア計算は無意味。
            // 「—」表示にして誤解を防ぐ
            if screen == .partySelect && is16x9Screenshot && idx == 2 {
                newScores.append(-1)
                continue
            }
            guard let tpl = baseTemplateForScore(roiIndex: idx) else {
                newScores.append(0)
                continue
            }
            // パーティ選択は実行時判定 (scanForPartySelect) と同じ非対称窓でテストする
            let (upRatio, downRatio) = partySearchMargins(roi: roi)
            let cx = Int32(w * roi.centerXRatio)
            let cy = Int32(h * (roi.centerYRatio - (upRatio - downRatio) / 2))
            let hMargin = Int32(w * roi.searchHMarginRatio)
            let vMargin = Int32(h * (upRatio + downRatio) / 2)
            let s = NakamonWrapper.performMatch(withScene: scene,
                                              templateImg: tpl,
                                              centerX: cx,
                                              centerY: cy,
                                              verticalMargin: vMargin,
                                              horizontalMargin: hMargin)
            newScores.append(s)
        }
        scores = newScores
    }

    /// 対戦じゅんびの VS ロゴだけ "VS_FM" を返す。それ以外は baseTemplate と同じ
    private func baseTemplateForScore(roiIndex: Int) -> UIImage? {
        baseTemplate()
    }

    /// インポート済みスクショが 16:9 (iPhone SE 系) かどうか
    private var is16x9Screenshot: Bool {
        guard let img = screenshotImage else { return false }
        return CalibrationDefaults.isWide16x9(width: Double(img.size.width),
                                              height: Double(img.size.height))
    }

    private func baseTemplate() -> UIImage? {
        let name: String
        switch screen {
        case .partySelect: name = "SELECT"
        case .battlePrep:  name = "VS_FM"
        case .win:         name = "WIN"
        case .lose:        name = "LOSE"
        }
        guard let path = Bundle.main.path(forResource: name, ofType: "png", inDirectory: "templates") else {
            return nil
        }
        return UIImage(contentsOfFile: path)
    }

    // MARK: - Auto-calibration

    /// パーティ選択画面用の自動校正。
    /// アルゴリズム (per-ROI 近傍探索):
    ///   1. 各デフォルト ROI (P1/P2/P3) の近傍窓内で BASE SELECT を matchTemplate
    ///      - X 窓: cx=0.787 ±0.12 (左半分の磁石 = ネームプレート左隣 を構造的に除外)
    ///      - Y 窓: 各 centerY ±0.065 (隣接パーティと重ならず、上下ツールバーも除外)
    ///   2. 各 ROI の窓内 best をそのまま P1/P2/P3 に割り当て (全画面 NMS は廃止)
    ///   3. 最高スコア位置で screenshot を切り出し、1080-ref サイズに正規化 → SELECT_custom.png
    ///
    /// 旧実装は全画面 NMS top-3 だったが、非フォーカス行のスコア低下時に
    /// 左半分の磁石へ乗っ取られる誤校正 (iPhone15 報告 2026-06-28) があったため、
    /// 探索範囲を各 ROI 近傍に限定して磁石を構造的に排除する方式へ変更した。
    private func runAutoCalibration() {
        guard let scene = screenshotImage else {
            statusMessage = "スクショが読み込めていません。"
            return
        }
        switch screen {
        case .partySelect: runPartySelectAutoCal(scene: scene)
        case .battlePrep:  runBattlePrepAutoCal(scene: scene)
        case .win:         runResultAutoCal(scene: scene, kind: .win)
        case .lose:        runResultAutoCal(scene: scene, kind: .lose)
        }
    }

    /// 勝利 / ざんねん画面用の自動校正。
    /// アルゴリズム:
    ///   1. BASE WIN.png または LOSE.png で findBestMatchLocation
    ///   2. 最高スコア位置にロゴ ROI を移動
    ///   3. クロップして 1080-ref に正規化 → WIN_custom.png または LOSE_custom.png
    private func runResultAutoCal(scene: UIImage, kind: CustomTemplateKind) {
        let baseName = (kind == .win) ? "WIN" : "LOSE"
        guard let base = loadTemplate(baseName) else {
            statusMessage = "BASE \(baseName).png が見つかりません。"
            return
        }
        beginAutoCal(kind: kind)

        DispatchQueue.global(qos: .userInitiated).async {
            // 26.12.1: 倍率 0.5〜2.5 を粗く → 最良の周辺を詳しく (iPad など「幅/1080」と表示倍率が違う端末のため)
            let found = self.findBestScaled(base, in: scene)
            let finalLoc = found?.loc ?? NakamonWrapper.findBestMatchLocation(inScene: scene, templateImg: base)
            let scale = found?.scale ?? scene.size.width / 1080.0
            DispatchQueue.main.async {
                handleResultAutoCalResult(matchLocation: finalLoc, measuredScale: scale, kind: kind, scene: scene)
            }
        }
    }

    private func handleResultAutoCalResult(matchLocation: NakamonMatchLocation,
                                           measuredScale: CGFloat,
                                           kind: CustomTemplateKind,
                                           scene: UIImage) {
        defer { isAutoCalibrating = false }
        guard matchLocation.score >= 0.4 else {
            failAutoCal(kind: kind, reason: String(format: "%@ ロゴを検出できませんでした (最高スコア %.3f)",
                                                   (kind == .win ? "勝利" : "ざんねん"),
                                                   matchLocation.score))
            return
        }
        let sceneW = Double(scene.size.width)
        let sceneH = Double(scene.size.height)
        let matchX = Double(matchLocation.centerX) / sceneW
        let matchY = Double(matchLocation.centerY) / sceneH

        let defaultROI = (kind == .win) ? CalibrationDefaults.winROI : CalibrationDefaults.loseROI
        var updated = defaultROI
        updated.centerXRatio = clamp(matchX, 0, 1)
        updated.centerYRatio = clamp(matchY, 0, 1)
        rois = [updated]

        // 切り出しの大きさは画面の拡大率に合わせる (iPhone は幅基準と 5% 以内なので従来の既定比率)
        let nonWidthScale = CalibrationDefaults.nonWidthBasedScale(Double(measuredScale), imageWidth: sceneW)
        let refW = defaultROI.widthRatio * 1080.0, refH = defaultROI.heightRatio * 2364.0
        if let custom = generateCustomTemplate(scene: scene,
                                               matchCenterXRatio: matchX,
                                               matchCenterYRatio: matchY,
                                               templateWidthRatio: nonWidthScale.map { refW * $0 / sceneW } ?? defaultROI.widthRatio,
                                               templateHeightRatio: nonWidthScale.map { refH * $0 / sceneH } ?? defaultROI.heightRatio) {
            CustomTemplateStore.save(custom, as: kind)
            hasCustomTemplate = true
        }

        recomputeScores()
        completeAutoCal(message: String(format: "自動校正完了 (スコア %.3f)", matchLocation.score))
    }

    private func runPartySelectAutoCal(scene: UIImage) {
        guard let baseSelect = baseTemplate() else {
            statusMessage = "BASE SELECT テンプレが見つかりません。"
            return
        }
        beginAutoCal(kind: .select)

        let sceneW = scene.size.width
        let sceneH = scene.size.height

        // 16:9 (iPhone SE 系) はテンプレ探索を使わず固定レイアウト校正へ。
        // 16:9 の iPhone は SE2/SE3 (750×1334) しか存在せず幾何は決定的なので、
        // NCC 実測で確定した固定座標 (CalibrationData の 16:9 プロファイル参照) が最も確実。
        // 探索式で起きた誤着地は旧定数のズレが原因だったが、探索は磁石テンプレや
        // 枠アニメーションの影響 (角スコアが 0.60〜0.94 で揺れる) を受けるため採らない。
        if CalibrationDefaults.isWide16x9(width: Double(sceneW), height: Double(sceneH)) {
            runPartySelect16x9FixedCal(scene: scene)
            return
        }

        // 26.12.1: 2 段構え (Android BattleAnalyzer.autoCalibrateParty と同方式)。照合はカラー・正規化なし
        DispatchQueue.global(qos: .userInitiated).async {
            let result = self.partyCalInDefaultWindows(scene: scene, tpl: baseSelect)
                ?? self.partyCalByFocusedCorner(scene: scene, tpl: baseSelect)
            DispatchQueue.main.async {
                handlePartyCalResult(result, scene: scene)
            }
        }
    }

    /// パーティ選択の自動校正結果 (26.12.1)。points = P1〜P3 の角の中心 (scene 画素)
    struct PartyCalResult {
        let points: [CGPoint]
        let scores: [Double]
        let scale: CGFloat
        let focusIndex: Int
        let rowPitchRatio: Double?   // 全体探索で決めたときの行間隔 (高さ比)。nil = 既定の窓で決めた
        let failure: String?
    }

    /// 段階 1: 既定位置の近傍 3 窓 (X ±0.12・Y 上 0.125/下 0.044。磁石 = ネームプレート左隣を窓外に追い出す。
    /// iPhone15 報告 2026-06-28 の全画面 NMS 誤校正の対策)。次の 3 条件がそろったときだけ採用する:
    ///  - 最高 ≥ 0.7 (REC 中に「選択中」と見なす値。旧ゲート 0.4 では選択枠の無いスクショでも磁石 0.6 で成功していた)
    ///  - 3 窓とも ≥ 0.4 (選択していない枠の角も見つかった)
    ///  - 隣の行と半行以上離れている (窓が重なる端末で 2 つの窓が同じ角を拾っていない。iPad で発生)
    private func partyCalInDefaultWindows(scene: UIImage, tpl: UIImage) -> PartyCalResult? {
        let sceneW = scene.size.width, sceneH = scene.size.height
        let widthRef = sceneW / 1080.0
        var best: (rows: [NakamonMatchLocation], ms: CGFloat)? = nil
        for ms in Self.autoCalMicroScales {
            let t = resizedImage(tpl, by: widthRef * ms)
            let rows = CalibrationDefaults.partySelectROIs.compactMap { def in
                matchInRect(scene: scene, tpl: t, cx: sceneW * def.centerXRatio, cy: sceneH * def.centerYRatio,
                            halfW: sceneW * 0.12, upH: sceneH * 0.125, downH: sceneH * 0.044)
            }
            guard rows.count == 3 else { continue }
            if best == nil || rows.map(\.score).reduce(0, +) > best!.rows.map(\.score).reduce(0, +) { best = (rows, ms) }
        }
        guard let b = best else { return nil }
        let sorted = b.rows.sorted { $0.centerY < $1.centerY }
        let pitch = CalibrationDefaults.partyRowPitchRef * widthRef * b.ms
        let distinct = (0..<2).allSatisfy { abs(sorted[$0 + 1].centerY - sorted[$0].centerY) >= pitch / 2 }
        let scores = sorted.map(\.score)
        guard (scores.max() ?? 0) >= 0.7, (scores.min() ?? 0) >= 0.4, distinct else { return nil }
        let focus = scores.indices.max { scores[$0] < scores[$1] } ?? 0
        return PartyCalResult(points: sorted.map { CGPoint(x: $0.centerX, y: $0.centerY) }, scores: scores,
                              scale: widthRef * b.ms, focusIndex: focus, rowPitchRatio: nil, failure: nil)
    }

    /// 段階 2: 選択中の枠の右上角を画像全体から探し、行間隔 400 × 拡大率 で残り 2 枠を決める。
    /// 上の行に角 (≥ 0.4) が何段あるかで選択中の番号を判定。見えない行 (下部バーの下) は予測位置。
    /// 選択中の角が 0.7 未満 (選択枠の無いスクショ・別の画面は 0.60〜0.61 止まり) なら失敗
    private func partyCalByFocusedCorner(scene: UIImage, tpl: UIImage) -> PartyCalResult {
        guard let found = findBestScaled(tpl, in: scene) else {
            return PartyCalResult(points: [], scores: [], scale: 1, focusIndex: 0, rowPitchRatio: nil,
                                  failure: "SELECT を検出できませんでした。")
        }
        guard found.loc.score >= 0.7 else {
            return PartyCalResult(points: [], scores: [], scale: found.scale, focusIndex: 0, rowPitchRatio: nil,
                                  failure: String(format: "選択中のパーティ (水色の枠) が見つかりません (最高 %.3f)。\nパーティを選んで水色の枠が付いた状態のスクショを使ってください。", found.loc.score))
        }
        let s = found.scale
        let t = resizedImage(tpl, by: s)
        let pitch = CGFloat(CalibrationDefaults.partyRowPitchRef) * s
        let fx = found.loc.centerX, fy = found.loc.centerY
        func corner(_ rowOffset: Int) -> NakamonMatchLocation? {
            guard let r = matchInRect(scene: scene, tpl: t, cx: fx, cy: fy + CGFloat(rowOffset) * pitch,
                                      halfW: 8 * s, upH: 0.15 * pitch, downH: 0.15 * pitch), r.score >= 0.4 else { return nil }
            return r
        }
        var focusIndex = 0
        while focusIndex < 2 && corner(-(focusIndex + 1)) != nil { focusIndex += 1 }
        var points: [CGPoint] = []
        var scores: [Double] = []
        for i in 0..<3 {
            let d = i - focusIndex
            if d == 0 {
                points.append(CGPoint(x: fx, y: fy)); scores.append(found.loc.score)
            } else if let c = corner(d) {
                points.append(CGPoint(x: c.centerX, y: c.centerY)); scores.append(c.score)
            } else {
                points.append(CGPoint(x: fx, y: fy + CGFloat(d) * pitch)); scores.append(-1)
            }
        }
        return PartyCalResult(points: points, scores: scores, scale: s, focusIndex: focusIndex,
                              rowPitchRatio: Double(pitch / scene.size.height), failure: nil)
    }

    /// 対戦じゅんび画面用の自動校正。
    /// アルゴリズム:
    ///   1. BASE VS_FM と VS_MG の両方で findBestMatchLocation → VS 位置決定 + カスタムテンプレ生成
    ///   2. 全 126 モンスターテンプレを scene スケールにリサイズしてキャッシュ
    ///   3. 各スロット (8 個) で広めの探索範囲を使い bestMonsterLocationInRegion
    ///      → 最高スコアのテンプレ位置をそのスロットの新中心とする
    ///   4. 重い処理 (126 × 8 + テンプレロード/リサイズ) なので砂時計表示
    private func runBattlePrepAutoCal(scene: UIImage) {
        guard let vsFM = loadTemplate("VS_FM") else {
            statusMessage = "BASE VS_FM テンプレが見つかりません。"
            return
        }
        let vsMG = loadTemplate("VS_MG")
        beginAutoCal(kind: .vs)

        DispatchQueue.global(qos: .userInitiated).async {
            // --- 1. VS 検出 + 拡大率の実測 (26.12.1: 倍率 0.5〜2.5 を粗く → 最良の周辺を詳しく) ---
            //   FM (通常) と MG (大会用) を別々に追跡し、MG の方が高ければ「大会用 VS をインポートした」= グランプリモード ON
            let fm = self.findBestScaled(vsFM, in: scene)
            let mg = vsMG.flatMap { self.findBestScaled($0, in: scene) }
            let isTournament = (mg?.loc.score ?? -1) > (fm?.loc.score ?? -1)
            guard let vs = isTournament ? mg : fm else {
                DispatchQueue.main.async {
                    isAutoCalibrating = false
                    failAutoCal(kind: .vs, reason: "VS ロゴを検出できませんでした。")
                }
                return
            }
            let geomScale = self.geometryScale(measured: vs.scale, sceneWidth: scene.size.width)

            // --- 2. 全モンスターテンプレを画面の拡大率にリサイズ + キャッシュ ---
            var resizedTemplates: [UIImage] = []
            var loadedIDs: [String] = []
            for entry in MonsterCatalog.all {
                guard let path = Bundle.main.path(forResource: entry.id, ofType: "png", inDirectory: "templates"),
                      let img = UIImage(contentsOfFile: path) else { continue }
                resizedTemplates.append(self.resizedImage(img, by: geomScale))
                loadedIDs.append(entry.id)
            }
            NakamonWrapper.cacheMonsterTemplates(resizedTemplates)

            // --- 3. 各スロットを VS ロゴの位置から推定し、その近傍で best-match ---
            // 26.12.1: 従来は既定位置の周りを 200×700 (1080 基準) で探していたが、VS ロゴから各モンスターまでの
            // 位置関係 (ゲーム内 px) はスマホ・Fold・iPad・Android タブで ±3px 以内で一致するため、VS 基準に変更
            let slotResults = self.monsterSlotsFromVS(scene: scene, vs: vs.loc, scale: geomScale) { cx, cy, w, h, _ in
                let match = NakamonWrapper.bestMonsterLocation(inRegion: scene, centerX: cx, centerY: cy, width: w, height: h)
                let id: String = (match.index >= 0 && match.index < loadedIDs.count) ? loadedIDs[match.index] : "?"
                return (Double(match.centerX), Double(match.centerY), match.score, id)
            }

            DispatchQueue.main.async {
                handleBattlePrepAutoCalResult(vsLocation: vs.loc,
                                              measuredScale: vs.scale,
                                              isTournament: isTournament,
                                              slotResults: slotResults,
                                              scene: scene)
            }
        }
    }

    /// VS ロゴの中心と拡大率から 8 スロットの推定位置を出し、各スロットの近傍を [search] で探す (26.12.1)。
    /// 窓は 200×300 (ゲーム内 px)。推定は ±3px 精度なので、縦 700 の旧窓より狭くてよい
    private func monsterSlotsFromVS(scene: UIImage, vs: NakamonMatchLocation, scale: CGFloat,
                                    search: (Int32, Int32, Int32, Int32, Int) -> (Double, Double, Double, String))
        -> [(ratioX: Double, ratioY: Double, score: Double, id: String)] {
        let sceneW = Double(scene.size.width)
        let sceneH = Double(scene.size.height)
        let s = Double(scale)
        return CalibrationDefaults.monsterOffsetsFromVS.enumerated().map { idx, off in
            let cx = Double(vs.centerX) + off.dx * s
            let cy = Double(vs.centerY) + off.dy * s
            let r = search(Int32(cx), Int32(cy), Int32(200 * s), Int32(300 * s), idx)
            // 見つからなければ (0.5 未満・未指定) VS 基準の推定位置を使う (既定位置よりずっと近い)
            return r.2 >= 0.5 ? (r.0 / sceneW, r.1 / sceneH, r.2, r.3) : (cx / sceneW, cy / sceneH, r.2, r.3)
        }
    }

    private func handleBattlePrepAutoCalResult(vsLocation: NakamonMatchLocation,
                                               measuredScale: CGFloat,
                                               isTournament: Bool,
                                               slotResults: [(ratioX: Double, ratioY: Double, score: Double, id: String)],
                                               scene: UIImage) {
        defer { isAutoCalibrating = false }
        guard vsLocation.score >= 0.4 else {
            // 検出失敗 = 退避したテンプレートとグランプリモードのフラグを元に戻す
            failAutoCal(kind: .vs, reason: String(format: "VS ロゴを検出できませんでした (最高スコア %.3f)", vsLocation.score))
            return
        }
        let sceneW = Double(scene.size.width)
        let sceneH = Double(scene.size.height)
        let vsX = Double(vsLocation.centerX) / sceneW
        let vsY = Double(vsLocation.centerY) / sceneH

        // VS 位置を更新
        var newROIs: [CalibrationROI] = []
        var newVS = CalibrationDefaults.battlePrepVSROI
        newVS.centerXRatio = clamp(vsX, 0, 1)
        newVS.centerYRatio = clamp(vsY, 0, 1)
        newROIs.append(newVS)

        // 各スロット位置を更新 (26.12.1: スコアが低いスロットは VS 基準の推定位置。monsterSlotsFromVS が差し替え済み)
        for (i, defROI) in CalibrationDefaults.battlePrepMonsterROIs.enumerated() {
            var copy = defROI
            if i < slotResults.count {
                copy.centerXRatio = clamp(slotResults[i].ratioX, 0, 1)
                copy.centerYRatio = clamp(slotResults[i].ratioY, 0, 1)
            }
            newROIs.append(copy)
        }
        rois = newROIs

        // VS カスタムテンプレを生成。切り出しの大きさは画面の拡大率に合わせる (iPhone は従来どおり幅基準)
        let defaultVS = CalibrationDefaults.battlePrepVSROI
        let nonWidthScale = CalibrationDefaults.nonWidthBasedScale(Double(measuredScale), imageWidth: sceneW)
        vsMeasuredScale = Double(measuredScale)
        if let custom = generateCustomTemplate(scene: scene,
                                               matchCenterXRatio: vsX,
                                               matchCenterYRatio: vsY,
                                               templateWidthRatio: nonWidthScale.map { 242.0 * $0 / sceneW } ?? defaultVS.widthRatio,
                                               templateHeightRatio: nonWidthScale.map { 148.0 * $0 / sceneH } ?? defaultVS.heightRatio) {
            CustomTemplateStore.save(custom, as: .vs)
            hasCustomTemplate = true
        }

        // 大会用 VS を校正した = グランプリ記録モードを ON (通常 VS なら OFF)。
        // B 方針: 校正が大会記録モードのスイッチを兼ねる。
        GrandPrixMode.isEnabled = isTournament
        isGrandPrixTemplate = isTournament

        recomputeScores()
        let slotSummary = slotResults.enumerated().map { idx, r in
            let label = idx < 4 ? "味方\(idx)" : "敵\(idx - 4)"
            return String(format: "%@:%@ %.2f", label, r.id, r.score)
        }.joined(separator: " / ")
        let modeNote = isTournament ? "\n🎖 グランプリ記録モード ON (大会用 VS を検出)" : ""
        completeAutoCal(message: String(format: "自動校正完了\nVS Score %.3f%@\n%@",
                                        vsLocation.score, modeNote, slotSummary))
    }

    /// 名前を指定して templates フォルダから BASE テンプレを取得
    private func loadTemplate(_ name: String) -> UIImage? {
        guard let path = Bundle.main.path(forResource: name, ofType: "png", inDirectory: "templates") else {
            return nil
        }
        return UIImage(contentsOfFile: path)
    }

    /// BASE テンプレ (1080-ref) を被探索 scene の横幅に合わせてリサイズする。
    /// matchTemplate は同一ピクセルスケール前提のため、低解像度端末 (例: iPhone SE 750w) では
    /// 詳細校正用の自動校正フロー。
    /// 1. VS 検出 (通常 auto-cal と同じくマルチスケール検索)
    /// 2. 各スロットでユーザー指定モンスター 1 体を 1-vs-1 で検索 (findSpecificMonsterLocation)
    /// 3. 磁石テンプレ干渉なしで真モンスター位置を確定し、ROI 中心を更新
    private func runBattlePrepDetailCal(scene: UIImage) {
        guard let vsFM = loadTemplate("VS_FM") else {
            statusMessage = "BASE VS_FM テンプレが見つかりません。"
            return
        }
        let vsMG = loadTemplate("VS_MG")
        let slotIds = DetailCalibrationConfig.slotIds
        // モンスターテンプレ事前ロード (8 スロットぶん、id→UIImage 辞書)
        var monsterImages: [String: UIImage] = [:]
        for case let id? in slotIds {
            if monsterImages[id] == nil,
               let path = Bundle.main.path(forResource: id, ofType: "png", inDirectory: "templates"),
               let img = UIImage(contentsOfFile: path) {
                monsterImages[id] = img
            }
        }

        beginAutoCal(kind: .vs)

        DispatchQueue.global(qos: .userInitiated).async {
            // --- 1. VS 検出 + 拡大率の実測 (通常の自動校正と同じ。FM/MG 別追跡で大会判定) ---
            let fm = self.findBestScaled(vsFM, in: scene)
            let mg = vsMG.flatMap { self.findBestScaled($0, in: scene) }
            let isTournament = (mg?.loc.score ?? -1) > (fm?.loc.score ?? -1)
            guard let vs = isTournament ? mg : fm else {
                DispatchQueue.main.async {
                    isAutoCalibrating = false
                    failAutoCal(kind: .vs, reason: "VS ロゴを検出できませんでした。")
                }
                return
            }
            let geomScale = self.geometryScale(measured: vs.scale, sceneWidth: scene.size.width)

            // --- 2. 各スロットを VS 基準の推定位置の近傍で、指定モンスター 1 体と 1-vs-1 で検索 ---
            let slotResults = self.monsterSlotsFromVS(scene: scene, vs: vs.loc, scale: geomScale) { cx, cy, w, h, slotIdx in
                guard let monsterId = slotIds[slotIdx], let baseTpl = monsterImages[monsterId] else {
                    return (Double(cx), Double(cy), 0, "?")
                }
                var bestLoc: NakamonMatchLocation? = nil
                for ms in Self.autoCalMicroScales {
                    let scaledTpl = self.resizedImage(baseTpl, by: geomScale * ms)
                    let loc = NakamonWrapper.findSpecificMonsterLocation(inRegion: scene, templateImg: scaledTpl,
                                                                          centerX: cx, centerY: cy, width: w, height: h)
                    if bestLoc == nil || loc.score > bestLoc!.score { bestLoc = loc }
                }
                let loc = bestLoc!
                return (Double(loc.centerX), Double(loc.centerY), loc.score, monsterId)
            }

            DispatchQueue.main.async {
                handleBattlePrepAutoCalResult(vsLocation: vs.loc,
                                              measuredScale: vs.scale,
                                              isTournament: isTournament,
                                              slotResults: slotResults,
                                              scene: scene)
            }
        }
    }

    /// テンプレを縮小しないと VS/WIN/LOSE 等の大きめロゴが検出できない。
    /// microScale で base スケール (scene.width / 1080) にさらに係数をかけられる。
    /// auto-cal で複数の倍率を試して最高スコアを取るために使う。
    private func templateScaledToScene(_ image: UIImage, scene: UIImage, microScale: CGFloat = 1.0) -> UIImage {
        let scale = (scene.size.width / 1080.0) * microScale
        let target = CGSize(width: image.size.width * scale,
                            height: image.size.height * scale)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        let renderer = UIGraphicsImageRenderer(size: target, format: format)
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }

    /// auto-cal 用のマイクロスケール群。
    /// ±10% (Android 標準) より広めの ±20% を採用し、iPhone SE3 等の
    /// アスペクト比が他機種と大きく異なる端末でも適切な倍率を捕捉できるようにする。
    /// 中央の 1.0 が含まれるため、Pixel 系・modern iPhone では従来同等のスコアになる。
    private static let autoCalMicroScales: [CGFloat] = [0.85, 0.95, 1.0, 1.10, 1.20]

    private func handlePartyCalResult(_ result: PartyCalResult, scene: UIImage) {
        defer { isAutoCalibrating = false }
        if let failure = result.failure {
            failAutoCal(kind: .select, reason: failure)
            return
        }
        let sceneW = Double(scene.size.width)
        let sceneH = Double(scene.size.height)
        let defaults = CalibrationDefaults.partySelectROIs
        rois = result.points.enumerated().map { i, p in
            var copy = defaults[i]
            copy.centerXRatio = clamp(Double(p.x) / sceneW, 0, 1)
            copy.centerYRatio = clamp(Double(p.y) / sceneH, 0, 1)
            return copy
        }
        partyRowPitchRatio = result.rowPitchRatio

        // 選択中 (水色) の角からカスタムテンプレを生成。大きさは画面の拡大率に合わせる (iPhone は従来の既定比率)
        let focus = result.points[result.focusIndex]
        let nonWidthScale = CalibrationDefaults.nonWidthBasedScale(Double(result.scale), imageWidth: sceneW)
        if let custom = generateCustomTemplate(scene: scene,
                                               matchCenterXRatio: Double(focus.x) / sceneW,
                                               matchCenterYRatio: Double(focus.y) / sceneH,
                                               templateWidthRatio: nonWidthScale.map { 50.0 * $0 / sceneW } ?? defaults[0].widthRatio,
                                               templateHeightRatio: nonWidthScale.map { 50.0 * $0 / sceneH } ?? defaults[0].heightRatio) {
            CustomTemplateStore.save(custom, as: .select)
            hasCustomTemplate = true
        }

        recomputeScores()
        let scoreList = result.scores.enumerated()
            .map { $0.element >= 0 ? String(format: "P%d %.3f", $0.offset + 1, $0.element) : "P\($0.offset + 1) 外挿" }
            .joined(separator: ", ")
        let note = result.rowPitchRatio != nil ? "\n(全体探索・選択中 P\(result.focusIndex + 1))" : ""
        completeAutoCal(message: "自動校正完了\n\(scoreList)\(note)")
    }

    // MARK: - 26.12.1 画面の拡大率の実測 (Android BattleAnalyzer と同じ方式)

    /// 画像を倍率 scale でリサイズ (format.scale = 1 で画素数どおり)
    private func resizedImage(_ image: UIImage, by scale: CGFloat) -> UIImage {
        let target = CGSize(width: max(1, image.size.width * scale), height: max(1, image.size.height * scale))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        return UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }

    /// scene の矩形内 (テンプレ中心が入る範囲: 中心 cx,cy から左右 halfW・上 upH・下 downH) で tpl を照合する。
    /// カラー・正規化なし (findBestMatchLocation を切り出し画像に当てる)。座標は scene の画素で返す
    private func matchInRect(scene: UIImage, tpl: UIImage, cx: CGFloat, cy: CGFloat,
                             halfW: CGFloat, upH: CGFloat, downH: CGFloat) -> NakamonMatchLocation? {
        guard let cg = scene.cgImage else { return nil }
        let tw = tpl.size.width, th = tpl.size.height
        let x0 = max(0, cx - halfW - tw / 2), y0 = max(0, cy - upH - th / 2)
        let x1 = min(CGFloat(cg.width), cx + halfW + tw / 2), y1 = min(CGFloat(cg.height), cy + downH + th / 2)
        let rect = CGRect(x: x0, y: y0, width: x1 - x0, height: y1 - y0).integral
        guard tw >= 4, rect.width > tw, rect.height > th, let crop = cg.cropping(to: rect) else { return nil }
        let loc = NakamonWrapper.findBestMatchLocation(inScene: UIImage(cgImage: crop), templateImg: tpl)
        return NakamonMatchLocation(centerX: rect.minX + loc.centerX, centerY: rect.minY + loc.centerY, score: loc.score)
    }

    /// 画像全体から base (1080 基準のテンプレ) の最良位置と倍率を探す。
    /// 粗: 1/2 縮小画像で飛び飛びの倍率 (+ 従来の「幅/1080 × 微調整」)、精: 最良の倍率の周辺 ×0.90〜1.10 (0.025 刻み) を原寸の近傍で。
    /// iPad では表示倍率 (1.02) が「幅/1080」(1.32) と違い、従来の倍率では VS・モンスターを正しく照合できなかった
    private func findBestScaled(_ base: UIImage, in scene: UIImage) -> (loc: NakamonMatchLocation, scale: CGFloat)? {
        let half = resizedImage(scene, by: 0.5)
        let widthRef = scene.size.width / 1080.0
        let coarse: [CGFloat] = [0.5, 0.7, 0.9, 1.0, 1.1, 1.3, 1.5, 1.7, 1.9, 2.1, 2.3, 2.5]
            + Self.autoCalMicroScales.map { widthRef * $0 }
        var best: (score: Double, scale: CGFloat, x: CGFloat, y: CGFloat)? = nil
        for sc in coarse {
            let t = resizedImage(base, by: sc * 0.5)
            guard t.size.width >= 8, t.size.width < half.size.width, t.size.height < half.size.height else { continue }
            let loc = NakamonWrapper.findBestMatchLocation(inScene: half, templateImg: t)
            if best == nil || loc.score > best!.score { best = (loc.score, sc, loc.centerX * 2, loc.centerY * 2) }
        }
        guard let c = best else { return nil }
        var fine: (loc: NakamonMatchLocation, scale: CGFloat)? = nil
        for i in 0...8 {
            let sc = c.scale * (0.90 + 0.025 * CGFloat(i))
            let t = resizedImage(base, by: sc)
            guard let loc = matchInRect(scene: scene, tpl: t, cx: c.x, cy: c.y,
                                        halfW: t.size.width * 0.5, upH: t.size.height * 0.5, downH: t.size.height * 0.5) else { continue }
            if fine == nil || loc.score > fine!.loc.score { fine = (loc, sc) }
        }
        return fine
    }

    /// 校正の幾何 (枠の配置・切り出しの大きさ) に使う倍率。実測値が「幅/1080」と 5% 以内 (iPhone) なら従来の幅基準を使い、
    /// 結果を従来と同じにする。違えば (iPad など) 実測値
    private func geometryScale(measured: CGFloat, sceneWidth: CGFloat) -> CGFloat {
        CalibrationDefaults.nonWidthBasedScale(Double(measured), imageWidth: Double(sceneWidth)).map { CGFloat($0) }
            ?? sceneWidth / 1080.0
    }

    // MARK: - 16:9 (iPhone SE 系) 固定レイアウト校正

    /// フォーカス枠 (水色) の判定用: ROI 中心のテンプレ相当領域における水色ピクセル率。
    /// SE3 コーパス実測: P1 フォーカス画像の P1 位置 = 28〜34%、非フォーカス位置 = 0.0%
    private func cyanRatio(scene: UIImage, roi: CalibrationROI) -> Double {
        guard let cg = scene.cgImage else { return 0 }
        let sW = Double(cg.width), sH = Double(cg.height)
        let w = Int(roi.widthRatio * sW), h = Int(roi.heightRatio * sH)
        let x = Int(roi.centerXRatio * sW) - w / 2
        let y = Int(roi.centerYRatio * sH) - h / 2
        guard w > 0, h > 0, x >= 0, y >= 0, x + w <= Int(sW), y + h <= Int(sH),
              let crop = cg.cropping(to: CGRect(x: x, y: y, width: w, height: h)) else { return 0 }
        var buf = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(data: &buf, width: w, height: h, bitsPerComponent: 8,
                                  bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return 0 }
        ctx.draw(crop, in: CGRect(x: 0, y: 0, width: w, height: h))
        var cyan = 0
        for p in 0..<(w * h) {
            let r = Int(buf[p * 4]), g = Int(buf[p * 4 + 1]), b = Int(buf[p * 4 + 2])
            if b > 140 && b > r + 40 && g > 120 { cyan += 1 }
        }
        return Double(cyan) / Double(w * h)
    }

    /// 16:9 用の固定レイアウト校正。テンプレ探索を行わず、NCC 実測済みの固定座標
    /// (x 0.768、P1 0.4940 / P2 0.6904 / P3 0.8868) をそのまま採用する。
    /// カスタムテンプレは P1/P2 固定位置のうち水色率が高い方 (=フォーカス枠) から切り出す。
    /// ゲート2段: ①どちらにも水色がなければ不成立 (P3 フォーカスや非選択画像)
    /// ②フォーカス位置の直上1窓にも水色があれば不成立 (スクロール済み画像 —
    /// 枠の右辺の縦線が固定列を貫くため①だけでは検出できない。コーパス実測:
    /// 未スクロール 0% / 16px スクロール 16% / 明確なスクロール 30% 前後)。
    private func runPartySelect16x9FixedCal(scene: UIImage) {
        defer { isAutoCalibrating = false }
        let defaults = CalibrationDefaults.partySelectROIs16x9
        let cyanP1 = cyanRatio(scene: scene, roi: defaults[0])
        let cyanP2 = cyanRatio(scene: scene, roi: defaults[1])
        let focusedIdx = cyanP1 >= cyanP2 ? 0 : 1
        let focusedCyan = max(cyanP1, cyanP2)
        guard focusedCyan >= 0.10 else {
            failAutoCal(kind: .select, reason: String(format: "フォーカス枠 (水色) を検出できませんでした (P1 %.0f%% / P2 %.0f%%)。\nパーティ1か2を選択した状態・スクロールなしの全画面スクショを使ってください。",
                                                      cyanP1 * 100, cyanP2 * 100))
            return
        }
        var aboveROI = defaults[focusedIdx]
        aboveROI.centerYRatio -= aboveROI.heightRatio
        let cyanAbove = cyanRatio(scene: scene, roi: aboveROI)
        guard cyanAbove < 0.10 else {
            failAutoCal(kind: .select, reason: String(format: "スクロールした状態の画像のようです (P%d 直上に水色 %.0f%%)。\nパーティ一覧をスクロールしていない状態の全画面スクショを使ってください。",
                                                      focusedIdx + 1, cyanAbove * 100))
            return
        }
        rois = defaults
        partyRowPitchRatio = nil   // 16:9 は専用の帯域窓 (CalibrationDefaults の 16:9 プロファイル) を使う
        if let custom = generateCustomTemplate(scene: scene,
                                               matchCenterXRatio: defaults[focusedIdx].centerXRatio,
                                               matchCenterYRatio: defaults[focusedIdx].centerYRatio,
                                               templateWidthRatio: defaults[focusedIdx].widthRatio,
                                               templateHeightRatio: defaults[focusedIdx].heightRatio) {
            CustomTemplateStore.save(custom, as: .select)
            hasCustomTemplate = true
        }
        recomputeScores()
        completeAutoCal(message: String(format: "自動校正完了 (16:9 固定レイアウト)\nフォーカス: P%d (水色率 %.0f%%)、P3 外挿",
                                        focusedIdx + 1, focusedCyan * 100))
    }

    /// scene から指定 ROI を切り出し、1080-ref ピクセルサイズに正規化したカスタムテンプレ PNG データを返す
    private func generateCustomTemplate(scene: UIImage,
                                        matchCenterXRatio: Double,
                                        matchCenterYRatio: Double,
                                        templateWidthRatio: Double,
                                        templateHeightRatio: Double) -> Data? {
        guard let cgScene = scene.cgImage else { return nil }
        let sW = Double(cgScene.width)
        let sH = Double(cgScene.height)
        let cx = matchCenterXRatio * sW
        let cy = matchCenterYRatio * sH
        let w = templateWidthRatio * sW
        let h = templateHeightRatio * sH
        let cropRect = CGRect(x: cx - w / 2, y: cy - h / 2, width: w, height: h)
            .integral
        guard cropRect.minX >= 0, cropRect.minY >= 0,
              cropRect.maxX <= sW, cropRect.maxY <= sH,
              let cropped = cgScene.cropping(to: cropRect) else {
            return nil
        }

        // 1080-ref サイズに正規化 (本番マッチング時に他の BASE と同じスケール扱いに)。
        // 高さは 2364 基準でなく切り出しのコンテンツ縦横比から導出する:
        // 実行時のテンプレスケールは幅基準 (frameWidth/1080) のため、高さを 2364 固定で
        // 正規化すると 19.7:9 以外のアスペクト (特に 16:9) でテンプレが縦に歪む
        let targetW = templateWidthRatio * 1080.0
        let targetH = cropRect.width > 0 ? targetW * (cropRect.height / cropRect.width)
                                         : templateHeightRatio * 2364.0
        let targetSize = CGSize(width: max(1, targetW), height: max(1, targetH))
        let renderer = UIGraphicsImageRenderer(size: targetSize, format: {
            let f = UIGraphicsImageRendererFormat()
            f.scale = 1.0
            return f
        }())
        let resized = renderer.image { _ in
            UIImage(cgImage: cropped).draw(in: CGRect(origin: .zero, size: targetSize))
        }
        return resized.pngData()
    }

    private func clamp(_ v: Double, _ lower: Double, _ upper: Double) -> Double {
        min(max(v, lower), upper)
    }
}
