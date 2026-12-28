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
    }
}
