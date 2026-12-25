package com.shadow.agent.llm

/**
 * GBNF grammar that forces the local model to emit exactly one agent action
 * as a single JSON object and nothing else.
 *
 * The grammar is enforced inside the llama.cpp sampler, so malformed JSON
 * cannot be produced even by a small 1B-3B quantized model. Every rule
 * referenced here is defined in this same grammar, and [ROOT_RULE] is the
 * start symbol passed to the native grammar sampler.
 */
object AgentGrammar {

    const val ROOT_RULE: String = "root"

    val GBNF: String = """
        root ::= "{" ws "\"thought\"" ws ":" ws string ws "," ws "\"action\"" ws ":" ws action ws "," ws "\"target_id\"" ws ":" ws target-id ws "," ws "\"text\"" ws ":" ws string ws "," ws "\"direction\"" ws ":" ws direction ws "}"
        action ::= "\"TAP\"" | "\"LONG_PRESS\"" | "\"TYPE\"" | "\"SWIPE\"" | "\"SCROLL\"" | "\"OPEN_APP\"" | "\"BACK\"" | "\"HOME\"" | "\"WAIT\"" | "\"DONE\""
        direction ::= "\"UP\"" | "\"DOWN\"" | "\"LEFT\"" | "\"RIGHT\"" | "\"NONE\""
        target-id ::= "-"? ([0-9] | [1-9] [0-9]{0,9})
        string ::= "\"" ([^"\\\x7F\x00-\x1F] | "\\" (["\\bfnrt] | "u" [0-9a-fA-F]{4}))* "\""
        ws ::= | " " | "\n" [ \t]{0,20}
    """.trimIndent()
}
