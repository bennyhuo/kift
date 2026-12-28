package com.bennyhuo.kift.bridge

/**
 * Lightweight, zero-PSI lexical scanner for Swift and Objective-C sources.
 * Properly skips line comments, nested block comments, raw/multiline strings,
 * and nested Swift string interpolations `\(...)`.
 */
object SourceScanner {
    enum class BridgeKind {
        FILE_FACADE,
        SHARED_OBJECT,
        COMPANION
    }

    enum class ObjCKind {
        PROTOCOL,
        CLASS,
        IMPLEMENTATION
    }

    data class SymbolOffset(val name: String, val offset: Int)

    data class BridgeCall(
        val owner: String,
        val ownerOffset: Int,
        val member: String,
        val memberOffset: Int,
        val kind: BridgeKind,
        val labels: List<String>
    ) {
        fun covers(offset: Int): Boolean =
            (offset >= memberOffset && offset < memberOffset + member.length) ||
                (offset >= ownerOffset && offset < ownerOffset + owner.length)
    }

    data class SwiftCaretContext(
        val identifier: String,
        val identifierOffset: Int,
        val owner: String?,
        val ownerOffset: Int,
        val bridgeKind: BridgeKind?,
        val callLabels: List<String>?,
        val isCall: Boolean
    )

    data class ObjCDecl(val kind: ObjCKind, val name: String, val offset: Int)

    data class ObjCCaretContext(val identifier: String, val identifierOffset: Int)

    enum class ObjCHeaderDeclKind {
        OBJC_PROTOCOL,
        OBJC_CLASS,
        OBJC_PROPERTY,
        OBJC_METHOD,
        C_SYMBOL
    }

    data class ObjCHeaderDeclAtCaret(
        val kind: ObjCHeaderDeclKind,
        val name: String,
        val ownerName: String? = null,
        val ownerKind: ObjCKind? = null,
        val isCategoryOwner: Boolean = false,
        val objcSelector: String? = null,
        val setterSelector: String? = null,
        val isClassMethod: Boolean = false
    )

    data class EnclosingCallable(
        val displayName: String,
        val shortName: String,
        val declOffset: Int
    )

    private enum class TokenKind {
        IDENT, DOT, LPAREN, RPAREN, COLON, COMMA, AT, SEMI, LBRACE, RBRACE, LANGLE, RANGLE, STRING, OTHER
    }

    private data class Token(val kind: TokenKind, val start: Int, val end: Int, val text: String) {
        fun identName(): String =
            if (text.length >= 2 && text.startsWith("`") && text.endsWith("`")) {
                text.substring(1, text.length - 1)
            } else {
                text
            }

        fun identOffset(): Int = if (text.startsWith("`")) start + 1 else start
    }

    private data class StringState(val hashes: Int, val multiline: Boolean, val parenDepth: Int)

    private val SWIFT_TYPE_MODIFIERS = setOf(
        "public", "open", "internal", "fileprivate", "private", "package",
        "final", "indirect", "nonisolated", "distributed", "dynamic"
    )

    private val C_EXPORT_MODIFIERS = setOf(
        "extern", "FOUNDATION_EXPORT", "FOUNDATION_EXTERN", "UIKIT_EXTERN", "CF_EXPORT", "OBJC_EXPORT"
    )

    private val C_ENUM_MACROS = setOf(
        "NS_ENUM", "NS_CLOSED_ENUM", "NS_OPTIONS", "NS_ERROR_ENUM", "CF_ENUM", "CF_CLOSED_ENUM", "CF_OPTIONS"
    )

    private val C_TRAILING_MACRO_NAMES = setOf(
        "NS_SWIFT_NAME", "CF_SWIFT_NAME", "API_AVAILABLE", "API_UNAVAILABLE", "API_DEPRECATED",
        "API_DEPRECATED_WITH_REPLACEMENT", "NS_AVAILABLE_IOS", "NS_DEPRECATED_IOS",
        "NS_ENUM_AVAILABLE_IOS", "__attribute__", "__OSX_AVAILABLE_STARTING", "SWIFT_NAME"
    )

    private val C_NULLABILITY_MODIFIERS = setOf(
        "nullable", "nonnull", "_Nullable", "_Nonnull", "__nullable", "__nonnull",
        "__unsafe_unretained", "__strong", "__weak", "__autoreleasing"
    )

    fun extractSwiftExports(text: CharSequence?): List<SymbolOffset> {
        if (text.isNullOrEmpty()) return emptyList()
        val tokens = tokenize(text, swift = true)
        val exports = mutableListOf<SymbolOffset>()
        var i = 0
        while (i + 5 < tokens.size) {
            if (tokens[i].kind != TokenKind.AT) {
                i++
                continue
            }
            val attr = tokens[i + 1]
            if (attr.kind != TokenKind.IDENT) {
                i++
                continue
            }
            val attrName = attr.identName()
            if (attrName != "_cdecl" && attrName != "cdecl") {
                i++
                continue
            }
            if (tokens[i + 2].kind != TokenKind.LPAREN || tokens[i + 3].kind != TokenKind.STRING) {
                i++
                continue
            }
            val symbol = unquoteString(tokens[i + 3].text)
            if (symbol.isNullOrEmpty()) {
                i++
                continue
            }
            // Scan forward past closing paren and modifiers/attributes until `func <name>`.
            for (j in i + 4 until tokens.size - 1) {
                val tk = tokens[j]
                if (tk.kind == TokenKind.LBRACE || tk.kind == TokenKind.SEMI) break
                if (tk.kind == TokenKind.IDENT && tk.identName() == "func") {
                    val fnName = tokens[j + 1]
                    if (fnName.kind == TokenKind.IDENT) {
                        exports.add(SymbolOffset(symbol, fnName.identOffset()))
                    }
                    break
                }
            }
            i++
        }
        return exports
    }

    fun extractSwiftBridgeCalls(text: CharSequence?): List<BridgeCall> {
        if (text.isNullOrEmpty()) return emptyList()
        val tokens = tokenize(text, swift = true)
        val calls = mutableListOf<BridgeCall>()
        for (i in tokens.indices) {
            parseBridgeCallAt(tokens, i)?.let { calls.add(it) }
        }
        return calls
    }

    fun extractSwiftContextAt(text: CharSequence?, offset: Int): SwiftCaretContext? {
        if (text == null || offset < 0 || offset >= text.length) return null
        val tokens = tokenize(text, swift = true)
        val idx = findTokenAt(tokens, offset)
        if (idx < 0) return null
        val target = tokens[idx]
        if (target.kind != TokenKind.IDENT) return null

        // Check if this identifier is the owner or member of a bridge call.
        for (start in maxOf(0, idx - 4)..idx) {
            val call = parseBridgeCallAt(tokens, start)
            if (call != null && call.covers(target.identOffset())) {
                return SwiftCaretContext(
                    identifier = target.identName(),
                    identifierOffset = target.identOffset(),
                    owner = call.owner,
                    ownerOffset = call.ownerOffset,
                    bridgeKind = call.kind,
                    callLabels = call.labels,
                    isCall = true
                )
            }
        }

        // Check simple `Owner.member(...)` or `Owner.member` pattern.
        if (idx >= 2 && tokens[idx - 1].kind == TokenKind.DOT && tokens[idx - 2].kind == TokenKind.IDENT) {
            val owner = tokens[idx - 2]
            var labels: List<String>? = null
            var isCall = false
            if (idx + 1 < tokens.size && tokens[idx + 1].kind == TokenKind.LPAREN) {
                labels = parseCallLabels(tokens, idx + 1)
                isCall = true
            }
            return SwiftCaretContext(
                identifier = target.identName(),
                identifierOffset = target.identOffset(),
                owner = owner.identName(),
                ownerOffset = owner.identOffset(),
                bridgeKind = null,
                callLabels = labels,
                isCall = isCall
            )
        }

        val isCall = idx + 1 < tokens.size && tokens[idx + 1].kind == TokenKind.LPAREN
        val labels = if (isCall) parseCallLabels(tokens, idx + 1) else null
        return SwiftCaretContext(
            identifier = target.identName(),
            identifierOffset = target.identOffset(),
            owner = null,
            ownerOffset = -1,
            bridgeKind = null,
            callLabels = labels,
            isCall = isCall
        )
    }

    fun extractSwiftObjCDeclarations(text: CharSequence?): List<ObjCDecl> {
        if (text.isNullOrEmpty()) return emptyList()
        val tokens = tokenize(text, swift = true)
        val decls = mutableListOf<ObjCDecl>()
        var i = 0
        while (i + 2 < tokens.size) {
            if (tokens[i].kind != TokenKind.AT) {
                i++
                continue
            }
            val attr = tokens[i + 1]
            if (attr.kind != TokenKind.IDENT || attr.identName() != "objc") {
                i++
                continue
            }

            var cursor = i + 2
            var explicitName: String? = null
            if (cursor < tokens.size && tokens[cursor].kind == TokenKind.LPAREN) {
                val close = findMatchingParen(tokens, cursor)
                if (close < 0) {
                    i++
                    continue
                }
                if (close > cursor + 1) {
                    val inside = tokens[cursor + 1]
                    if (inside.kind == TokenKind.IDENT) {
                        explicitName = inside.identName()
                    }
                }
                cursor = close + 1
            }

            while (cursor < tokens.size) {
                val tk = tokens[cursor]
                if (tk.kind == TokenKind.AT) {
                    cursor++
                    if (cursor < tokens.size && tokens[cursor].kind == TokenKind.IDENT) {
                        cursor++
                        if (cursor < tokens.size && tokens[cursor].kind == TokenKind.LPAREN) {
                            val close = findMatchingParen(tokens, cursor)
                            if (close < 0) break
                            cursor = close + 1
                        }
                    }
                } else if (tk.kind == TokenKind.IDENT && tk.identName() in SWIFT_TYPE_MODIFIERS) {
                    cursor++
                } else {
                    break
                }
            }

            if (cursor + 1 >= tokens.size) {
                i++
                continue
            }
            val kw = tokens[cursor]
            if (kw.kind != TokenKind.IDENT) {
                i++
                continue
            }
            val kind = when (kw.identName()) {
                "protocol" -> ObjCKind.PROTOCOL
                "class" -> ObjCKind.CLASS
                else -> null
            }
            if (kind == null) {
                i++
                continue
            }

            val name = tokens[cursor + 1]
            if (name.kind != TokenKind.IDENT) {
                i++
                continue
            }
            if (kind == ObjCKind.CLASS) {
                val after = name.identName()
                if (after == "func" || after == "var" || after == "let" || after == "subscript") {
                    i++
                    continue
                }
            }

            val swiftName = name.identName()
            if (!explicitName.isNullOrEmpty()) {
                decls.add(ObjCDecl(kind, explicitName, name.identOffset()))
                if (explicitName != swiftName) {
                    decls.add(ObjCDecl(kind, swiftName, name.identOffset()))
                }
            } else {
                decls.add(ObjCDecl(kind, swiftName, name.identOffset()))
            }
            i = cursor + 2
        }
        return decls
    }

    fun extractCSymbolDeclarations(text: CharSequence?): List<SymbolOffset> {
        if (text.isNullOrEmpty()) return emptyList()
        val tokens = tokenize(text, swift = false)
        val symbols = mutableListOf<SymbolOffset>()
        var i = 0
        while (i < tokens.size) {
            val tk = tokens[i]
            if (tk.kind != TokenKind.IDENT) {
                i++
                continue
            }
            val word = tk.identName()

            if (word in C_ENUM_MACROS && i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.LPAREN) {
                val close = findMatchingParen(tokens, i + 1)
                if (close > i + 1) {
                    lastIdentInRange(tokens, i + 2, close)?.let { enumName ->
                        symbols.add(SymbolOffset(enumName.identName(), enumName.identOffset()))
                    }
                    val brace = findTokenKindBefore(tokens, close + 1, TokenKind.LBRACE, TokenKind.SEMI)
                    if (brace >= 0) {
                        val closeBrace = findMatchingBrace(tokens, brace)
                        if (closeBrace > brace) {
                            collectEnumConstants(tokens, brace + 1, closeBrace, symbols)
                            i = closeBrace + 1
                            continue
                        }
                    }
                }
            }

            if (word == "typedef") {
                if (i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.IDENT
                    && tokens[i + 1].identName() in C_ENUM_MACROS
                ) {
                    i++
                    continue
                }
                val endIdx = skipTypedefAndCollect(tokens, i + 1, symbols)
                if (endIdx > i) {
                    i = endIdx + 1
                    continue
                }
            }

            if (word in C_EXPORT_MODIFIERS) {
                val semi = findSemiSkippingBracesAndParens(tokens, i + 1)
                if (semi > i + 1) {
                    extractExportedCSymbol(tokens, i + 1, semi)?.let { exported ->
                        symbols.add(SymbolOffset(exported.identName(), exported.identOffset()))
                    }
                    i = semi + 1
                    continue
                }
            }

            if (word == "static") {
                var cursor = i + 1
                while (cursor < tokens.size && tokens[cursor].kind == TokenKind.IDENT) {
                    val mod = tokens[cursor].identName()
                    if (mod == "static" || mod == "inline" || mod == "__inline" || mod == "__inline__" ||
                        mod == "const" || mod == "NS_INLINE"
                    ) {
                        cursor++
                    } else {
                        break
                    }
                }
                val endIdx = findStaticTerminator(tokens, cursor)
                if (endIdx > cursor) {
                    val terminator = tokens[endIdx]
                    if (terminator.kind == TokenKind.LBRACE) {
                        extractExportedCSymbol(tokens, cursor, endIdx)?.let { fn ->
                            symbols.add(SymbolOffset(fn.identName(), fn.identOffset()))
                        }
                    } else if (terminator.kind == TokenKind.SEMI) {
                        val eqIdx = findTopLevelTokenText(tokens, cursor, endIdx, "=")
                        if (eqIdx > cursor) {
                            extractLastDeclaredIdent(tokens, cursor, eqIdx)?.let { c ->
                                symbols.add(SymbolOffset(c.identName(), c.identOffset()))
                            }
                        }
                    }
                }
            }

            if ((word == "struct" || word == "enum")
                && i + 2 < tokens.size
                && tokens[i + 1].kind == TokenKind.IDENT
                && tokens[i + 2].kind == TokenKind.LBRACE
            ) {
                val name = tokens[i + 1]
                symbols.add(SymbolOffset(name.identName(), name.identOffset()))
            }
            i++
        }
        return symbols
    }

    fun findMemberOffsetInTypeBlock(
        text: CharSequence?,
        typeNameOffset: Int,
        objcSelector: String?,
        kotlinMemberName: String?,
        swift: Boolean
    ): Int {
        if (text == null || typeNameOffset < 0 || typeNameOffset >= text.length) return -1
        val firstSelectorPart = firstSelectorSegment(objcSelector)
        if (firstSelectorPart.isNullOrEmpty() && kotlinMemberName.isNullOrEmpty()) return -1

        val tokens = tokenize(text, swift)
        var startIdx = findTokenAt(tokens, typeNameOffset)
        if (startIdx < 0) startIdx = 0

        if (swift) {
            var openBrace = -1
            for (i in startIdx until tokens.size) {
                if (tokens[i].kind == TokenKind.LBRACE) {
                    openBrace = i
                    break
                }
            }
            if (openBrace < 0) return -1
            var depth = 1
            var i = openBrace + 1
            while (i + 1 < tokens.size && depth > 0) {
                val tk = tokens[i]
                when (tk.kind) {
                    TokenKind.LBRACE -> depth++
                    TokenKind.RBRACE -> depth--
                    TokenKind.IDENT if depth == 1 -> {
                        val kw = tk.identName()
                        if (kw == "func" || kw == "var" || kw == "let") {
                            val member = tokens[i + 1]
                            if (member.kind == TokenKind.IDENT
                                && matchesObjCMemberName(member.identName(), firstSelectorPart, kotlinMemberName)
                            ) {
                                return member.identOffset()
                            }
                        } else if (kw == "init"
                            && (kotlinMemberName == "init" || firstSelectorPart?.startsWith("init") == true)
                        ) {
                            return tk.identOffset()
                        }
                    }
                    else -> {}
                }
                i++
            }
            return -1
        }

        var blockEnd = tokens.size
        for (i in startIdx + 1 until tokens.size - 1) {
            if (tokens[i].kind == TokenKind.AT && tokens[i + 1].kind == TokenKind.IDENT) {
                val directive = tokens[i + 1].identName()
                if (directive == "end" || directive == "interface" || directive == "protocol" || directive == "implementation") {
                    blockEnd = i
                    break
                }
            }
        }

        var parenDepth = 0
        var braceDepth = 0
        var i = startIdx + 1
        while (i < blockEnd) {
            val tk = tokens[i]
            when (tk.kind) {
                TokenKind.LPAREN -> {
                    parenDepth++
                    i++
                    continue
                }
                TokenKind.RPAREN -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                    continue
                }
                TokenKind.LBRACE -> {
                    braceDepth++
                    i++
                    continue
                }
                TokenKind.RBRACE -> {
                    if (braceDepth > 0) braceDepth--
                    i++
                    continue
                }
                else -> {}
            }
            if (parenDepth != 0 || braceDepth != 0) {
                i++
                continue
            }

            if (tk.kind == TokenKind.AT && i + 1 < blockEnd
                && tokens[i + 1].kind == TokenKind.IDENT
                && tokens[i + 1].identName() == "property"
            ) {
                val semi = findTokenKindBefore(tokens, i + 2, TokenKind.SEMI, null)
                if (semi > i + 2 && semi <= blockEnd) {
                    var cursor = i + 2
                    var explicitGetter: String? = null
                    if (tokens[cursor].kind == TokenKind.LPAREN) {
                        val closeAttrs = findMatchingParen(tokens, cursor)
                        if (closeAttrs > cursor) {
                            explicitGetter = extractPropertyGetter(tokens, cursor + 1, closeAttrs)
                            cursor = closeAttrs + 1
                        }
                    }
                    val propName = extractLastDeclaredIdent(tokens, cursor, semi)
                    if (propName != null && (matchesObjCMemberName(propName.identName(), firstSelectorPart, kotlinMemberName)
                            || (explicitGetter != null && matchesObjCMemberName(explicitGetter, firstSelectorPart, kotlinMemberName)))
                    ) {
                        return propName.identOffset()
                    }
                    i = semi + 1
                    continue
                }
            } else if ((tk.text == "-" || tk.text == "+")
                && i + 1 < blockEnd
                && tokens[i + 1].kind == TokenKind.LPAREN
            ) {
                val closeRet = findMatchingParen(tokens, i + 1)
                if (closeRet > i + 1 && closeRet + 1 < blockEnd) {
                    val sel = tokens[closeRet + 1]
                    if (sel.kind == TokenKind.IDENT
                        && matchesObjCMemberName(sel.identName(), firstSelectorPart, kotlinMemberName)
                    ) {
                        return sel.identOffset()
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun firstSelectorSegment(selector: String?): String? {
        if (selector.isNullOrEmpty()) return null
        val colon = selector.indexOf(':')
        return if (colon >= 0) selector.substring(0, colon) else selector
    }

    private fun matchesObjCMemberName(
        candidate: String,
        firstSelectorPart: String?,
        kotlinMemberName: String?
    ): Boolean {
        if (!firstSelectorPart.isNullOrEmpty() && candidate == firstSelectorPart) return true
        if (!kotlinMemberName.isNullOrEmpty()) {
            if (candidate == kotlinMemberName) return true
            if (candidate.startsWith("is") && candidate.length > 2) {
                val unprefixed = Character.toLowerCase(candidate[2]) + candidate.substring(3)
                if (unprefixed == kotlinMemberName) return true
            }
            if (kotlinMemberName.startsWith("is") && kotlinMemberName.length > 2) {
                val unprefixed = Character.toLowerCase(kotlinMemberName[2]) + kotlinMemberName.substring(3)
                if (candidate == unprefixed) return true
            }
        }
        return false
    }

    private fun findStaticTerminator(tokens: List<Token>, start: Int): Int {
        var parenDepth = 0
        for (i in start until tokens.size) {
            when (tokens[i].kind) {
                TokenKind.LPAREN -> parenDepth++
                TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                TokenKind.LBRACE, TokenKind.SEMI -> if (parenDepth == 0) return i
                else -> {}
            }
        }
        return -1
    }

    private fun findTopLevelTokenText(tokens: List<Token>, start: Int, endExclusive: Int, target: String): Int {
        var parenDepth = 0
        var braceDepth = 0
        for (i in start until endExclusive) {
            val tk = tokens[i]
            when (tk.kind) {
                TokenKind.LPAREN -> parenDepth++
                TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                TokenKind.LBRACE -> braceDepth++
                TokenKind.RBRACE -> if (braceDepth > 0) braceDepth--
                else -> if (parenDepth == 0 && braceDepth == 0 && tk.text == target) return i
            }
        }
        return -1
    }

    private fun isTrailingCMacro(name: String): Boolean =
        name in C_TRAILING_MACRO_NAMES ||
            name.startsWith("API_") ||
            name.startsWith("NS_AVAILABLE") ||
            name.startsWith("NS_DEPRECATED") ||
            name.endsWith("_SWIFT_NAME")

    private fun extractDeclaredPropertyToken(tokens: List<Token>, start: Int, semiIdx: Int): Token? {
        val end = stripTrailingCAttributes(tokens, start, semiIdx)
        if (end <= start) return null
        if (tokens[end - 1].kind == TokenKind.RPAREN) {
            val openParams = findMatchingParenBackward(tokens, start, end - 1)
            if (openParams > start && tokens[openParams - 1].kind == TokenKind.RPAREN) {
                val openBlock = findMatchingParenBackward(tokens, start, openParams - 1)
                if (openBlock >= start) {
                    val isBlock = (openBlock + 1 until openParams - 1).any { tokens[it].text == "^" }
                    if (isBlock) {
                        lastIdentInRange(tokens, openBlock + 1, openParams - 1)?.let { return it }
                    }
                }
            }
        }
        return extractLastDeclaredIdent(tokens, start, end)
    }

    private fun extractPropertyAttribute(tokens: List<Token>, start: Int, endExclusive: Int, attrName: String): String? {
        for (i in start until endExclusive - 2) {
            val tk = tokens[i]
            if (tk.kind == TokenKind.IDENT && tk.identName() == attrName
                && tokens[i + 1].text == "="
                && tokens[i + 2].kind == TokenKind.IDENT
            ) {
                val value = tokens[i + 2].identName()
                val hasColon = i + 3 < endExclusive && tokens[i + 3].kind == TokenKind.COLON
                return if (hasColon) "$value:" else value
            }
        }
        return null
    }

    private fun isPropertyReadonly(tokens: List<Token>, start: Int, endExclusive: Int): Boolean {
        for (i in start until endExclusive) {
            val tk = tokens[i]
            if (tk.kind == TokenKind.IDENT && tk.identName() == "readonly") {
                return true
            }
        }
        return false
    }

    private fun extractPropertyGetter(tokens: List<Token>, start: Int, endExclusive: Int): String? =
        extractPropertyAttribute(tokens, start, endExclusive, "getter")

    private fun findMatchingParen(tokens: List<Token>, openIdx: Int): Int {
        var depth = 0
        for (i in openIdx until tokens.size) {
            if (tokens[i].kind == TokenKind.LPAREN) depth++
            else if (tokens[i].kind == TokenKind.RPAREN) {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    private fun findMatchingBrace(tokens: List<Token>, openIdx: Int): Int {
        var depth = 0
        for (i in openIdx until tokens.size) {
            if (tokens[i].kind == TokenKind.LBRACE) depth++
            else if (tokens[i].kind == TokenKind.RBRACE) {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    private fun findTokenKindBefore(
        tokens: List<Token>,
        start: Int,
        target: TokenKind,
        stopAt: TokenKind?
    ): Int {
        for (i in start until tokens.size) {
            val kind = tokens[i].kind
            if (kind == target) return i
            if (stopAt != null && kind == stopAt) return -1
        }
        return -1
    }

    private fun findSemiSkippingBracesAndParens(tokens: List<Token>, start: Int): Int {
        var parenDepth = 0
        var braceDepth = 0
        for (i in start until tokens.size) {
            when (tokens[i].kind) {
                TokenKind.LPAREN -> parenDepth++
                TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                TokenKind.LBRACE -> braceDepth++
                TokenKind.RBRACE -> if (braceDepth > 0) braceDepth--
                TokenKind.SEMI -> if (parenDepth == 0 && braceDepth == 0) return i
                else -> {}
            }
        }
        return -1
    }

    private fun lastIdentInRange(tokens: List<Token>, start: Int, endExclusive: Int): Token? {
        for (i in endExclusive - 1 downTo start) {
            if (tokens[i].kind == TokenKind.IDENT) return tokens[i]
        }
        return null
    }

    private fun collectEnumConstants(tokens: List<Token>, start: Int, closeBrace: Int, out: MutableList<SymbolOffset>) {
        var depth = 0
        var expectingConstant = true
        for (i in start until closeBrace) {
            val tk = tokens[i]
            when {
                tk.kind == TokenKind.LPAREN || tk.kind == TokenKind.LBRACE -> depth++
                tk.kind == TokenKind.RPAREN || tk.kind == TokenKind.RBRACE -> if (depth > 0) depth--
                depth == 0 && tk.kind == TokenKind.COMMA -> expectingConstant = true
                depth == 0 && expectingConstant && tk.kind == TokenKind.IDENT -> {
                    out.add(SymbolOffset(tk.identName(), tk.identOffset()))
                    expectingConstant = false
                }
            }
        }
    }

    private fun skipTypedefAndCollect(tokens: List<Token>, start: Int, out: MutableList<SymbolOffset>): Int {
        var braceDepth = 0
        var parenDepth = 0
        var lastTopBraceClose = -1
        for (i in start until tokens.size) {
            val kind = tokens[i].kind
            when {
                kind == TokenKind.LBRACE -> braceDepth++
                kind == TokenKind.RBRACE && braceDepth > 0 -> {
                    braceDepth--
                    if (braceDepth == 0) lastTopBraceClose = i
                }
                braceDepth == 0 && kind == TokenKind.LPAREN -> parenDepth++
                braceDepth == 0 && kind == TokenKind.RPAREN && parenDepth > 0 -> parenDepth--
                braceDepth == 0 && parenDepth == 0 && kind == TokenKind.SEMI -> {
                    if (i > start + 1 && tokens[start].kind == TokenKind.IDENT
                        && tokens[start].identName() in C_ENUM_MACROS
                    ) {
                        return i
                    }
                    if (lastTopBraceClose > start) {
                        if (tokens[start].kind == TokenKind.IDENT
                            && (tokens[start].identName() == "struct" || tokens[start].identName() == "enum")
                            && start + 2 < tokens.size
                            && tokens[start + 1].kind == TokenKind.IDENT
                            && tokens[start + 2].kind == TokenKind.LBRACE
                        ) {
                            val tag = tokens[start + 1]
                            out.add(SymbolOffset(tag.identName(), tag.identOffset()))
                        }
                        extractLastDeclaredIdent(tokens, lastTopBraceClose + 1, i)?.let { alias ->
                            out.add(SymbolOffset(alias.identName(), alias.identOffset()))
                        }
                        return i
                    }
                    extractExportedCSymbol(tokens, start, i)?.let { alias ->
                        out.add(SymbolOffset(alias.identName(), alias.identOffset()))
                    }
                    return i
                }
            }
        }
        return -1
    }

    private fun extractExportedCSymbol(tokens: List<Token>, start: Int, semiIdx: Int): Token? {
        val end = stripTrailingCAttributes(tokens, start, semiIdx)
        if (end <= start) return null
        if (tokens[end - 1].kind == TokenKind.RPAREN) {
            val open = findMatchingParenBackward(tokens, start, end - 1)
            if (open > start) {
                // Check for block / function-pointer typedef like `typedef void (^BlockName)(int);`
                if (open - 1 >= start && tokens[open - 1].kind == TokenKind.RPAREN) {
                    val nameOpen = findMatchingParenBackward(tokens, start, open - 1)
                    if (nameOpen >= start) {
                        lastIdentInRange(tokens, nameOpen + 1, open - 1)?.let { return it }
                    }
                }
                return extractLastDeclaredIdent(tokens, start, open)
            }
        }
        return extractLastDeclaredIdent(tokens, start, end)
    }

    private fun extractLastDeclaredIdent(tokens: List<Token>, start: Int, endExclusive: Int): Token? {
        val end = stripTrailingCAttributes(tokens, start, endExclusive)
        for (i in end - 1 downTo start) {
            val tk = tokens[i]
            if (tk.kind == TokenKind.IDENT && tk.identName() !in C_NULLABILITY_MODIFIERS) {
                return tk
            }
        }
        return null
    }

    private fun stripTrailingCAttributes(tokens: List<Token>, start: Int, endExclusive: Int): Int {
        var end = endExclusive
        while (end > start) {
            val last = tokens[end - 1]
            if (last.kind == TokenKind.IDENT && last.identName() in C_NULLABILITY_MODIFIERS) {
                end--
                continue
            }
            if (last.kind == TokenKind.RPAREN) {
                val open = findMatchingParenBackward(tokens, start, end - 1)
                if (open > start && tokens[open - 1].kind == TokenKind.IDENT) {
                    val macro = tokens[open - 1].identName()
                    if (macro in C_TRAILING_MACRO_NAMES
                        || macro.startsWith("API_")
                        || macro.startsWith("NS_AVAILABLE")
                        || macro.startsWith("NS_DEPRECATED")
                        || macro.endsWith("_SWIFT_NAME")
                    ) {
                        end = open - 1
                        continue
                    }
                }
            }
            break
        }
        return end
    }

    private fun findMatchingParenBackward(tokens: List<Token>, start: Int, closeIdx: Int): Int {
        var depth = 0
        for (i in closeIdx downTo start) {
            if (tokens[i].kind == TokenKind.RPAREN) depth++
            else if (tokens[i].kind == TokenKind.LPAREN) {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    fun extractObjCDeclarations(text: CharSequence?): List<ObjCDecl> {
        if (text.isNullOrEmpty()) return emptyList()
        val tokens = tokenize(text, swift = false)
        val decls = mutableListOf<ObjCDecl>()
        for (i in 0 until tokens.size - 2) {
            if (tokens[i].kind != TokenKind.AT) continue
            val kw = tokens[i + 1]
            if (kw.kind != TokenKind.IDENT) continue
            val kind = when (kw.identName()) {
                "protocol" -> ObjCKind.PROTOCOL
                "interface" -> ObjCKind.CLASS
                "implementation" -> ObjCKind.IMPLEMENTATION
                else -> null
            } ?: continue
            val name = tokens[i + 2]
            if (name.kind != TokenKind.IDENT) continue

            val nextIdx = i + 3
            if (kind == ObjCKind.PROTOCOL) {
                // Skip forward declarations like `@protocol Foo, Bar;`
                if (nextIdx < tokens.size && (tokens[nextIdx].kind == TokenKind.COMMA || tokens[nextIdx].kind == TokenKind.SEMI)) {
                    continue
                }
            } else {
                // Skip Objective-C categories like `@interface Foo (Category)`
                if (nextIdx < tokens.size && tokens[nextIdx].kind == TokenKind.LPAREN) {
                    continue
                }
            }
            decls.add(ObjCDecl(kind, name.identName(), name.identOffset()))
        }
        return decls
    }

    fun extractObjCContextAt(text: CharSequence?, offset: Int): ObjCCaretContext? {
        if (text == null || offset < 0 || offset >= text.length) return null
        val tokens = tokenize(text, swift = false)
        val idx = findTokenAt(tokens, offset)
        if (idx < 0) return null
        val target = tokens[idx]
        return if (target.kind == TokenKind.IDENT) ObjCCaretContext(target.identName(), target.identOffset()) else null
    }

    /**
     * Identifies an Objective-C or C declaration strictly when [offset] sits on the declaration's
     * own identifier (type name, property name, method selector label, or C symbol name).
     * Returns `null` for type references, parameter names, and other non-declaration tokens.
     */
    fun extractObjCHeaderDeclarationAt(text: CharSequence?, offset: Int): ObjCHeaderDeclAtCaret? {
        if (text == null || offset < 0 || offset >= text.length) return null
        val tokens = tokenize(text, swift = false)
        val idx = findTokenAt(tokens, offset)
        if (idx < 0) return null
        val target = tokens[idx]
        if (target.kind != TokenKind.IDENT) return null

        // Case 1: `@protocol Name` or `@interface Name` declaration name.
        if (idx >= 2 && tokens[idx - 2].kind == TokenKind.AT && tokens[idx - 1].kind == TokenKind.IDENT) {
            val directive = tokens[idx - 1].identName()
            val next = tokens.getOrNull(idx + 1)
            if (directive == "protocol") {
                if (next == null || (next.kind != TokenKind.COMMA && next.kind != TokenKind.SEMI)) {
                    val name = target.identName()
                    return ObjCHeaderDeclAtCaret(
                        kind = ObjCHeaderDeclKind.OBJC_PROTOCOL,
                        name = name,
                        ownerName = name,
                        ownerKind = ObjCKind.PROTOCOL
                    )
                }
                return null
            }
            if (directive == "interface") {
                if (next == null || next.kind != TokenKind.LPAREN) {
                    val name = target.identName()
                    return ObjCHeaderDeclAtCaret(
                        kind = ObjCHeaderDeclKind.OBJC_CLASS,
                        name = name,
                        ownerName = name,
                        ownerKind = ObjCKind.CLASS
                    )
                }
                return null
            }
        }

        // Case 2: `@property` or `-`/`+` method declared inside an enclosing `@protocol` / `@interface` block.
        val block = findEnclosingObjCHeaderBlock(tokens, idx)
        if (block != null) {
            val member = parseObjCHeaderMemberAt(tokens, block, idx)
            if (member != null) return member
            // Caret is inside a header block on a non-declaration token (e.g. a type reference); do not hijack it.
            return null
        }

        // Case 3: Top-level C symbol declaration (enum, enum constant, typedef, struct, exported/static inline/const).
        val targetOffset = target.identOffset()
        for (sym in extractCSymbolDeclarations(text)) {
            if (sym.offset == targetOffset) {
                return ObjCHeaderDeclAtCaret(
                    kind = ObjCHeaderDeclKind.C_SYMBOL,
                    name = sym.name
                )
            }
        }
        return null
    }

    private data class ObjCHeaderBlock(
        val ownerName: String,
        val ownerKind: ObjCKind,
        val isCategoryOwner: Boolean,
        val startIdx: Int,
        val endIdx: Int
    )

    private fun findEnclosingObjCHeaderBlock(tokens: List<Token>, caretIdx: Int): ObjCHeaderBlock? {
        var openBlock: ObjCHeaderBlock? = null
        var i = 0
        while (i < tokens.size) {
            if (tokens[i].kind == TokenKind.AT && i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.IDENT) {
                val directive = tokens[i + 1].identName()
                when (directive) {
                    "end" -> {
                        if (openBlock != null) {
                            val closed = openBlock.copy(endIdx = i)
                            if (caretIdx in closed.startIdx until closed.endIdx) return closed
                            openBlock = null
                        }
                    }

                    "protocol" -> {
                        if (i + 2 < tokens.size && tokens[i + 2].kind == TokenKind.IDENT) {
                            val next = tokens.getOrNull(i + 3)
                            if (next == null || (next.kind != TokenKind.COMMA && next.kind != TokenKind.SEMI)) {
                                if (openBlock != null) {
                                    val closed = openBlock.copy(endIdx = i)
                                    if (caretIdx in closed.startIdx until closed.endIdx) return closed
                                }
                                openBlock = ObjCHeaderBlock(
                                    ownerName = tokens[i + 2].identName(),
                                    ownerKind = ObjCKind.PROTOCOL,
                                    isCategoryOwner = false,
                                    startIdx = i + 3,
                                    endIdx = tokens.size
                                )
                            }
                        }
                    }

                    "interface" -> {
                        if (i + 2 < tokens.size && tokens[i + 2].kind == TokenKind.IDENT) {
                            if (openBlock != null) {
                                val closed = openBlock.copy(endIdx = i)
                                if (caretIdx in closed.startIdx until closed.endIdx) return closed
                            }
                            val nextIdx = i + 3
                            val isCat = nextIdx < tokens.size && tokens[nextIdx].kind == TokenKind.LPAREN
                            val bodyStart = if (isCat) {
                                val close = findMatchingParen(tokens, nextIdx)
                                if (close > nextIdx) close + 1 else nextIdx
                            } else {
                                nextIdx
                            }
                            openBlock = ObjCHeaderBlock(
                                ownerName = tokens[i + 2].identName(),
                                ownerKind = ObjCKind.CLASS,
                                isCategoryOwner = isCat,
                                startIdx = bodyStart,
                                endIdx = tokens.size
                            )
                        }
                    }
                }
            }
            i++
        }
        return openBlock?.takeIf { caretIdx in it.startIdx until it.endIdx }
    }

    private fun parseObjCHeaderMemberAt(
        tokens: List<Token>,
        block: ObjCHeaderBlock,
        caretIdx: Int
    ): ObjCHeaderDeclAtCaret? {
        var parenDepth = 0
        var braceDepth = 0
        var i = block.startIdx
        while (i < block.endIdx) {
            val tk = tokens[i]
            when (tk.kind) {
                TokenKind.LPAREN -> {
                    parenDepth++
                    i++
                    continue
                }
                TokenKind.RPAREN -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                    continue
                }
                TokenKind.LBRACE -> {
                    braceDepth++
                    i++
                    continue
                }
                TokenKind.RBRACE -> {
                    if (braceDepth > 0) braceDepth--
                    i++
                    continue
                }
                else -> {}
            }
            if (parenDepth != 0 || braceDepth != 0) {
                i++
                continue
            }

            if (tk.kind == TokenKind.AT && i + 1 < block.endIdx &&
                tokens[i + 1].kind == TokenKind.IDENT &&
                tokens[i + 1].identName() == "property"
            ) {
                val semi = findTokenKindBefore(tokens, i + 2, TokenKind.SEMI, null)
                if (semi > i + 2 && semi <= block.endIdx) {
                    if (caretIdx in i..semi) {
                        var cursor = i + 2
                        var explicitGetter: String? = null
                        var explicitSetter: String? = null
                        var readonly = false
                        if (tokens[cursor].kind == TokenKind.LPAREN) {
                            val closeAttrs = findMatchingParen(tokens, cursor)
                            if (closeAttrs > cursor) {
                                explicitGetter = extractPropertyAttribute(tokens, cursor + 1, closeAttrs, "getter")
                                explicitSetter = extractPropertyAttribute(tokens, cursor + 1, closeAttrs, "setter")
                                    ?.let { if (it.endsWith(":")) it else "$it:" }
                                readonly = isPropertyReadonly(tokens, cursor + 1, closeAttrs)
                                cursor = closeAttrs + 1
                            }
                        }
                        val propToken = extractDeclaredPropertyToken(tokens, cursor, semi) ?: return null
                        if (tokens[caretIdx].identOffset() != propToken.identOffset()) return null
                        val propName = propToken.identName()
                        val getterSel = explicitGetter ?: propName
                        val setterSel = if (readonly) {
                            null
                        } else {
                            explicitSetter ?: "set${propName.replaceFirstChar { it.uppercaseChar() }}:"
                        }
                        return ObjCHeaderDeclAtCaret(
                            kind = ObjCHeaderDeclKind.OBJC_PROPERTY,
                            name = propName,
                            ownerName = block.ownerName,
                            ownerKind = block.ownerKind,
                            isCategoryOwner = block.isCategoryOwner,
                            objcSelector = getterSel,
                            setterSelector = setterSel
                        )
                    }
                    i = semi + 1
                    continue
                }
            } else if ((tk.text == "-" || tk.text == "+") &&
                i + 1 < block.endIdx &&
                tokens[i + 1].kind == TokenKind.LPAREN
            ) {
                val closeRet = findMatchingParen(tokens, i + 1)
                if (closeRet > i + 1 && closeRet + 1 < block.endIdx) {
                    val methodEnd = findMethodTerminator(tokens, closeRet + 1, block.endIdx)
                    if (caretIdx in i..methodEnd) {
                        val selectorTokens = ArrayList<Token>()
                        var firstIdent: Token? = null
                        var mParen = 0
                        var k = closeRet + 1
                        while (k < methodEnd) {
                            val mt = tokens[k]
                            when (mt.kind) {
                                TokenKind.LPAREN -> mParen++
                                TokenKind.RPAREN -> if (mParen > 0) mParen--
                                TokenKind.IDENT if mParen == 0 -> {
                                    if (isTrailingCMacro(mt.identName()) &&
                                        k + 1 < methodEnd &&
                                        tokens[k + 1].kind == TokenKind.LPAREN
                                    ) {
                                        break
                                    }
                                    if (k + 1 < methodEnd && tokens[k + 1].kind == TokenKind.COLON) {
                                        selectorTokens.add(mt)
                                    } else if (selectorTokens.isEmpty() && firstIdent == null) {
                                        firstIdent = mt
                                    }
                                }
                                else -> {}
                            }
                            k++
                        }
                        val isUnary = selectorTokens.isEmpty()
                        val effectiveTokens = if (isUnary) listOfNotNull(firstIdent) else selectorTokens
                        if (effectiveTokens.none { it.identOffset() == tokens[caretIdx].identOffset() }) {
                            return null
                        }
                        val fullSelector = if (isUnary) {
                            effectiveTokens.first().identName()
                        } else {
                            effectiveTokens.joinToString("") { "${it.identName()}:" }
                        }
                        return ObjCHeaderDeclAtCaret(
                            kind = ObjCHeaderDeclKind.OBJC_METHOD,
                            name = effectiveTokens.first().identName(),
                            ownerName = block.ownerName,
                            ownerKind = block.ownerKind,
                            isCategoryOwner = block.isCategoryOwner,
                            objcSelector = fullSelector,
                            isClassMethod = tk.text == "+"
                        )
                    }
                    i = methodEnd + 1
                    continue
                }
            }
            i++
        }
        return null
    }

    private fun findMethodTerminator(tokens: List<Token>, start: Int, endExclusive: Int): Int {
        var parenDepth = 0
        for (i in start until endExclusive) {
            when (tokens[i].kind) {
                TokenKind.LPAREN -> parenDepth++
                TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                TokenKind.SEMI, TokenKind.LBRACE -> if (parenDepth == 0) return i
                else -> {}
            }
        }
        return endExclusive
    }

    /**
     * Finds the innermost enclosing Swift type/function/computed-property or Objective-C method
     * declaration containing [offset], ignoring closures, comments, and string literals.
     */
    fun findEnclosingAppleCallable(
        text: CharSequence?,
        offset: Int,
        isSwift: Boolean = true
    ): EnclosingCallable? {
        if (text.isNullOrEmpty() || offset < 0 || offset > text.length) return null
        val tokens = tokenize(text, swift = isSwift)
        return if (isSwift) {
            findEnclosingSwiftCallable(tokens, offset)
        } else {
            findEnclosingObjCCallable(tokens, offset)
        }
    }

    private fun findEnclosingSwiftCallable(tokens: List<Token>, offset: Int): EnclosingCallable? {
        data class BraceFrame(
            val isType: Boolean,
            val isCallable: Boolean,
            val isFunction: Boolean,
            val name: String,
            val declOffset: Int
        )

        val stack = ArrayDeque<BraceFrame>()
        for (i in tokens.indices) {
            val tk = tokens[i]
            if (tk.start > offset) break
            when (tk.kind) {
                TokenKind.LBRACE -> {
                    val header = classifySwiftBraceHeader(tokens, i)
                    stack.addLast(
                        BraceFrame(
                            isType = header?.first == true,
                            isCallable = header?.first == false,
                            isFunction = header?.second == true,
                            name = header?.third?.first.orEmpty(),
                            declOffset = header?.third?.second ?: tk.start
                        )
                    )
                }

                TokenKind.RBRACE -> {
                    if (stack.isNotEmpty() && tk.end <= offset) {
                        stack.removeLast()
                    }
                }

                else -> Unit
            }
        }

        val callableIdx = stack.indexOfLast { it.isCallable }
        if (callableIdx >= 0) {
            val callable = stack[callableIdx]
            val typeNames = stack.subList(0, callableIdx).filter { it.isType && it.name.isNotEmpty() }.map { it.name }
            val qualifiedShort = if (callable.isFunction) "${callable.name}()" else callable.name
            val display = if (typeNames.isEmpty()) qualifiedShort else "${typeNames.joinToString(".")}.$qualifiedShort"
            return EnclosingCallable(displayName = display, shortName = callable.name, declOffset = callable.declOffset)
        }

        val typeIdx = stack.indexOfLast { it.isType }
        if (typeIdx >= 0) {
            val typeNames = stack.subList(0, typeIdx + 1).filter { it.isType && it.name.isNotEmpty() }.map { it.name }
            if (typeNames.isNotEmpty()) {
                val frame = stack[typeIdx]
                return EnclosingCallable(
                    displayName = typeNames.joinToString("."),
                    shortName = frame.name,
                    declOffset = frame.declOffset
                )
            }
        }
        return null
    }

    /**
     * Returns `(isType, isFunction, name to declOffset)` if `tokens[braceIdx]` opens a Swift type
     * or callable member declaration, or `null` for closure literals and control-flow blocks.
     */
    private fun classifySwiftBraceHeader(
        tokens: List<Token>,
        braceIdx: Int
    ): Triple<Boolean, Boolean, Pair<String, Int>>? {
        if (braceIdx <= 0) return null
        val prev = tokens[braceIdx - 1]
        if (prev.kind == TokenKind.COLON || prev.text == "=") return null

        var parenDepth = 0
        var angleDepth = 0
        var bracketDepth = 0
        var topTokensSeen = 0
        var j = braceIdx - 1
        while (j >= 0 && topTokensSeen < 32) {
            val tk = tokens[j]
            when {
                tk.kind == TokenKind.RPAREN -> parenDepth++
                tk.kind == TokenKind.LPAREN -> {
                    if (parenDepth > 0) parenDepth-- else break
                }

                tk.text == "]" -> bracketDepth++
                tk.text == "[" -> {
                    if (bracketDepth > 0) bracketDepth-- else break
                }

                tk.kind == TokenKind.RANGLE -> angleDepth++
                tk.kind == TokenKind.LANGLE -> {
                    if (angleDepth > 0) angleDepth--
                }

                parenDepth == 0 && bracketDepth == 0 && angleDepth == 0 -> {
                    if (tk.kind == TokenKind.LBRACE || tk.kind == TokenKind.RBRACE || tk.kind == TokenKind.SEMI) {
                        break
                    }
                    if (tk.text == "=") break
                    topTokensSeen++
                    if (tk.kind == TokenKind.IDENT) {
                        val kw = tk.identName()
                        if (kw in SWIFT_CONTROL_FLOW_KEYWORDS) break
                        if (kw in SWIFT_CONTAINER_KEYWORDS) {
                            val nameTok = findFirstIdentInHeader(tokens, j + 1, braceIdx) ?: return null
                            return Triple(true, false, nameTok.identName() to nameTok.identOffset())
                        }
                        if (kw == "func") {
                            val nameTok = findFirstIdentInHeader(tokens, j + 1, braceIdx) ?: return null
                            return Triple(false, true, nameTok.identName() to nameTok.identOffset())
                        }
                        if (kw == "init" || kw == "deinit" || kw == "subscript") {
                            return Triple(false, kw != "subscript", kw to tk.identOffset())
                        }
                        if (kw == "var" || kw == "let") {
                            val nameTok = findFirstIdentInHeader(tokens, j + 1, braceIdx) ?: return null
                            return Triple(false, false, nameTok.identName() to nameTok.identOffset())
                        }
                    }
                }
            }
            j--
        }
        return null
    }

    private fun findFirstIdentInHeader(tokens: List<Token>, start: Int, end: Int): Token? {
        for (i in start until end) {
            if (tokens[i].kind == TokenKind.IDENT) return tokens[i]
        }
        return null
    }

    private fun findEnclosingObjCCallable(tokens: List<Token>, offset: Int): EnclosingCallable? {
        data class ObjcFrame(val callable: EnclosingCallable?)

        val stack = ArrayDeque<ObjcFrame>()
        var currentClass: String? = null
        var i = 0
        while (i < tokens.size) {
            val tk = tokens[i]
            if (tk.start > offset) break
            if (stack.isEmpty() && tk.kind == TokenKind.AT && i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.IDENT) {
                val directive = tokens[i + 1].identName()
                if (directive == "implementation" && i + 2 < tokens.size && tokens[i + 2].kind == TokenKind.IDENT) {
                    currentClass = tokens[i + 2].identName()
                } else if (directive == "end") {
                    currentClass = null
                }
            }

            when (tk.kind) {
                TokenKind.LBRACE -> {
                    val parsed = if (stack.isEmpty()) parseObjCMethodHeader(tokens, i, currentClass) else null
                    stack.addLast(ObjcFrame(parsed))
                }

                TokenKind.RBRACE -> {
                    if (stack.isNotEmpty() && tk.end <= offset) {
                        stack.removeLast()
                    }
                }

                else -> Unit
            }
            i++
        }

        return stack.lastOrNull { it.callable != null }?.callable
    }

    private fun parseObjCMethodHeader(
        tokens: List<Token>,
        braceIdx: Int,
        currentClass: String?
    ): EnclosingCallable? {
        var j = braceIdx - 1
        var signIdx = -1
        while (j >= 0) {
            val tk = tokens[j]
            if (tk.kind == TokenKind.SEMI || tk.kind == TokenKind.RBRACE || tk.kind == TokenKind.LBRACE) break
            if (tk.kind == TokenKind.AT && j + 1 < tokens.size && tokens[j + 1].kind == TokenKind.IDENT) {
                val kw = tokens[j + 1].identName()
                if (kw == "implementation" || kw == "end" || kw == "interface") break
            }
            if ((tk.text == "-" || tk.text == "+") && j + 1 < braceIdx && tokens[j + 1].kind == TokenKind.LPAREN) {
                signIdx = j
                break
            }
            j--
        }
        if (signIdx < 0) return null

        val sign = tokens[signIdx].text
        // Skip return type `(...)` right after `-` / `+`.
        var k = signIdx + 1
        var depth = 0
        while (k < braceIdx) {
            when (tokens[k].kind) {
                TokenKind.LPAREN -> depth++
                TokenKind.RPAREN -> {
                    depth--
                    if (depth == 0) {
                        k++
                        break
                    }
                }
                else -> Unit
            }
            k++
        }

        val selectorParts = ArrayList<String>()
        var firstIdent: Token? = null
        var parenDepth = 0
        while (k < braceIdx) {
            val tk = tokens[k]
            when (tk.kind) {
                TokenKind.LPAREN -> parenDepth++
                TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                TokenKind.IDENT -> {
                    if (parenDepth == 0) {
                        if (k + 1 < braceIdx && tokens[k + 1].kind == TokenKind.COLON) {
                            if (firstIdent == null) firstIdent = tk
                            selectorParts.add("${tk.identName()}:")
                        } else if (selectorParts.isEmpty() && firstIdent == null) {
                            firstIdent = tk
                        }
                    }
                }
                else -> Unit
            }
            k++
        }
        val decl = firstIdent ?: return null
        val selector = if (selectorParts.isNotEmpty()) selectorParts.joinToString("") else decl.identName()
        val display = if (currentClass != null) "$sign[$currentClass $selector]" else "$sign$selector"
        return EnclosingCallable(displayName = display, shortName = selector, declOffset = decl.identOffset())
    }

    private fun parseBridgeCallAt(tokens: List<Token>, i: Int): BridgeCall? {
        if (i + 2 >= tokens.size) return null
        val owner = tokens[i]
        if (owner.kind != TokenKind.IDENT || tokens[i + 1].kind != TokenKind.DOT) return null
        val second = tokens[i + 2]
        if (second.kind != TokenKind.IDENT) return null

        // Avoid matching chained member access like `foo.BarKt.baz()` where owner itself has a leading dot.
        if (i > 0 && tokens[i - 1].kind == TokenKind.DOT) return null

        val secondName = second.identName()
        val member: Token
        val callOpenIdx: Int
        val kind: BridgeKind

        if ((secondName == "shared" || secondName == "companion")
            && i + 4 < tokens.size
            && tokens[i + 3].kind == TokenKind.DOT
            && tokens[i + 4].kind == TokenKind.IDENT
        ) {
            member = tokens[i + 4]
            callOpenIdx = i + 5
            kind = if (secondName == "shared") BridgeKind.SHARED_OBJECT else BridgeKind.COMPANION
        } else if (owner.identName().endsWith("Kt")) {
            member = second
            callOpenIdx = i + 3
            kind = BridgeKind.FILE_FACADE
        } else {
            return null
        }

        if (callOpenIdx >= tokens.size) return null
        val afterMember = tokens[callOpenIdx]
        var labels: List<String>? = null
        if (afterMember.kind == TokenKind.LPAREN) {
            labels = parseCallLabels(tokens, callOpenIdx) ?: return null
        } else if (afterMember.kind != TokenKind.LBRACE) {
            return null
        }

        return BridgeCall(
            owner = owner.identName(),
            ownerOffset = owner.identOffset(),
            member = member.identName(),
            memberOffset = member.identOffset(),
            kind = kind,
            labels = labels ?: emptyList()
        )
    }

    private fun parseCallLabels(tokens: List<Token>, openParenIndex: Int): List<String>? {
        if (openParenIndex >= tokens.size || tokens[openParenIndex].kind != TokenKind.LPAREN) {
            return null
        }
        var depth = 1
        val labels = mutableListOf<String>()
        var expectingArgStart = true
        var i = openParenIndex + 1
        while (i < tokens.size && depth > 0) {
            val t = tokens[i]
            when (t.kind) {
                TokenKind.LPAREN -> {
                    if (depth == 1 && expectingArgStart) {
                        labels.add("_")
                        expectingArgStart = false
                    }
                    depth++
                }
                TokenKind.RPAREN -> {
                    depth--
                    if (depth == 0) {
                        if (i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.LBRACE) {
                            return null
                        }
                        return labels
                    }
                }
                TokenKind.LBRACE -> {
                    if (depth == 1 && expectingArgStart) {
                        labels.add("_")
                        expectingArgStart = false
                    }
                    depth++
                }
                TokenKind.RBRACE -> if (depth > 1) depth--
                TokenKind.COMMA -> if (depth == 1) expectingArgStart = true
                else -> {
                    if (depth == 1 && expectingArgStart) {
                        if (t.kind == TokenKind.IDENT && i + 1 < tokens.size && tokens[i + 1].kind == TokenKind.COLON) {
                            labels.add(t.identName())
                        } else {
                            labels.add("_")
                        }
                        expectingArgStart = false
                    }
                }
            }
            i++
        }
        return null
    }

    private fun findTokenAt(tokens: List<Token>, offset: Int): Int {
        var lo = 0
        var hi = tokens.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val t = tokens[mid]
            when {
                offset < t.start -> hi = mid - 1
                offset >= t.end -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    private fun unquoteString(raw: String?): String? {
        if (raw == null || raw.length < 2) return null
        var hashes = 0
        while (hashes < raw.length && raw[hashes] == '#') hashes++
        if (hashes * 2 + 2 > raw.length) return null
        if (raw[hashes] != '"' || raw[raw.length - hashes - 1] != '"') return null
        val inner = raw.substring(hashes + 1, raw.length - hashes - 1)
        return if ("\\(" in inner) null else inner
    }

    private fun tokenize(text: CharSequence, swift: Boolean): List<Token> {
        val len = text.length
        val tokens = mutableListOf<Token>()
        val interpStack = ArrayDeque<StringState>()
        var i = 0
        while (i < len) {
            val c = text[i]
            if (Character.isWhitespace(c)) {
                i++
                continue
            }
            // Line comment
            if (c == '/' && i + 1 < len && text[i + 1] == '/') {
                i += 2
                while (i < len && text[i] != '\n' && text[i] != '\r') i++
                continue
            }
            // Block comment (nested in Swift)
            if (c == '/' && i + 1 < len && text[i + 1] == '*') {
                i += 2
                var depth = 1
                while (i < len && depth > 0) {
                    if (swift && text[i] == '/' && i + 1 < len && text[i + 1] == '*') {
                        depth++
                        i += 2
                    } else if (text[i] == '*' && i + 1 < len && text[i + 1] == '/') {
                        depth--
                        i += 2
                    } else {
                        i++
                    }
                }
                continue
            }
            // String literals
            if (swift && (c == '"' || c == '#')) {
                var hashes = 0
                var p = i
                while (p < len && text[p] == '#') {
                    hashes++
                    p++
                }
                if (p < len && text[p] == '"') {
                    val multiline = p + 2 < len && text[p + 1] == '"' && text[p + 2] == '"'
                    val start = i
                    i = p + if (multiline) 3 else 1
                    i = scanSwiftStringSegment(text, i, hashes, multiline, interpStack, tokens, start)
                    continue
                }
            } else if (!swift && (c == '"' || (c == '@' && i + 1 < len && text[i + 1] == '"'))) {
                val start = i
                i += if (c == '@') 2 else 1
                while (i < len) {
                    val sc = text[i]
                    if (sc == '\n' || sc == '\r') break
                    if (sc == '\\' && i + 1 < len) {
                        i += 2
                    } else if (sc == '"') {
                        i++
                        break
                    } else {
                        i++
                    }
                }
                tokens.add(Token(TokenKind.STRING, start, i, text.subSequence(start, i).toString()))
                continue
            }

            // Backticked Swift identifier: `repeat`
            if (swift && c == '`') {
                var end = i + 1
                while (end < len && text[end] != '`' && text[end] != '\n' && text[end] != '\r') {
                    end++
                }
                if (end < len && text[end] == '`') {
                    end++
                    tokens.add(Token(TokenKind.IDENT, i, end, text.subSequence(i, end).toString()))
                    i = end
                    continue
                }
            }

            if (isIdentStart(c)) {
                val start = i++
                while (i < len && isIdentPart(text[i])) i++
                tokens.add(Token(TokenKind.IDENT, start, i, text.subSequence(start, i).toString()))
                continue
            }

            if (interpStack.isNotEmpty()) {
                val top = interpStack.last()
                if (c == '(') {
                    interpStack.removeLast()
                    interpStack.addLast(StringState(top.hashes, top.multiline, top.parenDepth + 1))
                } else if (c == ')') {
                    if (top.parenDepth <= 1) {
                        interpStack.removeLast()
                        i++
                        i = scanSwiftStringSegment(text, i, top.hashes, top.multiline, interpStack, tokens, -1)
                        continue
                    } else {
                        interpStack.removeLast()
                        interpStack.addLast(StringState(top.hashes, top.multiline, top.parenDepth - 1))
                    }
                }
            }

            val kind = when (c) {
                '.' -> TokenKind.DOT
                '(' -> TokenKind.LPAREN
                ')' -> TokenKind.RPAREN
                ':' -> TokenKind.COLON
                ',' -> TokenKind.COMMA
                '@' -> TokenKind.AT
                ';' -> TokenKind.SEMI
                '{' -> TokenKind.LBRACE
                '}' -> TokenKind.RBRACE
                '<' -> TokenKind.LANGLE
                '>' -> TokenKind.RANGLE
                else -> TokenKind.OTHER
            }
            tokens.add(Token(kind, i, i + 1, c.toString()))
            i++
        }
        return tokens
    }

    private fun scanSwiftStringSegment(
        text: CharSequence,
        startCursor: Int,
        hashes: Int,
        multiline: Boolean,
        interpStack: ArrayDeque<StringState>,
        tokens: MutableList<Token>,
        literalStart: Int
    ): Int {
        var cursor = startCursor
        val len = text.length
        while (cursor < len) {
            val c = text[cursor]
            if (!multiline && (c == '\n' || c == '\r')) {
                if (literalStart >= 0) {
                    tokens.add(Token(TokenKind.STRING, literalStart, cursor, text.subSequence(literalStart, cursor).toString()))
                }
                return cursor
            }
            if (matchesClosingQuote(text, cursor, hashes, multiline)) {
                cursor += (if (multiline) 3 else 1) + hashes
                if (literalStart >= 0) {
                    tokens.add(Token(TokenKind.STRING, literalStart, cursor, text.subSequence(literalStart, cursor).toString()))
                }
                return cursor
            }
            if (c == '\\' && matchesHashes(text, cursor + 1, hashes)) {
                val afterHashes = cursor + 1 + hashes
                if (afterHashes < len && text[afterHashes] == '(') {
                    interpStack.addLast(StringState(hashes, multiline, 1))
                    return afterHashes + 1
                }
                cursor = minOf(afterHashes + 1, len)
                continue
            }
            cursor++
        }
        if (literalStart >= 0) {
            tokens.add(Token(TokenKind.STRING, literalStart, cursor, text.subSequence(literalStart, cursor).toString()))
        }
        return cursor
    }

    private fun matchesHashes(text: CharSequence, start: Int, count: Int): Boolean {
        if (start + count > text.length) return false
        for (i in 0 until count) {
            if (text[start + i] != '#') return false
        }
        return true
    }

    private fun matchesClosingQuote(text: CharSequence, pos: Int, hashes: Int, multiline: Boolean): Boolean {
        val quotes = if (multiline) 3 else 1
        if (pos + quotes + hashes > text.length) return false
        for (q in 0 until quotes) {
            if (text[pos + q] != '"') return false
        }
        return matchesHashes(text, pos + quotes, hashes)
    }

    private val SWIFT_CONTAINER_KEYWORDS = setOf(
        "struct", "class", "enum", "actor", "protocol", "extension"
    )

    private val SWIFT_CONTROL_FLOW_KEYWORDS = setOf(
        "if", "else", "for", "while", "repeat", "switch", "case", "default",
        "guard", "do", "catch", "defer", "return", "throw"
    )

    private fun isIdentStart(c: Char): Boolean = Character.isLetter(c) || c == '_'
    private fun isIdentPart(c: Char): Boolean = Character.isLetterOrDigit(c) || c == '_'
}
