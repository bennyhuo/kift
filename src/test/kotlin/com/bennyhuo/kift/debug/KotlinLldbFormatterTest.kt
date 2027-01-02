package com.bennyhuo.kift.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class KotlinLldbFormatterTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun extractsBundledKotlinLldbScriptAndReusesHashedCache() {
        val cacheDir = temp.root.toPath().toRealPath().resolve("lldb-cache")
        val first = LldbDapConfigBuilder.extractBundledKotlinLldbScript(cacheDir)
        assertNotNull(first)
        assertTrue(Files.isRegularFile(first!!))
        assertTrue(first.fileName.toString().startsWith("kmp_kotlin_lldb_"))
        assertTrue(first.fileName.toString().endsWith(".py"))

        val (resolved, isBundled) = LldbDapConfigBuilder.resolveKotlinLldbScript(
            cacheDir = cacheDir,
            konanHome = temp.root.toPath().resolve("empty-konan")
        )
        assertTrue(isBundled)
        assertEquals(first, resolved)

        val content = Files.readString(first, StandardCharsets.UTF_8)
        assertTrue(content.contains("KonanFastSyntheticProvider"))
        assertTrue(content.contains("kotlin_object_summary"))
    }

    @Test
    fun parsesKotlinAndSwiftValuePresentations() {
        assertEquals(
            LldbDapValue.ParsedValuePresentation(null, LldbDapValue.ValueKind.NULL, "null"),
            LldbDapValue.parsePresentation("ObjHeader *", "null")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation(null, LldbDapValue.ValueKind.NULL, "null"),
            LldbDapValue.parsePresentation("ObjHeader *", "0x0000000000000000")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("String", LldbDapValue.ValueKind.STRING, "hello"),
            LldbDapValue.parsePresentation("ObjHeader *", "\"hello\"")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("ArrayList", LldbDapValue.ValueKind.STRUCTURED, "3 values"),
            LldbDapValue.parsePresentation("ObjHeader *", "ArrayList (3 values)")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("LinkedHashMap", LldbDapValue.ValueKind.STRUCTURED, "2 entries"),
            LldbDapValue.parsePresentation("ObjHeader *", "LinkedHashMap (2 entries)")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("User", LldbDapValue.ValueKind.STRUCTURED, "id = 42, name = \"Benny\""),
            LldbDapValue.parsePresentation("ObjHeader *", "User(id = 42, name = \"Benny\")")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("Empty", LldbDapValue.ValueKind.STRUCTURED, "{}"),
            LldbDapValue.parsePresentation("ObjHeader *", "Empty()")
        )

        // Real lldb-dap output with leading 64-bit hex pointer addresses.
        assertEquals(
            LldbDapValue.ParsedValuePresentation(
                displayType = "ComposerImpl",
                kind = LldbDapValue.ValueKind.STRUCTURED,
                displayText = "applier = DefaultUiApplier, parentContext = Recomposer",
                address = "0x118a08028"
            ),
            LldbDapValue.parsePresentation(
                "ObjHeader *",
                "0x0000000118a08028 ComposerImpl(applier = DefaultUiApplier, parentContext = Recomposer)"
            )
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation(
                displayType = "ArrayList",
                kind = LldbDapValue.ValueKind.STRUCTURED,
                displayText = "13 values",
                address = "0x10bf173b8"
            ),
            LldbDapValue.parsePresentation("ObjHeader *", "0x000000010bf173b8 ArrayList (13 values)")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation(null, LldbDapValue.ValueKind.NULL, "null", address = null),
            LldbDapValue.parsePresentation("ObjHeader *", "0x0000000000000000 null")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation(
                displayType = "String",
                kind = LldbDapValue.ValueKind.STRING,
                displayText = "Benny",
                address = "0x10bf173e0"
            ),
            LldbDapValue.parsePresentation("ObjHeader *", "0x000000010bf173e0 \"Benny\"")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation(
                displayType = "ArrayList",
                kind = LldbDapValue.ValueKind.STRUCTURED,
                displayText = "2 values",
                address = "0x10abc"
            ),
            LldbDapValue.parsePresentation("ObjHeader *", "ArrayList (2 values)", memoryReference = "0x0000000000010ABC")
        )
        assertNull(LldbDapValue.compactHexAddress("0x0"))
        assertNull(LldbDapValue.compactHexAddress("0x0000000000000000"))
        assertEquals("0x10bf173b8", LldbDapValue.compactHexAddress("0x000000010bf173b8"))
        assertTrue(LldbDapValue.isShowObjectAddresses())

        // Swift values that already include `@ 0x...` must not receive a duplicate address.
        assertEquals(
            LldbDapValue.ParsedValuePresentation(
                displayType = "KiftShowcaseApp.ContentView",
                kind = LldbDapValue.ValueKind.RAW,
                displayText = "KiftShowcaseApp.ContentView @ 0x16d16f7d8",
                address = null
            ),
            LldbDapValue.parsePresentation(
                "KiftShowcaseApp.ContentView",
                "KiftShowcaseApp.ContentView @ 0x16d16f7d8",
                memoryReference = "0x000000016d16f7d8"
            )
        )

        // Compact leading zeros in trailing address suffixes on shadowed variable names.
        assertEquals(
            "\$composer @ 0x16d171a00",
            LldbDapValue.formatVariableName("\$composer @ 0x000000016d171a00")
        )
        assertEquals("applier", LldbDapValue.formatVariableName("applier"))

        // Leading hex address extraction must still succeed even when summary body includes `@ 0x...`.
        assertEquals(
            "0x118a08028",
            LldbDapValue.extractAddressFromValueText(
                "0x0000000118a08028 ComposerImpl(note = \"ref @ 0xdeadbeef\")"
            )
        )
        assertEquals("0x118a08028", LldbDapValue.extractAddressFromValueText("0x0000000118a08028"))
        assertNull(LldbDapValue.extractAddressFromValueText("0x0000000000000000"))
        assertEquals("\$composer", LldbDapValue.stripVariableAddressSuffix("\$composer @ 0x16d171a00"))
        assertEquals("snapshot", LldbDapValue.stripVariableAddressSuffix("snapshot"))

        // Swift / C primitives keep their native type and literal styling.
        assertEquals(
            LldbDapValue.ParsedValuePresentation("Int", LldbDapValue.ValueKind.NUMERIC, "42"),
            LldbDapValue.parsePresentation("Int", "42")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("Bool", LldbDapValue.ValueKind.KEYWORD, "true"),
            LldbDapValue.parsePresentation("Bool", "true")
        )
        assertEquals(
            LldbDapValue.ParsedValuePresentation("String?", LldbDapValue.ValueKind.NULL, "nil"),
            LldbDapValue.parsePresentation("String?", "nil")
        )
        assertNull(LldbDapValue.parsePresentation(null, "0x0").displayType)
        assertFalse(
            LldbDapValue.parsePresentation("Double", "3.14").kind == LldbDapValue.ValueKind.STRING
        )
    }

    @Test
    fun pythonFormatterReadsArraysListsMapsSetsObjectsStringsAndCachesProperly() {
        val cacheDir = temp.root.toPath().toRealPath().resolve("py-test")
        val scriptPath = LldbDapConfigBuilder.extractBundledKotlinLldbScript(cacheDir)!!

        val driver = """
            import importlib.util, struct, sys

            spec = importlib.util.spec_from_file_location("kmp_kotlin_lldb", r"${scriptPath}")
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)

            class Mem:
                def __init__(self, base=0x10000):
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

                def write_ptr(self, addr, val):
                    self.write(addr, struct.pack("<Q", val))

                def write_i32(self, addr, val):
                    self.write(addr, struct.pack("<i", val))

                def write_u32(self, addr, val):
                    self.write(addr, struct.pack("<I", val))

                def write_u8(self, addr, val):
                    self.write(addr, struct.pack("<B", val))

                def cstr(self, text):
                    b = text.encode("utf-8") + b"\x00"
                    addr = self.alloc(len(b), align=1)
                    self.write(addr, b)
                    return addr

                def read(self, addr, size):
                    off = addr - self.base
                    if off < 0 or off + size > len(self.buf):
                        return None
                    return bytes(self.buf[off:off+size])

            class FakeErr:
                def __init__(self, ok=True): self._ok = ok
                def Success(self): return self._ok

            class FakeSym:
                def __init__(self, name, addr=0):
                    self._name = name
                    self._addr = addr
                def IsValid(self): return bool(self._name)
                def GetName(self): return self._name
                def GetStartAddress(self): return self
                def GetLoadAddress(self, _target): return self._addr
                def GetSymbol(self): return self

            class FakeProcess:
                def __init__(self, mem, uid=1, stop_id=1):
                    self.mem = mem
                    self.uid = uid
                    self.stop_id = stop_id
                def IsValid(self): return True
                def GetUniqueID(self): return self.uid
                def GetStopID(self): return self.stop_id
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
                def ResolveLoadAddress(self, addr):
                    return FakeSym(self.symbols.get(addr, ""), addr)
                def FindSymbols(self, name):
                    for addr, sym_name in self.symbols.items():
                        if sym_name == name or sym_name == "_" + name:
                            return [FakeSym(sym_name, addr)]
                    return []

            mem = Mem()
            symbols = {}

            def make_type(sym_name, fields=None, elem_rt=None):
                tip = mem.alloc(16)
                ext = mem.alloc(32)
                mem.write_ptr(tip, tip)        # self-pointer
                mem.write_ptr(tip + 8, ext)    # extendedInfo_
                if elem_rt is not None:
                    mem.write_i32(ext, -elem_rt)
                else:
                    fields = fields or []
                    mem.write_i32(ext, len(fields))
                    if fields:
                        offs = mem.alloc(4 * len(fields), 4)
                        types = mem.alloc(len(fields), 1)
                        names = mem.alloc(8 * len(fields), 8)
                        for i, (fname, foff, frt) in enumerate(fields):
                            mem.write_i32(offs + i * 4, foff)
                            mem.write_u8(types + i, frt)
                            mem.write_ptr(names + i * 8, mem.cstr(fname))
                        mem.write_ptr(ext + 8, offs)
                        mem.write_ptr(ext + 16, types)
                        mem.write_ptr(ext + 24, names)
                symbols[tip] = sym_name
                return tip

            def make_array(tip, elem_size, values, packer):
                header = 16
                base_off = (header + elem_size - 1) & ~(elem_size - 1)
                arr = mem.alloc(base_off + len(values) * elem_size, 8)
                mem.write_ptr(arr, tip)
                mem.write_u32(arr + 8, len(values))
                for i, v in enumerate(values):
                    mem.write(arr + base_off + i * elem_size, packer(v))
                return arr

            str_tip = make_type("kclass:kotlin.String")
            int_arr_tip = make_type("kclass:kotlin.IntArray", elem_rt=mod.RT_INT32)
            obj_arr_tip = make_type("kclass:kotlin.Array", elem_rt=mod.RT_OBJECT)
            list_tip = make_type("kclass:kotlin.collections.ArrayList", [
                ("backing", 8, mod.RT_OBJECT),
                ("offset", 16, mod.RT_INT32),
                ("length", 20, mod.RT_INT32),
            ])
            map_tip = make_type("kclass:kotlin.collections.LinkedHashMap", [
                ("keysArray", 8, mod.RT_OBJECT),
                ("valuesArray", 16, mod.RT_OBJECT),
                ("presenceArray", 24, mod.RT_OBJECT),
                ("length", 32, mod.RT_INT32),
                ("_size", 36, mod.RT_INT32),
            ])
            set_tip = make_type("kclass:kotlin.collections.HashSet", [
                ("backing", 8, mod.RT_OBJECT),
            ])
            user_tip = make_type("kclass:com.example.User", [
                ("id", 8, mod.RT_INT32),
                ("name", 16, mod.RT_OBJECT),
                ("active", 24, mod.RT_BOOLEAN),
                ("next", 32, mod.RT_OBJECT),
            ])

            # Mock string decoding with call counter to prove per-stop caching works.
            str1 = mem.alloc(16); mem.write_ptr(str1, str_tip | 0x2)  # tagged GC low bits
            str2 = mem.alloc(16); mem.write_ptr(str2, str_tip)
            str_values = {str1: "Benny", str2: "host"}
            eval_calls = {"count": 0}

            def fake_eval(_target, expr):
                eval_calls["count"] += 1
                class V:
                    def __init__(self, u=0, s=0): self._u, self._s = u, s
                    def GetError(self): return FakeErr(True)
                    def GetValueAsUnsigned(self, _d=0): return self._u
                    def GetValueAsSigned(self, _d=0): return self._s
                if "Konan_DebugBuffer()" in expr:
                    return V(u=buf_addr)
                if "Konan_DebugBufferSize()" in expr:
                    return V(s=128)
                for ptr, text in str_values.items():
                    if f"{ptr:#x}" in expr:
                        b = text.encode("utf-8")
                        mem.write(buf_addr, b + b"\x00")
                        return V(s=len(b))
                return V(s=0)

            buf_addr = mem.alloc(128, 1)
            mod._evaluate_fast = fake_eval

            # Patch SBError for non-LLDB environment.
            class _FakeLldb:
                SBError = FakeErr
            mod.lldb = _FakeLldb

            proc = FakeProcess(mem, uid=1, stop_id=10)
            target = FakeTarget(proc, symbols)
            cache = mod.get_process_cache(proc)

            # 1. Null & String (with GC tag bits + per-stop cache).
            assert mod.format_object_summary(target, proc, cache, 0) == "null"
            assert mod.format_object_summary(target, proc, cache, str1) == '"Benny"'
            calls_after_first = eval_calls["count"]
            assert mod.format_object_summary(target, proc, cache, str1) == '"Benny"'
            assert eval_calls["count"] == calls_after_first, "Expected per-stop string cache hit"

            # Changing stop_id invalidates string cache.
            proc.stop_id = 11
            cache.sync_stop(proc.stop_id)
            assert mod.format_object_summary(target, proc, cache, str1) == '"Benny"'
            assert eval_calls["count"] == calls_after_first + 1

            # 2. IntArray.
            iarr = make_array(int_arr_tip, 4, [10, 20, 30], lambda v: struct.pack("<i", v))
            assert mod.format_object_summary(target, proc, cache, iarr) == "IntArray (3 values)"

            # 3. ArrayList with offset=1, length=2 over 3-element backing array.
            oarr = make_array(obj_arr_tip, 8, [str1, str2, str1], lambda v: struct.pack("<Q", v))
            lst = mem.alloc(32)
            mem.write_ptr(lst, list_tip)
            mem.write_ptr(lst + 8, oarr)
            mem.write_i32(lst + 16, 1)
            mem.write_i32(lst + 20, 2)
            assert mod.format_object_summary(target, proc, cache, lst) == "ArrayList (2 values)"
            b_arr, b_meta, b_off, b_len = mod._resolve_list_backing(target, proc, cache, lst, mod.get_type_meta(target, proc, cache, lst))
            assert (b_arr, b_off, b_len) == (oarr, 1, 2)

            # 4. LinkedHashMap with 1 tombstone (-1) in presenceArray.
            karr = make_array(obj_arr_tip, 8, [str2, str1, str2], lambda v: struct.pack("<Q", v))
            varr = make_array(obj_arr_tip, 8, [str1, str2, 0], lambda v: struct.pack("<Q", v))
            parr = make_array(int_arr_tip, 4, [0, -1, 1], lambda v: struct.pack("<i", v))
            mp = mem.alloc(48)
            mem.write_ptr(mp, map_tip)
            mem.write_ptr(mp + 8, karr)
            mem.write_ptr(mp + 16, varr)
            mem.write_ptr(mp + 24, parr)
            mem.write_i32(mp + 32, 3)
            mem.write_i32(mp + 36, 2)
            assert mod.format_object_summary(target, proc, cache, mp) == "LinkedHashMap (2 entries)"
            _, _, _, _, live = mod._resolve_map_storage(target, proc, cache, mp, mod.get_type_meta(target, proc, cache, mp))
            assert live == [0, 2], f"Unexpected live map slots: {live}"

            # 5. HashSet wrapping Map.
            hs = mem.alloc(16)
            mem.write_ptr(hs, set_tip)
            mem.write_ptr(hs + 8, mp)
            assert mod.format_object_summary(target, proc, cache, hs) == "HashSet (2 values)"

            # 6. data class User with nested object summary kept concise at depth=1 and self-cycle guard.
            other = mem.alloc(40)
            mem.write_ptr(other, user_tip)
            mem.write_i32(other + 8, 7)
            mem.write_ptr(other + 16, str2)
            mem.write_u8(other + 24, 0)
            mem.write_ptr(other + 32, 0)

            user = mem.alloc(40)
            mem.write_ptr(user, user_tip)
            mem.write_i32(user + 8, 42)
            mem.write_ptr(user + 16, str1)
            mem.write_u8(user + 24, 1)
            mem.write_ptr(user + 32, other)
            summary = mod.format_object_summary(target, proc, cache, user)
            assert summary == 'User(id = 42, name = "Benny", active = true, next = User)', f"Got: {summary}"

            mem.write_ptr(user + 32, user)  # self cycle
            cycle_summary = mod.format_object_summary(target, proc, cache, user)
            assert cycle_summary == 'User(id = 42, name = "Benny", active = true, next = <cycle>)', f"Got: {cycle_summary}"

            # 7. Process cache reset when process UID changes.
            proc2 = FakeProcess(mem, uid=2, stop_id=1)
            cache2 = mod.get_process_cache(proc2)
            assert cache2 is not cache
            assert len(cache2.type_info_cache) == 0

            # 8. Meta-object indirection resolves TypeInfo.
            meta_obj = mem.alloc(16)
            mem.write_ptr(meta_obj, user_tip)
            obj_with_meta = mem.alloc(16)
            mem.write_ptr(obj_with_meta, meta_obj | 0x1)
            assert mod.resolve_type_info(proc2, obj_with_meta) == user_tip

            # 9. Symbol prefix stripping.
            assert mod.normalize_symbol_name("_kclass:com.example.Foo#internal") == "com.example.Foo"
            assert mod.normalize_symbol_name("ktype:kotlin.String") == "kotlin.String"
            assert mod.simple_class_name("com.example.Foo") == "Foo"
            print("PYTHON_FORMATTER_OK")
        """.trimIndent()

        val process = ProcessBuilder("/usr/bin/env", "python3", "-c", driver)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("python3 timed out", process.waitFor(10, TimeUnit.SECONDS))
        assertEquals("Python formatter test failed:\n$output", 0, process.exitValue())
        assertTrue(output.contains("PYTHON_FORMATTER_OK"))
    }
}
