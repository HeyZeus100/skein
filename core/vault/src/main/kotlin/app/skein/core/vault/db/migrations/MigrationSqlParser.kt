package app.skein.core.vault.db.migrations

import java.util.Locale

/**
 * Shared SQLite comment stripper and DDL parser used by both [Migrator] and
 * [app.skein.core.vault.lifecycle.VaultLifecycle].
 *
 * Strips `--` line comments and `/* ... */` block comments while respecting
 * single-quoted string literals and quoted SQLite identifiers (`"double"`,
 * `` `backtick` ``, `[bracket]`), then parses DDL statements using token
 * boundaries so partial identifier matches and comment prose are never
 * mistaken for schema object names.
 */
internal object MigrationSqlParser {
    internal sealed class Ddl {
        internal data class CreateTable(
            val table: String,
        ) : Ddl()

        internal data class CreateVirtualTable(
            val table: String,
        ) : Ddl()

        internal data class CreateIndex(
            val index: String,
            val table: String,
        ) : Ddl()

        internal data class CreateTrigger(
            val trigger: String,
            val table: String,
        ) : Ddl()

        internal data class AlterTableAddColumn(
            val table: String,
            val column: String,
        ) : Ddl()

        internal data class DropTable(
            val table: String,
        ) : Ddl()

        internal data class DropIndex(
            val index: String,
        ) : Ddl()

        internal data class DropTrigger(
            val trigger: String,
        ) : Ddl()
    }

    /**
     * Removes SQL line (`-- ...`) and block (`/* ... */`) comments from [sql],
     * replacing each comment with whitespace so adjacent tokens never merge,
     * while leaving string literals and quoted identifiers intact.
     */
    internal fun stripComments(sql: String): String {
        val out = StringBuilder(sql.length)
        var i = 0
        while (i < sql.length) {
            val ch = sql[i]
            when {
                ch == '\'' -> i = copyQuoted(sql, i, '\'', out)
                ch == '"' -> i = copyQuoted(sql, i, '"', out)
                ch == '`' -> i = copyQuoted(sql, i, '`', out)
                ch == '[' -> i = copyBracketed(sql, i, out)
                ch == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                    i += 2
                    while (i < sql.length && sql[i] != '\n') i++
                    if (i < sql.length && sql[i] == '\n') {
                        out.append('\n')
                        i++
                    } else {
                        out.append(' ')
                    }
                }
                ch == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < sql.length && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    i = if (i + 1 < sql.length) i + 2 else sql.length
                    out.append(' ')
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * Parses a single SQL migration statement (comment-stripped first) into a
     * recognized [Ddl] descriptor, or `null` if the statement is not a
     * recognized DDL form or has malformed/partial syntax.
     */
    internal fun parseStatement(rawStatement: String): Ddl? {
        val cleaned = stripComments(rawStatement)
        if (cleaned.isBlank()) return null
        val tokens = tokenize(cleaned)
        if (tokens.isEmpty()) return null
        return when {
            tokens.isWord(0, "CREATE") -> parseCreate(tokens)
            tokens.isWord(0, "DROP") -> parseDrop(tokens)
            tokens.isWord(0, "ALTER") -> parseAlter(tokens)
            else -> null
        }
    }

    private fun parseCreate(tokens: List<Token>): Ddl? =
        when {
            tokens.isWord(1, "TABLE") -> {
                val afterIf = consumeOptionalIfNotExists(tokens, 2) ?: return null
                val (name, next) = parseQualifiedName(tokens, afterIf) ?: return null
                if (tokens.isSymbol(next, '(') || tokens.isWord(next, "AS")) {
                    Ddl.CreateTable(name)
                } else {
                    null
                }
            }
            tokens.isWord(1, "VIRTUAL") && tokens.isWord(2, "TABLE") -> {
                val afterIf = consumeOptionalIfNotExists(tokens, 3) ?: return null
                val (name, next) = parseQualifiedName(tokens, afterIf) ?: return null
                if (tokens.isWord(next, "USING")) {
                    Ddl.CreateVirtualTable(name)
                } else {
                    null
                }
            }
            tokens.isWord(1, "INDEX") || (tokens.isWord(1, "UNIQUE") && tokens.isWord(2, "INDEX")) -> {
                val start = if (tokens.isWord(1, "UNIQUE")) 3 else 2
                val afterIf = consumeOptionalIfNotExists(tokens, start) ?: return null
                val (indexName, afterIndex) = parseQualifiedName(tokens, afterIf) ?: return null
                if (!tokens.isWord(afterIndex, "ON")) return null
                val (tableName, afterTable) = parseQualifiedName(tokens, afterIndex + 1) ?: return null
                if (tokens.isSymbol(afterTable, '(')) {
                    Ddl.CreateIndex(index = indexName, table = tableName)
                } else {
                    null
                }
            }
            tokens.isWord(1, "TRIGGER") -> parseCreateTrigger(tokens)
            else -> null
        }

    private fun parseCreateTrigger(tokens: List<Token>): Ddl.CreateTrigger? {
        val afterIf = consumeOptionalIfNotExists(tokens, 2) ?: return null
        val (triggerName, afterTrigger) = parseQualifiedName(tokens, afterIf) ?: return null
        var idx = afterTrigger
        when {
            tokens.isWord(idx, "BEFORE") || tokens.isWord(idx, "AFTER") -> idx++
            tokens.isWord(idx, "INSTEAD") && tokens.isWord(idx + 1, "OF") -> idx += 2
        }
        when {
            tokens.isWord(idx, "DELETE") || tokens.isWord(idx, "INSERT") -> idx++
            tokens.isWord(idx, "UPDATE") -> {
                idx++
                if (tokens.isWord(idx, "OF")) {
                    idx++
                    if (identValue(tokens.getOrNull(idx)) == null) return null
                    idx++
                    while (tokens.isSymbol(idx, ',')) {
                        idx++
                        if (identValue(tokens.getOrNull(idx)) == null) return null
                        idx++
                    }
                }
            }
            else -> return null
        }
        if (!tokens.isWord(idx, "ON")) return null
        val (tableName, afterTable) = parseQualifiedName(tokens, idx + 1) ?: return null
        return if (
            tokens.isWord(afterTable, "FOR") ||
            tokens.isWord(afterTable, "WHEN") ||
            tokens.isWord(afterTable, "BEGIN")
        ) {
            Ddl.CreateTrigger(trigger = triggerName, table = tableName)
        } else {
            null
        }
    }

    private fun parseDrop(tokens: List<Token>): Ddl? {
        val kind = (tokens.getOrNull(1) as? Token.Word)?.text?.uppercase(Locale.ROOT) ?: return null
        if (kind != "TABLE" && kind != "INDEX" && kind != "TRIGGER") return null
        val afterIf = consumeOptionalIfExists(tokens, 2) ?: return null
        val (name, next) = parseQualifiedName(tokens, afterIf) ?: return null
        if (next != tokens.size && !tokens.isSymbol(next, ';')) return null
        return when (kind) {
            "TABLE" -> Ddl.DropTable(name)
            "INDEX" -> Ddl.DropIndex(name)
            "TRIGGER" -> Ddl.DropTrigger(name)
            else -> null
        }
    }

    private fun parseAlter(tokens: List<Token>): Ddl? {
        if (!tokens.isWord(1, "TABLE")) return null
        val (tableName, afterTable) = parseQualifiedName(tokens, 2) ?: return null
        if (!tokens.isWord(afterTable, "ADD")) return null
        val colIndex = if (tokens.isWord(afterTable + 1, "COLUMN")) afterTable + 2 else afterTable + 1
        val colName = identValue(tokens.getOrNull(colIndex)) ?: return null
        val afterCol = tokens.getOrNull(colIndex + 1)
        val validFollower =
            afterCol == null ||
                afterCol == Token.Symbol(';') ||
                afterCol is Token.Word ||
                afterCol is Token.QuotedIdent
        return if (validFollower) {
            Ddl.AlterTableAddColumn(table = tableName, column = colName)
        } else {
            null
        }
    }

    private fun consumeOptionalIfNotExists(
        tokens: List<Token>,
        index: Int,
    ): Int? {
        if (!tokens.isWord(index, "IF")) return index
        return if (tokens.isWord(index + 1, "NOT") && tokens.isWord(index + 2, "EXISTS")) {
            index + 3
        } else {
            null
        }
    }

    private fun consumeOptionalIfExists(
        tokens: List<Token>,
        index: Int,
    ): Int? {
        if (!tokens.isWord(index, "IF")) return index
        return if (tokens.isWord(index + 1, "EXISTS")) {
            index + 2
        } else {
            null
        }
    }

    private fun parseQualifiedName(
        tokens: List<Token>,
        index: Int,
    ): ParsedName? {
        val first = identValue(tokens.getOrNull(index)) ?: return null
        if (tokens.isSymbol(index + 1, '.')) {
            val second = identValue(tokens.getOrNull(index + 2)) ?: return null
            if (tokens.isSymbol(index + 3, '.')) return null
            return ParsedName(name = second, nextIndex = index + 3)
        }
        return ParsedName(name = first, nextIndex = index + 1)
    }

    private fun identValue(token: Token?): String? =
        when (token) {
            is Token.Word -> token.text
            is Token.QuotedIdent -> token.value
            else -> null
        }

    private fun List<Token>.isWord(
        index: Int,
        expected: String,
    ): Boolean = (getOrNull(index) as? Token.Word)?.text?.equals(expected, ignoreCase = true) == true

    private fun List<Token>.isSymbol(
        index: Int,
        ch: Char,
    ): Boolean = getOrNull(index) == Token.Symbol(ch)

    private fun tokenize(sql: String): List<Token> {
        val tokens = ArrayList<Token>()
        var i = 0
        while (i < sql.length) {
            val ch = sql[i]
            when {
                ch.isWhitespace() -> i++
                ch == '"' || ch == '`' -> {
                    val (token, next) = readQuotedIdent(sql, i, ch)
                    tokens += token
                    i = next
                }
                ch == '[' -> {
                    val (token, next) = readBracketIdent(sql, i)
                    tokens += token
                    i = next
                }
                ch == '\'' -> {
                    val (token, next) = readStringLiteral(sql, i)
                    tokens += token
                    i = next
                }
                (ch == 'x' || ch == 'X') && i + 1 < sql.length && sql[i + 1] == '\'' -> {
                    val (token, next) = readStringLiteral(sql, i + 1)
                    tokens += token
                    i = next
                }
                isIdentStart(ch) -> {
                    val start = i
                    i++
                    while (i < sql.length && isIdentPart(sql[i])) i++
                    tokens += Token.Word(sql.substring(start, i))
                }
                ch in '0'..'9' -> {
                    i++
                    while (i < sql.length && (sql[i] in '0'..'9' || sql[i] == '.')) i++
                    tokens += Token.NumberLiteral
                }
                else -> {
                    tokens += Token.Symbol(ch)
                    i++
                }
            }
        }
        return tokens
    }

    private fun readQuotedIdent(
        sql: String,
        start: Int,
        quote: Char,
    ): Pair<Token, Int> {
        val sb = StringBuilder()
        var i = start + 1
        while (i < sql.length) {
            val ch = sql[i]
            if (ch == quote) {
                if (i + 1 < sql.length && sql[i + 1] == quote) {
                    sb.append(quote)
                    i += 2
                } else {
                    val name = sb.toString()
                    val token = if (name.isEmpty()) Token.Invalid else Token.QuotedIdent(name)
                    return token to (i + 1)
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return Token.Invalid to sql.length
    }

    private fun readBracketIdent(
        sql: String,
        start: Int,
    ): Pair<Token, Int> {
        val close = sql.indexOf(']', start + 1)
        if (close < 0) return Token.Invalid to sql.length
        val name = sql.substring(start + 1, close)
        val token = if (name.isEmpty()) Token.Invalid else Token.QuotedIdent(name)
        return token to (close + 1)
    }

    private fun readStringLiteral(
        sql: String,
        start: Int,
    ): Pair<Token, Int> {
        var i = start + 1
        while (i < sql.length) {
            if (sql[i] == '\'') {
                if (i + 1 < sql.length && sql[i + 1] == '\'') {
                    i += 2
                } else {
                    return Token.StringLiteral to (i + 1)
                }
            } else {
                i++
            }
        }
        return Token.Invalid to sql.length
    }

    private fun copyQuoted(
        sql: String,
        start: Int,
        quote: Char,
        out: StringBuilder,
    ): Int {
        out.append(quote)
        var i = start + 1
        while (i < sql.length) {
            val ch = sql[i]
            out.append(ch)
            i++
            if (ch == quote) {
                if (i < sql.length && sql[i] == quote) {
                    out.append(quote)
                    i++
                } else {
                    return i
                }
            }
        }
        return i
    }

    private fun copyBracketed(
        sql: String,
        start: Int,
        out: StringBuilder,
    ): Int {
        out.append('[')
        var i = start + 1
        while (i < sql.length) {
            val ch = sql[i]
            out.append(ch)
            i++
            if (ch == ']') return i
        }
        return i
    }

    private fun isIdentStart(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch.code >= NON_ASCII_START

    private fun isIdentPart(ch: Char): Boolean = isIdentStart(ch) || ch in '0'..'9' || ch == '$'

    private data class ParsedName(
        val name: String,
        val nextIndex: Int,
    )

    private sealed class Token {
        data class Word(
            val text: String,
        ) : Token()

        data class QuotedIdent(
            val value: String,
        ) : Token()

        data object StringLiteral : Token()

        data object NumberLiteral : Token()

        data class Symbol(
            val ch: Char,
        ) : Token()

        data object Invalid : Token()
    }

    private const val NON_ASCII_START: Int = 0x80
}
