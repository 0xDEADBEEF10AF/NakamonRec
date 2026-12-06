package com.dqw.nakamonrec

/**
 * 戦績ファイル一覧の並び順 (26.12.1、iOS BattleHistoryStore.nameOrder と同じ規則)。
 * 拡張子を除いた名前を先頭から 1 文字ずつ比べる単純な名前順。半角英字の大文字小文字は区別しない。
 * それ以外 (数字・かな・漢字など) は文字コード (UTF-16) 順。両 OS で結果が一致するよう、ロケール依存の比較は使わない。
 * 「年月_名前」で付けたファイルはそのまま時系列に並ぶ (数字を数値として比べる自然順は「20263Q」が「202604」より前に来るため不採用。
 * ビーフ決定 2026-12-06「ルールはシンプルな方がよい」)。
 * 以前は filesDir.listFiles() の戻り順のままで、名前順でも作成順でもなかった。
 */
object FileNameOrder {
    val byName: Comparator<String> = Comparator { a, b ->
        val n = minOf(a.length, b.length)
        for (k in 0 until n) {
            val c = a[k].asciiLower().compareTo(b[k].asciiLower())
            if (c != 0) return@Comparator c
        }
        a.length - b.length
    }

    private fun Char.asciiLower() = if (this in 'A'..'Z') this + 32 else this
}
