package com.bennyhuo.kift.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

class KotlinMemoryLayoutTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun pythonInspectObjectLayoutProducesExactOffsetsPaddingObjCAssocAndContainerStats() {
        val cacheDir = temp.root.toPath().toRealPath().resolve("layout-py-test")
        val scriptPath = LldbDapConfigBuilder.extractBundledKotlinLldbScript(cacheDir)!!

        val driver = """
            import importlib.util, json, struct

            spec = importlib.util.spec_from_file_location("kmp_kotlin_lldb", r"$scriptPath")
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)

            class Mem:
                def __init__(self, base=0x20000):
                    self.base = base
                    self.buf = bytearray(0x6000)
                    self.cursor = 0x100
                def alloc(self, size, align=8):
                    self.cursor = (self.cursor + align - 1) & ~(align - 1)
                    off = self.cursor
                    self.cursor += size
                    return self.base + off
                def write(self, addr, data):
                    off = addr - self.base
                    self.buf[off:off+len(data)] = data
                def write_ptr(self, addr, val): self.write(addr, struct.pack("<Q", val))
                def write_i32(self, addr, val): self.write(addr, struct.pack("<i", val))
                def write_u32(self, addr, val): self.write(addr, struct.pack("<I", val))
                def write_u8(self, addr, val): self.write(addr, struct.pack("<B", val))
                def cstr(self, text):
                    b = text.encode("utf-8") + b"\x00"
                    a = self.alloc(len(b), 1)
                    self.write(a, b)
                    return a
                def read(self, addr, size):
                    off = addr - self.base
                    if off < 0 or off + size > len(self.buf):
                        return None
                    return bytes(self.buf[off:off+size])

            class FakeErr:
                def __init__(self, ok=True): self._ok = ok
                def Success(self): return self._ok

            class FakeSym:
                def __init__(self, name, addr=0): self._name, self._addr = name, addr
                def IsValid(self): return bool(self._name)
                def GetName(self): return self._name
                def GetStartAddress(self): return self
                def GetLoadAddress(self, _t): return self._addr
                def GetSymbol(self): return self

            class FakeProcess:
                def __init__(self, mem): self.mem = mem
                def IsValid(self): return True
                def GetUniqueID(self): return 99
                def GetStopID(self): return 1
                def GetAddressByteSize(self): return 8
                def ReadMemory(self, addr, size, err):
                    d = self.mem.read(addr, size)
                    if d is None:
                        err._ok = False
                        return b""
                    return d
                def ReadPointerFromMemory(self, addr, err):
                    d = self.mem.read(addr, 8)
                    if d is None:
                        err._ok = False
                        return 0
                    return struct.unpack("<Q", d)[0]
                def ReadCStringFromMemory(self, addr, max_len, err):
                    d = self.mem.read(addr, min(max_len, len(self.mem.buf) - (addr - self.mem.base)))
                    if not d:
                        err._ok = False
                        return ""
                    nul = d.find(b"\x00")
                    return (d[:nul] if nul >= 0 else d).decode("utf-8")

            class FakeTarget:
                def __init__(self, process, symbols):
                    self.process = process
                    self.symbols = symbols
                def GetProcess(self): return self.process
                def ResolveLoadAddress(self, addr): return FakeSym(self.symbols.get(addr, ""), addr)
                def FindSymbols(self, name):
                    for addr, sym in self.symbols.items():
                        if sym == name: return [FakeSym(sym, addr)]
                    return []

            mem = Mem()
            symbols = {}

            def make_type(sym_name, fields=None, elem_rt=None, instance_size=None, super_tip=0):
                tip = mem.alloc(48)
                ext = mem.alloc(32)
                mem.write_ptr(tip, tip)
                mem.write_ptr(tip + 8, ext)
                mem.write_u32(tip + 16, 0x01)
                if instance_size is not None:
                    mem.write_i32(tip + 20, instance_size)
                if super_tip:
                    mem.write_ptr(tip + 24, super_tip)
                if elem_rt is not None:
                    mem.write_i32(ext, -elem_rt)
                else:
                    fields = fields or []
                    mem.write_i32(ext, len(fields))
                    if fields:
                        offs = mem.alloc(4 * len(fields), 4)
                        types = mem.alloc(len(fields), 1)
                        names = mem.alloc(8 * len(fields), 8)
                        for i, (fn, fo, frt) in enumerate(fields):
                            mem.write_i32(offs + i * 4, fo)
                            mem.write_u8(types + i, frt)
                            mem.write_ptr(names + i * 8, mem.cstr(fn))
                        mem.write_ptr(ext + 8, offs)
                        mem.write_ptr(ext + 16, types)
                        mem.write_ptr(ext + 24, names)
                symbols[tip] = sym_name
                return tip

            any_tip = make_type("kclass:kotlin.Any", [], instance_size=8)
            str_tip = make_type("kclass:kotlin.String", [], instance_size=16)
            obj_arr_tip = make_type("kclass:kotlin.Array", elem_rt=mod.RT_OBJECT)
            list_tip = make_type("kclass:kotlin.collections.ArrayList", [
                ("backing", 8, mod.RT_OBJECT),
                ("offset", 16, mod.RT_INT32),
                ("length", 20, mod.RT_INT32),
            ], instance_size=24, super_tip=any_tip)
            user_tip = make_type("kclass:com.example.Profile", [
                ("flag", 8, mod.RT_BOOLEAN),       # +8 (1B) -> 3B padding (+9..+12)
                ("age", 12, mod.RT_INT32),         # +12 (4B)
                ("name", 16, mod.RT_OBJECT),       # +16 (8B)
                ("score", 24, mod.RT_INT8),        # +24 (1B) -> 7B trailing padding (+25..+32)
            ], instance_size=32, super_tip=any_tip)

            # Fake Objective-C associated object in memory.
            objc_meta_cls = mem.alloc(16); mem.write_ptr(objc_meta_cls, objc_meta_cls)
            objc_cls = mem.alloc(16); mem.write_ptr(objc_cls, objc_meta_cls)
            symbols[objc_cls] = "OBJC_CLASS_${'$'}_MyObjCDelegate"
            objc_obj = mem.alloc(32); mem.write_ptr(objc_obj, objc_cls)
            objc_cls_name_cstr = mem.cstr("MyObjCDelegate")

            str1 = mem.alloc(16); mem.write_ptr(str1, str_tip)
            buf_addr = mem.alloc(128, 1)

            # Build Profile instance with ExtraObjectData pointing to objc_obj.
            prof = mem.alloc(32)
            extra = mem.alloc(32)
            mem.write_ptr(extra, user_tip)       # +0 typeInfo_
            mem.write_ptr(extra + 8, prof)       # +8 baseObject_
            mem.write_ptr(extra + 16, objc_obj)  # +16 associatedObject_

            mem.write_ptr(prof, extra | 0x2)     # ExtraObjectData + GC tag bits 0b10
            mem.write_u8(prof + 8, 1)            # flag = true
            mem.write_i32(prof + 12, 29)         # age = 29
            mem.write_ptr(prof + 16, str1)       # name = "Benny"
            mem.write_u8(prof + 24, 7)           # score = 7

            class FakeIvar:
                def __init__(self, n, t, v): self._n, self._t, self._v = n, t, v
                def IsValid(self): return True
                def GetName(self): return self._n
                def GetTypeName(self): return self._t
                def GetSummary(self): return None
                def GetValue(self): return self._v

            class FakeIdVal:
                def IsValid(self): return True
                def GetError(self): return FakeErr(True)
                def GetDynamicValue(self, _m): return self
                def GetObjectDescription(self): return "<MyObjCDelegate: 0x20abc; tag=99>"
                def GetSummary(self): return None
                def GetNumChildren(self): return 1
                def GetChildAtIndex(self, idx): return FakeIvar("_tag", "NSInteger", "99")

            def fake_eval(_target, expr):
                class V:
                    def __init__(self, u=0, s=0): self._u, self._s = u, s
                    def GetError(self): return FakeErr(True)
                    def GetValueAsUnsigned(self, _d=0): return self._u
                    def GetValueAsSigned(self, _d=0): return self._s
                if "Konan_DebugBuffer()" in expr: return V(u=buf_addr)
                if "Konan_DebugBufferSize()" in expr: return V(s=128)
                if "Konan_DebugObjectToUtf8Array" in expr:
                    b = b"Benny"
                    mem.write(buf_addr, b + b"\x00")
                    return V(s=len(b))
                if "object_getClassName" in expr:
                    return V(u=objc_cls_name_cstr)
                if expr.startswith("(id)"):
                    return FakeIdVal()
                return V()

            class _FakeLldb:
                SBError = FakeErr
                eDynamicCanRunTarget = 1

            mod.lldb = _FakeLldb
            mod._evaluate_fast = fake_eval

            proc = FakeProcess(mem)
            target = FakeTarget(proc, symbols)
            cache = mod.get_process_cache(proc)

            report = mod.inspect_object_layout(target, proc, cache, prof)
            print("__KIFT_LAYOUT_JSON_BEGIN__")
            print(json.dumps(report))
            print("__KIFT_LAYOUT_JSON_END__")

            # Also verify Kotlin/Native 2.x ExtraObjectData layout where +0x08 is flags_ (not baseObject_)
            # and associatedObject_ sits at +0x18.
            prof_kn2 = mem.alloc(32)
            extra_kn2 = mem.alloc(48)
            mem.write_ptr(extra_kn2, user_tip)       # +0x00 typeInfo_
            mem.write_u32(extra_kn2 + 8, 0x03)       # +0x08 flags_ (NOT baseObject_)
            mem.write_ptr(extra_kn2 + 16, prof_kn2)  # +0x10 baseObject_
            mem.write_ptr(extra_kn2 + 24, objc_obj)  # +0x18 associatedObject_
            mem.write_ptr(prof_kn2, extra_kn2 | 0x2)
            mem.write_u8(prof_kn2 + 8, 1)
            mem.write_i32(prof_kn2 + 12, 31)
            mem.write_ptr(prof_kn2 + 16, str1)
            mem.write_u8(prof_kn2 + 24, 9)
            kn2_report = mod.inspect_object_layout(target, proc, cache, prof_kn2)
            assert kn2_report["associatedObjC"] is not None, f"Expected ObjC assoc in K/N 2.x layout: {kn2_report}"
            assert kn2_report["associatedObjC"]["className"] == "MyObjCDelegate"

            # Also verify ArrayList backing stats.
            arr = mem.alloc(16 + 8 * 8)
            mem.write_ptr(arr, obj_arr_tip)
            mem.write_u32(arr + 8, 8)
            mem.write_ptr(arr + 16, str1)
            lst = mem.alloc(24)
            mem.write_ptr(lst, list_tip)
            mem.write_ptr(lst + 8, arr)
            mem.write_i32(lst + 16, 0)
            mem.write_i32(lst + 20, 1)
            lst_report = mod.inspect_object_layout(target, proc, cache, lst)
            assert lst_report["containerStats"]["usedCount"] == 1
            assert lst_report["containerStats"]["capacity"] == 8
            assert lst_report["containerStats"]["wastedBytes"] == 7 * 8
        """.trimIndent()

        val proc = ProcessBuilder("/usr/bin/env", "python3", "-c", driver)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("python3 timed out", proc.waitFor(10, TimeUnit.SECONDS))
        assertEquals("Python layout script failed:\n$output", 0, proc.exitValue())

        val parsed = KotlinMemoryLayoutReport.parseFromLldbOutput(output).getOrThrow()
        assertEquals("com.example.Profile", parsed.qualifiedName)
        assertEquals("kotlin.Any", parsed.superTypeName)
        assertEquals(2, parsed.gcTagBits)
        assertTrue(parsed.hasExtraObjectData)
        assertEquals(32, parsed.totalSize)
        assertEquals(8, parsed.headerSize)
        assertEquals(14, parsed.payloadSize) // 1 + 4 + 8 + 1
        assertEquals(10, parsed.paddingSize) // 3 internal + 7 trailing

        // Verify Objective-C associatedObject_ was confirmed and parsed with class + description + ivars.
        val objc = parsed.associatedObjC
        assertNotNull(objc)
        assertEquals("MyObjCDelegate", objc!!.className)
        assertEquals("<MyObjCDelegate: 0x20abc; tag=99>", objc.description)
        assertEquals(1, objc.ivars.size)
        assertEquals("_tag", objc.ivars[0].name)
        assertEquals("99", objc.ivars[0].value)

        // Verify exact field offsets & values in segment list.
        val byName = parsed.segments.associateBy { it.name }
        assertEquals(8, byName["flag"]!!.offset)
        assertEquals("true", byName["flag"]!!.value)
        assertEquals(12, byName["age"]!!.offset)
        assertEquals("29", byName["age"]!!.value)
        assertEquals(16, byName["name"]!!.offset)
        assertEquals("\"Benny\"", byName["name"]!!.value)
        assertTrue(byName["name"]!!.isGcRef)
        assertNotNull(byName["name"]!!.childAddress)

        // Verify Hex dump and plain text formatting.
        val hexDump = KotlinMemoryLayoutReport.formatHexDump(parsed.rawHex, parsed.address)
        assertTrue(hexDump.contains("+0000"))
        assertTrue(hexDump.contains("+0010"))
        val plain = KotlinMemoryLayoutReport.formatPlainTextReport(parsed)
        assertTrue(plain.contains("Associated ObjC Object: MyObjCDelegate"))
        assertTrue(plain.contains("Padding: 10 B"))
    }

    @Test
    fun reportsErrorsCleanlyForInvalidOrErrorPayloads() {
        val errPayload = """
            ${KotlinMemoryLayoutReport.JSON_BEGIN}
            {"error": "Null object pointer (0x0)."}
            ${KotlinMemoryLayoutReport.JSON_END}
        """.trimIndent()
        val res = KotlinMemoryLayoutReport.parseFromLldbOutput(errPayload)
        assertTrue(res.isFailure)
        assertFalse(res.exceptionOrNull()?.message.isNullOrBlank())

        val nonJsonErr = KotlinMemoryLayoutReport.parseFromLldbOutput(
            "error: 'kift-layout' is not a valid command."
        )
        assertTrue(nonJsonErr.isFailure)
        assertTrue(
            nonJsonErr.exceptionOrNull()?.message.orEmpty().contains("not a valid command")
        )
    }

    @Test
    fun allPluginXmlIconsExistOnClasspath() {
        val pluginXmlStream = requireNotNull(
            javaClass.classLoader.getResourceAsStream("META-INF/plugin.xml")
        ) { "META-INF/plugin.xml must be on test classpath" }
        val xml = pluginXmlStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val iconRefs = Regex("""icon="([^"]+)"""").findAll(xml).map { it.groupValues[1] }.toList()
        assertTrue("Expected icon attributes in plugin.xml", iconRefs.isNotEmpty())

        for (iconRef in iconRefs) {
            if (iconRef.startsWith("AllIcons.")) {
                val parts = iconRef.removePrefix("AllIcons.").split(".")
                var cls: Class<*> = Class.forName("com.intellij.icons.AllIcons")
                for (nested in parts.dropLast(1)) {
                    cls = cls.declaredClasses.firstOrNull { it.simpleName == nested }
                        ?: throw AssertionError("Icon holder class not found for '$iconRef' (missing '$nested')")
                }
                val fieldName = parts.last()
                val field = cls.fields.firstOrNull { it.name == fieldName }
                    ?: throw AssertionError("Icon field '$fieldName' not found on ${cls.name} for '$iconRef'")
                assertNotNull("Icon '$iconRef' resolved to null", field.get(null))
            } else if (iconRef.startsWith("/")) {
                val res = javaClass.getResource(iconRef)
                assertNotNull("Bundled icon resource '$iconRef' not found on classpath", res)
            }
        }
    }

    @Test
    fun pythonLayoutDegradesGracefullyWithoutExtendedInfoAndHandlesEdgeCases() {
        val cacheDir = temp.root.toPath().toRealPath().resolve("layout-edge-py-test")
        val scriptPath = LldbDapConfigBuilder.extractBundledKotlinLldbScript(cacheDir)!!

        val driver = """
            import importlib.util, json, struct

            spec = importlib.util.spec_from_file_location("kmp_kotlin_lldb", r"$scriptPath")
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)

            class Mem:
                def __init__(self, base=0x30000):
                    self.base = base
                    self.buf = bytearray(0x4000)
                    self.cursor = 0x100
                def alloc(self, size, align=8):
                    self.cursor = (self.cursor + align - 1) & ~(align - 1)
                    off = self.cursor
                    self.cursor += size
                    return self.base + off
                def write(self, addr, data):
                    off = addr - self.base
                    self.buf[off:off+len(data)] = data
                def write_ptr(self, addr, val): self.write(addr, struct.pack("<Q", val))
                def write_i32(self, addr, val): self.write(addr, struct.pack("<i", val))
                def write_u32(self, addr, val): self.write(addr, struct.pack("<I", val))
                def read(self, addr, size):
                    off = addr - self.base
                    if off < 0 or off + size > len(self.buf):
                        return None
                    return bytes(self.buf[off:off+size])

            class FakeErr:
                def __init__(self, ok=True, msg=""):
                    self._ok = ok
                    self._msg = msg
                def Success(self): return self._ok
                def GetCString(self): return self._msg

            class FakeSym:
                def __init__(self, name, addr=0): self._name, self._addr = name, addr
                def IsValid(self): return bool(self._name)
                def GetName(self): return self._name
                def GetStartAddress(self): return self
                def GetLoadAddress(self, _t): return self._addr
                def GetSymbol(self): return self

            class FakeProcess:
                def __init__(self, mem): self.mem = mem
                def IsValid(self): return True
                def GetUniqueID(self): return 101
                def GetStopID(self): return 1
                def GetAddressByteSize(self): return 8
                def ReadMemory(self, addr, size, err):
                    d = self.mem.read(addr, size)
                    if d is None:
                        err._ok = False
                        return b""
                    return d
                def ReadPointerFromMemory(self, addr, err):
                    d = self.mem.read(addr, 8)
                    if d is None:
                        err._ok = False
                        return 0
                    return struct.unpack("<Q", d)[0]
                def ReadCStringFromMemory(self, addr, max_len, err):
                    # Simulate LLDB raising UnicodeDecodeError on invalid UTF-8 bytes.
                    d = self.mem.read(addr, min(max_len, 16))
                    if d and b"\xff" in d:
                        raise UnicodeDecodeError("utf-8", d, 0, 1, "invalid start byte")
                    if not d:
                        err._ok = False
                        return ""
                    nul = d.find(b"\x00")
                    return (d[:nul] if nul >= 0 else d).decode("utf-8")

            class FakeTarget:
                def __init__(self, process, symbols):
                    self.process = process
                    self.symbols = symbols
                def GetProcess(self): return self.process
                def ResolveLoadAddress(self, addr): return FakeSym(self.symbols.get(addr, ""), addr)
                def FindSymbols(self, name): return []

            class FakeResult:
                def __init__(self): self.out = ""
                def PutCString(self, s):
                    # Verify strictly ASCII-encodable output (never fails on surrogates).
                    s.encode("utf-8")
                    self.out += s

            mem = Mem()
            symbols = {}

            # 1. Object whose TypeInfo has NULL extendedInfo_ (e.g. release/prebuilt klib).
            no_ext_tip = mem.alloc(48)
            mem.write_ptr(no_ext_tip, no_ext_tip)   # self pointer
            mem.write_ptr(no_ext_tip + 8, 0)        # extendedInfo_ == NULL
            mem.write_u32(no_ext_tip + 16, 0x01)    # flags_
            mem.write_i32(no_ext_tip + 20, 40)      # instanceSize_ = 40 B
            symbols[no_ext_tip] = "kclass:com.danceui.PrebuiltNode"

            # ExtraObjectData whose typeInfo_ also carries low tag bit 0x1.
            extra = mem.alloc(32)
            mem.write_ptr(extra, no_ext_tip | 0x1)
            obj = mem.alloc(40)
            mem.write_ptr(obj, extra | 0x2)

            # 2. Array without extendedInfo_ (instanceSize_ = -4 -> IntArray).
            arr_tip = mem.alloc(48)
            mem.write_ptr(arr_tip, arr_tip)
            mem.write_ptr(arr_tip + 8, 0)
            mem.write_i32(arr_tip + 20, -4)
            symbols[arr_tip] = "kclass:kotlin.IntArray"
            arr = mem.alloc(32)
            mem.write_ptr(arr, arr_tip)
            mem.write_u32(arr + 8, 2)
            mem.write_i32(arr + 16, 111)
            mem.write_i32(arr + 20, 222)

            # 3. Non-UTF-8 CString safety check.
            bad_str = mem.alloc(16, 1)
            mem.write(bad_str, b"hi\xff\xfe!\x00")

            class _FakeLldb:
                SBError = FakeErr
            mod.lldb = _FakeLldb

            proc = FakeProcess(mem)
            target = FakeTarget(proc, symbols)
            cache = mod.get_process_cache(proc)

            # Verify non-UTF-8 cstring does not raise.
            decoded_bad = mod._read_cstring(proc, bad_str)
            assert decoded_bad is not None and decoded_bad.startswith("hi"), f"Unexpected cstring: {decoded_bad!r}"

            # Verify object without ExtendedTypeInfo degrades gracefully.
            rep = mod.inspect_object_layout(target, proc, cache, obj)
            assert "error" not in rep, f"Unexpected error: {rep}"
            assert rep["qualifiedName"] == "com.danceui.PrebuiltNode"
            assert rep["totalSize"] == 40
            assert rep["paddingSize"] == 0
            assert rep["payloadSize"] == 32
            assert any("no ExtendedTypeInfo" in s["name"] for s in rep["segments"])

            # Verify IntArray without ExtendedTypeInfo still inspects elements.
            arr_rep = mod.inspect_object_layout(target, proc, cache, arr)
            assert "error" not in arr_rep, f"Unexpected array error: {arr_rep}"
            assert arr_rep["arrayCount"] == 2
            seg_vals = {s["name"]: s["value"] for s in arr_rep["segments"]}
            assert seg_vals["[0]"] == "111"
            assert seg_vals["[1]"] == "222"

            # Verify _emit_layout_json safely handles lone UTF-16 surrogates & CJK characters.
            res = FakeResult()
            mod._emit_layout_json(res, {"qualifiedName": "中文\ud800测试"})
            assert "__KIFT_LAYOUT_JSON_BEGIN__" in res.out
            assert "__KIFT_LAYOUT_JSON_END__" in res.out

            # Verify _strip_var_addr_suffix cleans shadowed LLDB variable names.
            assert mod._strip_var_addr_suffix("${'$'}composer @ 0x000000016d171a00") == "${'$'}composer"
            assert mod._strip_var_addr_suffix("snapshot") == "snapshot"

            # Verify kift_layout_command resolves GetValueForVariablePath and reports eval errors explicitly.
            class FakeVal:
                def __init__(self, valid, addr=0, err_msg=None):
                    self._valid = valid
                    self._addr = addr
                    self._err = FakeErr(err_msg is None, err_msg or "")
                def IsValid(self): return self._valid
                def GetError(self): return self._err
                def GetNonSyntheticValue(self): return self
                def GetValueAsUnsigned(self, _d=0): return self._addr

            class FakeFrame:
                def IsValid(self): return True
                def FindVariable(self, name):
                    return FakeVal(True, obj) if name == "${'$'}composer" else FakeVal(False)
                def GetValueForVariablePath(self, path):
                    return FakeVal(True, arr) if path == "node->items" else FakeVal(False)
                def EvaluateExpression(self, expr, _opts):
                    return FakeVal(True, 0, f"use of undeclared identifier '{expr}'")

            class FakeThread:
                def GetSelectedFrame(self): return FakeFrame()

            proc.GetSelectedThread = lambda: FakeThread()

            class FakeDebugger:
                def GetSelectedTarget(self): return target

            r1 = FakeResult()
            mod.kift_layout_command(FakeDebugger(), "${'$'}composer @ 0x16d171a00", r1, {})
            assert "com.danceui.PrebuiltNode" in r1.out, f"Expected shadowed var resolution: {r1.out}"

            r2 = FakeResult()
            mod.kift_layout_command(FakeDebugger(), "node->items", r2, {})
            assert "kotlin.IntArray" in r2.out, f"Expected variable path resolution: {r2.out}"

            r3 = FakeResult()
            mod._fast_expression_options = lambda: None
            mod.kift_layout_command(FakeDebugger(), "missing_var", r3, {})
            assert "undeclared identifier" in r3.out, f"Expected explicit error message: {r3.out}"

            print("EDGE_LAYOUT_OK")
        """.trimIndent()

        val proc = ProcessBuilder("/usr/bin/env", "python3", "-c", driver)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("python3 timed out", proc.waitFor(10, TimeUnit.SECONDS))
        assertEquals("Python edge layout test failed:\n$output", 0, proc.exitValue())
        assertTrue(output.contains("EDGE_LAYOUT_OK"))
    }
}
