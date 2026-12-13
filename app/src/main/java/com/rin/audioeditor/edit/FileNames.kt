package com.rin.audioeditor.edit

object FileNames {
    private val map = mapOf(
        '\\' to "⦑1⦒",
        '/' to "⦑2⦒",
        ':' to "⦑3⦒",
        '*' to "⦑4⦒",
        '?' to "⦑5⦒",
        '"' to "⦑6⦒",
        '<' to "⦑7⦒",
        '>' to "⦑8⦒",
        '|' to "⦑9⦒",
        '⦑' to "⦑10⦒",
        '⦒' to "⦑11⦒",
    )

    /** ユーザー入力をファイル名に使える形に変換する（1文字ずつ置き換えるので、置換結果が再び置換されることはない）。 */
    fun sanitize(input: String): String {
        val sb = StringBuilder()
        for ((i, ch) in input.withIndex()) {
            val edgeDot = ch == '.' && (i == 0 || i == input.lastIndex)
            sb.append(if (edgeDot) "⦑0⦒" else map[ch] ?: ch.toString())
        }
        return sb.toString()
    }

    /** 保存するファイル名（拡張子つき）を決める。入力が空なら「元の名前_edit」。同名があれば末尾に番号。 */
    fun outputName(input: String, originalBase: String, ext: String, exists: (String) -> Boolean): String {
        val base = if (input.isEmpty()) originalBase + "_edit" else sanitize(input)
        var name = "$base.$ext"
        var n = 1
        while (exists(name)) {
            name = "${base}_$n.$ext"
            n++
        }
        return name
    }
}
