package com.sebialex.agent.obd.profile

/**
 * Tiny arithmetic evaluator for profile formulas like `A*0.25-40` or `(A*256+B)/4-40`.
 * Supports the response bytes A, B, C, D, numbers, + - * / ( ) and unary minus. No eval, no
 * reflection: a ~60-line recursive-descent parser, so untrusted contributor JSON can never
 * execute anything.
 */
object ObdFormula {

    fun compile(expression: String): (DoubleArray) -> Double {
        val tokens = Lexer(expression).tokenize()
        val parser = Parser(tokens)
        val ast = parser.parseExpression()
        parser.expectEnd()
        return { bytes -> ast.eval(bytes) }
    }

    private sealed interface Node {
        fun eval(bytes: DoubleArray): Double
    }

    private data class Num(val v: Double) : Node {
        override fun eval(bytes: DoubleArray) = v
    }

    private data class ByteRef(val index: Int) : Node {
        override fun eval(bytes: DoubleArray) = bytes.getOrElse(index) { 0.0 }
    }

    private data class Bin(val op: Char, val l: Node, val r: Node) : Node {
        override fun eval(bytes: DoubleArray) = when (op) {
            '+' -> l.eval(bytes) + r.eval(bytes)
            '-' -> l.eval(bytes) - r.eval(bytes)
            '*' -> l.eval(bytes) * r.eval(bytes)
            '/' -> l.eval(bytes) / r.eval(bytes)
            else -> throw IllegalArgumentException("bad op $op")
        }
    }

    private data class Neg(val n: Node) : Node {
        override fun eval(bytes: DoubleArray) = -n.eval(bytes)
    }

    private class Lexer(private val src: String) {
        private var i = 0
        fun tokenize(): List<Any> {
            val out = ArrayList<Any>()
            while (i < src.length) {
                val c = src[i]
                when {
                    c.isWhitespace() -> i++
                    c in "+-*/()" -> { out.add(c); i++ }
                    c in 'A'..'D' -> { out.add(ByteRef(c - 'A')); i++ }
                    c.isDigit() || c == '.' -> {
                        val start = i
                        while (i < src.length && (src[i].isDigit() || src[i] == '.')) i++
                        val num = src.substring(start, i).toDoubleOrNull()
                            ?: throw IllegalArgumentException("bad number in formula: $src")
                        out.add(Num(num))
                    }
                    else -> throw IllegalArgumentException("bad character '$c' in formula: $src")
                }
            }
            return out
        }
    }

    private class Parser(private val tokens: List<Any>) {
        private var pos = 0
        fun expectEnd() {
            if (pos != tokens.size) throw IllegalArgumentException("unexpected token in formula")
        }

        fun parseExpression(): Node {
            var left = parseTerm()
            while (pos < tokens.size && (tokens[pos] == '+' || tokens[pos] == '-')) {
                val op = tokens[pos] as Char
                pos++
                left = Bin(op, left, parseTerm())
            }
            return left
        }

        private fun parseTerm(): Node {
            var left = parseFactor()
            while (pos < tokens.size && (tokens[pos] == '*' || tokens[pos] == '/')) {
                val op = tokens[pos] as Char
                pos++
                left = Bin(op, left, parseFactor())
            }
            return left
        }

        private fun parseFactor(): Node {
            if (pos >= tokens.size) throw IllegalArgumentException("formula ended unexpectedly")
            val t = tokens[pos]
            return when {
                t == '-' -> { pos++; Neg(parseFactor()) }
                t == '+' -> { pos++; parseFactor() }
                t == '(' -> {
                    pos++
                    val e = parseExpression()
                    if (pos >= tokens.size || tokens[pos] != ')') {
                        throw IllegalArgumentException("missing ) in formula")
                    }
                    pos++
                    e
                }
                t is Num -> { pos++; t }
                t is ByteRef -> { pos++; t }
                else -> throw IllegalArgumentException("bad token in formula")
            }
        }
    }
}
