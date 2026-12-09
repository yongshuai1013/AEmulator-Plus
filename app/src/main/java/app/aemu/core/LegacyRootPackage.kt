package app.aemu.core

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

internal enum class LegacyRootPackage(val method: RootMethod, val packageName: String) {
    SUPERSU(RootMethod.SUPERSU, "eu.chainfire.supersu"),
    CHAINSDD(RootMethod.CHAINSDD, "com.noshufou.android.su");

    private val storagePath get() = "/data/.aemu-${method.id}"
    private val backupSuffix get() = ".aemu-${method.id}-original"
    private val files get() = if (this == SUPERSU) SUPER_SU_FILES else CHAINSDD_FILES

    private data class Payload(val directory: String, val elf: Pair<Int, Int>)

    enum class BootStage {
        WAITING_FOR_ANDROID,
        MANAGER_INSTALLED,
        FAILED,
    }

    data class BootStatus(val stage: BootStage, val detail: String)

    fun offered(img: GuestImage): Boolean = when (this) {
        SUPERSU -> (img.api in 21..25 && img.engine == Engine.N64) ||
            (img.api in 18..19 && img.engine == Engine.KK && !GuestRunner.usesDirectNative32(img))
        CHAINSDD -> img.api in 3..17 && img.engine == Engine.KK && !GuestRunner.usesDirectNative32(img)
    }

    fun runner(paths: VmPaths, img: GuestImage): File = paths.nativeBin(when {
        this == SUPERSU && img.engine == Engine.N64 -> Kernel64.forApi(img.api).runner
        img.arch == GuestArch.ARM -> CHAINSDD_ARM_RUNNER
        else -> img.arch.translator(img.engine)
    })

    fun runnerSupported(runner: File, engine: Engine): Boolean {
        val marker = when {
            this == CHAINSDD -> CHAINSDD_ENV
            engine == Engine.N64 -> "aemu-supersu-sockets-v2"
            else -> SUPERSU_QEMU_ENV
        }

        return runCatching { runner.readBytes().toString(Charsets.ISO_8859_1).contains(marker) }.getOrDefault(false)
    }

    fun activeSu(root: File): File = storage(root, "active/su")

    fun installed(root: File): Boolean = storage(root, "package.zip").isFile

    fun bootStatus(paths: VmPaths): BootStatus? = runCatching {
        val text = statusFile(paths).readText()
        BootStatus(BootStage.valueOf(text.substringBefore('\n')), text.substringAfter('\n', ""))
    }.getOrNull()

    fun recordBootStatus(paths: VmPaths, stage: BootStage, detail: String) {
        val status = statusFile(paths)
        val temp = File(paths.bin, "${status.name}.tmp")

        Files.createDirectories(paths.bin.toPath())
        temp.writeText("${stage.name}\n${detail.take(500)}")
        Files.move(temp.toPath(), status.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun statusFile(paths: VmPaths): File = File(paths.bin, "${method.id}-root.status")

    fun managerApk(root: File): File = storage(root, "active/Superuser.apk")

    fun managerInstallPending(root: File): Boolean = storage(root, "manager.pending").isFile

    fun clearManagerInstall(root: File) {
        Files.deleteIfExists(storage(root, "manager.pending").toPath())
    }

    fun install(ctx: Context, id: String, uri: Uri) {
        val paths = VmPaths(ctx, id)
        val lease = VmStorageLease(ctx.filesDir)
        val dest = storage(paths.root, "package.zip")
        val pending = storage(paths.root, "package.new")
        val scratch = File(paths.bin, "${method.id}-import")

        lease.use {
            val img: GuestImage
            val manager: android.content.pm.PackageInfo

            it.acquire()
            GuestStorageWriters.requireIdle(ctx)
            img = ImageStore.get(ctx, id) ?: error("VM no longer exists")
            require(offered(img.effective(BinderProtocol.wants8(paths)))) { "This root package is unavailable on the VM’s Android version or engine" }
            check(dest.parentFile?.mkdirs() == true || dest.parentFile?.isDirectory == true)
            Files.deleteIfExists(pending.toPath())
            try {
                (ctx.contentResolver.openInputStream(uri) ?: error("Cannot open the root package")).use { input ->
                    pending.outputStream().use { output -> input.copyTo(output) }
                }
                unpack(paths.root, img, pending, scratch)
                manager = ctx.packageManager.getPackageArchiveInfo(File(scratch, "Superuser.apk").path, 0)
                    ?: error("The archive must contain a valid manager APK")
                require(manager.packageName == packageName) { "The archive needs a manager APK for $packageName" }
                require((manager.applicationInfo?.minSdkVersion ?: 1) <= img.api) {
                    "The manager APK requires a newer Android version than this guest"
                }
                Files.deleteIfExists(storage(paths.root, "manager.pending").toPath())
                Files.createFile(storage(paths.root, "manager.pending").toPath())
                Files.move(pending.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                runCatching { Files.deleteIfExists(statusFile(paths).toPath()) }
                ImageStore.update(ctx, id) { saved -> saved.copy(sizeBytes = ImageStore.du(paths.dir)) }
            } finally {
                Files.deleteIfExists(pending.toPath())
                MagiskCore.deleteTree(scratch.toPath())
            }
        }
    }

    fun remove(ctx: Context, id: String) {
        val paths = VmPaths(ctx, id)

        VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            deactivate(paths.root)
            Files.deleteIfExists(storage(paths.root, "package.zip").toPath())
            clearManagerInstall(paths.root)
            runCatching { Files.deleteIfExists(statusFile(paths).toPath()) }
            ImageStore.update(ctx, id) { saved ->
                val settings = if (saved.settings.rootMethod == method) {
                    saved.settings.copy(rootMethod = RootMethod.NONE)
                } else saved.settings
                saved.copy(settings = settings, sizeBytes = ImageStore.du(paths.dir))
            }
        }
    }

    fun canRetryWithArm32(root: File, img: GuestImage): Boolean =
        this == SUPERSU && img.engine == Engine.N64 && img.arch == GuestArch.ARM &&
            MagiskCore.hasArm64Userland(root) &&
            GuestArch.elfInfo(resolve(root, "/system/bin/linker")) == (1 to GuestArch.EM_ARM)

    fun activate(root: File, img: GuestImage, useArm32: Boolean = false) {
        val active = storage(root, "active")
        val shell = File(active, "sugote-mksh")
        val payload: Payload
        val libraryDir: String

        try {
            payload = unpack(root, img, storage(root, "package.zip"), active, useArm32)
            libraryDir = if (payload.elf.first == 2) "/system/lib64/" else "/system/lib/"
            if (this == SUPERSU) {
                Files.copy(resolve(root, "/system/bin/sh").toPath(), shell.toPath())
                check(shell.setExecutable(true, false)) { "Cannot make the SuperSU shell executable" }
                if (img.engine == Engine.N64) Files.createDirectories(resolve(root, SUPERSU_CREDS).toPath())
            }
            for ((guestPath, name) in files) {
                if (name == "libsupol.so" && !guestPath.startsWith(libraryDir)) continue
                if (File(active, name).isFile) link(root, guestPath, File(active, name))
            }
        } catch (failure: Exception) {
            runCatching { deactivate(root) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    fun deactivate(root: File) {
        val active = MagiskCore.resolveInRoot(root, "$storagePath/active") ?: return

        if (this == SUPERSU) MagiskCore.deleteTree(destination(root, SUPERSU_CREDS).toPath())
        if (!active.exists()) return
        for ((guestPath, name) in files) {
            val dest = destination(root, guestPath)
            val source = File(active, name)
            val path = dest.toPath()
            val backup = File(dest.parentFile, dest.name + backupSuffix).toPath()
            val ours = Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == target(dest, source)
            if (ours) Files.delete(path)
            if (Files.exists(backup, NOFOLLOW_LINKS) && !Files.exists(path, NOFOLLOW_LINKS)) {
                Files.move(backup, path)
            }
            check(!Files.exists(backup, NOFOLLOW_LINKS)) { "Cannot restore the original $guestPath" }
        }
        MagiskCore.deleteTree(active.toPath())
    }

    private fun link(root: File, guestPath: String, source: File) {
        val dest = destination(root, guestPath)
        val path = dest.toPath()
        val backup = File(dest.parentFile, dest.name + backupSuffix).toPath()
        val relative = target(dest, source)

        if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == relative) return
        require(!Files.exists(backup, NOFOLLOW_LINKS)) { "Root package backup already exists for $guestPath" }
        require(!Files.isDirectory(path, NOFOLLOW_LINKS)) { "$guestPath is a directory" }
        Files.createDirectories(path.parent)
        if (Files.exists(path, NOFOLLOW_LINKS)) Files.move(path, backup)
        Files.createSymbolicLink(path, relative)
    }

    private fun destination(root: File, path: String): File =
        File(resolve(root, path.substringBeforeLast('/')), path.substringAfterLast('/'))

    private fun target(dest: File, source: File) =
        dest.toPath().toAbsolutePath().parent.relativize(source.toPath().toAbsolutePath())

    private fun storage(root: File, name: String): File = File(resolve(root, storagePath), name)

    private fun resolve(root: File, path: String): File =
        MagiskCore.resolveInRoot(root, path) ?: error("Cannot resolve $path in the VM")

    private fun unpack(root: File, img: GuestImage, archive: File, output: File, useArm32: Boolean = false): Payload {
        val is64 = !useArm32 && MagiskCore.hasArm64Userland(root)
        val payload = when (img.arch) {
            GuestArch.ARM -> if (is64) Payload("arm64", 2 to GuestArch.EM_AARCH64)
                else Payload("armv7", 1 to GuestArch.EM_ARM)
            GuestArch.X86 -> Payload("x86", 1 to GuestArch.EM_386)
            GuestArch.X86_64 -> Payload("x64", 2 to GuestArch.EM_X86_64)
        }

        MagiskCore.deleteTree(output.toPath())
        try {
            ZipFile.builder().setFile(archive).get().use { zip ->
                when (this) {
                    SUPERSU -> {
                        extract(zip, "${payload.directory}/su", File(output, "su"), payload.elf)
                        if (img.api >= 19) {
                            extract(zip, "${payload.directory}/supolicy", File(output, "supolicy"), payload.elf)
                            extract(zip, "${payload.directory}/libsupol.so", File(output, "libsupol.so"), payload.elf)
                        }
                        extract(zip, "common/Superuser.apk", File(output, "Superuser.apk"))
                    }
                    CHAINSDD -> {
                        unpackChainsDd(zip, output, payload.elf)
                        if (img.api < 7) checkPreApi7Manager(File(output, "Superuser.apk"))
                    }
                }
            }
        } catch (failure: Exception) {
            runCatching { MagiskCore.deleteTree(output.toPath()) }.onFailure(failure::addSuppressed)
            throw failure
        }
        return payload
    }

    private fun checkPreApi7Manager(apk: File) {
        java.util.zip.ZipFile(apk).use { zip ->
            val dex = zip.getEntry("classes.dex") ?: error("The ChainsDD manager APK is missing classes.dex")
            val bytes: ByteArray

            require(dex.size in 1..MAX_ENTRY_BYTES) { "Invalid ChainsDD manager classes.dex size" }
            bytes = ByteArray(dex.size.toInt())
            java.io.DataInputStream(zip.getInputStream(dex)).use { input ->
                input.readFully(bytes)
            }
            require(!bytes.toString(Charsets.ISO_8859_1).contains("Lcom/actionbarsherlock/ActionBarSherlock;")) {
                "This ChainsDD manager requires Android 2.1 or later. Choose an older ChainsDD installer ZIP for this guest."
            }
        }
    }

    private fun unpackChainsDd(zip: ZipFile, output: File, elf: Pair<Int, Int>) {
        val files = chainsDdFiles(zip)
        val wrapped: ZipArchiveEntry
        val nested = File(output, "installer.zip")

        if (files != null) {
            extract(zip, files.first, File(output, "su"), elf)
            extract(zip, files.second, File(output, "Superuser.apk"))
            return
        }
        wrapped = zip.entries.toList().singleOrNull {
            CHAINSDD_ZIP.matches(it.name.replace('\\', '/').substringAfterLast('/')) && !it.isDirectory
        } ?: error(CHAINSDD_ARCHIVE_ERROR)
        extract(zip, wrapped, nested)
        try {
            ZipFile.builder().setFile(nested).get().use { installer ->
                val payload = chainsDdFiles(installer) ?: error(CHAINSDD_ARCHIVE_ERROR)

                extract(installer, payload.first, File(output, "su"), elf)
                extract(installer, payload.second, File(output, "Superuser.apk"))
            }
        } finally {
            Files.deleteIfExists(nested.toPath())
        }
    }

    private fun chainsDdFiles(zip: ZipFile): Pair<ZipArchiveEntry, ZipArchiveEntry>? {
        val files = zip.entries.toList().filterNot { it.isDirectory || it.isUnixSymlink }
            .groupBy { it.name.replace('\\', '/').removePrefix("./") }
        val managers = files.keys.filter { it == CHAINSDD_APK || it.endsWith("/$CHAINSDD_APK") }
        val packages = managers.mapNotNull { name ->
            val prefix = name.removeSuffix(CHAINSDD_APK)
            val manager = files[name]?.singleOrNull() ?: return@mapNotNull null
            val su = CHAINSDD_SU.firstNotNullOfOrNull { files[prefix + it]?.singleOrNull() } ?: return@mapNotNull null

            su to manager
        }

        return packages.singleOrNull()
    }

    private fun extract(zip: ZipFile, name: String, dest: File, elf: Pair<Int, Int>? = null) {
        val entry = zip.getEntry(name) ?: error("Root package ZIP is missing $name")

        extract(zip, entry, dest, elf)
    }

    private fun extract(zip: ZipFile, entry: ZipArchiveEntry, dest: File, elf: Pair<Int, Int>? = null) {
        val name = entry.name
        val buffer = ByteArray(8192)
        var total = 0L
        var count: Int

        require(!entry.isDirectory && !entry.isUnixSymlink && entry.size in 1..MAX_ENTRY_BYTES && zip.canReadEntryData(entry)) {
            "Invalid root package entry: $name"
        }
        Files.createDirectories(dest.toPath().parent)
        zip.getInputStream(entry).use { input ->
            dest.outputStream().use { output ->
                while (true) {
                    count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= entry.size) { "Invalid root package entry size: $name" }
                    output.write(buffer, 0, count)
                }
            }
        }
        require(total == entry.size) { "Incomplete root package entry: $name" }
        if (elf != null) require(GuestArch.elfInfo(dest) == elf) { "Wrong guest architecture for $name" }
        check(dest.setReadable(true, false) && (elf == null || dest.setExecutable(true, false))) { "Cannot set permissions for $name" }
    }

    companion object {
        const val SUPERSU_DAEMON = "/system/xbin/daemonsu"
        const val CHAINSDD_ARM_RUNNER = ARM_TRANSLATOR
        const val CHAINSDD_ENV = "GUEST_CHAINSDD_SU"
        const val SUPERSU_QEMU_ENV = "GUEST_SUPERSU_VM"
        private const val SUPERSU_CREDS = "/dev/.aemu-supersu-creds"
        private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
        private const val CHAINSDD_APK = "system/app/Superuser.apk"
        private const val CHAINSDD_ARCHIVE_ERROR = "Choose a ChainsDD installer ZIP containing Superuser.apk and su."
        private val CHAINSDD_SU = listOf("system/xbin/su", "system/bin/su")
        private val CHAINSDD_ZIP = Regex("""(?:Superuser|su)-[\w.-]+-signed\.zip""", RegexOption.IGNORE_CASE)
        private val CHAINSDD_FILES = mapOf("/system/bin/su" to "su", "/system/xbin/su" to "su")
        private val SUPER_SU_FILES = CHAINSDD_FILES + mapOf(
            "/system/bin/.ext/.su" to "su",
            SUPERSU_DAEMON to "su",
            "/system/xbin/sugote" to "su",
            "/system/xbin/sugote-mksh" to "sugote-mksh",
            "/system/xbin/supolicy" to "supolicy",
            "/system/lib/libsupol.so" to "libsupol.so",
            "/system/lib64/libsupol.so" to "libsupol.so",
        )

        fun forMethod(method: RootMethod): LegacyRootPackage? = entries.firstOrNull { it.method == method }
    }
}
