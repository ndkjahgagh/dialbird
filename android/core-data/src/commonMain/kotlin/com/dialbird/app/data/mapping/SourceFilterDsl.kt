package com.dialbird.app.data.mapping

/**
 * Per-source include/exclude filter DSL (Tier 2A #19).
 * Uses plain substring/glob matching (no `\p{L}`/`\p{N}` or catastrophic regexes).
 * Syntax (one rule per line or comma-separated):
 * - `+term` or `term` -> include rule
 * - `-term` or `!term` -> exclude rule (always wins over include)
 * - `group:term` -> match group only; `title:term` -> match title only
 */
object SourceFilterDsl {
    const val MAX_EXPRESSION_LENGTH = 4_000

    data class TermRule(
        val exclude: Boolean,
        val field: Field,
        val termLower: String,
    )

    enum class Field { ANY, GROUP, TITLE }

    data class CompiledFilter(
        val rules: List<TermRule>,
    ) {
        private val hasInclude = rules.any { !it.exclude }

        fun matches(group: String, title: String): Boolean {
            if (rules.isEmpty()) return true
            val gLow = group.lowercase()
            val tLow = title.lowercase()
            var included = !hasInclude
            for (rule in rules) {
                val hit = when (rule.field) {
                    Field.GROUP -> rule.termLower in gLow
                    Field.TITLE -> rule.termLower in tLow
                    Field.ANY -> rule.termLower in gLow || rule.termLower in tLow
                }
                if (hit) {
                    if (rule.exclude) return false
                    included = true
                }
            }
            return included
        }
    }

    fun compile(expression: String): CompiledFilter {
        if (expression.isBlank()) return CompiledFilter(emptyList())
        val rules = ArrayList<TermRule>()
        for (rawToken in expression.split('\n', '\r', ';', ',', '\u060C', '\uFF0C', '\u3001')) {
            var tok = rawToken.trim()
            if (tok.isEmpty()) continue
            val exclude = tok.startsWith("-") || tok.startsWith("!")
            if (exclude || tok.startsWith("+")) tok = tok.substring(1).trim()
            val field = when {
                tok.startsWith("group:", ignoreCase = true) -> {
                    tok = tok.substring(6).trim()
                    Field.GROUP
                }
                tok.startsWith("title:", ignoreCase = true) -> {
                    tok = tok.substring(6).trim()
                    Field.TITLE
                }
                else -> Field.ANY
            }
            val clean = tok.lowercase()
            if (clean.isNotEmpty()) {
                rules.add(TermRule(exclude = exclude, field = field, termLower = clean))
            }
        }
        return CompiledFilter(rules)
    }

    /** False when text was entered but none of it forms a rule (for example a lone "-"), or it is too long. */
    fun isValid(expression: String): Boolean =
        expression.isBlank() || (expression.length <= MAX_EXPRESSION_LENGTH && compile(expression).rules.isNotEmpty())
}
