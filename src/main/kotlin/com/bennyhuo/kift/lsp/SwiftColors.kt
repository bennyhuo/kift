package com.bennyhuo.kift.lsp

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import org.jetbrains.kotlin.idea.highlighter.KotlinHighlightingColors

/**
 * Color keys used for Swift fallback highlighting, LSP semantic tokens, and KMP bridge call sites.
 */
object SwiftColors {
    val KEYWORD: TextAttributesKey = key("KEYWORD", DefaultLanguageHighlighterColors.KEYWORD)
    val ATTRIBUTE: TextAttributesKey = key("ATTRIBUTE", DefaultLanguageHighlighterColors.METADATA)
    val STRING: TextAttributesKey = key("STRING", DefaultLanguageHighlighterColors.STRING)
    val NUMBER: TextAttributesKey = key("NUMBER", DefaultLanguageHighlighterColors.NUMBER)
    val LINE_COMMENT: TextAttributesKey = key("LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
    val BLOCK_COMMENT: TextAttributesKey = key("BLOCK_COMMENT", DefaultLanguageHighlighterColors.BLOCK_COMMENT)
    val DOC_COMMENT: TextAttributesKey = key("DOC_COMMENT", DefaultLanguageHighlighterColors.DOC_COMMENT)
    val TYPE: TextAttributesKey = key("TYPE", DefaultLanguageHighlighterColors.CLASS_NAME)
    val FUNCTION: TextAttributesKey = key("FUNCTION", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION)
    val CALL: TextAttributesKey = key("CALL", DefaultLanguageHighlighterColors.FUNCTION_CALL)
    val PROPERTY: TextAttributesKey = key("PROPERTY", DefaultLanguageHighlighterColors.INSTANCE_FIELD)
    val KOTLIN_TYPE: TextAttributesKey = key("KOTLIN_TYPE", KotlinHighlightingColors.CLASS)
    val KOTLIN_FUNCTION: TextAttributesKey = key("KOTLIN_FUNCTION", DefaultLanguageHighlighterColors.STATIC_METHOD)

    private fun key(name: String, fallback: TextAttributesKey): TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("KIFT_SWIFT_$name", fallback)
}
