/* AEmulator Plus addition, 2026-11-21. GPL-3.0; see LICENSE. */
package app.aemu.core

import android.content.Context
import android.net.Uri
import java.io.File

/** Android side of [MagiskCore]: installing a picked Magisk APK into a stopped VM and taking it out again. */
internal object MagiskSupport {
    /**
     * Offered for the native engine and an arm64 firmware with a 64-bit side. A firmware that is 32-bit only would need
     * the armeabi-v7a build under qemu-arm, which has no setns/mount stand-ins: not done.
     */
    fun offered(img: GuestImage, root: File): Boolean =
        img.effective().engine == Engine.N64 && img.arch == GuestArch.ARM && MagiskCore.hasArm64Userland(root)

    /** [uri] is the Magisk app APK (the full app, not the stub). Stop all VMs first, as for the other imports. */
    fun install(ctx: Context, id: String, uri: Uri): MagiskCore.Info =
        VmStorageLease(ctx.filesDir).use { lease ->
            val paths = VmPaths(ctx, id)
            val apk = File(ctx.cacheDir, "magisk-${System.nanoTime()}.apk")
            val old: GuestImage

            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            old = ImageStore.get(ctx, id) ?: error("VM no longer exists")
            require(offered(old, paths.root)) { "Magisk requires an ARM64 Android guest" }
            try {
                val packageName: String
                val info: MagiskCore.Info

                (ctx.contentResolver.openInputStream(uri) ?: error("Cannot open the APK")).use { i ->
                    apk.outputStream().use { i.copyTo(it) }
                }
                packageName = ctx.packageManager.getPackageArchiveInfo(apk.path, 0)?.packageName
                    ?: error("Cannot read the root manager APK")
                info = MagiskCore.install(paths.root, apk, packageName)
                ImageStore.update(ctx, id) { it.copy(sizeBytes = ImageStore.du(paths.dir)) }
                info
            } finally { apk.delete() }
        }

    fun remove(ctx: Context, id: String) {
        val paths = VmPaths(ctx, id)

        VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            MagiskCore.uninstall(paths.root)
            ImageStore.update(ctx, id) { saved ->
                val settings = if (saved.settings.rootMethod == RootMethod.MAGISK) {
                    saved.settings.copy(rootMethod = RootMethod.NONE)
                } else saved.settings
                saved.copy(settings = settings, sizeBytes = ImageStore.du(paths.dir))
            }
        }
    }
}
