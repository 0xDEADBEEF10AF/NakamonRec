package com.dqw.nakamonrec

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.Locale
import kotlin.math.abs

class BattleAnalyzer(private val monsterMaster: List<MonsterData>) {
    private val identifiedNames = arrayOfNulls<String>(8)
    private val identifiedScores = arrayOfNulls<Double>(8)
    var calibrationData: CalibrationData = CalibrationData()
        set(value) {
            field = value
            prepareScaledTemplates()
        }
    private var appContext: Context? = null

    private var vsFmTemplate: Mat? = null
    private var vsMgTemplate: Mat? = null
    private var vsCustomTemplate: Mat? = null
    private var winTemplate: Mat? = null
    private var loseTemplate: Mat? = null
    private var winCustomTemplate: Mat? = null
    private var loseCustomTemplate: Mat? = null
    private var partySelectTemplate: Mat? = null
    private var partyCustomTemplate: Mat? = null
    
    private val scaledMonsterTemplates = mutableMapOf<String, List<Mat>>()
    private var vsFmTemplateScaled: Mat? = null
    private var vsMgTemplateScaled: Mat? = null
    private var vsCustomTemplateScaled: Mat? = null
    private var winTemplateScaled: Mat? = null
    private var loseTemplateScaled: Mat? = null
    private var winCustomTemplateScaled: Mat? = null
    private var loseCustomTemplateScaled: Mat? = null
    private var partySelectTemplateScaled: Mat? = null
    private var partyCustomTemplateScaled: Mat? = null
    private var cachedScale = -1.0
    private var bestImageIndex = 0 // バースト画像の中で成功したインデックスを保持
    private var nextAnalysisSlot = 0 // ラウンドロビン用のスロット追跡
    private val monsterMatchCounts = mutableMapOf<String, Int>() // 出現頻度統計
    var dataManager: BattleDataManager? = null // フライトレコーダー書き込み用
    private val slotCandidates = arrayOfNulls<Set<String>>(8) // Top-K 追跡用 (O(1) lookup のため Set)

    // --- 低速端末対策 (2026-10-31、iOS 26.11.1 と同じ方針) ---
    // 背景で走る解析は端末によって照合 1 回が 10 倍遅くなる (iOS 実測)。計算量そのものを下げる:
    //  1. 1 フレームの bitmap→Mat 変換を 1 回にまとめ、そのフレーム内の全ロゴ照合 (VS/勝敗/パーティ) で使い回す
    //  2. 大きなロゴ (VS/WIN/LOSE) は 1/4 縮小で最良位置を探し、原寸は周辺 ±12px だけ照合する (粗→精)
    //  3. モンスターの Top-K 選抜は 1/2 縮小テンプレで行い、原寸照合は Top-K だけにする
    private var scanSceneMat: Mat? = null
    private var scanSceneBitmap: Bitmap? = null
    private val coarseLogoCache = java.util.IdentityHashMap<Mat, Mat>()
    private val scaledMonsterTemplatesHalf = mutableMapOf<String, List<Mat>>()

    // ユーザー可変の検知閾値。MediaCaptureService が dataManager から取得して書き戻す。
    var vsThreshold: Double = DEFAULT_VS_THRESHOLD
    var winThreshold: Double = DEFAULT_WIN_THRESHOLD
    var loseThreshold: Double = DEFAULT_LOSE_THRESHOLD

    fun applyThresholds(vs: Double, win: Double, lose: Double) {
        vsThreshold = vs.coerceIn(THRESHOLD_MIN, THRESHOLD_MAX)
        winThreshold = win.coerceIn(THRESHOLD_MIN, THRESHOLD_MAX)
        loseThreshold = lose.coerceIn(THRESHOLD_MIN, THRESHOLD_MAX)
    }

    companion object {
        // VS / WIN / LOSE 閾値のデフォルトと許容範囲 (ユーザー設定で 0.4〜0.8 に可変)
        // iOS 版 (DetectionThresholdsConfig) とデフォルト値を統一
        const val DEFAULT_VS_THRESHOLD = 0.5
        const val DEFAULT_WIN_THRESHOLD = 0.5
        const val DEFAULT_LOSE_THRESHOLD = 0.5
        const val THRESHOLD_MIN = 0.4
        const val THRESHOLD_MAX = 0.8
        private const val MONSTER_THRESHOLD = 0.7
        private const val PARTY_THRESHOLD = 0.7
        // パーティ枠の行間隔 (ゲーム内 px、1080 幅基準)。スマホ・iPad・Android タブで 389〜400 を実測 (26.12.1)
        private const val PARTY_ROW_PITCH_REF = 400.0
        // 帯域窓 (行間隔に対する比率)。最大スクロール 0.859 を上で覆い、上下合計 0.95 で隣と重ならない
        private const val PARTY_BAND_UP = 0.90
        private const val PARTY_BAND_DOWN = 0.05
        private const val CANDIDATE_COUNT = 10 // Top-10 追跡
        private const val FALLBACK_THRESHOLD = 0.7 // Frame 1 がこれ未満なら次フレームもフルスキャン
        // 識別閾値 (MONSTER_THRESHOLD=0.7) に合わせる。
        // 0.5〜0.7 のグレーゾーンで「磁石テンプレ」(id037 / id055 / id109 等、軽負荷対象外の
        // 弱マッチしやすいテンプレ群) が Top-K を占有し、正解テンプレがランク外に押し出される
        // ケースが iOS の診断ログで実機確認されたため、Android も揃えて穴を塞ぐ。

        // performDeepAnalysisBatch のハードキャップ。v1.5.0 の最悪 ~26s を超えないための上限。
        // 超過したら残りフレームを切り捨てて識別をコミットし、次バトル開始の検知漏れを防ぐ。
        private const val ANALYSIS_BUDGET_MS: Long = 24_000L
        // 粗→精ロゴ照合: 縮小率と、粗の最良位置の周辺を原寸で確認する余白 (px)。粗スコアがこれ未満なら原寸確認を省く
        private const val LOGO_COARSE_FACTOR = 4
        private const val LOGO_COARSE_PAD = LOGO_COARSE_FACTOR * 3
        private const val LOGO_COARSE_SKIP_BELOW = 0.25
        private const val LOGO_COARSE_MIN_SIDE = 64   // これより小さいテンプレ (SELECT 等) は原寸のまま
        // モンスター Top-K 粗選抜の縮小率
        private const val MONSTER_COARSE_SCALE = 0.5
        // フレーム間 yield。サーマルスロットリング下でも SoC に短い idle 期間を与える。
        private const val INTER_FRAME_YIELD_MS: Long = 50L
        
        /**
         * ROI（探索範囲）を広げるためのパディング値（ピクセル）。
         */
        const val ROI_PAD_MONSTER = 20
        const val ROI_PAD_PARTY_H = 30  // GALAXY等の縦横比ズレを考慮
        const val ROI_PAD_PARTY_V = 100 // GALAXY等の縦方向ズレを考慮
        const val ROI_PAD_PARTY_SCROLL_V = 100 // ユーザースクロール吸収の上方向追加分 (detectSelectedParty 専用)
        const val ROI_PAD_GENERAL_H = 10 // 一般的な水平マージン

        // Case D で参照するテンプレートの基準解像度幅 (Pixel 10 Pro Fold 由来)。
        // 実フレーム幅 / TEMPLATE_BASE_WIDTH > 1.0 のとき ROI を 1/ratio で
        // INTER_AREA ダウンサンプリングしてからマッチングを実施する。
        const val TEMPLATE_BASE_WIDTH = 1080.0
    }

    data class ScanResult(val config: BoxConfig, val score: Double, val scale: Double)

    fun getWinTemplate(): Mat? = winTemplate
    fun getLoseTemplate(): Mat? = loseTemplate

    /**
     * REC 中のフレーム幅 (MediaCaptureService.setupVirtualDisplay で設定)。
     * VS 校正の実測倍率をフレームの解像度へ換算するのに使う (26.12.1)
     */
    var frameWidth: Int = 0
        set(value) {
            if (field == value) return
            field = value
            cachedScale = -1.0
            prepareScaledTemplates()
        }

    /**
     * VS 校正で実測した倍率を、幅 [frameW] の画像での「モンスターの拡大率」に換算する (26.12.1)。
     * null = 従来の計算 (幅 / 1080) を使う。未計測の旧データに加え、縦長スマホのように実測値が
     * 幅 / 1080 と 5% 以内で一致する端末も null を返し、従来の挙動を 1 bit も変えない
     * (5% = 実測の刻み 2.5% の倍。これより大きいずれは Fold 1.92→1.04、iPad 1.32→1.02 などの別物)
     */
    private fun measuredMonsterScale(frameW: Int): Double? {
        val s = calibrationData.vsMeasuredScale ?: return null
        val shotW = calibrationData.vsScreenshotWidth ?: return null
        if (frameW <= 0 || shotW <= 0) return null
        return nonWidthBasedScale(s.toDouble() * frameW / shotW, frameW)
    }

    /** 幅 [imageW] の画像での拡大率 [scale] が「幅 / 1080」と 5% 以内なら null (従来の計算を使う)、違えばそのまま返す */
    fun nonWidthBasedScale(scale: Double, imageW: Int): Double? {
        if (imageW <= 0) return null
        val widthBased = imageW / TEMPLATE_BASE_WIDTH
        return if (abs(scale / widthBased - 1.0) <= 0.05) null else scale
    }

    private fun prepareScaledTemplates() {
        val s = calibrationData.uiScale.toDouble()
        val measured = measuredMonsterScale(frameWidth)
        // キャッシュは uiScale と実測倍率の両方が同じときだけ使う
        val cacheKey = s * 1000.0 + (measured ?: 0.0)
        if (cacheKey == cachedScale) return

        scaledMonsterTemplates.values.forEach { list -> list.forEach { it.release() } }
        scaledMonsterTemplates.clear()

        // モンスターテンプレ scale 戦略:
        //   uiScale > 1.0 (高 DPI 端末: POCO F7 1280×2772 等):
        //     テンプレを INTER_CUBIC で upscale するとエッジが鈍り、ネイティブ
        //     高解像度描画された実画面とのシャープネス不一致で NCC が落ちる。
        //     → テンプレはネイティブのまま保持し、tryIdentify 側で ROI を
        //       1/uiScale で INTER_AREA ダウンサンプリングして比較する。
        //   uiScale ≤ 1.0 (Pixel-base / 小型機):
        //     従来通りテンプレを uiScale × micro で pre-scale して使う。
        //   26.12.1: VS 校正の実測倍率があればそれを使う (uiScale は全画面の校正で上書きされるため)
        val monsterScale = measured ?: s
        val templateBaseScale = if (monsterScale > 1.0) 1.0 else monsterScale
        // GALAXY等の特殊なレンダリング（場所による縮小）に対応するため、探索範囲を +/- 10% に拡大
        val microScales = listOf(templateBaseScale * 0.90, templateBaseScale * 0.95, templateBaseScale * 1.0, templateBaseScale * 1.05, templateBaseScale * 1.10)

        scaledMonsterTemplatesHalf.values.forEach { list -> list.forEach { it.release() } }
        scaledMonsterTemplatesHalf.clear()
        coarseLogoCache.values.forEach { it.release() }
        coarseLogoCache.clear()

        monsterMaster.forEach { data ->
            data.templateMat?.let { tpl ->
                val variants = microScales.map { ms ->
                    val scaled = Mat()
                    Imgproc.resize(tpl, scaled, Size(), ms, ms, Imgproc.INTER_CUBIC)
                    scaled
                }
                scaledMonsterTemplates[data.name] = variants
                // Top-K 粗選抜用の 1/2 縮小版 (INTER_AREA)
                scaledMonsterTemplatesHalf[data.name] = variants.map { v ->
                    val half = Mat()
                    Imgproc.resize(v, half, Size(), MONSTER_COARSE_SCALE, MONSTER_COARSE_SCALE, Imgproc.INTER_AREA)
                    half
                }
            }
        }

        vsFmTemplateScaled?.release(); vsFmTemplateScaled = vsFmTemplate?.let { Mat().apply { Imgproc.resize(it, this, Size(), s, s, Imgproc.INTER_CUBIC) } }
        vsMgTemplateScaled?.release(); vsMgTemplateScaled = vsMgTemplate?.let { Mat().apply { Imgproc.resize(it, this, Size(), s, s, Imgproc.INTER_CUBIC) } }
        
        // カスタムテンプレートは、その端末で切り出されたものなので uiScale を適用せず 1.0 で使用する
        vsCustomTemplateScaled?.release(); vsCustomTemplateScaled = vsCustomTemplate?.let { val m = Mat(); it.copyTo(m); m }
        
        winTemplateScaled?.release(); winTemplateScaled = winTemplate?.let { Mat().apply { Imgproc.resize(it, this, Size(), s, s, Imgproc.INTER_CUBIC) } }
        loseTemplateScaled?.release(); loseTemplateScaled = loseTemplate?.let { Mat().apply { Imgproc.resize(it, this, Size(), s, s, Imgproc.INTER_CUBIC) } }
        
        // カスタムテンプレートは 1.0 固定
        winCustomTemplateScaled?.release(); winCustomTemplateScaled = winCustomTemplate?.let { val m = Mat(); it.copyTo(m); m }
        loseCustomTemplateScaled?.release(); loseCustomTemplateScaled = loseCustomTemplate?.let { val m = Mat(); it.copyTo(m); m }
        
        partySelectTemplateScaled?.release(); partySelectTemplateScaled = partySelectTemplate?.let { Mat().apply { Imgproc.resize(it, this, Size(), s, s, Imgproc.INTER_CUBIC) } }
        
        // カスタムテンプレートは 1.0 固定
        partyCustomTemplateScaled?.release(); partyCustomTemplateScaled = partyCustomTemplate?.let { val m = Mat(); it.copyTo(m); m }

        cachedScale = cacheKey
    }

    fun loadTemplates(context: Context) {
        this.appContext = context
        monsterMaster.forEach { data ->
            try {
                context.assets.open("templates/${data.fileName}").use { stream ->
                    val bitmap = BitmapFactory.decodeStream(stream)
                    val mat = Mat()
                    Utils.bitmapToMat(bitmap, mat)
                    Imgproc.cvtColor(mat, mat, Imgproc.COLOR_RGBA2RGB)
                    data.templateMat = mat
                }
            } catch (_: Exception) {}
        }
        vsFmTemplate = loadColorTemplate(context, "templates/VS_FM.png")
        vsMgTemplate = loadColorTemplate(context, "templates/VS_MG.png")
        winTemplate = loadColorTemplate(context, "templates/WIN.png")
        loseTemplate = loadColorTemplate(context, "templates/LOSE.png")
        partySelectTemplate = loadColorTemplate(context, "templates/SELECT.png")

        loadCustomTemplates(context)
        prepareScaledTemplates()
    }

    /**
     * matchTemplate / minMaxLoc / normalize 等の hot path を一度実行して
     * ART JIT コンパイラ・OpenCV 内部キャッシュを warm にする。
     * cold-state からの初戦 (アプリ起動直後の 1 戦目) で解析時間が 3-4 倍に
     * ふくれる現象を防ぐための前処理。
     *
     * onCreate / 初期化フェーズで 1 回呼ぶ想定。コストは数百 ms 程度で、
     * REC ボタン押下から実バトル開始までの間に余裕で完了する。
     */
    fun warmupMatchPipeline() {
        if (scaledMonsterTemplates.isEmpty() || monsterMaster.isEmpty()) return
        val firstName = scaledMonsterTemplates.keys.first()
        val firstMonster = monsterMaster.firstOrNull { it.name == firstName } ?: return

        // ダミー ROI を生成して本番と同じ stack を 1 回通す
        // (submat → copyTo → normalize → matchTemplate × micro-scales → minMaxLoc)
        val dummyFrame = Mat(400, 400, CvType.CV_8UC3, Scalar.all(128.0))
        try {
            // tryIdentify のロジックをミニマル再現 (private なので直接呼ばずインライン化)
            val workRoi = Mat()
            dummyFrame.copyTo(workRoi)
            Core.normalize(workRoi, workRoi, 0.0, 255.0, Core.NORM_MINMAX)
            findBestMonsterMatchMicroScales(workRoi, listOf(firstMonster), returnAll = true)
            workRoi.release()
        } catch (_: Exception) {
            // warmup 失敗しても production には影響しない
        } finally {
            dummyFrame.release()
        }
        Log.i("BattleAnalyzer", "🔥 warmupMatchPipeline 完了")
    }

    fun loadCustomTemplates(context: Context) {
        val vsFile = File(context.filesDir, "vs_custom.png")
        if (vsFile.exists()) {
            vsCustomTemplate = loadExternalTemplate(vsFile.absolutePath)
        }
        val partyFile = File(context.filesDir, "party_custom.png")
        if (partyFile.exists()) {
            partyCustomTemplate = loadExternalTemplate(partyFile.absolutePath)
        }
        val winFile = File(context.filesDir, "win_custom.png")
        if (winFile.exists()) {
            winCustomTemplate = loadExternalTemplate(winFile.absolutePath)
        }
        val loseFile = File(context.filesDir, "lose_custom.png")
        if (loseFile.exists()) {
            loseCustomTemplate = loadExternalTemplate(loseFile.absolutePath)
        }
    }

    private fun loadExternalTemplate(path: String): Mat? {
        return try {
            val bitmap = BitmapFactory.decodeFile(path) ?: return null
            val mat = Mat()
            Utils.bitmapToMat(bitmap, mat)
            val rgbMat = Mat()
            Imgproc.cvtColor(mat, rgbMat, Imgproc.COLOR_RGBA2RGB)
            mat.release()
            rgbMat
        } catch (_: Exception) { null }
    }

    private fun loadColorTemplate(context: Context, path: String): Mat? {
        return try {
            context.assets.open(path).use { stream ->
                val bitmap = BitmapFactory.decodeStream(stream)
                val mat = Mat()
                Utils.bitmapToMat(bitmap, mat)
                val rgbMat = Mat()
                Imgproc.cvtColor(mat, rgbMat, Imgproc.COLOR_RGBA2RGB)
                mat.release()
                rgbMat
            }
        } catch (_: Exception) { null }
    }

    /**
     * [fineAroundWidthRef] = true なら、既定の飛び飛びの倍率に加えて「画面幅 / 1080」の 0.90〜1.10 倍を
     * 0.025 刻みで試す (1080 基準のベース VS テンプレ用、iOS の autoCalMicroScales と同じ考え方)。
     * 大会用 VS ロゴは正解倍率から 5% ずれるだけでスコアが急落するため、720 幅 (正解 0.65) や
     * 960 幅 (正解 0.87) では既定の 0.5 / 0.7 / 0.9 の間に落ちて取り逃がし、別の場所に誤って
     * 当たっていた (2026-11-13 GP 中の Oukitel C61 Pro / Pixel 9 Pro 報告、Mac で再現確認)。
     * 既定の倍率も残すので、画面幅と表示倍率が比例しない端末 (Fold・画面分割) の結果は変わらない
     */
    private fun findTemplateWithScale(
        scene: Mat,
        template: Mat?,
        useGray: Boolean,
        topLimit: Float,
        bottomLimit: Float,
        fineAroundWidthRef: Boolean = false
    ): ScanResult? {
        if (template == null) return null

        val workScene = Mat()
        if (useGray) Imgproc.cvtColor(scene, workScene, Imgproc.COLOR_RGBA2GRAY)
        else scene.copyTo(workScene)

        val startY = (workScene.rows() * topLimit).toInt().coerceAtMost(workScene.rows() - 1)
        val endY = (workScene.rows() * bottomLimit).toInt().coerceIn(startY + 1, workScene.rows())
        val roiScene = workScene.submat(startY, endY, 0, workScene.cols())

        var bestScore = -1.0
        var bestPos = Point()
        var bestScale = 1.0

        val coarseScales = listOf(0.5, 0.7, 0.9, 1.0, 1.1, 1.3, 1.5, 1.7, 1.9, 2.1, 2.3, 2.5)
        val scales = if (fineAroundWidthRef) {
            val ref = workScene.cols() / TEMPLATE_BASE_WIDTH
            coarseScales + (0..8).map { ref * (0.90 + 0.025 * it) }
        } else coarseScales
        fun tryScale(s: Double) {
            val workTpl = Mat()
            Imgproc.resize(template, workTpl, Size(), s, s, Imgproc.INTER_CUBIC)
            if (useGray) Imgproc.cvtColor(workTpl, workTpl, Imgproc.COLOR_RGB2GRAY)

            if (workTpl.cols() < roiScene.cols() && workTpl.rows() < roiScene.rows()) {
                val result = Mat()
                Imgproc.matchTemplate(roiScene, workTpl, result, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(result)
                if (mm.maxVal > bestScore) {
                    bestScore = mm.maxVal
                    bestPos = mm.maxLoc
                    bestScale = s
                }
                result.release()
            }
            workTpl.release()
        }
        scales.forEach { tryScale(it) }
        // 26.12.1: 最良の倍率の周辺 (×0.90〜1.10、0.025 刻み) も試す。画面幅と表示倍率が比例しない端末
        // (Fold 全画面: 幅基準 1.92 / 正解 1.05) では正解が飛び飛びの既定倍率 (1.0 と 1.1) の間に落ち、
        // 通常 VS が 0.748 止まりで大会用 VS (0.791) に負けてグランプリと誤判定していた (Mac で再現、
        // 周辺も試すと通常 0.859 で正しく判定。スマホ・分割・タブレット・iPad の 5 枚も判定は変わらない)
        if (fineAroundWidthRef && bestScore > -1.0) {
            val center = bestScale
            (0..8).filter { it != 4 }.forEach { tryScale(center * (0.90 + 0.025 * it)) }
        }

        val res = if (bestScore > 0.4) {
            val tw = (template.cols() * bestScale).toInt()
            val th = (template.rows() * bestScale).toInt()
            val config = BoxConfig((bestPos.x + tw / 2).toFloat() / scene.cols(), (bestPos.y + startY + th / 2).toFloat() / scene.rows(), tw, th)
            ScanResult(config, bestScore, bestScale)
        } else null

        roiScene.release()
        workScene.release()
        return res
    }

    fun findTemplateGlobal(sceneBitmap: Bitmap, template: Mat?, useGray: Boolean = false, topLimit: Float = 0.0f, bottomLimit: Float = 1.0f): Pair<BoxConfig, Double>? {
        val scene = Mat()
        Utils.bitmapToMat(sceneBitmap, scene)
        Imgproc.cvtColor(scene, scene, Imgproc.COLOR_RGBA2RGB)
        val res = findTemplateWithScale(scene, template, useGray, topLimit, bottomLimit)
        scene.release()
        return res?.let { it.config to it.score }
    }

    /** 直近の VS 自動校正で大会用 VS (MG) が採用されたか。CalibrationActivity が読む。 */
    var lastVsCalibrationWasTournament: Boolean = false
        private set

    fun autoCalibrateBattleScene(sceneBitmap: Bitmap): CalibrationData? {
        val fullMat = Mat()
        Utils.bitmapToMat(sceneBitmap, fullMat)
        Imgproc.cvtColor(fullMat, fullMat, Imgproc.COLOR_RGBA2RGB)

        // 各種テンプレートで個別に検索
        // 26.12.1: カラーで照合する (旧: グレー)。グレーでは大会用 VS が通常の VS 画面にも 0.79〜0.86 で一致し、
        // 通常/大会の差が 0.014〜0.10 しかなく Fold 全画面でグランプリと誤判定していた。カラーなら差 0.21〜0.26
        // (スマホ・Fold・Galaxy Fold7・iPad・Android タブ 10 枚)、GP の VS 画面では大会用が 0.14 上回る
        val customRes = findTemplateWithScale(fullMat, vsCustomTemplate, false, 0.3f, 0.8f)
        val fmRes = findTemplateWithScale(fullMat, vsFmTemplate, false, 0.3f, 0.8f, fineAroundWidthRef = true)
        val mgRes = findTemplateWithScale(fullMat, vsMgTemplate, false, 0.3f, 0.8f, fineAroundWidthRef = true)

        // 最もスコアの高い結果を位置基準として採用
        val bestRes = listOfNotNull(customRes, fmRes, mgRes).maxByOrNull { it.score }

        if (bestRes == null || bestRes.score < 0.4) {
            fullMat.release()
            return null
        }

        // 大会用 (MG) が通常 (FM) より高スコアなら「大会用 VS をインポートした」と判定
        // (グランプリモード判定。CalibrationActivity が読んで GrandPrixMode を設定する)。
        lastVsCalibrationWasTournament = (mgRes?.score ?: -1.0) > (fmRes?.score ?: -1.0)
        
        // 標準アセット幅を取得（1080p基準）
        val standardVsWidth = (vsFmTemplate ?: vsMgTemplate)?.cols()?.toDouble() ?: return null

        // 標準アセット（モンスター等）のためのスケールを決定
        val assetRes = listOfNotNull(fmRes, mgRes).maxByOrNull { it.score }
        val vsScaleForAssets = if (assetRes != null) {
            assetRes.scale
        } else if (customRes != null) {
            // カスタムしか見つからない場合、カスタムテンプレートの画像サイズから本来の uiScale を逆算する
            customRes.config.width.toDouble() / standardVsWidth
        } else {
            bestRes.scale
        }
        
        val vsBox = bestRes.config
        val newData = CalibrationData()
        newData.vsBox = vsBox
        newData.uiScale = vsScaleForAssets.toFloat()

        val vsCx = vsBox.centerX * fullMat.cols()
        val vsCy = vsBox.centerY * fullMat.rows()

        fun getMonsterConfig(refX: Float, refY: Float): BoxConfig {
            // 座標計算には「標準(1080p)から実機への倍率」である vsScaleForAssets を使用
            val dx = (refX - 540f) * vsScaleForAssets
            val dy = (refY - 1260f) * vsScaleForAssets
            val estCx = (vsCx + dx).toFloat()
            val estCy = (vsCy + dy).toFloat()
            return findBestMonsterStrict(fullMat, estCx / fullMat.cols(), estCy / fullMat.rows(), vsScaleForAssets)
                ?: BoxConfig(estCx / fullMat.cols(), estCy / fullMat.rows(), (80 * vsScaleForAssets).toInt(), (130 * vsScaleForAssets).toInt())
        }

        newData.myPartyBoxes = listOf(getMonsterConfig(196f, 1635f), getMonsterConfig(391f, 1635f), getMonsterConfig(585f, 1635f), getMonsterConfig(780f, 1635f))
        newData.enemyPartyBoxes = listOf(getMonsterConfig(201f, 915f), getMonsterConfig(396f, 915f), getMonsterConfig(590f, 915f), getMonsterConfig(785f, 915f))

        fullMat.release()
        return newData
    }

    private fun findBestMonsterStrict(scene: Mat, estCX: Float, estCY: Float, baseScale: Double): BoxConfig? {
        val searchW = (scene.cols() * 0.15).toInt()
        val searchH = (scene.rows() * 0.15).toInt()

        // 探索範囲が画像サイズを超えないように制限
        if (searchW <= 0 || searchH <= 0 || searchW > scene.cols() || searchH > scene.rows()) return null

        val startX = ((scene.cols() * estCX) - (searchW / 2)).toInt().coerceIn(0, (scene.cols() - searchW).coerceAtLeast(0))
        val startY = ((scene.rows() * estCY) - (searchH / 2)).toInt().coerceIn(0, (scene.rows() - searchH).coerceAtLeast(0))

        val rawRoi = scene.submat(startY, startY + searchH, startX, startX + searchW)

        // Case D (tryIdentify と同じ戦略): 高 DPI 端末は ROI を 1/baseScale で
        // INTER_AREA ダウンサンプリングして、テンプレはネイティブ解像度で比較。
        // これにより auto-cal でもネイティブシャープな実画面とテンプレのエッジ
        // 特性が揃い、127 テンプレ走査中の false positive (磁石テンプレ→ラベル
        // 上ロックオン) を抑制する。
        val useDownscale = baseScale > 1.0
        val matchRoi: Mat
        val templateLocalScales: List<Double>
        if (useDownscale) {
            val inv = 1.0 / baseScale
            matchRoi = Mat()
            Imgproc.resize(rawRoi, matchRoi, Size(), inv, inv, Imgproc.INTER_AREA)
            templateLocalScales = listOf(0.9, 1.0, 1.1)  // ネイティブ基準
        } else {
            matchRoi = rawRoi  // submat なのでメモリ共有、release は rawRoi のみで OK
            templateLocalScales = listOf(baseScale * 0.9, baseScale * 1.0, baseScale * 1.1)
        }

        var bestScore = -1.0
        var bestPos = Point()
        // 初期値: useDownscale=true ならネイティブ 80×130、false なら baseScale 適用
        var bestSize = if (useDownscale) Size(80.0, 130.0) else Size(80.0 * baseScale, 130.0 * baseScale)

        val monsters = monsterMaster // 校正時は全モンスターを対象
        for (m in monsters) {
            val tpl = m.templateMat ?: continue
            for (ls in templateLocalScales) {
                val scaledTpl = Mat()
                Imgproc.resize(tpl, scaledTpl, Size(), ls, ls, Imgproc.INTER_CUBIC)
                if (scaledTpl.cols() < matchRoi.cols() && scaledTpl.rows() < matchRoi.rows()) {
                    val result = Mat()
                    Imgproc.matchTemplate(matchRoi, scaledTpl, result, Imgproc.TM_CCOEFF_NORMED)
                    val mm = Core.minMaxLoc(result)
                    if (mm.maxVal > bestScore) {
                        bestScore = mm.maxVal
                        bestPos = mm.maxLoc
                        bestSize = Size(scaledTpl.cols().toDouble(), scaledTpl.rows().toDouble())
                    }
                    result.release()
                }
                scaledTpl.release()
            }
        }

        // 座標とサイズを scene 座標系に戻す
        // useDownscale=true の場合、bestPos / bestSize はダウンサンプル空間の値なので
        // baseScale を掛けて元解像度に戻す。useDownscale=false は変換不要 (×1.0)。
        val scaleBack = if (useDownscale) baseScale else 1.0
        // 位置確定の閾値は意図的に 0.55 と低め:
        //   高 DPI 端末 (POCO F7 等) ではテンプレと実描画のシャープネス不一致で
        //   NCC が depressed する傾向があり、真モンスターの一致でも 0.55-0.68
        //   程度に頭打ちすることが実測で確認されている。識別閾値 0.7 と揃えると
        //   ほとんどのスロットが推定位置にフォールバックし、refinement の恩恵が
        //   失われるため敢えて 0.55 のまま維持。false positive (磁石テンプレが
        //   近傍テキストにロックオン) リスクは残るが、15% × 15% の探索窓で
        //   位置は推定位置近傍に限定されるため、runtime 側で pad 探索によって
        //   許容範囲内で吸収されることを期待する。
        val config = if (bestScore > 0.55) {
            val centerX = (startX + bestPos.x * scaleBack + bestSize.width * scaleBack / 2.0).toFloat() / scene.cols()
            val centerY = (startY + bestPos.y * scaleBack + bestSize.height * scaleBack / 2.0).toFloat() / scene.rows()
            val w = (bestSize.width * scaleBack).toInt()
            val h = (bestSize.height * scaleBack).toInt()
            BoxConfig(centerX, centerY, w, h)
        } else null

        if (useDownscale) matchRoi.release()
        rawRoi.release()
        return config
    }

    /**
     * 「詳細校正」用: 指定された 1 体のテンプレだけで matchTemplate を実行し、探索窓内の
     * 最良位置を返す。findBestMonsterStrict の 127 体走査と違い、磁石テンプレが false
     * positive を引き起こす余地がない (競合相手がいないため、指定モンスター本人の peak が
     * 必ず勝つ)。閾値判定もしない (1-vs-1 なので最良位置が必ず正解と仮定)。
     */
    private fun findSpecificMonster(
        scene: Mat,
        estCX: Float,
        estCY: Float,
        baseScale: Double,
        monsterId: String
    ): BoxConfig? {
        val monster = monsterMaster.firstOrNull { it.name == monsterId } ?: return null
        val tpl = monster.templateMat ?: return null

        val searchW = (scene.cols() * 0.15).toInt()
        val searchH = (scene.rows() * 0.15).toInt()
        if (searchW <= 0 || searchH <= 0 || searchW > scene.cols() || searchH > scene.rows()) return null

        val startX = ((scene.cols() * estCX) - (searchW / 2)).toInt().coerceIn(0, (scene.cols() - searchW).coerceAtLeast(0))
        val startY = ((scene.rows() * estCY) - (searchH / 2)).toInt().coerceIn(0, (scene.rows() - searchH).coerceAtLeast(0))

        val rawRoi = scene.submat(startY, startY + searchH, startX, startX + searchW)

        // findBestMonsterStrict と同じ Case D 戦略
        val useDownscale = baseScale > 1.0
        val matchRoi: Mat
        val templateLocalScales: List<Double>
        if (useDownscale) {
            val inv = 1.0 / baseScale
            matchRoi = Mat()
            Imgproc.resize(rawRoi, matchRoi, Size(), inv, inv, Imgproc.INTER_AREA)
            templateLocalScales = listOf(0.9, 1.0, 1.1)
        } else {
            matchRoi = rawRoi
            templateLocalScales = listOf(baseScale * 0.9, baseScale * 1.0, baseScale * 1.1)
        }

        var bestScore = -1.0
        var bestPos = Point()
        var bestSize = if (useDownscale) Size(80.0, 130.0) else Size(80.0 * baseScale, 130.0 * baseScale)

        for (ls in templateLocalScales) {
            val scaledTpl = Mat()
            Imgproc.resize(tpl, scaledTpl, Size(), ls, ls, Imgproc.INTER_CUBIC)
            if (scaledTpl.cols() < matchRoi.cols() && scaledTpl.rows() < matchRoi.rows()) {
                val result = Mat()
                Imgproc.matchTemplate(matchRoi, scaledTpl, result, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(result)
                if (mm.maxVal > bestScore) {
                    bestScore = mm.maxVal
                    bestPos = mm.maxLoc
                    bestSize = Size(scaledTpl.cols().toDouble(), scaledTpl.rows().toDouble())
                }
                result.release()
            }
            scaledTpl.release()
        }

        val config = if (bestScore >= 0.0) {
            val scaleBack = if (useDownscale) baseScale else 1.0
            val centerX = (startX + bestPos.x * scaleBack + bestSize.width * scaleBack / 2.0).toFloat() / scene.cols()
            val centerY = (startY + bestPos.y * scaleBack + bestSize.height * scaleBack / 2.0).toFloat() / scene.rows()
            val w = (bestSize.width * scaleBack).toInt()
            val h = (bestSize.height * scaleBack).toInt()
            BoxConfig(centerX, centerY, w, h)
        } else null

        if (useDownscale) matchRoi.release()
        rawRoi.release()
        return config
    }

    /**
     * 「詳細校正」: ユーザーが事前に 8 スロット分のモンスターを指定した上で実行する。
     * 各スロットで findSpecificMonster を使うため、127 体走査の磁石テンプレ false
     * positive 問題を原理的に回避できる。POCO F7 等の高 DPI 端末で auto-cal の
     * 緑枠がラベル等に乗ってしまう症状の救済策。
     *
     * @param specifiedMonsters サイズ 8 のリスト。
     *                          index 0..3 = 味方 [0..3]、index 4..7 = 敵 [0..3]
     */
    fun autoCalibrateBattleSceneWithSpec(
        sceneBitmap: Bitmap,
        specifiedMonsters: List<String>
    ): CalibrationData? {
        require(specifiedMonsters.size == 8) { "specifiedMonsters must have exactly 8 entries" }

        val fullMat = Mat()
        Utils.bitmapToMat(sceneBitmap, fullMat)
        Imgproc.cvtColor(fullMat, fullMat, Imgproc.COLOR_RGBA2RGB)

        // VS マッチング (autoCalibrateBattleScene と同じ)
        // 26.12.1: カラーで照合する (旧: グレー)。グレーでは大会用 VS が通常の VS 画面にも 0.79〜0.86 で一致し、
        // 通常/大会の差が 0.014〜0.10 しかなく Fold 全画面でグランプリと誤判定していた。カラーなら差 0.21〜0.26
        // (スマホ・Fold・Galaxy Fold7・iPad・Android タブ 10 枚)、GP の VS 画面では大会用が 0.14 上回る
        val customRes = findTemplateWithScale(fullMat, vsCustomTemplate, false, 0.3f, 0.8f)
        val fmRes = findTemplateWithScale(fullMat, vsFmTemplate, false, 0.3f, 0.8f, fineAroundWidthRef = true)
        val mgRes = findTemplateWithScale(fullMat, vsMgTemplate, false, 0.3f, 0.8f, fineAroundWidthRef = true)
        // 大会用 (MG) が通常 (FM) を上回れば大会 VS と判定 (通常経路と同じ、GP モード連動用)
        lastVsCalibrationWasTournament = (mgRes?.score ?: -1.0) > (fmRes?.score ?: -1.0)
        val bestRes = listOfNotNull(customRes, fmRes, mgRes).maxByOrNull { it.score }

        if (bestRes == null || bestRes.score < 0.4) {
            fullMat.release()
            return null
        }

        val standardVsWidth = (vsFmTemplate ?: vsMgTemplate)?.cols()?.toDouble() ?: return null
        val assetRes = listOfNotNull(fmRes, mgRes).maxByOrNull { it.score }
        val vsScaleForAssets = if (assetRes != null) {
            assetRes.scale
        } else if (customRes != null) {
            customRes.config.width.toDouble() / standardVsWidth
        } else {
            bestRes.scale
        }

        val vsBox = bestRes.config
        val newData = CalibrationData()
        newData.vsBox = vsBox
        newData.uiScale = vsScaleForAssets.toFloat()

        val vsCx = vsBox.centerX * fullMat.cols()
        val vsCy = vsBox.centerY * fullMat.rows()

        fun getMonsterConfigWithSpec(refX: Float, refY: Float, monsterId: String): BoxConfig {
            val dx = (refX - 540f) * vsScaleForAssets
            val dy = (refY - 1260f) * vsScaleForAssets
            val estCx = (vsCx + dx).toFloat()
            val estCy = (vsCy + dy).toFloat()
            return findSpecificMonster(fullMat, estCx / fullMat.cols(), estCy / fullMat.rows(), vsScaleForAssets, monsterId)
                ?: BoxConfig(estCx / fullMat.cols(), estCy / fullMat.rows(), (80 * vsScaleForAssets).toInt(), (130 * vsScaleForAssets).toInt())
        }

        newData.myPartyBoxes = listOf(
            getMonsterConfigWithSpec(196f, 1635f, specifiedMonsters[0]),
            getMonsterConfigWithSpec(391f, 1635f, specifiedMonsters[1]),
            getMonsterConfigWithSpec(585f, 1635f, specifiedMonsters[2]),
            getMonsterConfigWithSpec(780f, 1635f, specifiedMonsters[3])
        )
        newData.enemyPartyBoxes = listOf(
            getMonsterConfigWithSpec(201f, 915f, specifiedMonsters[4]),
            getMonsterConfigWithSpec(396f, 915f, specifiedMonsters[5]),
            getMonsterConfigWithSpec(590f, 915f, specifiedMonsters[6]),
            getMonsterConfigWithSpec(785f, 915f, specifiedMonsters[7])
        )

        fullMat.release()
        return newData
    }

    /** パーティ選択の自動校正結果。[rowPitchPx] は全体探索 (段階 2) で決めたときの行間隔 (校正スクショ px)。null = 従来の窓で決めた */
    data class PartyCalibration(val boxes: List<BoxConfig>, val uiScale: Float, val rowPitchPx: Int?, val focusIndex: Int)

    /**
     * パーティ選択の自動校正 (26.12.1 で 2 段構え)。
     *  段階 1: 従来の「既定位置の近傍 3 窓」。スマホではこれで決まり、結果は従来と同じ。
     *  段階 2: 段階 1 が成立しないとき (フォルダブル・タブレット・分割画面) に、選択中の枠の右上角を
     *          画像全体から探し、行間隔 400 × 拡大率 で残り 2 枠を決める。
     * 照合はカラー。グレースケールでは選択していない角も 0.76〜0.79 になり、選択中 (0.98) と区別できず
     * P1 と P2 が同じ枠に乗る誤校正が起きていた (Fold 分割・タブレット・iPad のスクショで再現)。
     * カラーなら選択中 0.98 / 選択していない角・磁石 ≤ 0.63 (7 枚で実測)。
     */
    fun autoCalibrateParty(sceneBitmap: Bitmap): PartyCalibration? {
        val standardTpl = partySelectTemplate ?: return null

        val rgba = Mat()
        Utils.bitmapToMat(sceneBitmap, rgba)
        val scene = Mat()
        Imgproc.cvtColor(rgba, scene, Imgproc.COLOR_RGBA2RGB)
        rgba.release()

        try {
            val windowResult = calibratePartyInDefaultWindows(scene, standardTpl)
            if (windowResult != null) return windowResult
            return calibratePartyByFocusedCorner(scene, standardTpl)
        } finally {
            scene.release()
        }
    }

    /** [scene] の矩形内 (テンプレ中心が入る範囲) で [tpl] を倍率 [s] で照合し、(スコア, 中心 x, 中心 y) を返す */
    private fun matchInRect(scene: Mat, tpl: Mat, s: Double, cx: Double, cy: Double, halfW: Double, upH: Double, downH: Double): Triple<Double, Double, Double>? {
        val scaled = Mat()
        Imgproc.resize(tpl, scaled, Size(), s, s, Imgproc.INTER_CUBIC)
        val tw = scaled.cols(); val th = scaled.rows()
        val x0 = (cx - halfW - tw / 2.0).toInt().coerceAtLeast(0)
        val y0 = (cy - upH - th / 2.0).toInt().coerceAtLeast(0)
        val x1 = (cx + halfW + tw / 2.0).toInt().coerceAtMost(scene.cols())
        val y1 = (cy + downH + th / 2.0).toInt().coerceAtMost(scene.rows())
        if (tw < 4 || x1 - x0 <= tw || y1 - y0 <= th) { scaled.release(); return null }
        val roi = scene.submat(y0, y1, x0, x1)
        val result = Mat()
        Imgproc.matchTemplate(roi, scaled, result, Imgproc.TM_CCOEFF_NORMED)
        val mm = Core.minMaxLoc(result)
        result.release(); roi.release(); scaled.release()
        return Triple(mm.maxVal, x0 + mm.maxLoc.x + tw / 2.0, y0 + mm.maxLoc.y + th / 2.0)
    }

    /**
     * 段階 1: 既定位置の近傍 3 窓 (iOS runPartySelectAutoCal と同方式)。
     * 旧実装は全画面 NMS top-3 で、非フォーカス行のスコア低下時に左半分の磁石 (ネームプレート左隣) へ
     * 枠が乗っ取られる誤校正があった (iPhone15 報告 2026-06-28)。各パーティのデフォルト中心
     * (Pixel10Pro 1080x2364 基準、cx=850/1080, cy=1030/1430/1830/2364) の周囲だけを探す。
     * X ±0.12 → 0.67〜0.91 (左半分の磁石を窓外に追い出す)。Y は上下非対称 (上 0.125 / 下 0.044)。
     * ゲーム UI は幅基準でスケールし上寄せ配置のため、縦長端末では枠が上へシフトする
     * (21:9 Xperia 1080x2520 実測 2026-08-01: P1 0.364 / P2 0.519 / P3 0.671)。
     *
     * 26.12.1: 次の 3 条件がそろったときだけ採用する (そろわなければ段階 2 へ)。
     *  - 最高スコア ≥ PARTY_THRESHOLD (0.7、REC 中に「選択中」と見なす値): 選択中の枠が写っている
     *    (旧ゲート 0.4 では選択枠の無いスクショや別の画面でも 0.6 前後の磁石で「成功」していた)
     *  - 3 窓とも ≥ 0.4: 選択していない枠の角 (0.55〜0.6) も窓の中に見つかった
     *  - 隣の行と半行以上離れている: 窓が重なる端末で 2 つの窓が同じ角を拾っていない
     */
    private fun calibratePartyInDefaultWindows(scene: Mat, tpl: Mat): PartyCalibration? {
        val sceneW = scene.cols().toDouble()
        val sceneH = scene.rows().toDouble()
        val roiCxRatio = 850.0 / 1080.0
        val roiCyRatios = doubleArrayOf(1030.0 / 2364.0, 1430.0 / 2364.0, 1830.0 / 2364.0)
        val halfWRatio = 0.12
        val upHalfHRatio = 0.125
        val downHalfHRatio = 0.044

        var best: Pair<List<Triple<Double, Double, Double>>, Double>? = null
        for (s in listOf(0.7, 1.0, 1.3, 1.6, 1.9, 2.2, 2.5)) {
            val rows = roiCyRatios.map { cyR ->
                matchInRect(scene, tpl, s, roiCxRatio * sceneW, cyR * sceneH, halfWRatio * sceneW, upHalfHRatio * sceneH, downHalfHRatio * sceneH)
            }
            if (rows.any { it == null }) continue
            val found = rows.filterNotNull()
            if (best == null || found.sumOf { it.first } > best.first.sumOf { it.first }) best = found to s
        }
        val (rows, s) = best ?: return null
        val pitch = PARTY_ROW_PITCH_REF * s
        val distinct = (0 until 2).all { abs(rows[it + 1].third - rows[it].third) >= pitch / 2 }
        if (rows.maxOf { it.first } < PARTY_THRESHOLD || rows.minOf { it.first } < 0.4 || !distinct) return null

        val tw = (tpl.cols() * s).toInt(); val th = (tpl.rows() * s).toInt()
        val sorted = rows.sortedBy { it.third }
        val boxes = sorted.map { BoxConfig((it.second / sceneW).toFloat(), (it.third / sceneH).toFloat(), tw, th) }
        val focusIndex = sorted.indices.maxByOrNull { sorted[it].first } ?: 0
        return PartyCalibration(boxes, s.toFloat(), null, focusIndex)
    }

    /**
     * 段階 2: 選択中の枠の右上角を画像全体から探し、行間隔から 3 枠を決める (26.12.1)。
     * 行間隔はどの機種でもゲーム内 400 px (スマホ・iPad・Android タブで実測 389〜400)。
     *  1. 1/2 縮小画像で倍率 0.4〜2.4 (0.1 刻み) を粗く探し、原寸で ±0.1 (0.02 刻み) を詰める
     *  2. 選択中の角が PARTY_THRESHOLD 未満なら失敗 (選択枠の無いスクショ・別の画面は 0.60〜0.61 止まり)
     *  3. 上の行に角 (≥ 0.4) が何段あるかで、選択中の枠の番号を決める (上が無ければ P1)
     *  4. 他の行は予測位置の近傍で角を探し、見つからなければ (画面外・下部バーの下) 予測位置を使う
     */
    private fun calibratePartyByFocusedCorner(scene: Mat, tpl: Mat): PartyCalibration? {
        val half = Mat()
        Imgproc.resize(scene, half, Size(), 0.5, 0.5, Imgproc.INTER_AREA)
        var coarseScore = -1.0; var coarseScale = 1.0; var coarseX = 0.0; var coarseY = 0.0
        var s = 0.4
        while (s <= 2.4 + 1e-9) {
            val t = Mat()
            Imgproc.resize(tpl, t, Size(), s * 0.5, s * 0.5, Imgproc.INTER_AREA)
            if (t.cols() >= 8 && t.cols() < half.cols() && t.rows() < half.rows()) {
                val result = Mat()
                Imgproc.matchTemplate(half, t, result, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(result)
                if (mm.maxVal > coarseScore) {
                    coarseScore = mm.maxVal; coarseScale = s
                    coarseX = (mm.maxLoc.x + t.cols() / 2.0) * 2; coarseY = (mm.maxLoc.y + t.rows() / 2.0) * 2
                }
                result.release()
            }
            t.release()
            s += 0.1
        }
        half.release()
        if (coarseScore < 0) return null

        var focus: Triple<Double, Double, Double>? = null
        var scale = coarseScale
        var fs = coarseScale - 0.1
        while (fs <= coarseScale + 0.1 + 1e-9) {
            val r = matchInRect(scene, tpl, fs, coarseX, coarseY, 50 * fs, 50 * fs, 50 * fs)
            if (r != null && (focus == null || r.first > focus.first)) { focus = r; scale = fs }
            fs += 0.02
        }
        val f = focus ?: return null
        dataManager?.appendFlightLog(String.format(Locale.US, "パーティ校正 (全体探索) 選択中の角 %.3f 倍率 %.2f 位置 (%.3f, %.3f)",
            f.first, scale, f.second / scene.cols(), f.third / scene.rows()))
        if (f.first < PARTY_THRESHOLD) return null

        val pitch = PARTY_ROW_PITCH_REF * scale
        val halfW = 8 * scale
        val halfH = 0.15 * pitch
        fun cornerAt(rowOffset: Int): Triple<Double, Double, Double>? =
            matchInRect(scene, tpl, scale, f.second, f.third + rowOffset * pitch, halfW, halfH, halfH)?.takeIf { it.first >= 0.4 }

        // 上に角が何段あるか = 選択中の枠の番号 (0 = P1)
        var focusIndex = 0
        while (focusIndex < 2 && cornerAt(-(focusIndex + 1)) != null) focusIndex++

        val tw = (tpl.cols() * scale).toInt(); val th = (tpl.rows() * scale).toInt()
        val boxes = (0 until 3).map { i ->
            val d = i - focusIndex
            val (x, y) = when {
                d == 0 -> f.second to f.third
                else -> cornerAt(d)?.let { it.second to it.third } ?: (f.second to f.third + d * pitch)
            }
            BoxConfig((x / scene.cols()).toFloat(), (y / scene.rows()).toFloat(), tw, th)
        }
        return PartyCalibration(boxes, scale.toFloat(), pitch.toInt(), focusIndex)
    }

    /**
     * パーティ選択の REC 中の探索窓: (中心を上へずらす px, 上下マージン px, 左右マージン px)。
     * 段階 2 で校正した端末 (行間隔あり) は、スクロールで角が上へ動く範囲を覆う帯にする (26.12.1)。
     * 最大スクロールは行間隔の 0.859 倍 (iPhone SE3 225/262・Android タブ 334/389 で一致) なので
     * 上 0.90 / 下 0.05 × 行間隔。合計 0.95 < 1 で隣の行の帯とは重ならない。
     * 行間隔なし (スマホ・旧データ) は従来の「上 200 / 下 100 × uiScale」のまま。
     */
    fun partySearchWindow(): Triple<Float, Int, Int> {
        val hMargin = (ROI_PAD_PARTY_H * calibrationData.uiScale).toInt()
        val pitch = calibrationData.partyRowPitchPx
        if (pitch != null && pitch > 0) {
            val up = pitch * PARTY_BAND_UP
            val down = pitch * PARTY_BAND_DOWN
            return Triple(((up - down) / 2).toFloat(), ((up + down) / 2).toInt(), hMargin)
        }
        val shift = (ROI_PAD_PARTY_SCROLL_V / 2f) * calibrationData.uiScale
        val vMargin = ((ROI_PAD_PARTY_V + ROI_PAD_PARTY_SCROLL_V / 2) * calibrationData.uiScale).toInt()
        return Triple(shift, vMargin, hMargin)
    }

    fun autoCalibrateResult(sceneBitmap: Bitmap, isWin: Boolean): Pair<BoxConfig, Float>? {
        val standardTpl = (if (isWin) winTemplate else loseTemplate) ?: return null
        val customTpl = if (isWin) winCustomTemplate else loseCustomTemplate
        
        val fullMat = Mat()
        Utils.bitmapToMat(sceneBitmap, fullMat)
        Imgproc.cvtColor(fullMat, fullMat, Imgproc.COLOR_RGBA2RGB)
        
        val standardWidth = standardTpl.cols().toDouble()
        
        // カスタムと標準の両方で検索（上半分 0.0〜0.5 を重点的に）
        val customRes = findTemplateWithScale(fullMat, customTpl, false, 0.0f, 0.5f)
        val assetRes = findTemplateWithScale(fullMat, standardTpl, false, 0.0f, 0.5f)
        
        val bestRes = listOfNotNull(customRes, assetRes).maxByOrNull { it.score }
        
        if (bestRes == null || bestRes.score < 0.4) {
            fullMat.release()
            return null
        }
        
        // スケールの決定
        val finalUiScale = if (assetRes != null) {
            assetRes.scale
        } else if (customRes != null) {
            customRes.config.width.toDouble() / standardWidth
        } else {
            bestRes.scale
        }
        
        fullMat.release()
        return bestRes.config to finalUiScale.toFloat()
    }

    fun isVsDetected(bitmap: Bitmap): Boolean {
        // VS検知には画面高さの10%程度の大きな垂直マージンを持たせる (GALAXY等のナビバー対策)
        val vMargin = (bitmap.height * 0.1).toInt()
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()
        
        var detected = false
        if (vsCustomTemplateScaled != null) {
            if (performColorMatchCached(bitmap, calibrationData.vsBox, vsCustomTemplateScaled, vMargin, hMargin) > vsThreshold) detected = true
        }
        if (!detected && performColorMatchCached(bitmap, calibrationData.vsBox, vsFmTemplateScaled, vMargin, hMargin) > vsThreshold) detected = true
        if (!detected && performColorMatchCached(bitmap, calibrationData.vsBox, vsMgTemplateScaled, vMargin, hMargin) > vsThreshold) detected = true
        
        if (detected) {
            saveRoi(bitmap, calibrationData.vsBox, "vs", vMargin, hMargin)
        }
        return detected
    }

    /** VS 検知で勝ったテンプレ種別 (グランプリ二段ゲート用)。未検知は null */
    enum class VsTemplateKind { CUSTOM, FM, MG }

    fun detectVsTemplate(bitmap: Bitmap): VsTemplateKind? {
        val vMargin = (bitmap.height * 0.1).toInt()
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()
        var bestKind: VsTemplateKind? = null
        var bestScore = 0.0
        vsCustomTemplateScaled?.let {
            val s = performColorMatchCached(bitmap, calibrationData.vsBox, it, vMargin, hMargin)
            if (s > bestScore) { bestScore = s; bestKind = VsTemplateKind.CUSTOM }
        }
        run {
            val s = performColorMatchCached(bitmap, calibrationData.vsBox, vsFmTemplateScaled, vMargin, hMargin)
            if (s > bestScore) { bestScore = s; bestKind = VsTemplateKind.FM }
        }
        run {
            val s = performColorMatchCached(bitmap, calibrationData.vsBox, vsMgTemplateScaled, vMargin, hMargin)
            if (s > bestScore) { bestScore = s; bestKind = VsTemplateKind.MG }
        }
        if (bestScore > vsThreshold && bestKind != null) {
            saveRoi(bitmap, calibrationData.vsBox, "vs", vMargin, hMargin)
            return bestKind
        }
        return null
    }

    fun checkBattleResult(bitmap: Bitmap): String? {
        val vMargin = (bitmap.height * 0.05).toInt() // 勝敗ロゴは5%程度のマージン
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()

        // WIN判定
        var detected: String? = null
        if (winCustomTemplateScaled != null) {
            if (performColorMatchCached(bitmap, calibrationData.winBox, winCustomTemplateScaled, vMargin, hMargin) > winThreshold) detected = "WIN"
        }
        if (detected == null && performColorMatchCached(bitmap, calibrationData.winBox, winTemplateScaled, vMargin, hMargin) > winThreshold) detected = "WIN"

        if (detected == "WIN") {
            saveRoi(bitmap, calibrationData.winBox, "result", vMargin, hMargin)
            return "WIN"
        }

        // LOSE判定
        if (loseCustomTemplateScaled != null) {
            if (performColorMatchCached(bitmap, calibrationData.loseBox, loseCustomTemplateScaled, vMargin, hMargin) > loseThreshold) detected = "LOSE"
        }
        if (detected == null && performColorMatchCached(bitmap, calibrationData.loseBox, loseTemplateScaled, vMargin, hMargin) > loseThreshold) detected = "LOSE"
        
        if (detected == "LOSE") {
            saveRoi(bitmap, calibrationData.loseBox, "result", vMargin, hMargin)
            return "LOSE"
        }
        
        return null
    }

    /** 直近に変換したフレームの Mat を返す (同じ Bitmap インスタンスなら再利用。1 tick 内の複数照合で共有する) */
    private fun sceneMatFor(bitmap: Bitmap): Mat {
        val cached = scanSceneMat
        if (cached != null && scanSceneBitmap === bitmap && !cached.empty()) return cached
        cached?.release()
        val m = Mat()
        Utils.bitmapToMat(bitmap, m)
        Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2RGB)
        scanSceneMat = m
        scanSceneBitmap = bitmap
        return m
    }

    /** テンプレの 1/4 縮小版 (粗→精の粗側)。テンプレ Mat の同一性でキャッシュし、prepareScaledTemplates で破棄 */
    private fun coarseTemplateFor(template: Mat): Mat? {
        if (template.rows() < LOGO_COARSE_MIN_SIDE || template.cols() < LOGO_COARSE_MIN_SIDE) return null
        coarseLogoCache[template]?.let { return it }
        val small = Mat()
        val inv = 1.0 / LOGO_COARSE_FACTOR
        Imgproc.resize(template, small, Size(), inv, inv, Imgproc.INTER_AREA)
        coarseLogoCache[template] = small
        return small
    }

    private fun performColorMatchCached(bitmap: Bitmap, config: BoxConfig, scaledTemplate: Mat?, verticalMargin: Int = 0, horizontalMargin: Int = 0): Double {
        if (scaledTemplate == null) return 0.0
        val fullMat = sceneMatFor(bitmap)
        val imgW = fullMat.cols()
        val imgH = fullMat.rows()

        // テンプレートが画像より大きい場合は、テンプレート側に合わせるのではなく失敗とする
        if (scaledTemplate.cols() > imgW || scaledTemplate.rows() > imgH) return 0.0

        val centerX = (imgW * config.centerX).toInt()
        val centerY = (imgH * config.centerY).toInt()

        // 探索範囲の設定 (テンプレートサイズ + マージン)
        // 探索範囲自体が画像サイズを超えないように制限
        val roiW = (scaledTemplate.cols() + horizontalMargin * 2).coerceAtMost(imgW)
        val roiH = (scaledTemplate.rows() + verticalMargin * 2).coerceAtMost(imgH)

        val left = (centerX - roiW / 2).coerceIn(0, (imgW - roiW).coerceAtLeast(0))
        val top = (centerY - roiH / 2).coerceIn(0, (imgH - roiH).coerceAtLeast(0))

        var score = 0.0
        try {
            // submatの終点が画像サイズを超えないことを保証
            val actualW = if (left + roiW > imgW) imgW - left else roiW
            val actualH = if (top + roiH > imgH) imgH - top else roiH

            if (actualW >= scaledTemplate.cols() && actualH >= scaledTemplate.rows()) {
                val roi = fullMat.submat(top, top + actualH, left, left + actualW)
                val coarseTpl = coarseTemplateFor(scaledTemplate)
                if (coarseTpl == null) {
                    // 小さなテンプレ (SELECT 等) は原寸のまま
                    val res = Mat()
                    Imgproc.matchTemplate(roi, scaledTemplate, res, Imgproc.TM_CCOEFF_NORMED)
                    score = Core.minMaxLoc(res).maxVal
                    res.release()
                } else {
                    // 粗: 1/4 縮小で最良位置
                    val roiSmall = Mat()
                    val inv = 1.0 / LOGO_COARSE_FACTOR
                    Imgproc.resize(roi, roiSmall, Size(), inv, inv, Imgproc.INTER_AREA)
                    if (coarseTpl.cols() > roiSmall.cols() || coarseTpl.rows() > roiSmall.rows()) {
                        val res = Mat()
                        Imgproc.matchTemplate(roi, scaledTemplate, res, Imgproc.TM_CCOEFF_NORMED)
                        score = Core.minMaxLoc(res).maxVal
                        res.release()
                    } else {
                        val coarseRes = Mat()
                        Imgproc.matchTemplate(roiSmall, coarseTpl, coarseRes, Imgproc.TM_CCOEFF_NORMED)
                        val mm = Core.minMaxLoc(coarseRes)
                        coarseRes.release()
                        if (mm.maxVal < LOGO_COARSE_SKIP_BELOW) {
                            score = mm.maxVal   // 閾値の下限 0.4 より十分下。原寸確認は省く
                        } else {
                            // 精: 粗の最良位置の周辺だけ原寸で照合
                            val fx = (mm.maxLoc.x * LOGO_COARSE_FACTOR).toInt()
                            val fy = (mm.maxLoc.y * LOGO_COARSE_FACTOR).toInt()
                            val x0 = (fx - LOGO_COARSE_PAD).coerceAtLeast(0)
                            val y0 = (fy - LOGO_COARSE_PAD).coerceAtLeast(0)
                            val x1 = (fx + scaledTemplate.cols() + LOGO_COARSE_PAD).coerceAtMost(roi.cols())
                            val y1 = (fy + scaledTemplate.rows() + LOGO_COARSE_PAD).coerceAtMost(roi.rows())
                            if (x1 - x0 >= scaledTemplate.cols() && y1 - y0 >= scaledTemplate.rows()) {
                                val fineRoi = roi.submat(y0, y1, x0, x1)
                                val res = Mat()
                                Imgproc.matchTemplate(fineRoi, scaledTemplate, res, Imgproc.TM_CCOEFF_NORMED)
                                score = Core.minMaxLoc(res).maxVal
                                res.release()
                                fineRoi.release()
                            } else {
                                score = mm.maxVal
                            }
                        }
                    }
                    roiSmall.release()
                }
                roi.release()
            }
        } catch (_: Exception) {}
        return score
    }

    fun resetIdentification() { 
        identifiedNames.fill(null)
        identifiedScores.fill(null)
        slotCandidates.fill(null) // 候補もリセット
        bestImageIndex = 0 
        nextAnalysisSlot = 0 // リセット
    }

    fun isAllIdentified(): Boolean = identifiedNames.all { it != null }

    /** モンスター 8 枠の切り出し画像 (last_roi_monster_*.png) を消す。戦闘開始時に呼ぶ */
    fun clearMonsterRois() {
        val ctx = appContext ?: return
        for (i in 0 until 8) File(ctx.filesDir, "last_roi_monster_$i.png").delete()
    }

    /**
     * バースト解析を一括実行する (iOS版 performDeepAnalysis 同期ロジック)
     *
     * 設計:
     *   - 5 フレーム × 8 スロットを一括処理。フレーム単位で bitmap → Mat 変換を 1 回だけ実施。
     *   - per-slot は narrow のみ。wide pad は廃止 (Top-K キャッシュ汚染対策)。
     *   - per-ROI normalize は tryIdentify 内部で実施 (テンプレと同条件)。
     *   - Top-K + フォールバック: Frame 1 で全テンプレ走査して上位 K 件を記憶、
     *     Frame 2-5 ではその K 件だけ評価。max < 0.5 のスロットは fallback として
     *     全テンプレ走査を継続。
     *   - 早期 finalize しない: 5 フレーム全体で最高スコアを追跡し、最後にまとめて確定。
     *
     * 安全機構 (連続バトル下でのサーマルスロットリング対策):
     *   - 解析時間ハードキャップ ANALYSIS_BUDGET_MS。超過時は残りフレームをスキップして
     *     その時点までの best 結果でコミット。次バトル開始の検知を絶対に取り逃さないため。
     *   - フレーム間に短い yield を挿入。v1.5.0 の repeatScan 100ms delay と同様、
     *     CPU governor / JIT / GC に recovery 時間を与える狙い。
     *
     * @param bitmaps バースト 5 フレーム (RGBA)
     * @param allowedMonsters 軽負荷モードのフィルタ、null なら全モンスター
     */
    fun performDeepAnalysisBatch(bitmaps: List<Bitmap>, allowedMonsters: Set<String>?) {
        if (bitmaps.isEmpty()) return

        val sortedMonsters = monsterMaster.filter { allowedMonsters == null || allowedMonsters.contains(it.name) }
            .sortedByDescending { monsterMatchCounts.getOrDefault(it.name, 0) }

        val slotFallback = BooleanArray(8) { false }

        // 5 フレーム全体での最高スコアを追跡 (早期 finalize しない)
        val bestScores = DoubleArray(8) { -1.0 }
        val bestNames = arrayOfNulls<String>(8)

        // 診断ログ用: Frame 1 の Top-K 候補と各スコアを保持 (グレーゾーン解析用)
        val slotTopKDiag = arrayOfNulls<List<Pair<String, Double>>>(8)

        val analysisStartTime = System.currentTimeMillis()
        var processedFrames = 0
        var budgetExceeded = false
        // 診断: 解析内訳 (iOS と同形)
        val frameTimesMs = mutableListOf<Long>()
        val frame1Max = mutableListOf<Double>()

        for (fIdx in bitmaps.indices) {
            // ハードキャップ: v1.5.0 の最悪 ~26s を超えないための安全弁。
            // 超過した時点で残りフレームを切り捨て、その時点までの結果でコミット。
            val elapsed = System.currentTimeMillis() - analysisStartTime
            if (elapsed > ANALYSIS_BUDGET_MS) {
                budgetExceeded = true
                Log.w("BattleAnalyzer", "解析予算超過 (${elapsed}ms) — Frame ${fIdx + 1} 以降をスキップ")
                dataManager?.appendFlightLog(String.format(
                    Locale.US,
                    "⏱ 解析予算 %dms 超過、Frame %d 以降スキップ (%d/%d 完了)",
                    ANALYSIS_BUDGET_MS, fIdx + 1, processedFrames, bitmaps.size))
                break
            }

            // フレーム間 yield: v1.5.0 の repeatScan delay 模倣。
            // SoC に短い idle 期間を与え、サーマルスロットリングを抑制する狙い。
            if (fIdx > 0) {
                try { Thread.sleep(INTER_FRAME_YIELD_MS) } catch (_: InterruptedException) {}
            }

            val bitmap = bitmaps[fIdx]
            val fullMat = Mat()
            Utils.bitmapToMat(bitmap, fullMat)
            val imgW = fullMat.cols().toFloat()
            val imgH = fullMat.rows().toFloat()
            Imgproc.cvtColor(fullMat, fullMat, Imgproc.COLOR_RGBA2RGB)

            val isFirstFrame = (fIdx == 0)
            val frameStart = System.currentTimeMillis()

            for (slotIndex in 0..7) {
                val config = if (slotIndex < 4) calibrationData.myPartyBoxes[slotIndex] else calibrationData.enemyPartyBoxes[slotIndex - 4]
                val narrowPad = (20 * calibrationData.uiScale).toInt()

                // 低速端末対策 (2026-10-31、iOS と同方式):
                //   Top-K 未確定 (Frame 1、または前フレームまでに原寸で 0.7 以上が出ていない) のスロットは
                //   1/2 縮小テンプレで全モンスターを粗選抜 → 原寸は Top-K だけ照合。原寸で 0.7 以上が出たら Top-K を固定。
                //   原寸での全テンプレ走査 (133 体 × 5 スケール × 8 スロット) は廃止。
                //   VS 早検知でカードがまだ映っていないフレームでは次のフレームで粗選抜からやり直す。
                if (isFirstFrame) slotFallback[slotIndex] = true
                val resultNarrow: MatchResult
                if (slotFallback[slotIndex]) {
                    val coarse = tryIdentify(fullMat, config, narrowPad, imgW, imgH, sortedMonsters, returnAll = true, useHalf = true)
                    val topK = (coarse.allScores ?: emptyList()).sortedByDescending { it.second }.take(CANDIDATE_COUNT)
                    val topNames = topK.map { it.first }.toSet()
                    val fine = if (topNames.isEmpty()) MatchResult("", -1.0)
                               else tryIdentify(fullMat, config, narrowPad, imgW, imgH, sortedMonsters.filter { topNames.contains(it.name) })
                    if (isFirstFrame || fine.score >= FALLBACK_THRESHOLD) {
                        slotTopKDiag[slotIndex] = topK
                        slotCandidates[slotIndex] = topNames
                    }
                    if (fine.score >= FALLBACK_THRESHOLD) slotFallback[slotIndex] = false   // Top-K 確定
                    resultNarrow = fine
                } else {
                    val candidates = slotCandidates[slotIndex] ?: emptySet()
                    resultNarrow = tryIdentify(fullMat, config, narrowPad, imgW, imgH, sortedMonsters.filter { candidates.contains(it.name) })
                }
                if (isFirstFrame) frame1Max.add(resultNarrow.score)

                // best スコア更新?
                // 注: 旧コードはここで wide-pad 2 段階探索を実施していたが、
                //   - Frame 1 で wide が隣スロットに食い込んで誤マッチした候補が Top-K に
                //     混入し、Frame 2-5 を支配して撃沈する汚染ケースが発生していた
                //   - wide ROI は narrow より探索面積が大きく per-call が重い
                //   - iOS は最初から narrow のみ (search margin) 設計で動作している
                // → batch 解析は narrow のみに統一。校正がズレている端末はユーザー側で
                //   校正画面から再校正する運用とする。
                if (resultNarrow.score > bestScores[slotIndex]) {
                    bestScores[slotIndex] = resultNarrow.score
                    bestNames[slotIndex] = resultNarrow.name
                    saveRoi(bitmap, config, "monster_$slotIndex", narrowPad, narrowPad)
                }
            }

            fullMat.release()
            processedFrames++
            frameTimesMs.add(System.currentTimeMillis() - frameStart)
        }

        // 診断: 解析内訳 (iOS と同形。Frame1 各スロット最大 / 最後まで Top-K を確定できなかったスロット数 / フレーム別所要)
        dataManager?.appendFlightLog(String.format(Locale.US,
            "解析内訳: Frame1最大 [%s], フォールバック %d/8, フレーム別 %ss, テンプレ %d体 ×%dスケール",
            frame1Max.joinToString(" ") { String.format(Locale.US, "%.2f", it) },
            slotFallback.count { it },
            frameTimesMs.joinToString("/") { String.format(Locale.US, "%.1f", it / 1000.0) },
            sortedMonsters.size,
            scaledMonsterTemplates.values.firstOrNull()?.size ?: 0))

        // 全フレーム (もしくは予算内ぶん) 終了後にまとめて確定 (iOS の finalize 相当)
        for (slotIndex in 0..7) {
            val score = bestScores[slotIndex]
            val name = bestNames[slotIndex]
            identifiedScores[slotIndex] = score
            if (name != null && score >= MONSTER_THRESHOLD) {
                identifiedNames[slotIndex] = name
                monsterMatchCounts[name] = monsterMatchCounts.getOrDefault(name, 0) + 1
            } else {
                identifiedNames[slotIndex] = null  // 識別失敗 → getCurrentResults() が "?" を返す
            }

            // 診断ログ: グレーゾーン (0.5 <= best < 0.7) のスロットのみ Frame 1 Top-K を吐く
            if (score >= 0.5 && score < 0.7) {
                val isEnemy = slotIndex >= 4
                val side = if (isEnemy) "敵" else "味方"
                val withinSide = if (isEnemy) slotIndex - 4 else slotIndex
                val topK = slotTopKDiag[slotIndex]
                if (topK != null) {
                    val detail = topK.mapIndexed { rank, (n, s) ->
                        String.format(Locale.US, "#%d:%s(%.2f)", rank + 1, n, s)
                    }.joinToString(" ")
                    val fb = if (slotFallback[slotIndex]) " [fallback使用]" else ""
                    dataManager?.appendFlightLog("🔍 $side[$withinSide] Frame1 Top-K$fb: $detail")
                }
            }
        }

        if (budgetExceeded) {
            val identified = identifiedNames.count { it != null }
            dataManager?.appendFlightLog(
                "⚠ 予算切れ確定: $identified/8 識別 ($processedFrames/${bitmaps.size} フレーム処理)")
        }
    }

    fun identifyStepByStep(bitmap: Bitmap, allowedMonsters: Set<String>? = null) {
        val monsters = monsterMaster.filter { allowedMonsters == null || allowedMonsters.contains(it.name) }
            .sortedByDescending { monsterMatchCounts.getOrDefault(it.name, 0) }
        identifySlot(bitmap, (0..7).firstOrNull { identifiedNames[it] == null } ?: return, monsters)
    }

    private fun identifySlot(bitmap: Bitmap, slotIndex: Int, sortedMonsters: List<MonsterData>): Boolean {
        // 注: Top-K 追跡は本番バースト解析 (performDeepAnalysisBatch) のみで使用。
        // この identifySlot は校正画面の単発テスト用なので、毎回フルスキャンする。
        val mat = Mat()
        Utils.bitmapToMat(bitmap, mat)
        val imgW = mat.cols().toFloat()
        val imgH = mat.rows().toFloat()
        Imgproc.cvtColor(mat, mat, Imgproc.COLOR_RGBA2RGB)

        val config = if (slotIndex < 4) calibrationData.myPartyBoxes[slotIndex] else calibrationData.enemyPartyBoxes[slotIndex - 4]

        // 2段階探索： 1. 狭い範囲 (パディング最小)
        val narrowPad = (20 * calibrationData.uiScale).toInt()
        val resultNarrow = tryIdentify(mat, config, narrowPad, imgW, imgH, sortedMonsters)

        if (resultNarrow.score > MONSTER_THRESHOLD) {
            finalizeSlot(slotIndex, resultNarrow, bitmap, config, narrowPad)
            mat.release()
            return true
        }

        // 2段階探索： 2. 広い範囲 (driftFactor適用)
        val driftFactor = Math.abs(config.centerX - 0.5f) * 2.5f
        val basePad = (ROI_PAD_MONSTER * calibrationData.uiScale).toInt()
        val extraPad = (40 * driftFactor * calibrationData.uiScale).toInt()
        val widePad = basePad + extraPad

        val resultWide = tryIdentify(mat, config, widePad, imgW, imgH, sortedMonsters)

        // スコア更新（原因調査用：はみ出しの -1.0 も含めて記録する）
        if (resultWide.score > (identifiedScores[slotIndex] ?: -2.0)) {
            identifiedScores[slotIndex] = resultWide.score
            // スコアが更新されたら、その時点のROIを「最もマシな画像」として暫定保存
            saveRoi(bitmap, config, "monster_$slotIndex", widePad, widePad)
        }

        if (resultWide.score > MONSTER_THRESHOLD) {
            finalizeSlot(slotIndex, resultWide, bitmap, config, widePad)
            mat.release()
            return true
        }

        mat.release()
        return false
    }

    private fun tryIdentify(fullMat: Mat, config: BoxConfig, pad: Int, imgW: Float, imgH: Float, monsters: List<MonsterData>, returnAll: Boolean = false, useHalf: Boolean = false): MatchResult {
        val expandedConfig = BoxConfig(config.centerX, config.centerY, config.width + pad * 2, config.height + pad * 2)
        
        // 画像サイズ制限ガード
        if (expandedConfig.width > imgW || expandedConfig.height > imgH) return MatchResult("", -1.0)

        val left = ((imgW * expandedConfig.centerX) - (expandedConfig.width / 2)).toInt().coerceIn(0, (imgW.toInt() - expandedConfig.width).coerceAtLeast(0))
        val top = ((imgH * expandedConfig.centerY) - (expandedConfig.height / 2)).toInt().coerceIn(0, (imgH.toInt() - expandedConfig.height).coerceAtLeast(0))
        
        return try {
            val roi = fullMat.submat(top, top + expandedConfig.height, left, left + expandedConfig.width)

            // 【重要】ループに入る前に一度だけコントラスト補正を行う
            val workRoi = Mat()
            // Case D: 発動条件は保存された uiScale ではなく実フレーム幅で判定する。
            //   ユーザーが校正画面で「デフォルト」を選ぶと uiScale=1.0 が保存されてしまい、
            //   POCO F7 等の高 DPI 端末でも Case D が起動しないバグがあった。
            //   実フレーム幅 / 1080-base で見ると uiScale 保存値に依存せず判定できる。
            //   26.12.1: VS 校正の実測倍率があればそちらを使う (Fold 全画面では幅基準 1.92 で
            //   ROI を半分に縮めてしまい、モンスターを識別できなかった)
            val effectiveScale = measuredMonsterScale(fullMat.cols()) ?: (fullMat.cols() / TEMPLATE_BASE_WIDTH)
            if (effectiveScale > 1.0) {
                // ROI をテンプレネイティブ解像度にダウンサンプリング (INTER_AREA)
                val inv = 1.0 / effectiveScale
                Imgproc.resize(roi, workRoi, Size(), inv, inv, Imgproc.INTER_AREA)
            } else {
                roi.copyTo(workRoi)
            }
            Core.normalize(workRoi, workRoi, 0.0, 255.0, Core.NORM_MINMAX)

            // useHalf: Top-K 粗選抜用に ROI も 1/2 に縮小し、1/2 テンプレ群と照合する
            val matchRoi = if (useHalf) Mat().also {
                Imgproc.resize(workRoi, it, Size(), MONSTER_COARSE_SCALE, MONSTER_COARSE_SCALE, Imgproc.INTER_AREA)
            } else workRoi
            val result = findBestMonsterMatchMicroScales(matchRoi, monsters, returnAll, useHalf)
            if (useHalf) matchRoi.release()

            workRoi.release()
            roi.release()
            result
        } catch (_: Exception) { MatchResult("", -1.0) }
    }

    private fun finalizeSlot(slotIndex: Int, result: MatchResult, bitmap: Bitmap, config: BoxConfig, pad: Int) {
        identifiedNames[slotIndex] = result.name
        identifiedScores[slotIndex] = result.score
        monsterMatchCounts[result.name] = monsterMatchCounts.getOrDefault(result.name, 0) + 1
        
        Log.i("BattleAnalyzer", "🎉 Slot[$slotIndex] ${result.name} 確定！ (Score: ${String.format(Locale.US, "%.3f", result.score)})")
        
        // 確定した瞬間のROIを保存
        saveRoi(bitmap, config, "monster_$slotIndex", pad, pad)
    }

    /**
     * iOS版同期: 8スロット分の解析結果サマリーを取得する
     */
    fun getIdentificationSummary(): List<String> {
        val summary = mutableListOf<String>()
        for (i in 0..7) {
            val isEnemy = i >= 4
            val side = if (isEnemy) "敵" else "味方"
            val withinSide = if (isEnemy) i - 4 else i
            val score = identifiedScores[i] ?: -1.0
            val name = identifiedNames[i] ?: "?"
            val marker = if (score >= MONSTER_THRESHOLD) "✅" else "❓"
            
            summary.add(String.format(Locale.US, "%s %s[%d] %s Score %.3f",
                marker, side, withinSide, name, score))
        }
        return summary
    }

    private fun findBestMonsterMatchMicroScales(workRoi: Mat, monsters: List<MonsterData>, returnAll: Boolean = false, useHalf: Boolean = false): MatchResult {
        var bestScore = -1.0
        var bestName = ""
        val allScores = if (returnAll) mutableListOf<Pair<String, Double>>() else null
        val templateMap = if (useHalf) scaledMonsterTemplatesHalf else scaledMonsterTemplates

        for (monster in monsters) {
            val variants = templateMap[monster.name] ?: continue
            var monsterMaxScore = -1.0
            for (scaledTpl in variants) {
                if (scaledTpl.cols() <= workRoi.cols() && scaledTpl.rows() <= workRoi.rows()) {
                    val result = Mat()
                    Imgproc.matchTemplate(workRoi, scaledTpl, result, Imgproc.TM_CCOEFF_NORMED)
                    val score = Core.minMaxLoc(result).maxVal
                    if (score > monsterMaxScore) {
                        monsterMaxScore = score
                    }
                    result.release()
                }
            }
            
            if (monsterMaxScore > bestScore) {
                bestScore = monsterMaxScore
                bestName = monster.name
            }
            allScores?.add(monster.name to monsterMaxScore)
        }
        return MatchResult(bestName, bestScore, allScores)
    }

    data class MatchResult(val name: String, val score: Double, val allScores: List<Pair<String, Double>>? = null)

    fun getCurrentResults(): Triple<List<String>, List<String>, Pair<List<Double>, List<Double>>> {
        val my = identifiedNames.slice(0..3).map { it ?: "?" }
        val enemy = identifiedNames.slice(4..7).map { it ?: "?" }
        val myScores = identifiedScores.slice(0..3).map { it ?: -1.0 }
        val enemyScores = identifiedScores.slice(4..7).map { it ?: -1.0 }
        return Triple(my, enemy, Pair(myScores, enemyScores))
    }

    fun detectSelectedParty(bitmap: Bitmap): Pair<Int, List<Double>> {
        val template = partyCustomTemplateScaled ?: partySelectTemplateScaled ?: return -1 to emptyList()
        val allScores = mutableListOf<Double>()
        var bestIndex = -1
        var maxScore = -1.0

        // スクロール吸収: 探索窓を上方向のみ +100px (@1080-ref) 拡張する (上 200 / 下 100)。
        // パーティ選択リストのスクロールは「下を見るため内容が上へ動く」一方向で、
        // iPhone 15 実測では枠高の約半分 (~165px) 上へずれて旧 ±100px 窓を外れた (P? 事象)。
        // 対称 ±200 では P2/P3 窓が接触し、想定超スクロール時に隣パーティを高スコア
        // 誤記録するため下側は据え置き、P? で止まる安全バッファを残す。
        // performColorMatchCached は対称窓のみのため「中心を上へ 50px ずらした ±150px 窓」で渡す。
        // 26.12.1: 窓は partySearchWindow に集約 (全体探索で校正した端末は帯域窓)
        val (scrollShiftPx, vMargin, hMargin) = partySearchWindow()
        for (i in calibrationData.partySelectBoxes.indices) {
            val config = calibrationData.partySelectBoxes[i]
            val shifted = config.copy(centerY = config.centerY - scrollShiftPx / bitmap.height)
            val score = performColorMatchCached(bitmap, shifted, template, vMargin, hMargin)
            
            allScores.add(score)
            if (score > maxScore) {
                maxScore = score
                bestIndex = i
            }
        }

        val finalIdx = if (maxScore >= PARTY_THRESHOLD) bestIndex else -1

        // 注: 旧コードはここで 3 枚 ROI を毎フレーム保存していたが、画面遷移中の
        // フェードフレームで最後の score>=0.7 フレームを上書きしてしまい、結果として
        // "うっすらした切り出し" が残るバグがあった。
        // 保存責務は MediaCaptureService.handleIdleState に移し、パーティ index が
        // 変化したタイミング (= 初回検知 or 心変わり) のみ 3 枚セットで保存する。
        return finalIdx to allScores
    }

    fun saveDebugBitmap(bitmap: Bitmap, label: String) {
        val ctx = appContext ?: return
        try {
            val file = File(ctx.filesDir, "debug_${label}.png")
            file.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Log.i("BattleAnalyzer", "📸 デバッグ画像を保存しました: ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e("BattleAnalyzer", "デバッグ画像の保存失敗: ${e.message}")
        }
    }

    fun saveRoi(bitmap: Bitmap, config: BoxConfig, label: String, vMargin: Int = 0, hMargin: Int = 0) {
        val ctx = appContext ?: return
        try {
            val imgW = bitmap.width
            val imgH = bitmap.height
            
            // マージンを含めたROIサイズを計算
            val roiW = (config.width + hMargin * 2).coerceIn(2, imgW)
            val roiH = (config.height + vMargin * 2).coerceIn(2, imgH)
            
            val centerX = (imgW * config.centerX).toInt()
            val centerY = (imgH * config.centerY).toInt()
            
            val left = (centerX - roiW / 2).coerceIn(0, (imgW - roiW).coerceAtLeast(0))
            val top = (centerY - roiH / 2).coerceIn(0, (imgH - roiH).coerceAtLeast(0))
            
            val cropped = Bitmap.createBitmap(bitmap, left, top, roiW, roiH)
            val file = File(ctx.filesDir, "last_roi_${label}.png")
            file.outputStream().use {
                cropped.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            cropped.recycle()
        } catch (_: Exception) {}
    }

    fun detectVsScore(bitmap: Bitmap, config: BoxConfig): Double {
        val vMargin = (bitmap.height * 0.1).toInt()
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()
        val s1 = if (vsCustomTemplateScaled != null) performColorMatchCached(bitmap, config, vsCustomTemplateScaled, vMargin, hMargin) else 0.0
        val s2 = performColorMatchCached(bitmap, config, vsFmTemplateScaled, vMargin, hMargin)
        val s3 = performColorMatchCached(bitmap, config, vsMgTemplateScaled, vMargin, hMargin)
        return maxOf(s1, maxOf(s2, s3))
    }
    fun detectWinScore(bitmap: Bitmap, config: BoxConfig): Double {
        val vMargin = (bitmap.height * 0.05).toInt()
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()
        val s1 = if (winCustomTemplateScaled != null) performColorMatchCached(bitmap, config, winCustomTemplateScaled, vMargin, hMargin) else 0.0
        val s2 = performColorMatchCached(bitmap, config, winTemplateScaled, vMargin, hMargin)
        return maxOf(s1, s2)
    }
    fun detectLoseScore(bitmap: Bitmap, config: BoxConfig): Double {
        val vMargin = (bitmap.height * 0.05).toInt()
        val hMargin = (ROI_PAD_GENERAL_H * calibrationData.uiScale).toInt()
        val s1 = if (loseCustomTemplateScaled != null) performColorMatchCached(bitmap, config, loseCustomTemplateScaled, vMargin, hMargin) else 0.0
        val s2 = performColorMatchCached(bitmap, config, loseTemplateScaled, vMargin, hMargin)
        return maxOf(s1, s2)
    }
    fun detectPartyScore(bitmap: Bitmap, config: BoxConfig): Double {
        val template = partyCustomTemplateScaled ?: partySelectTemplateScaled ?: return 0.0
        val vMargin = (ROI_PAD_PARTY_V * calibrationData.uiScale).toInt()
        val hMargin = (ROI_PAD_PARTY_H * calibrationData.uiScale).toInt()
        return performColorMatchCached(bitmap, config, template, vMargin, hMargin)
    }

    fun detectMonsterScore(bitmap: Bitmap, config: BoxConfig, scaleOverride: Double? = null): Double {
        val mat = Mat()
        Utils.bitmapToMat(bitmap, mat)
        Imgproc.cvtColor(mat, mat, Imgproc.COLOR_RGBA2RGB)
        val imgW = mat.cols()
        val imgH = mat.rows()

        // 画像サイズ制限ガード
        if (config.width > imgW || config.height > imgH) {
            mat.release()
            return -1.0
        }

        val centerX = (imgW * config.centerX).toInt()
        val centerY = (imgH * config.centerY).toInt()
        val left = (centerX - config.width / 2).coerceIn(0, (imgW - config.width).coerceAtLeast(0))
        val top = (centerY - config.height / 2).coerceIn(0, (imgH - config.height).coerceAtLeast(0))
        
        return try {
            val roi = mat.submat(top, top + config.height, left, left + config.width)
            // tryIdentify と同じ Case D ダウンサンプリング戦略を適用
            // (発動条件は実フレーム幅基準。uiScale 保存値には依存しない)
            val workRoi = Mat()
            // 校正画面では、表示中の VS 校正の実測倍率を [scaleOverride] で受け取る (26.12.1)
            val effectiveScale = scaleOverride ?: measuredMonsterScale(mat.cols()) ?: (mat.cols() / TEMPLATE_BASE_WIDTH)
            if (effectiveScale > 1.0) {
                val inv = 1.0 / effectiveScale
                Imgproc.resize(roi, workRoi, Size(), inv, inv, Imgproc.INTER_AREA)
            } else {
                roi.copyTo(workRoi)
            }
            val res = findBestMonsterMatchMicroScales(workRoi, monsterMaster)
            workRoi.release(); roi.release(); mat.release()
            res.score
        } catch (_: Exception) {
            mat.release()
            -1.0
        }
    }

    fun releaseTemplates() {
        monsterMaster.forEach { it.templateMat?.release() }
        vsFmTemplate?.release()
        vsMgTemplate?.release()
        vsCustomTemplate?.release()
        winTemplate?.release()
        loseTemplate?.release()
        winCustomTemplate?.release()
        loseCustomTemplate?.release()
        partySelectTemplate?.release()
        partyCustomTemplate?.release()
        
        scaledMonsterTemplates.values.forEach { list -> list.forEach { it.release() } }
        scaledMonsterTemplatesHalf.values.forEach { list -> list.forEach { it.release() } }
        scaledMonsterTemplatesHalf.clear()
        coarseLogoCache.values.forEach { it.release() }
        coarseLogoCache.clear()
        scanSceneMat?.release(); scanSceneMat = null; scanSceneBitmap = null
        vsFmTemplateScaled?.release()
        vsMgTemplateScaled?.release()
        vsCustomTemplateScaled?.release()
        winTemplateScaled?.release()
        loseTemplateScaled?.release()
        winCustomTemplateScaled?.release()
        loseCustomTemplateScaled?.release()
        partySelectTemplateScaled?.release()
        partyCustomTemplateScaled?.release()
    }

    fun saveCustomTemplate(bitmap: Bitmap, config: BoxConfig, fileName: String) {
        val ctx = appContext ?: return
        val imgW = bitmap.width
        val imgH = bitmap.height
        val centerX = (imgW * config.centerX).toInt()
        val centerY = (imgH * config.centerY).toInt()
        val left = (centerX - config.width / 2).coerceIn(0, imgW - config.width)
        val top = (centerY - config.height / 2).coerceIn(0, imgH - config.height)
        
        try {
            val cropped = Bitmap.createBitmap(bitmap, left, top, config.width, config.height)
            val file = File(ctx.filesDir, fileName)
            file.outputStream().use {
                cropped.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Log.i("BattleAnalyzer", "✨ カスタムテンプレートを保存しました: ${file.absolutePath}")
            
            // 即座に読み込んで適用
            if (fileName == "vs_custom.png") {
                vsCustomTemplate?.release()
                vsCustomTemplate = loadExternalTemplate(file.absolutePath)
            } else if (fileName == "party_custom.png") {
                partyCustomTemplate?.release()
                partyCustomTemplate = loadExternalTemplate(file.absolutePath)
            } else if (fileName == "win_custom.png") {
                winCustomTemplate?.release()
                winCustomTemplate = loadExternalTemplate(file.absolutePath)
            } else if (fileName == "lose_custom.png") {
                loseCustomTemplate?.release()
                loseCustomTemplate = loadExternalTemplate(file.absolutePath)
            }
            cachedScale = -1.0 // 再スケーリングを強制
            prepareScaledTemplates()
        } catch (e: Exception) {
            Log.e("BattleAnalyzer", "カスタムテンプレート保存失敗: ${e.message}")
        }
    }

    fun deleteCustomTemplate(fileName: String) {
        val ctx = appContext ?: return
        val file = File(ctx.filesDir, fileName)
        if (file.exists()) file.delete()

        if (fileName == "vs_custom.png") {
            vsCustomTemplate?.release()
            vsCustomTemplate = null
        } else if (fileName == "party_custom.png") {
            partyCustomTemplate?.release()
            partyCustomTemplate = null
        } else if (fileName == "win_custom.png") {
            winCustomTemplate?.release()
            winCustomTemplate = null
        } else if (fileName == "lose_custom.png") {
            loseCustomTemplate?.release()
            loseCustomTemplate = null
        }
        
        cachedScale = -1.0 // 再スケーリングを強制してフォールバック
        prepareScaledTemplates()
        Log.i("BattleAnalyzer", "🗑️ カスタムテンプレート $fileName を削除しました。標準に戻ります。")
    }
}
