package app.aemu.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Test

class ProductOverlayTest {
    private fun tree(test: (File) -> Unit) {
        val root = Files.createTempDirectory("aess-product-overlay").toFile()
        try {
            File(root, "vendor").mkdirs()
            File(root, "vendor/build.prop").writeText("ro.product.vendor.device=dew\nro.product.vendor.name=vnd_dew\n")
            test(root)
        } finally { root.deleteRecursively() }
    }
    private fun put(root: File, rel: String, text: String) = File(root, rel).apply { parentFile.mkdirs(); writeText(text) }

    @Test fun miExtFileIsAddedAndReplacesTheOriginal() = tree { root ->
        put(root, "product/overlay/Own.apk", "own")
        put(root, "product/overlay/Both.apk", "original")
        put(root, "mi_ext/product/overlay/Both.apk", "from mi_ext")
        put(root, "mi_ext/product/etc/permissions/privapp-permissions-miext.xml", "<permissions/>")
        val r = ProductOverlay.apply(root)!!
        assertEquals(2, r.fromMiExt)
        assertEquals(1, r.replaced)
        assertEquals("own", File(root, "product/overlay/Own.apk").readText())
        assertEquals("from mi_ext", File(root, "product/overlay/Both.apk").readText())
        assertEquals("<permissions/>", File(root, "product/etc/permissions/privapp-permissions-miext.xml").readText())
    }

    @Test fun codenameDirectoryWinsOverMiExt() = tree { root ->
        put(root, "product/etc/a.xml", "original")
        put(root, "mi_ext/product/etc/a.xml", "mi_ext")
        put(root, "product/dew/etc/a.xml", "codename")
        put(root, "product/dew/priv-app/X/X.apk", "x")
        val r = ProductOverlay.apply(root)!!
        assertEquals("dew", r.codename)
        assertEquals("codename", File(root, "product/etc/a.xml").readText())
        assertEquals("x", File(root, "product/priv-app/X/X.apk").readText())
    }

    @Test fun reservedDirectoryIsNeverACodename() = tree { root ->
        File(root, "vendor/build.prop").writeText("ro.product.device=etc\n")
        put(root, "product/etc/keep.xml", "keep")
        val r = ProductOverlay.apply(root)!!
        assertNull(r.codename)
        assertEquals("keep", File(root, "product/etc/keep.xml").readText())
    }

    @Test fun secondRunChangesNothing() = tree { root ->
        put(root, "product/etc/a.xml", "original")
        put(root, "mi_ext/product/etc/a.xml", "mi_ext")
        put(root, "mi_ext/product/etc/b.xml", "b")
        ProductOverlay.apply(root)
        val inode = Files.getAttribute(File(root, "product/etc/a.xml").toPath(), "unix:ino")
        val r = ProductOverlay.apply(root)!!
        assertEquals(0, r.replaced)
        assertEquals(0, r.failed)
        assertEquals(inode, Files.getAttribute(File(root, "product/etc/a.xml").toPath(), "unix:ino"))
        assertEquals("mi_ext", File(root, "product/etc/a.xml").readText())
    }

    @Test fun symlinksAreCopiedAsLinksAndNotFollowed() = tree { root ->
        File(root, "product").mkdirs()
        put(root, "mi_ext/product/lib64/real.so", "so")
        Files.createSymbolicLink(File(root, "mi_ext/product/lib64/alias.so").toPath(), Paths.get("real.so"))
        ProductOverlay.apply(root)
        assertEquals("real.so", Files.readSymbolicLink(File(root, "product/lib64/alias.so").toPath()).toString())
        assertEquals("so", File(root, "product/lib64/alias.so").readText())
    }

    @Test fun oldLayoutUsesSystemProduct() = tree { root ->
        put(root, "system/product/etc/a.xml", "original")
        put(root, "mi_ext/product/etc/a.xml", "mi_ext")
        val r = ProductOverlay.apply(root)!!
        assertEquals("system/product", r.product)
        assertEquals("mi_ext", File(root, "system/product/etc/a.xml").readText())
    }

    @Test fun noProductDirectoryMeansNothingToDo() = tree { root ->
        put(root, "mi_ext/product/etc/a.xml", "x")
        assertNull(ProductOverlay.apply(root))
    }

    @Test fun linkOutOfTheTreeIsNotWrittenThrough() = tree { root ->
        val outside = Files.createTempDirectory("aess-outside").toFile()
        try {
            Files.createSymbolicLink(File(root, "product").toPath(), outside.toPath())
            put(root, "mi_ext/product/etc/a.xml", "x")
            assertNull(ProductOverlay.apply(root))
            assertEquals(0, outside.listFiles().orEmpty().size)
        } finally { outside.deleteRecursively() }
    }
}
