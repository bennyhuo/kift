#!/usr/bin/env python3
"""
Fast, cached, zero-JIT LLDB formatter for Kotlin/Native objects.

Design goals:
1. Avoid invoking `frame.EvaluateExpression` for type checks, field metadata,
   arrays, lists, maps, sets, and regular object traversal. Everything except
   `kotlin.String` text decoding reads target memory directly via SBProcess.
2. Cache TypeInfo metadata (class name, kind, field layout) per process and
   cache decoded `kotlin.String` previews per (stop_id, object_addr).
3. Produce concise Xcode/Swift-aligned summaries and direct logical children:
   - null -> `null` (0 children)
   - String -> `"..."` (0 children)
   - Array / List / Set -> `<Type> (<N> value[s])` with `[0]`, `[1]`, ...
   - Map -> `<Type> (<N> entr[y|ies])` with `[<key>]` -> value
   - Object / data class -> `<Type>(field = val, ...)` with real field names
"""

from typing import Any, Dict, List, Optional, Set, Tuple
import json
import struct

try:
    import lldb  # type: ignore
except ImportError:  # Allows importing this module in plain Python unit tests.
    lldb = None  # type: ignore

# Kotlin/Native runtime type IDs (stable in ExtendedTypeInfo / RTTIGenerator).
RT_INVALID = 0
RT_OBJECT = 1
RT_INT8 = 2
RT_INT16 = 3
RT_INT32 = 4
RT_INT64 = 5
RT_FLOAT32 = 6
RT_FLOAT64 = 7
RT_NATIVE_PTR = 8
RT_BOOLEAN = 9
RT_VECTOR128 = 10

_RT_SIZE_64 = {
    RT_OBJECT: 8,
    RT_INT8: 1,
    RT_INT16: 2,
    RT_INT32: 4,
    RT_INT64: 8,
    RT_FLOAT32: 4,
    RT_FLOAT64: 8,
    RT_NATIVE_PTR: 8,
    RT_BOOLEAN: 1,
    RT_VECTOR128: 16,
}

_RT_TYPE_NAMES = {
    RT_OBJECT: "Ref (ObjHeader*)",
    RT_INT8: "Byte (Int8)",
    RT_INT16: "Short (Int16)",
    RT_INT32: "Int (Int32)",
    RT_INT64: "Long (Int64)",
    RT_FLOAT32: "Float (Float32)",
    RT_FLOAT64: "Double (Float64)",
    RT_NATIVE_PTR: "NativePtr",
    RT_BOOLEAN: "Boolean",
    RT_VECTOR128: "Vector128",
}

_MAX_LAYOUT_ARRAY_PREVIEW = 32
_MAX_LAYOUT_HEX_BYTES = 512
_MAX_OBJC_IVARS = 24
_LAYOUT_JSON_BEGIN = "__KIFT_LAYOUT_JSON_BEGIN__"
_LAYOUT_JSON_END = "__KIFT_LAYOUT_JSON_END__"

_LIST_BACKING_FIELDS = ("backing", "backingArray", "$this_asList")
_MAX_REASONABLE_ARRAY_COUNT = 1_000_000
_MAX_REASONABLE_FIELD_COUNT = 4_096
_DEFAULT_MAX_CHILDREN = 256
_MAX_STRING_PREVIEW_CHARS = 256
_MAX_OBJECT_PREVIEW_FIELDS = 4
_MAX_PREVIEW_DEPTH = 1
_MAX_CSTRING_LEN = 512

KOTLIN_CATEGORY = "Kotlin"


def _align_up(size: int, alignment: int) -> int:
    if alignment <= 1:
        return size
    return (size + alignment - 1) & ~(alignment - 1)


def normalize_symbol_name(raw_name: Optional[str]) -> str:
    """Strips Mach-O/Konan symbol prefixes and `#internal` suffixes."""
    if not raw_name:
        return ""
    name = raw_name.strip()
    if name.startswith("_kclass:"):
        name = name[len("_kclass:"):]
    elif name.startswith("kclass:"):
        name = name[len("kclass:"):]
    elif name.startswith("_ktype:"):
        name = name[len("_ktype:"):]
    elif name.startswith("ktype:"):
        name = name[len("ktype:"):]
    elif name.startswith("_"):
        # Unrecognized non-Kotlin symbol.
        return ""
    else:
        return ""
    if "#" in name:
        name = name.split("#", 1)[0]
    return name.strip()


def simple_class_name(qualified_name: str) -> str:
    if not qualified_name:
        return "Object"
    # Strip trailing generic/internal qualifiers if any slipped through.
    clean = qualified_name.split("#", 1)[0]
    dot = clean.rfind(".")
    return clean[dot + 1:] if dot >= 0 else clean


def escape_string_preview(text: str, max_chars: int = _MAX_STRING_PREVIEW_CHARS) -> str:
    truncated = len(text) > max_chars
    sample = text[:max_chars] if truncated else text
    escaped = (
        sample.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
    )
    if truncated:
        return f"\"{escaped}…\""
    return f"\"{escaped}\""


class FieldMeta:
    __slots__ = ("name", "offset", "rt_type")

    def __init__(self, name: str, offset: int, rt_type: int):
        self.name = name
        self.offset = offset
        self.rt_type = rt_type


class TypeMeta:
    __slots__ = (
        "tip",
        "qualified_name",
        "simple_name",
        "is_string",
        "is_array",
        "elem_type",
        "fields",
        "has_extended_info",
        "field_by_name",
        "kind",
        "list_backing_field",
        "list_offset_field",
        "list_length_field",
        "map_keys_field",
        "map_values_field",
        "map_presence_field",
        "map_length_field",
        "map_size_field",
        "set_backing_field",
    )

    def __init__(
        self,
        tip: int,
        qualified_name: str,
        is_string: bool,
        is_array: bool,
        elem_type: int,
        fields: List[FieldMeta],
        has_extended_info: bool = True,
    ):
        self.tip = tip
        self.qualified_name = qualified_name
        self.simple_name = simple_class_name(qualified_name)
        self.is_string = is_string
        self.is_array = is_array
        self.elem_type = elem_type
        self.fields = fields
        self.has_extended_info = has_extended_info
        self.field_by_name: Dict[str, FieldMeta] = {f.name: f for f in fields}

        self.list_backing_field: Optional[FieldMeta] = None
        self.list_offset_field: Optional[FieldMeta] = None
        self.list_length_field: Optional[FieldMeta] = None

        self.map_keys_field: Optional[FieldMeta] = None
        self.map_values_field: Optional[FieldMeta] = None
        self.map_presence_field: Optional[FieldMeta] = None
        self.map_length_field: Optional[FieldMeta] = None
        self.map_size_field: Optional[FieldMeta] = None

        self.set_backing_field: Optional[FieldMeta] = None

        self.kind = self._classify()

    def _classify(self) -> str:
        if self.is_string:
            return "string"
        if self.is_array:
            return "array"

        fmap = self.field_by_name
        keys_f = fmap.get("keysArray")
        values_f = fmap.get("valuesArray")
        if keys_f is not None and keys_f.rt_type == RT_OBJECT and (
            values_f is not None and values_f.rt_type == RT_OBJECT
        ):
            self.map_keys_field = keys_f
            self.map_values_field = values_f
            self.map_presence_field = fmap.get("presenceArray")
            self.map_length_field = fmap.get("length")
            self.map_size_field = fmap.get("_size") or fmap.get("size")
            return "map"

        if self.simple_name in ("HashSet", "LinkedHashSet", "SetBuilder", "MutableSetBuilder"):
            backing = fmap.get("backing")
            if backing is not None and backing.rt_type == RT_OBJECT:
                self.set_backing_field = backing
                return "set"

        # Match standard Kotlin/Native list/sublist/builder implementations.
        if self.simple_name in (
            "ArrayList",
            "ListBuilder",
            "ArraySubList",
            "EmptyList",
            "SingletonList",
        ) or any(
            name in fmap and fmap[name].rt_type == RT_OBJECT for name in _LIST_BACKING_FIELDS
        ):
            for name in _LIST_BACKING_FIELDS:
                candidate = fmap.get(name)
                if candidate is not None and candidate.rt_type == RT_OBJECT:
                    self.list_backing_field = candidate
                    break
            if self.list_backing_field is not None:
                self.list_offset_field = fmap.get("offset")
                self.list_length_field = fmap.get("length")
                return "list"

        return "object"


class ProcessCache:
    """Caches TypeInfo metadata, symbol lookups, and per-stop String previews for one process."""

    def __init__(self, process_uid: Any):
        self.process_uid = process_uid
        self.type_info_cache: Dict[int, Optional[TypeMeta]] = {}
        self.string_tip_addr: Optional[int] = None
        self.string_tip_resolved: bool = False
        self.debug_buffer_info: Optional[Tuple[int, int]] = None
        self.debug_buffer_resolved: bool = False
        self.last_stop_id: Optional[int] = None
        self.string_value_cache: Dict[int, Optional[str]] = {}
        self.ptr_size: int = 8
        self.max_children: int = _DEFAULT_MAX_CHILDREN
        self.max_children_resolved: bool = False

    def sync_stop(self, stop_id: int) -> None:
        if self.last_stop_id != stop_id:
            self.last_stop_id = stop_id
            self.string_value_cache.clear()


_GLOBAL_CACHE: Optional[ProcessCache] = None


def reset_cache() -> None:
    global _GLOBAL_CACHE
    _GLOBAL_CACHE = None


def get_process_cache(process: Any) -> ProcessCache:
    global _GLOBAL_CACHE
    uid = process.GetUniqueID()
    if _GLOBAL_CACHE is None or _GLOBAL_CACHE.process_uid != uid:
        _GLOBAL_CACHE = ProcessCache(uid)
        byte_size = process.GetAddressByteSize()
        if byte_size in (4, 8):
            _GLOBAL_CACHE.ptr_size = byte_size
    stop_id = process.GetStopID()
    _GLOBAL_CACHE.sync_stop(stop_id)
    return _GLOBAL_CACHE


def _read_bytes(process: Any, addr: int, size: int) -> Optional[bytes]:
    if addr == 0 or size <= 0:
        return None
    err = lldb.SBError() if lldb is not None else _DummyError()
    data = process.ReadMemory(addr, size, err)
    if not err.Success() or data is None or len(data) < size:
        return None
    return bytes(data)


def _read_ptr(process: Any, addr: int, ptr_size: int = 8) -> Optional[int]:
    if addr == 0:
        return None
    err = lldb.SBError() if lldb is not None else _DummyError()
    value = process.ReadPointerFromMemory(addr, err)
    if not err.Success():
        return None
    return int(value)


def _read_u32(process: Any, addr: int) -> Optional[int]:
    data = _read_bytes(process, addr, 4)
    if data is None:
        return None
    return struct.unpack("<I", data)[0]


def _read_i32(process: Any, addr: int) -> Optional[int]:
    data = _read_bytes(process, addr, 4)
    if data is None:
        return None
    return struct.unpack("<i", data)[0]


def _read_i8(process: Any, addr: int) -> Optional[int]:
    data = _read_bytes(process, addr, 1)
    if data is None:
        return None
    return struct.unpack("<b", data)[0]


def _read_i16(process: Any, addr: int) -> Optional[int]:
    data = _read_bytes(process, addr, 2)
    if data is None:
        return None
    return struct.unpack("<h", data)[0]


def _read_i64(process: Any, addr: int) -> Optional[int]:
    data = _read_bytes(process, addr, 8)
    if data is None:
        return None
    return struct.unpack("<q", data)[0]


def _read_f32(process: Any, addr: int) -> Optional[float]:
    data = _read_bytes(process, addr, 4)
    if data is None:
        return None
    return struct.unpack("<f", data)[0]


def _read_f64(process: Any, addr: int) -> Optional[float]:
    data = _read_bytes(process, addr, 8)
    if data is None:
        return None
    return struct.unpack("<d", data)[0]


def _read_cstring(process: Any, addr: int, max_len: int = _MAX_CSTRING_LEN) -> Optional[str]:
    if addr == 0:
        return None
    try:
        err = lldb.SBError() if lldb is not None else _DummyError()
        s = process.ReadCStringFromMemory(addr, max_len, err)
        if not err.Success():
            return None
        return s
    except Exception:
        # Guard against UnicodeDecodeError from LLDB's Python binding on non-UTF-8 memory.
        raw = _read_bytes(process, addr, min(max_len, 128))
        if raw is None:
            return None
        nul = raw.find(b"\x00")
        if nul >= 0:
            raw = raw[:nul]
        return raw.decode("utf-8", errors="replace")


class _DummyError:
    def Success(self) -> bool:
        return True


def _get_max_children(target: Any, cache: ProcessCache) -> int:
    if not cache.max_children_resolved and lldb is not None and target is not None:
        cache.max_children_resolved = True
        try:
            debugger = target.GetDebugger()
            v = debugger.GetInternalVariableValue("target.max-children-count", debugger.GetInstanceName())
            if v and v.GetSize() > 0:
                parsed = int(v.GetStringAtIndex(0))
                if parsed > 0:
                    cache.max_children = parsed
        except Exception:
            pass
    return cache.max_children


def _get_string_tip_addr(target: Any, cache: ProcessCache) -> Optional[int]:
    if cache.string_tip_resolved:
        return cache.string_tip_addr
    cache.string_tip_resolved = True
    try:
        symbols = target.FindSymbols("kclass:kotlin.String")
        for sym_ctx in symbols:
            addr = sym_ctx.GetSymbol().GetStartAddress().GetLoadAddress(target)
            if addr and addr != (1 << 64) - 1:
                cache.string_tip_addr = int(addr)
                return cache.string_tip_addr
    except Exception:
        pass
    return None


def resolve_header_info(
    process: Any, obj_addr: int, ptr_size: int = 8
) -> Optional[Tuple[int, int, int, Optional[int]]]:
    """
    Inspects `ObjHeader.typeInfoOrMeta_` via direct memory reads and returns
    `(raw_header, gc_tag_bits, type_info_addr, extra_object_data_addr)`.
    """
    if obj_addr == 0:
        return None
    raw = _read_ptr(process, obj_addr, ptr_size)
    if raw is None:
        return None
    gc_tag_bits = raw & 0x3
    candidate = raw & ~0x3
    if candidate == 0:
        return None
    first = _read_ptr(process, candidate, ptr_size)
    if first is None or first == 0:
        return None
    if (first & ~0x3) == candidate:
        return (raw, gc_tag_bits, candidate, None)
    # Meta-object / ExtraObjectData indirection: follow one hop to verify TypeInfo self-pointer.
    first_clean = first & ~0x3
    if first_clean != 0:
        second = _read_ptr(process, first_clean, ptr_size)
        if second is not None and (second & ~0x3) == first_clean:
            return (raw, gc_tag_bits, first_clean, candidate)
    return None


def resolve_type_info(process: Any, obj_addr: int, ptr_size: int = 8) -> Optional[int]:
    """
    Resolves `TypeInfo*` from an `ObjHeader*` strictly via memory reads.
    Follows Kotlin/Native's self-referencing TypeInfo / meta-object contract while
    masking the two low GC tag bits (`& ~0x3`).
    """
    info = resolve_header_info(process, obj_addr, ptr_size)
    return info[2] if info is not None else None


def _resolve_symbol_class_name(target: Any, tip: int) -> str:
    try:
        sb_addr = target.ResolveLoadAddress(tip)
        if sb_addr and sb_addr.IsValid():
            sym = sb_addr.GetSymbol()
            if sym and sym.IsValid():
                return normalize_symbol_name(sym.GetName())
    except Exception:
        pass
    return ""


def _infer_array_elem_type_without_ext(qualified_name: str, elem_size: int) -> int:
    simple = simple_class_name(qualified_name)
    by_name = {
        "BooleanArray": RT_BOOLEAN,
        "ByteArray": RT_INT8,
        "ShortArray": RT_INT16,
        "CharArray": RT_INT16,
        "IntArray": RT_INT32,
        "LongArray": RT_INT64,
        "FloatArray": RT_FLOAT32,
        "DoubleArray": RT_FLOAT64,
        "Array": RT_OBJECT,
    }
    if simple in by_name:
        return by_name[simple]
    by_size = {
        1: RT_INT8,
        2: RT_INT16,
        4: RT_INT32,
        8: RT_OBJECT,
        16: RT_VECTOR128,
    }
    return by_size.get(elem_size, RT_OBJECT)


def get_type_meta(target: Any, process: Any, cache: ProcessCache, obj_addr: int) -> Optional[TypeMeta]:
    """Returns cached TypeMeta for `obj_addr`, populating it via zero-JIT memory reads."""
    tip = resolve_type_info(process, obj_addr, cache.ptr_size)
    if tip is None:
        return None
    if tip in cache.type_info_cache:
        return cache.type_info_cache[tip]

    ptr_size = cache.ptr_size
    qualified_name = _resolve_symbol_class_name(target, tip)
    string_tip = _get_string_tip_addr(target, cache)
    is_string = (string_tip is not None and tip == string_tip) or qualified_name == "kotlin.String"
    if not qualified_name and is_string:
        qualified_name = "kotlin.String"

    ext_ptr = _read_ptr(process, tip + ptr_size, ptr_size)
    fields_count = _read_i32(process, ext_ptr) if ext_ptr else None

    if not ext_ptr or fields_count is None:
        # Release / prebuilt klib modules or synthetic classes may omit ExtendedTypeInfo (`extendedInfo_ == nullptr`).
        # Degrade gracefully using TypeInfo symbol & `instanceSize_` instead of failing layout inspection.
        details = _read_type_info_details(target, process, ptr_size, tip, ptr_size, is_array=False)
        raw_inst = details.get("rawInstanceSize")
        is_array = bool(raw_inst is not None and raw_inst < 0 and not is_string)
        elem_type = (
            _infer_array_elem_type_without_ext(qualified_name, -raw_inst)
            if is_array and raw_inst is not None
            else RT_INVALID
        )
        meta = TypeMeta(
            tip=tip,
            qualified_name=qualified_name,
            is_string=is_string,
            is_array=is_array,
            elem_type=elem_type,
            fields=[],
            has_extended_info=False,
        )
        cache.type_info_cache[tip] = meta
        return meta

    is_array = fields_count < 0
    elem_type = -fields_count if is_array else RT_INVALID
    fields: List[FieldMeta] = []

    if not is_array and 0 <= fields_count <= _MAX_REASONABLE_FIELD_COUNT:
        if fields_count > 0:
            offsets_ptr = _read_ptr(process, ext_ptr + ptr_size, ptr_size) or 0
            types_ptr = _read_ptr(process, ext_ptr + ptr_size * 2, ptr_size) or 0
            names_ptr = _read_ptr(process, ext_ptr + ptr_size * 3, ptr_size) or 0
            if offsets_ptr and types_ptr and names_ptr:
                offsets_bytes = _read_bytes(process, offsets_ptr, fields_count * 4)
                types_bytes = _read_bytes(process, types_ptr, fields_count)
                names_bytes = _read_bytes(process, names_ptr, fields_count * ptr_size)
                if offsets_bytes and types_bytes and names_bytes:
                    offsets = struct.unpack(f"<{fields_count}i", offsets_bytes)
                    ptr_fmt = "<Q" if ptr_size == 8 else "<I"
                    name_ptrs = [p[0] for p in struct.iter_unpack(ptr_fmt, names_bytes)]
                    for i in range(fields_count):
                        name = _read_cstring(process, name_ptrs[i]) or f"field_{i}"
                        fields.append(FieldMeta(name, offsets[i], types_bytes[i]))

    meta = TypeMeta(
        tip=tip,
        qualified_name=qualified_name,
        is_string=is_string,
        is_array=is_array,
        elem_type=elem_type,
        fields=fields,
        has_extended_info=True,
    )
    cache.type_info_cache[tip] = meta
    return meta


def _array_count(process: Any, cache: ProcessCache, array_addr: int) -> int:
    count = _read_u32(process, array_addr + cache.ptr_size)
    if count is None or count > _MAX_REASONABLE_ARRAY_COUNT:
        return 0
    return int(count)


def _array_element_address(cache: ProcessCache, array_addr: int, elem_type: int, index: int) -> Optional[int]:
    elem_size = _RT_SIZE_64.get(elem_type)
    if elem_size is None:
        return None
    header_size = cache.ptr_size * 2
    base = array_addr + _align_up(header_size, elem_size)
    return base + index * elem_size


def _resolve_list_backing(
    target: Any,
    process: Any,
    cache: ProcessCache,
    obj_addr: int,
    meta: TypeMeta,
) -> Tuple[int, Optional[TypeMeta], int, int]:
    """
    Resolves `(backing_array_addr, backing_meta, offset, length)` for a List/ArrayList/SubList.
    Supports one extra unwrap hop when `ArraySubList.backing` points to another List.
    """
    cur_addr = obj_addr
    cur_meta: Optional[TypeMeta] = meta
    total_offset = 0
    forced_length: Optional[int] = None

    for _ in range(3):
        if cur_meta is None:
            return (0, None, 0, 0)
        if cur_meta.is_array:
            count = _array_count(process, cache, cur_addr)
            safe_offset = max(0, min(total_offset, count))
            length = count - safe_offset if forced_length is None else max(0, min(forced_length, count - safe_offset))
            return (cur_addr, cur_meta, safe_offset, length)
        if cur_meta.kind != "list" or cur_meta.list_backing_field is None:
            return (0, None, 0, 0)

        if cur_meta.list_offset_field is not None:
            off_val = _read_i32(process, cur_addr + cur_meta.list_offset_field.offset)
            if off_val is not None and off_val > 0:
                total_offset += off_val
        if forced_length is None and cur_meta.list_length_field is not None:
            len_val = _read_i32(process, cur_addr + cur_meta.list_length_field.offset)
            if len_val is not None and len_val >= 0:
                forced_length = len_val

        next_addr = _read_ptr(process, cur_addr + cur_meta.list_backing_field.offset, cache.ptr_size)
        if next_addr is None or next_addr == 0:
            return (0, None, 0, 0)
        cur_addr = next_addr
        cur_meta = get_type_meta(target, process, cache, cur_addr)

    return (0, None, 0, 0)


def _resolve_map_storage(
    target: Any,
    process: Any,
    cache: ProcessCache,
    obj_addr: int,
    meta: TypeMeta,
) -> Tuple[int, Optional[TypeMeta], int, Optional[TypeMeta], List[int]]:
    """
    Returns `(keys_arr, keys_meta, values_arr, values_meta, live_slot_indices)` for a Map.
    Skips tombstones where `presenceArray[i] < 0`.
    """
    if meta.map_keys_field is None or meta.map_values_field is None:
        return (0, None, 0, None, [])

    keys_addr = _read_ptr(process, obj_addr + meta.map_keys_field.offset, cache.ptr_size) or 0
    values_addr = _read_ptr(process, obj_addr + meta.map_values_field.offset, cache.ptr_size) or 0
    if keys_addr == 0 or values_addr == 0:
        return (0, None, 0, None, [])

    keys_meta = get_type_meta(target, process, cache, keys_addr)
    values_meta = get_type_meta(target, process, cache, values_addr)
    if keys_meta is None or not keys_meta.is_array or values_meta is None or not values_meta.is_array:
        return (0, None, 0, None, [])

    keys_count = _array_count(process, cache, keys_addr)
    values_count = _array_count(process, cache, values_addr)
    scan_limit = min(keys_count, values_count)
    if meta.map_length_field is not None:
        length_val = _read_i32(process, obj_addr + meta.map_length_field.offset)
        if length_val is not None and 0 <= length_val < scan_limit:
            scan_limit = length_val

    presence_bytes: Optional[bytes] = None
    if meta.map_presence_field is not None and scan_limit > 0:
        pres_addr = _read_ptr(process, obj_addr + meta.map_presence_field.offset, cache.ptr_size) or 0
        if pres_addr != 0:
            pres_meta = get_type_meta(target, process, cache, pres_addr)
            if pres_meta is not None and pres_meta.is_array and pres_meta.elem_type == RT_INT32:
                pres_count = _array_count(process, cache, pres_addr)
                if pres_count >= scan_limit:
                    pres_base = _array_element_address(cache, pres_addr, RT_INT32, 0)
                    if pres_base is not None:
                        presence_bytes = _read_bytes(process, pres_base, scan_limit * 4)

    max_entries = _get_max_children(target, cache)
    live_slots: List[int] = []
    if presence_bytes is not None:
        pres_vals = struct.unpack(f"<{scan_limit}i", presence_bytes)
        for idx, marker in enumerate(pres_vals):
            if marker >= 0:
                live_slots.append(idx)
                if len(live_slots) >= max_entries:
                    break
    else:
        count = min(scan_limit, max_entries)
        live_slots = list(range(count))

    return (keys_addr, keys_meta, values_addr, values_meta, live_slots)


def _fast_expression_options() -> Any:
    opts = lldb.SBExpressionOptions()
    opts.SetIgnoreBreakpoints(True)
    opts.SetAutoApplyFixIts(False)
    opts.SetFetchDynamicValue(False)
    opts.SetGenerateDebugInfo(False)
    opts.SetSuppressPersistentResult(True)
    opts.SetREPLMode(False)
    opts.SetAllowJIT(True)
    if hasattr(opts, "SetUnwindOnError"):
        opts.SetUnwindOnError(True)
    if hasattr(opts, "SetTrapExceptions"):
        opts.SetTrapExceptions(True)
    # Never resume sibling threads during stepping/layout inspection to avoid deadlocks or stop-state corruption.
    if hasattr(opts, "SetTryAllThreads"):
        opts.SetTryAllThreads(False)
    if hasattr(opts, "SetTimeoutInMicroSeconds"):
        opts.SetTimeoutInMicroSeconds(250_000)
    opts.SetLanguage(lldb.eLanguageTypeObjC_plus_plus)
    return opts


def _evaluate_fast(target: Any, expr: str) -> Any:
    if lldb is None:
        return None
    process = target.GetProcess()
    thread = process.GetSelectedThread() if process else None
    frame = thread.GetSelectedFrame() if thread else None
    opts = _fast_expression_options()
    if frame and frame.IsValid():
        return frame.EvaluateExpression(expr, opts)
    return target.EvaluateExpression(expr, opts)


def read_kotlin_string(target: Any, process: Any, cache: ProcessCache, obj_addr: int) -> Optional[str]:
    """
    Decodes `kotlin.String` via Kotlin/Native's `Konan_DebugObjectToUtf8Array` (handling compact
    strings and NSString-bridged strings reliably across K/N forks) with per-stop caching.
    """
    if obj_addr in cache.string_value_cache:
        return cache.string_value_cache[obj_addr]

    if not cache.debug_buffer_resolved:
        cache.debug_buffer_resolved = True
        try:
            buf_val = _evaluate_fast(target, "(void *)Konan_DebugBuffer()")
            size_val = _evaluate_fast(target, "(int)Konan_DebugBufferSize()")
            if buf_val and size_val and buf_val.GetError().Success() and size_val.GetError().Success():
                buf_addr = int(buf_val.GetValueAsUnsigned(0))
                buf_size = int(size_val.GetValueAsSigned(0))
                if buf_addr != 0 and buf_size > 0:
                    cache.debug_buffer_info = (buf_addr, buf_size)
        except Exception:
            pass

    if cache.debug_buffer_info is None:
        cache.string_value_cache[obj_addr] = None
        return None

    buf_addr, buf_size = cache.debug_buffer_info
    try:
        len_val = _evaluate_fast(
            target,
            f"(int)Konan_DebugObjectToUtf8Array((void *){obj_addr:#x}, (void *){buf_addr:#x}, {buf_size})",
        )
        if not len_val or not len_val.GetError().Success():
            cache.string_value_cache[obj_addr] = None
            return None
        byte_len = int(len_val.GetValueAsSigned(0))
        if byte_len <= 0:
            cache.string_value_cache[obj_addr] = None
            return None
        raw = _read_bytes(process, buf_addr, min(byte_len, buf_size))
        if raw is None:
            cache.string_value_cache[obj_addr] = None
            return None
        nul = raw.find(b"\x00")
        if nul >= 0:
            raw = raw[:nul]
        decoded = raw.decode("utf-8", errors="replace")
        cache.string_value_cache[obj_addr] = decoded
        return decoded
    except Exception:
        cache.string_value_cache[obj_addr] = None
        return None


def _format_primitive_at(process: Any, addr: int, rt_type: int) -> str:
    if rt_type == RT_BOOLEAN:
        val = _read_i8(process, addr)
        return "true" if val else "false" if val is not None else "?"
    if rt_type == RT_INT8:
        val = _read_i8(process, addr)
        return str(val) if val is not None else "?"
    if rt_type == RT_INT16:
        val = _read_i16(process, addr)
        return str(val) if val is not None else "?"
    if rt_type == RT_INT32:
        val = _read_i32(process, addr)
        return str(val) if val is not None else "?"
    if rt_type == RT_INT64:
        val = _read_i64(process, addr)
        return str(val) if val is not None else "?"
    if rt_type == RT_FLOAT32:
        val = _read_f32(process, addr)
        return f"{val:g}" if val is not None else "?"
    if rt_type == RT_FLOAT64:
        val = _read_f64(process, addr)
        return f"{val:g}" if val is not None else "?"
    if rt_type == RT_NATIVE_PTR:
        val = _read_ptr(process, addr, 8)
        return f"{val:#x}" if val is not None else "?"
    return "?"


def _plural(count: int, singular: str, plural: str) -> str:
    return f"{count} {singular}" if count == 1 else f"{count} {plural}"


def format_object_summary(
    target: Any,
    process: Any,
    cache: ProcessCache,
    obj_addr: int,
    depth: int = 0,
    visited: Optional[Set[int]] = None,
) -> str:
    """Produces a concise Xcode/Swift-aligned summary string for any Kotlin/Native object."""
    if obj_addr == 0:
        return "null"

    if visited is None:
        visited = set()
    if obj_addr in visited:
        return "<cycle>"
    visited.add(obj_addr)

    meta = get_type_meta(target, process, cache, obj_addr)
    if meta is None:
        return f"{obj_addr:#x}"

    if meta.kind == "string":
        text = read_kotlin_string(target, process, cache, obj_addr)
        if text is None:
            return f"String ({obj_addr:#x})"
        return escape_string_preview(text)

    if meta.kind == "array":
        count = _array_count(process, cache, obj_addr)
        return f"{meta.simple_name} ({_plural(count, 'value', 'values')})"

    if meta.kind == "list":
        _, _, _, length = _resolve_list_backing(target, process, cache, obj_addr, meta)
        return f"{meta.simple_name} ({_plural(length, 'value', 'values')})"

    if meta.kind == "map":
        _, _, _, _, live_slots = _resolve_map_storage(target, process, cache, obj_addr, meta)
        count = len(live_slots)
        if meta.map_size_field is not None:
            size_val = _read_i32(process, obj_addr + meta.map_size_field.offset)
            if size_val is not None and size_val >= 0:
                count = size_val
        return f"{meta.simple_name} ({_plural(count, 'entry', 'entries')})"

    if meta.kind == "set" and meta.set_backing_field is not None:
        map_addr = _read_ptr(process, obj_addr + meta.set_backing_field.offset, cache.ptr_size) or 0
        map_meta = get_type_meta(target, process, cache, map_addr) if map_addr else None
        if map_meta is not None and map_meta.kind == "map":
            _, _, _, _, live_slots = _resolve_map_storage(target, process, cache, map_addr, map_meta)
            count = len(live_slots)
            if map_meta.map_size_field is not None:
                size_val = _read_i32(process, map_addr + map_meta.map_size_field.offset)
                if size_val is not None and size_val >= 0:
                    count = size_val
            return f"{meta.simple_name} ({_plural(count, 'value', 'values')})"
        return f"{meta.simple_name} (0 values)"

    # Regular Kotlin class / data class.
    if not meta.fields:
        if not meta.has_extended_info:
            return f"{meta.simple_name} ({obj_addr:#x})" if depth == 0 else meta.simple_name
        return f"{meta.simple_name}()" if depth == 0 else meta.simple_name
    if depth >= _MAX_PREVIEW_DEPTH:
        return meta.simple_name

    parts: List[str] = []
    preview_fields = meta.fields[:_MAX_OBJECT_PREVIEW_FIELDS]
    for field in preview_fields:
        addr = obj_addr + field.offset
        if field.rt_type == RT_OBJECT:
            child_ptr = _read_ptr(process, addr, cache.ptr_size)
            if child_ptr is None:
                val_str = "?"
            elif child_ptr == 0:
                val_str = "null"
            else:
                val_str = format_object_summary(target, process, cache, child_ptr, depth + 1, visited)
        else:
            val_str = _format_primitive_at(process, addr, field.rt_type)
        parts.append(f"{field.name} = {val_str}")
    if len(meta.fields) > _MAX_OBJECT_PREVIEW_FIELDS:
        parts.append("…")
    return f"{meta.simple_name}({', '.join(parts)})"


def _sb_type_for_rt(target: Any, valobj: Any, rt_type: int) -> Any:
    if rt_type == RT_OBJECT:
        return valobj.GetType()
    if rt_type == RT_INT8:
        return target.GetBasicType(lldb.eBasicTypeChar)
    if rt_type == RT_INT16:
        return target.GetBasicType(lldb.eBasicTypeShort)
    if rt_type == RT_INT32:
        return target.GetBasicType(lldb.eBasicTypeInt)
    if rt_type == RT_INT64:
        return target.GetBasicType(lldb.eBasicTypeLongLong)
    if rt_type == RT_FLOAT32:
        return target.GetBasicType(lldb.eBasicTypeFloat)
    if rt_type == RT_FLOAT64:
        return target.GetBasicType(lldb.eBasicTypeDouble)
    if rt_type == RT_NATIVE_PTR:
        return target.GetBasicType(lldb.eBasicTypeVoid).GetPointerType()
    if rt_type == RT_BOOLEAN:
        return target.GetBasicType(lldb.eBasicTypeBool)
    return valobj.GetType()


def kotlin_object_summary(valobj: Any, internal_dict: Dict[str, Any]) -> str:
    """LLDB type summary callback for `ObjHeader *` and `ArrayHeader *`."""
    try:
        raw = valobj.GetNonSyntheticValue()
        obj_addr = int(raw.GetValueAsUnsigned(0))
        if obj_addr == 0:
            return "null"
        target = raw.GetTarget()
        process = target.GetProcess()
        if not process or not process.IsValid():
            return f"{obj_addr:#x}"
        cache = get_process_cache(process)
        return format_object_summary(target, process, cache, obj_addr)
    except Exception:
        return str(valobj.GetValue() or "null")


class KonanFastSyntheticProvider:
    """Zero-JIT synthetic children provider for Kotlin/Native objects and collections."""

    def __init__(self, valobj: Any, internal_dict: Dict[str, Any]):
        self._valobj = valobj
        self._raw = valobj.GetNonSyntheticValue()
        self._target = self._raw.GetTarget()
        self._process = self._target.GetProcess()
        self._cache = get_process_cache(self._process) if self._process and self._process.IsValid() else None
        self._obj_addr = 0
        self._meta: Optional[TypeMeta] = None
        self._children: List[Tuple[str, int, int]] = []
        self._name_to_index: Dict[str, int] = {}
        self.update()

    def update(self) -> bool:
        self._raw = self._valobj.GetNonSyntheticValue()
        self._obj_addr = int(self._raw.GetValueAsUnsigned(0))
        self._children = []
        self._name_to_index = {}

        if self._obj_addr == 0 or self._cache is None or not self._process or not self._process.IsValid():
            self._meta = None
            return False

        self._cache.sync_stop(self._process.GetStopID())
        meta = get_type_meta(self._target, self._process, self._cache, self._obj_addr)
        self._meta = meta
        if meta is None or meta.kind == "string":
            return False

        max_children = _get_max_children(self._target, self._cache)

        if meta.kind == "array":
            count = min(_array_count(self._process, self._cache, self._obj_addr), max_children)
            for i in range(count):
                addr = _array_element_address(self._cache, self._obj_addr, meta.elem_type, i)
                if addr is not None:
                    self._add_child(f"[{i}]", addr, meta.elem_type)
            return False

        if meta.kind == "list":
            backing_addr, backing_meta, offset, length = _resolve_list_backing(
                self._target, self._process, self._cache, self._obj_addr, meta
            )
            if backing_meta is not None and length > 0:
                count = min(length, max_children)
                for i in range(count):
                    addr = _array_element_address(self._cache, backing_addr, backing_meta.elem_type, offset + i)
                    if addr is not None:
                        self._add_child(f"[{i}]", addr, backing_meta.elem_type)
            return False

        if meta.kind == "map":
            keys_addr, keys_meta, values_addr, values_meta, live_slots = _resolve_map_storage(
                self._target, self._process, self._cache, self._obj_addr, meta
            )
            if keys_meta is not None and values_meta is not None:
                for display_idx, slot in enumerate(live_slots[:max_children]):
                    val_addr = _array_element_address(self._cache, values_addr, values_meta.elem_type, slot)
                    if val_addr is None:
                        continue
                    key_label = self._format_map_key(keys_addr, keys_meta, slot, display_idx)
                    self._add_child(f"[{key_label}]", val_addr, values_meta.elem_type)
            return False

        if meta.kind == "set" and meta.set_backing_field is not None:
            map_addr = _read_ptr(self._process, self._obj_addr + meta.set_backing_field.offset, self._cache.ptr_size) or 0
            map_meta = get_type_meta(self._target, self._process, self._cache, map_addr) if map_addr else None
            if map_meta is not None and map_meta.kind == "map":
                keys_addr, keys_meta, _, _, live_slots = _resolve_map_storage(
                    self._target, self._process, self._cache, map_addr, map_meta
                )
                if keys_meta is not None:
                    for display_idx, slot in enumerate(live_slots[:max_children]):
                        elem_addr = _array_element_address(self._cache, keys_addr, keys_meta.elem_type, slot)
                        if elem_addr is not None:
                            self._add_child(f"[{display_idx}]", elem_addr, keys_meta.elem_type)
            return False

        # Regular Kotlin object fields.
        for field in meta.fields[:max_children]:
            self._add_child(field.name, self._obj_addr + field.offset, field.rt_type)
        return False

    def _add_child(self, name: str, addr: int, rt_type: int) -> None:
        unique_name = name
        if unique_name in self._name_to_index:
            unique_name = f"{name} #{len(self._children)}"
        self._name_to_index[unique_name] = len(self._children)
        self._children.append((unique_name, addr, rt_type))

    def _format_map_key(self, keys_addr: int, keys_meta: TypeMeta, slot: int, fallback_idx: int) -> str:
        assert self._cache is not None
        key_addr = _array_element_address(self._cache, keys_addr, keys_meta.elem_type, slot)
        if key_addr is None:
            return str(fallback_idx)
        if keys_meta.elem_type == RT_OBJECT:
            ptr = _read_ptr(self._process, key_addr, self._cache.ptr_size)
            if ptr is None:
                return str(fallback_idx)
            if ptr == 0:
                return "null"
            return format_object_summary(self._target, self._process, self._cache, ptr, depth=1)
        return _format_primitive_at(self._process, key_addr, keys_meta.elem_type)

    def num_children(self) -> int:
        return len(self._children)

    def has_children(self) -> bool:
        return len(self._children) > 0

    def get_child_index(self, name: str) -> int:
        return self._name_to_index.get(name, -1)

    def get_child_at_index(self, index: int) -> Any:
        if index < 0 or index >= len(self._children):
            return None
        name, addr, rt_type = self._children[index]
        sb_type = _sb_type_for_rt(self._target, self._raw, rt_type)
        return self._raw.CreateValueFromAddress(name, addr, sb_type)


def _find_dwarf_member_offset(target: Any, type_names: Tuple[str, ...], field_name: str) -> Optional[int]:
    if target is None or not hasattr(target, "FindFirstType"):
        return None
    for type_name in type_names:
        try:
            sb_type = target.FindFirstType(type_name)
            if not sb_type or not sb_type.IsValid():
                continue
            num_fields = sb_type.GetNumberOfFields()
            for i in range(num_fields):
                field = sb_type.GetFieldAtIndex(i)
                if field and field.IsValid() and field.GetName() == field_name:
                    return int(field.GetOffsetInBytes())
        except Exception:
            continue
    return None


def _read_type_info_details(
    target: Any,
    process: Any,
    ptr_size: int,
    tip: int,
    min_instance_size: int,
    is_array: bool,
) -> Dict[str, Any]:
    """
    Reads `instanceSize_`, `flags_`, and `superType_` from `TypeInfo` using DWARF offsets
    when available, falling back to verified Kotlin/Native 64-bit ABI offsets.
    """
    inst_off = _find_dwarf_member_offset(target, ("TypeInfo", "struct TypeInfo"), "instanceSize_")
    flags_off = _find_dwarf_member_offset(target, ("TypeInfo", "struct TypeInfo"), "flags_")
    super_off = _find_dwarf_member_offset(target, ("TypeInfo", "struct TypeInfo"), "superType_")

    # Standard 64-bit Kotlin/Native TypeInfo layout:
    # +0x00 typeInfo_, +0x08 extendedInfo_, +0x10 flags_ (or unused_), +0x14 instanceSize_, +0x18 superType_
    if flags_off is None:
        flags_off = ptr_size * 2
    if inst_off is None:
        inst_off = ptr_size * 2 + 4
    if super_off is None:
        super_off = ptr_size * 3

    flags_val = _read_u32(process, tip + flags_off)
    raw_inst_size = _read_i32(process, tip + inst_off)
    super_ptr = _read_ptr(process, tip + super_off, ptr_size) or 0
    super_name = ""
    if super_ptr != 0 and super_ptr != tip:
        super_self = _read_ptr(process, super_ptr, ptr_size)
        if super_self == super_ptr:
            super_name = _resolve_symbol_class_name(target, super_ptr)

    instance_size: Optional[int] = None
    if not is_array and raw_inst_size is not None:
        if min_instance_size <= raw_inst_size <= 65536:
            instance_size = raw_inst_size

    return {
        "flags": flags_val,
        "rawInstanceSize": raw_inst_size,
        "instanceSize": instance_size,
        "superTypeName": super_name,
    }


def _is_likely_objc_pointer(target: Any, process: Any, ptr: int, ptr_size: int) -> bool:
    """
    Safely checks whether `ptr` is a tagged Objective-C pointer or points to readable memory
    whose `isa` word resolves to a readable Objective-C class pointer.
    """
    if ptr == 0:
        return False
    # ARM64 Objective-C tagged pointer has bit 63 set.
    if ptr_size == 8 and (ptr & (1 << 63)) != 0:
        return True
    if (ptr & (ptr_size - 1)) != 0 or ptr < 0x10000:
        return False
    isa_word = _read_ptr(process, ptr, ptr_size)
    if isa_word is None or isa_word == 0:
        return False
    # Mask arm64 / x86_64 non-pointer ISA bits to obtain the raw Class pointer.
    isa_masks = (0x0000000FFFFFFFF8, 0x00007FFFFFFFFFF8, ~0x7) if ptr_size == 8 else (0xFFFFFFFC,)
    cls_ptr = 0
    meta_isa = None
    for mask in isa_masks:
        cand_cls = isa_word & mask
        if cand_cls < 0x10000 or cand_cls == ptr:
            continue
        cand_meta = _read_ptr(process, cand_cls, ptr_size)
        if cand_meta is not None and cand_meta != 0:
            cls_ptr = cand_cls
            meta_isa = cand_meta
            break
    if cls_ptr == 0 or meta_isa is None:
        return False
    # Fast confirmation or rejection via symbol lookup on the class pointer.
    try:
        sb_addr = target.ResolveLoadAddress(cls_ptr)
        if sb_addr and sb_addr.IsValid():
            sym = sb_addr.GetSymbol()
            if sym and sym.IsValid():
                sym_name = sym.GetName() or ""
                if "OBJC_CLASS_$_" in sym_name or "OBJC_METACLASS_$_" in sym_name:
                    return True
                if (
                    "kclass:" in sym_name
                    or "ktype:" in sym_name
                    or "ktypew:" in sym_name
                    or "vtable for" in sym_name
                    or "_ZTV" in sym_name
                    or "typeinfo for" in sym_name
                ):
                    return False
    except Exception:
        pass
    # Require a readable metaclass pointer as well so arbitrary C++ structs / counters are rejected.
    for mask in isa_masks:
        meta_ptr = meta_isa & mask
        if meta_ptr >= 0x10000 and _read_ptr(process, meta_ptr, ptr_size) is not None:
            return True
    return False


def _inspect_objc_object(target: Any, process: Any, ptr: int, ptr_size: int) -> Optional[Dict[str, Any]]:
    """
    Confirms whether `ptr` is a live Objective-C object and extracts its class name,
    object description, and instance variables for the Memory Layout Inspector.
    """
    if not _is_likely_objc_pointer(target, process, ptr, ptr_size):
        return None
    if lldb is None or target is None:
        return None

    class_name = ""
    description = ""
    ivars: List[Dict[str, str]] = []

    try:
        # 1. Confirm via Objective-C runtime `object_getClassName((id)ptr)`.
        cls_val = _evaluate_fast(target, f"(const char *)object_getClassName((id){ptr:#x})")
        if cls_val and cls_val.GetError().Success():
            cstr_addr = int(cls_val.GetValueAsUnsigned(0))
            if cstr_addr != 0:
                name = _read_cstring(process, cstr_addr, 256)
                if name and name != "nil":
                    class_name = name
    except Exception:
        pass

    if not class_name:
        return None

    try:
        # 2. Construct an ObjC `id` SBValue to read description & ivars safely.
        id_val = _evaluate_fast(target, f"(id){ptr:#x}")
        if id_val and id_val.GetError().Success():
            try:
                dyn = id_val.GetDynamicValue(lldb.eDynamicCanRunTarget)
                if dyn and dyn.IsValid() and dyn.GetError().Success():
                    id_val = dyn
            except Exception:
                pass
            # Prefer side-effect-free LLDB summary before falling back to GetObjectDescription (`po`),
            # which runs ObjC `-description` and can deadlock during single-stepping.
            try:
                summary = id_val.GetSummary()
                if summary:
                    description = str(summary).strip()
            except Exception:
                pass
            if not description:
                try:
                    desc = id_val.GetObjectDescription()
                    if desc:
                        description = str(desc).strip()
                except Exception:
                    pass
            try:
                num_children = min(int(id_val.GetNumChildren()), _MAX_OBJC_IVARS)
                for i in range(num_children):
                    child = id_val.GetChildAtIndex(i)
                    if not child or not child.IsValid():
                        continue
                    cname = str(child.GetName() or f"ivar_{i}")
                    ctype = str(child.GetTypeName() or "")
                    cval = child.GetSummary() or child.GetValue() or ""
                    ivars.append({
                        "name": cname,
                        "type": ctype,
                        "value": str(cval),
                    })
            except Exception:
                pass
    except Exception:
        pass

    return {
        "address": f"{ptr:#x}",
        "className": class_name,
        "description": description,
        "ivars": ivars,
    }


def _inspect_extra_object_data(
    target: Any,
    process: Any,
    ptr_size: int,
    obj_addr: int,
    extra_ptr: int,
) -> Dict[str, Any]:
    """
    Inspects Kotlin/Native `mm::ExtraObjectData` attached to `obj_addr`, resolving
    `associatedObject_` and checking whether it is a live Objective-C object.
    """
    base_off = _find_dwarf_member_offset(
        target, ("kotlin::mm::ExtraObjectData", "ExtraObjectData"), "baseObject_"
    )
    assoc_off = _find_dwarf_member_offset(
        target, ("kotlin::mm::ExtraObjectData", "ExtraObjectData"), "associatedObject_"
    )
    weak_off = _find_dwarf_member_offset(
        target, ("kotlin::mm::ExtraObjectData", "ExtraObjectData"), "weakReferenceCounter_"
    )
    flags_off = _find_dwarf_member_offset(
        target, ("kotlin::mm::ExtraObjectData", "ExtraObjectData"), "flags_"
    )

    candidate_assoc_ptrs: List[int] = []
    if assoc_off is not None:
        val = _read_ptr(process, extra_ptr + assoc_off, ptr_size)
        if val is not None and val != 0:
            candidate_assoc_ptrs.append(val)
    else:
        # Kotlin/Native `mm::ExtraObjectData` field order varies across K/N 1.9 / 2.0 / 2.4+
        # (e.g. `typeInfo_` at +0x00, followed by `baseObject_`, `flags_`, `associatedObject_`,
        # `weakReferenceCounter_` in different orders depending on runtime version).
        # Probe pointer-aligned slots +1..+6 while skipping self/object/TypeInfo pointers.
        type_info_ptr = _read_ptr(process, extra_ptr, ptr_size) or 0
        skip_addrs = {0, obj_addr, extra_ptr, type_info_ptr}
        for slot in range(1, 7):
            val = _read_ptr(process, extra_ptr + ptr_size * slot, ptr_size)
            if val is not None and val not in skip_addrs and val not in candidate_assoc_ptrs:
                candidate_assoc_ptrs.append(val)

    associated_objc: Optional[Dict[str, Any]] = None
    associated_raw_addr: Optional[str] = None
    for cand in candidate_assoc_ptrs:
        objc_info = _inspect_objc_object(target, process, cand, ptr_size)
        if objc_info is not None:
            associated_objc = objc_info
            associated_raw_addr = objc_info["address"]
            break
    if associated_raw_addr is None and assoc_off is not None and candidate_assoc_ptrs:
        associated_raw_addr = f"{candidate_assoc_ptrs[0]:#x}"

    has_weak_ref = False
    if weak_off is not None:
        weak_ptr = _read_ptr(process, extra_ptr + weak_off, ptr_size)
        has_weak_ref = bool(weak_ptr)

    extra_flags = _read_u32(process, extra_ptr + flags_off) if flags_off is not None else None

    return {
        "extraObjectDataAddr": f"{extra_ptr:#x}",
        "associatedObjectRawAddr": associated_raw_addr,
        "associatedObjC": associated_objc,
        "hasWeakReferenceCounter": has_weak_ref,
        "extraFlags": extra_flags,
    }


def _compute_container_stats(
    target: Any,
    process: Any,
    cache: ProcessCache,
    obj_addr: int,
    meta: TypeMeta,
) -> Optional[Dict[str, Any]]:
    if meta.kind == "list":
        backing_addr, backing_meta, _, length = _resolve_list_backing(target, process, cache, obj_addr, meta)
        if backing_addr != 0 and backing_meta is not None:
            capacity = _array_count(process, cache, backing_addr)
            elem_size = _RT_SIZE_64.get(backing_meta.elem_type, cache.ptr_size)
            header_size = _align_up(cache.ptr_size * 2, elem_size)
            backing_bytes = _align_up(header_size + capacity * elem_size, cache.ptr_size)
            wasted_bytes = max(0, capacity - length) * elem_size
            return {
                "kind": meta.simple_name,
                "backingAddress": f"{backing_addr:#x}",
                "usedCount": length,
                "capacity": capacity,
                "backingBytes": backing_bytes,
                "wastedBytes": wasted_bytes,
            }
    elif meta.kind == "map":
        keys_addr, keys_meta, values_addr, values_meta, live_slots = _resolve_map_storage(
            target, process, cache, obj_addr, meta
        )
        if keys_addr != 0 and keys_meta is not None and values_addr != 0 and values_meta is not None:
            capacity = _array_count(process, cache, keys_addr)
            used = len(live_slots)
            if meta.map_size_field is not None:
                sv = _read_i32(process, obj_addr + meta.map_size_field.offset)
                if sv is not None and sv >= 0:
                    used = sv
            k_elem = _RT_SIZE_64.get(keys_meta.elem_type, cache.ptr_size)
            v_elem = _RT_SIZE_64.get(values_meta.elem_type, cache.ptr_size)
            k_bytes = _align_up(_align_up(cache.ptr_size * 2, k_elem) + capacity * k_elem, cache.ptr_size)
            v_bytes = _align_up(_align_up(cache.ptr_size * 2, v_elem) + capacity * v_elem, cache.ptr_size)
            wasted = max(0, capacity - used) * (k_elem + v_elem)
            return {
                "kind": meta.simple_name,
                "backingAddress": f"{keys_addr:#x}",
                "usedCount": used,
                "capacity": capacity,
                "backingBytes": k_bytes + v_bytes,
                "wastedBytes": wasted,
            }
    return None


def inspect_object_layout(
    target: Any,
    process: Any,
    cache: ProcessCache,
    obj_addr: int,
) -> Dict[str, Any]:
    """
    Produces a complete byte-level memory layout report for a Kotlin/Native object or array,
    including ObjHeader/ExtraObjectData/associated ObjC object, exact field offsets & values,
    alignment padding holes, container backing storage stats, and a raw hex dump.
    """
    if obj_addr == 0:
        return {"error": "Null object pointer (0x0)."}

    header_info = resolve_header_info(process, obj_addr, cache.ptr_size)
    if header_info is None:
        return {"error": f"Address {obj_addr:#x} is not a valid Kotlin/Native ObjHeader."}

    raw_header, gc_tag_bits, tip, extra_ptr = header_info
    meta = get_type_meta(target, process, cache, obj_addr)
    if meta is None:
        return {"error": f"Unable to resolve TypeInfo metadata at {tip:#x}."}

    ptr_size = cache.ptr_size
    segments: List[Dict[str, Any]] = []

    header_value_desc = (
        f"ExtraObjectData @ {extra_ptr:#x} -> TypeInfo @ {tip:#x}"
        if extra_ptr is not None
        else f"TypeInfo @ {tip:#x}"
    )
    if gc_tag_bits != 0:
        header_value_desc += f" (GC tag bits: 0b{gc_tag_bits:02b})"

    segments.append({
        "offset": 0,
        "size": ptr_size,
        "kind": "header",
        "name": "ObjHeader.typeInfoOrMeta_",
        "typeName": "TypeInfo*" if extra_ptr is None else "ExtraObjectData*",
        "value": header_value_desc,
        "childAddress": None,
        "isGcRef": False,
    })

    array_count = 0
    array_elem_type = ""
    array_elem_size = 0
    header_size = ptr_size
    payload_size = 0
    padding_size = 0
    total_size = ptr_size

    if meta.is_array:
        array_count = _array_count(process, cache, obj_addr)
        array_elem_size = _RT_SIZE_64.get(meta.elem_type, ptr_size)
        array_elem_type = _RT_TYPE_NAMES.get(meta.elem_type, f"rt#{meta.elem_type}")
        segments.append({
            "offset": ptr_size,
            "size": 4,
            "kind": "header",
            "name": "ArrayHeader.count_",
            "typeName": "UInt32",
            "value": f"{array_count} ({_plural(array_count, 'element', 'elements')})",
            "childAddress": None,
            "isGcRef": False,
        })
        header_size = ptr_size + 4
        base_off = _align_up(ptr_size * 2, array_elem_size)
        if base_off > header_size:
            pad_len = base_off - header_size
            padding_size += pad_len
            segments.append({
                "offset": header_size,
                "size": pad_len,
                "kind": "padding",
                "name": "<header alignment padding>",
                "typeName": "padding",
                "value": f"{pad_len} B",
                "childAddress": None,
                "isGcRef": False,
            })

        preview_count = min(array_count, _MAX_LAYOUT_ARRAY_PREVIEW)
        for i in range(preview_count):
            elem_off = base_off + i * array_elem_size
            elem_addr = obj_addr + elem_off
            child_addr_hex: Optional[str] = None
            if meta.elem_type == RT_OBJECT:
                child_ptr = _read_ptr(process, elem_addr, ptr_size)
                if child_ptr is None:
                    val_str = "?"
                elif child_ptr == 0:
                    val_str = "null"
                else:
                    try:
                        val_str = format_object_summary(target, process, cache, child_ptr, depth=0)
                    except Exception:
                        val_str = f"{child_ptr:#x}"
                    child_addr_hex = f"{child_ptr:#x}"
            else:
                val_str = _format_primitive_at(process, elem_addr, meta.elem_type)
            segments.append({
                "offset": elem_off,
                "size": array_elem_size,
                "kind": "ref" if meta.elem_type == RT_OBJECT else "element",
                "name": f"[{i}]",
                "typeName": array_elem_type,
                "value": val_str,
                "childAddress": child_addr_hex,
                "isGcRef": meta.elem_type == RT_OBJECT,
            })

        if array_count > preview_count:
            rem_count = array_count - preview_count
            rem_off = base_off + preview_count * array_elem_size
            rem_size = rem_count * array_elem_size
            segments.append({
                "offset": rem_off,
                "size": rem_size,
                "kind": "element",
                "name": f"[{preview_count}..{array_count - 1}]",
                "typeName": f"{array_elem_type} × {rem_count}",
                "value": f"({rem_count} more elements, {rem_size} B)",
                "childAddress": None,
                "isGcRef": meta.elem_type == RT_OBJECT,
            })

        payload_size = array_count * array_elem_size
        raw_end = base_off + payload_size
        total_size = _align_up(raw_end, ptr_size)
        if total_size > raw_end:
            trail_pad = total_size - raw_end
            padding_size += trail_pad
            segments.append({
                "offset": raw_end,
                "size": trail_pad,
                "kind": "padding",
                "name": "<trailing alignment padding>",
                "typeName": "padding",
                "value": f"{trail_pad} B",
                "childAddress": None,
                "isGcRef": False,
            })
        type_details = _read_type_info_details(target, process, ptr_size, tip, total_size, is_array=True)
    else:
        sorted_fields = sorted(meta.fields, key=lambda f: f.offset)
        cursor = ptr_size
        max_field_end = ptr_size
        for field in sorted_fields:
            fsize = _RT_SIZE_64.get(field.rt_type, ptr_size)
            if field.offset > cursor:
                pad_len = field.offset - cursor
                padding_size += pad_len
                segments.append({
                    "offset": cursor,
                    "size": pad_len,
                    "kind": "padding",
                    "name": "<alignment padding>",
                    "typeName": "padding",
                    "value": f"{pad_len} B",
                    "childAddress": None,
                    "isGcRef": False,
                })
            field_addr = obj_addr + field.offset
            child_addr_hex = None
            field_type_label = _RT_TYPE_NAMES.get(field.rt_type, f"rt#{field.rt_type}")
            if field.rt_type == RT_OBJECT:
                child_ptr = _read_ptr(process, field_addr, ptr_size)
                if child_ptr is None:
                    val_str = "?"
                elif child_ptr == 0:
                    val_str = "null"
                else:
                    child_meta = get_type_meta(target, process, cache, child_ptr)
                    if child_meta is not None:
                        field_type_label = f"Ref<{child_meta.simple_name}>"
                    try:
                        val_str = format_object_summary(target, process, cache, child_ptr, depth=0)
                    except Exception:
                        val_str = f"{child_ptr:#x}"
                    child_addr_hex = f"{child_ptr:#x}"
            else:
                val_str = _format_primitive_at(process, field_addr, field.rt_type)

            segments.append({
                "offset": field.offset,
                "size": fsize,
                "kind": "ref" if field.rt_type == RT_OBJECT else "field",
                "name": field.name,
                "typeName": field_type_label,
                "value": val_str,
                "childAddress": child_addr_hex,
                "isGcRef": field.rt_type == RT_OBJECT,
            })
            payload_size += fsize
            cursor = max(cursor, field.offset + fsize)
            max_field_end = max(max_field_end, field.offset + fsize)

        type_details = _read_type_info_details(target, process, ptr_size, tip, max_field_end, is_array=False)
        reported_inst = type_details.get("instanceSize")
        total_size = reported_inst if reported_inst is not None else _align_up(max_field_end, ptr_size)
        if not meta.has_extended_info and total_size > cursor:
            opaque_len = total_size - cursor
            payload_size += opaque_len
            segments.append({
                "offset": cursor,
                "size": opaque_len,
                "kind": "field",
                "name": "<fields unavailable (no ExtendedTypeInfo)>",
                "typeName": "opaque",
                "value": f"{opaque_len} B",
                "childAddress": None,
                "isGcRef": False,
            })
            cursor = total_size
        elif total_size > cursor:
            trail_pad = total_size - cursor
            padding_size += trail_pad
            segments.append({
                "offset": cursor,
                "size": trail_pad,
                "kind": "padding",
                "name": "<trailing alignment padding>",
                "typeName": "padding",
                "value": f"{trail_pad} B",
                "childAddress": None,
                "isGcRef": False,
            })

    extra_details = None
    if extra_ptr is not None:
        try:
            extra_details = _inspect_extra_object_data(target, process, ptr_size, obj_addr, extra_ptr)
        except Exception:
            extra_details = {
                "extraObjectDataAddr": f"{extra_ptr:#x}",
                "associatedObjectRawAddr": None,
                "associatedObjC": None,
                "hasWeakReferenceCounter": False,
                "extraFlags": None,
            }
    try:
        container_stats = _compute_container_stats(target, process, cache, obj_addr, meta)
    except Exception:
        container_stats = None

    dump_len = min(total_size, _MAX_LAYOUT_HEX_BYTES)
    raw_bytes = _read_bytes(process, obj_addr, dump_len)
    raw_hex = raw_bytes.hex() if raw_bytes is not None else ""

    utilization = round(((total_size - padding_size) * 100.0 / total_size), 1) if total_size > 0 else 100.0

    return {
        "address": f"{obj_addr:#x}",
        "qualifiedName": meta.qualified_name or meta.simple_name,
        "simpleName": meta.simple_name,
        "kind": meta.kind,
        "ptrSize": ptr_size,
        "headerRaw": f"{raw_header:#x}",
        "gcTagBits": gc_tag_bits,
        "typeInfoAddr": f"{tip:#x}",
        "superTypeName": type_details.get("superTypeName") or "",
        "typeFlags": type_details.get("flags"),
        "hasExtraObjectData": extra_ptr is not None,
        "extraObjectDataAddr": extra_details["extraObjectDataAddr"] if extra_details else None,
        "associatedObjectRawAddr": extra_details["associatedObjectRawAddr"] if extra_details else None,
        "associatedObjC": extra_details["associatedObjC"] if extra_details else None,
        "hasWeakReferenceCounter": extra_details["hasWeakReferenceCounter"] if extra_details else False,
        "totalSize": total_size,
        "headerSize": header_size,
        "payloadSize": payload_size,
        "paddingSize": padding_size,
        "utilizationPercent": utilization,
        "arrayCount": array_count,
        "arrayElemType": array_elem_type,
        "arrayElemSize": array_elem_size,
        "segments": segments,
        "containerStats": container_stats,
        "rawHex": raw_hex,
    }


def _strip_var_addr_suffix(expr: str) -> str:
    idx = expr.rfind(" @ 0x")
    if idx < 0:
        idx = expr.rfind(" @ 0X")
    if idx > 0:
        suffix = expr[idx + 5:].strip()
        if suffix and all(c in "0123456789abcdefABCDEF" for c in suffix):
            return expr[:idx].strip()
    return expr


def _emit_layout_json(result: Any, report: Dict[str, Any]) -> None:
    # Always use ASCII-escaped JSON so SBCommandReturnObject.PutCString never raises
    # UnicodeEncodeError on lone UTF-16 surrogates or exotic bytes inside Kotlin Strings.
    payload = json.dumps(report, ensure_ascii=True)
    result.PutCString(f"{_LAYOUT_JSON_BEGIN}\n{payload}\n{_LAYOUT_JSON_END}")


def kift_layout_command(debugger: Any, command: str, result: Any, internal_dict: Dict[str, Any]) -> None:
    """LLDB command `kift-layout <hex_addr_or_expr>` printing JSON layout for Kift UI."""
    arg = (command or "").strip()
    if not arg:
        _emit_layout_json(result, {"error": "Usage: kift-layout <0xAddress | variable>"})
        return
    target = debugger.GetSelectedTarget()
    process = target.GetProcess() if target else None
    if not process or not process.IsValid():
        _emit_layout_json(result, {"error": "No active debug process."})
        return

    obj_addr = 0
    try:
        if arg.startswith(("0x", "0X")):
            obj_addr = int(arg, 16)
        elif arg.isdigit():
            obj_addr = int(arg, 10)
        else:
            expr = _strip_var_addr_suffix(arg)
            thread = process.GetSelectedThread()
            frame = thread.GetSelectedFrame() if thread else None
            if not frame or not frame.IsValid():
                _emit_layout_json(result, {"error": f"No active stack frame to resolve '{expr}'."})
                return
            val = frame.FindVariable(expr)
            if (not val or not val.IsValid()) and hasattr(frame, "GetValueForVariablePath"):
                val = frame.GetValueForVariablePath(expr)
            if not val or not val.IsValid():
                val = frame.EvaluateExpression(expr, _fast_expression_options())
            if not val or not val.IsValid():
                _emit_layout_json(result, {"error": f"Unable to resolve variable or expression '{expr}'."})
                return
            val_err = val.GetError()
            if val_err and not val_err.Success():
                err_msg = val_err.GetCString() or f"Failed to evaluate '{expr}'."
                _emit_layout_json(result, {"error": f"Failed to resolve '{expr}': {err_msg}"})
                return
            raw = val.GetNonSyntheticValue()
            obj_addr = int(raw.GetValueAsUnsigned(0))
    except Exception as exc:
        _emit_layout_json(result, {"error": f"Failed to resolve '{arg}': {exc}"})
        return

    try:
        cache = get_process_cache(process)
        report = inspect_object_layout(target, process, cache, obj_addr)
        _emit_layout_json(result, report)
    except Exception as exc:
        _emit_layout_json(result, {"error": f"Layout inspection failed ({type(exc).__name__}): {exc}"})


def __lldb_init_module(debugger: Any, internal_dict: Dict[str, Any]) -> None:
    if lldb is None:
        return
    reset_cache()
    debugger.HandleCommand(
        f'type summary add --category {KOTLIN_CATEGORY} --expand -F {__name__}.kotlin_object_summary "ObjHeader *" "ArrayHeader *"'
    )
    debugger.HandleCommand(
        f'type synthetic add --category {KOTLIN_CATEGORY} -l {__name__}.KonanFastSyntheticProvider "ObjHeader *" "ArrayHeader *"'
    )
    debugger.HandleCommand(f"type category enable {KOTLIN_CATEGORY}")
    debugger.HandleCommand(
        f"command script add -f {__name__}.kift_layout_command kift-layout"
    )
    debugger.HandleCommand("settings set target.process.thread.step-avoid-regexp ^::Kotlin_")
