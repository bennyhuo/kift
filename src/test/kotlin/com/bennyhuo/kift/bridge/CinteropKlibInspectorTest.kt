package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CinteropKlibInspectorTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun detectsCinteropKlibArchivesAndUnpackedDirsViaManifest() {
        val root = temp.root.toPath().toRealPath()

        val cinteropZip = writeKlibZip(
            root.resolve("lib-cinterop-demo.klib"),
            "builtins_platform=NATIVE\ninterop=true\npackage=com.example.demo\n"
        )
        val regularZip = writeKlibZip(
            root.resolve("compose-ui.klib"),
            "builtins_platform=NATIVE\npackage=androidx.compose.ui\n"
        )
        val corruptCinteropName = Files.writeString(root.resolve("foo-cinterop-bar.klib"), "not a zip")
        val corruptRegularName = Files.writeString(root.resolve("foo.klib"), "not a zip")

        val unpackedInterop = Files.createDirectories(root.resolve("unpacked-interop"))
        Files.createDirectories(unpackedInterop.resolve("default/linkdata/package_demo"))
        Files.writeString(unpackedInterop.resolve("default/manifest"), "interop=true\n")

        val unpackedRegular = Files.createDirectories(root.resolve("unpacked-regular"))
        Files.createDirectories(unpackedRegular.resolve("default/linkdata/package_demo"))
        Files.writeString(unpackedRegular.resolve("default/manifest"), "package=demo\n")

        assertTrue(CinteropKlibInspector.isCinteropKlibArchive(cinteropZip))
        assertFalse(CinteropKlibInspector.isCinteropKlibArchive(regularZip))
        assertTrue(CinteropKlibInspector.isCinteropKlibArchive(corruptCinteropName))
        assertFalse(CinteropKlibInspector.isCinteropKlibArchive(corruptRegularName))
        assertFalse(CinteropKlibInspector.isCinteropKlibArchive(root.resolve("missing.klib")))

        assertTrue(CinteropKlibInspector.isCinteropKlibPath("$cinteropZip!/default/linkdata/package_demo/0_demo.knm"))
        assertFalse(CinteropKlibInspector.isCinteropKlibPath("$regularZip!/default/linkdata/package_demo/0_demo.knm"))
        assertTrue(CinteropKlibInspector.isCinteropKlibPath(unpackedInterop.resolve("default/linkdata/package_demo/0_demo.knm").toString()))
        assertFalse(CinteropKlibInspector.isCinteropKlibPath(unpackedRegular.resolve("default/linkdata/package_demo/0_demo.knm").toString()))
        assertFalse(CinteropKlibInspector.isCinteropKlibPath(null))
    }

    @Test
    fun normalizesObjCProtocolAndClassNames() {
        val proto = CinteropKlibInspector.classifyTypeName(
            "KiftShowcaseCorePerformanceServiceProtocol",
            true,
            "com.bennyhuo.kift.showcase"
        )
        assertEquals("KiftShowcaseCorePerformanceService", proto.nativeName)
        assertEquals(CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL, proto.kind)

        val protoMeta = CinteropKlibInspector.classifyTypeName(
            "KiftShowcaseCorePerformanceServiceProtocolMeta",
            true,
            "com.bennyhuo.kift.showcase"
        )
        assertEquals("KiftShowcaseCorePerformanceService", protoMeta.nativeName)
        assertEquals(CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL, protoMeta.kind)

        val classMeta = CinteropKlibInspector.classifyTypeName(
            "UIViewControllerMeta",
            true,
            "platform.UIKit"
        )
        assertEquals("UIViewController", classMeta.nativeName)
        assertEquals(CinteropKlibInspector.NativeSymbolKind.OBJC_CLASS, classMeta.kind)

        val cls = CinteropKlibInspector.classifyTypeName(
            "ComposePerformanceServiceImpl",
            false,
            "com.bennyhuo.kift.showcase"
        )
        assertEquals("ComposePerformanceServiceImpl", cls.nativeName)
        assertEquals(CinteropKlibInspector.NativeSymbolKind.OBJC_CLASS, cls.kind)
    }

    private fun writeKlibZip(file: Path, manifest: String): Path {
        ZipOutputStream(Files.newOutputStream(file)).use { out ->
            out.putNextEntry(ZipEntry("default/manifest"))
            out.write(manifest.toByteArray(StandardCharsets.UTF_8))
            out.closeEntry()
        }
        return file
    }
}
