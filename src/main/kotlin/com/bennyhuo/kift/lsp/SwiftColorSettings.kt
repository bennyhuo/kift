package com.bennyhuo.kift.lsp

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.PlainSyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import javax.swing.Icon

/**
 * Color scheme configuration page for Swift semantic tokens and KMP bridge symbols.
 */
class SwiftColorSettings : ColorSettingsPage {
    override fun getDisplayName(): String = "Swift (Kift)"

    override fun getIcon(): Icon = SwiftFileType.icon

    override fun getHighlighter(): SyntaxHighlighter = PlainSyntaxHighlighter()

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = ATTRIBUTE_DESCRIPTORS

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = HIGHLIGHTING_TAGS

    override fun getDemoText(): String = DEMO_TEXT

    private companion object {
        private val ATTRIBUTE_DESCRIPTORS = arrayOf(
            AttributesDescriptor("Keyword", SwiftColors.KEYWORD),
            AttributesDescriptor("Attribute and macro", SwiftColors.ATTRIBUTE),
            AttributesDescriptor("String", SwiftColors.STRING),
            AttributesDescriptor("Number", SwiftColors.NUMBER),
            AttributesDescriptor("Comments//Line", SwiftColors.LINE_COMMENT),
            AttributesDescriptor("Comments//Block", SwiftColors.BLOCK_COMMENT),
            AttributesDescriptor("Comments//Documentation", SwiftColors.DOC_COMMENT),
            AttributesDescriptor("Type name", SwiftColors.TYPE),
            AttributesDescriptor("Function declaration", SwiftColors.FUNCTION),
            AttributesDescriptor("Function call", SwiftColors.CALL),
            AttributesDescriptor("Property and parameter", SwiftColors.PROPERTY),
            AttributesDescriptor("Kotlin bridge//Object or file class", SwiftColors.KOTLIN_TYPE),
            AttributesDescriptor("Kotlin bridge//Function or property", SwiftColors.KOTLIN_FUNCTION)
        )

        private val HIGHLIGHTING_TAGS = mapOf(
            "kw" to SwiftColors.KEYWORD,
            "attr" to SwiftColors.ATTRIBUTE,
            "str" to SwiftColors.STRING,
            "num" to SwiftColors.NUMBER,
            "line" to SwiftColors.LINE_COMMENT,
            "block" to SwiftColors.BLOCK_COMMENT,
            "doc" to SwiftColors.DOC_COMMENT,
            "type" to SwiftColors.TYPE,
            "func" to SwiftColors.FUNCTION,
            "call" to SwiftColors.CALL,
            "prop" to SwiftColors.PROPERTY,
            "ktType" to SwiftColors.KOTLIN_TYPE,
            "ktFunc" to SwiftColors.KOTLIN_FUNCTION
        )

        private val DEMO_TEXT = """
            <kw>import</kw> SwiftUI

            <doc>/// A SwiftUI view that opens a shared Kotlin controller.</doc>
            <kw>struct</kw> <type>ContentView</type>: <type>View</type> {
                <attr>@State</attr> <kw>private var</kw> <prop>title</prop> = <str>"Demos"</str>
                <kw>var</kw> <prop>body</prop>: <kw>some</kw> <type>View</type> {
                    <type>Text</type>(<prop>title</prop>).<call>padding</call>(<num>16</num>)
                }

                <line>// Call Kotlin through its exported object.</line>
                <kw>func</kw> <func>openDemo</func>() {
                    <ktType>DemoFactory</ktType>.shared.<ktFunc>createController</ktFunc>()
                }
            }
            <block>/* End of preview. */</block>
        """.trimIndent() + "\n"
    }
}
