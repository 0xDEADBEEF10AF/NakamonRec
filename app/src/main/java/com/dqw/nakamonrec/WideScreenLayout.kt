package com.dqw.nakamonrec

import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * 横に広い画面 (フォルダブルを開いた状態・タブレット) で、画面の中身をスマホ相当の幅に収めて中央に置く (26.12.1)。
 * レイアウトは 1080x2364 のスマホ前提で作っており、横に広げると行が間延びするため。
 *
 * 幅の上限 = 画面の高さ × 9/16 (縦長スマホで最も横に広い 16:9 の比率)。縦横比が 16:9 以下の画面
 * (19.5:9・21:9 のスマホ、16:9 の SE 系、分割画面の窓) では上限が幅を超えるので何も変わらない。
 * 左右の余白は中身と同じ背景色で塗り、黒帯として見せる。
 */
object WideScreenLayout {
    private const val MAX_WIDTH_PER_HEIGHT = 9.0 / 16.0

    fun apply(root: View) {
        val container = root.parent as? FrameLayout ?: return
        (root.background as? ColorDrawable)?.let { container.setBackgroundColor(it.color) }
        container.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val width = right - left
            val height = bottom - top
            if (width <= 0 || height <= 0) return@addOnLayoutChangeListener
            val maxWidth = (height * MAX_WIDTH_PER_HEIGHT).toInt()
            val desired = if (width > maxWidth) maxWidth else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return@addOnLayoutChangeListener
            if (lp.width != desired) {
                lp.width = desired
                lp.gravity = Gravity.CENTER_HORIZONTAL
                // レイアウト中の再要求を避け、次のフレームで反映する
                root.post { root.layoutParams = lp }
            }
        }
    }
}
