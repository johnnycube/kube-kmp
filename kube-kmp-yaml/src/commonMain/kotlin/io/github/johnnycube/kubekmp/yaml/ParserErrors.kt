package io.github.johnnycube.kubekmp.yaml

/**
 * Turns the parser library's problem text into a reason that cannot contain input.
 *
 * The library's messages quote characters, tag handles and versions from the input ("found unknown escape character
 * q(113)", "found undefined tag handle !secret!"). Rather than trying to scrub them, only known message prefixes
 * are passed on, replaced by fixed text; anything else becomes "malformed YAML". The position still says where.
 */
internal object ParserErrors {
    private val KNOWN: List<Pair<String, String>> = listOf(
        "mapping values are not allowed here" to "mapping values are not allowed here",
        "mapping keys are not allowed here" to "mapping keys are not allowed here",
        "sequence entries are not allowed here" to "sequence entries are not allowed here",
        "could not find expected ':'" to "could not find expected ':'",
        "found character" to "found a character that cannot start any token",
        "found a tab character" to "tabs are not allowed for indentation",
        "found a key after" to "tabs are not allowed for indentation",
        "found unexpected end of stream" to "found unexpected end of stream",
        "found unexpected document separator" to "found unexpected document separator",
        "found unknown escape character" to "found an unknown escape character",
        "found undefined tag handle" to "found an undefined tag handle",
        "found duplicate YAML directive" to "found a duplicate YAML directive",
        "found duplicate tag handle" to "found a duplicate tag handle",
        "found incompatible YAML document" to "found an incompatible YAML version",
        "found a number which cannot represent a valid version" to "found an invalid YAML version",
        "expected alphabetic or numeric character" to "expected an alphabetic or numeric character",
        "expected chomping or indentation indicators" to "expected chomping or indentation indicators",
        "expected indentation indicator" to "expected an indentation indicator in the range 1-9",
        "expected a comment or a line break" to "expected a comment or a line break",
        "expected escape sequence" to "invalid escape sequence",
        "expected URI" to "invalid tag URI",
        "expected the node content" to "expected the node content",
        "expected <document start>" to "expected a document start",
        "expected <block end>" to "expected the end of a block",
        "expected ',' or ']'" to "expected ',' or ']'",
        "expected ',' or '}'" to "expected ',' or '}'",
        "expected a digit" to "expected a digit",
        "expected ' '" to "expected a space",
        "expected '!'" to "expected '!'",
        "expected '>'" to "expected '>'",
        "special characters are not allowed" to "special characters are not allowed",
        "DEL character" to "the DEL character is not allowed here",
        "unexpected character found" to "unexpected character",
        "Unexpected block chomping indicator" to "unexpected block chomping indicator",
    )

    fun reason(problem: String?): String {
        if (problem.isNullOrBlank()) return "malformed YAML"
        return KNOWN.firstOrNull { (prefix, _) -> problem.startsWith(prefix) }?.second ?: "malformed YAML"
    }

    /** 1-based line and column of the [codePointIndex]-th code point of [text], for errors that only carry an index. */
    fun position(text: String, codePointIndex: Int): Pair<Int, Int> {
        var line = 1
        var column = 1
        var index = 0
        var codePoints = 0
        while (index < text.length && codePoints < codePointIndex) {
            val char = text[index]
            index += if (char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) 2 else 1
            codePoints++
            if (char == '\n') {
                line++
                column = 1
            } else {
                column++
            }
        }
        return line to column
    }
}
