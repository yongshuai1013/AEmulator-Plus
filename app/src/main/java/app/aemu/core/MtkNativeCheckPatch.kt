/* AEmulator Plus addition, 2026-12-08. GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * MediaTek firmware (Android 4.x, Dalvik): system_server dies in its first start because com.mediatek.common.jpe.NativeCheck.checkMtk()
 * (called from PluginManager when the settings provider loads its plug-in) runs MediaTek's "DRVB" check in libnativecheck-jni.so:
 *
 *   JpeNativeCheck: before calling ncheckMtk()
 *   [DRVB] drvb_f0: CRE_PATTER_2 verify fail DRVB(0x6014)
 *   [DRVB] drvb_crash_heap: ... DRVB POST PROCESS DONE
 *   JpeException: error - not mtk      (and, on other runs, SIGSEGV at 0xddeeaadc: the check poisons registers and the heap with 0xddeeaadd)
 *
 * The check verifies a pattern only a real MediaTek chip answers (it is not a property or /proc/cpuinfo test: with the properties, the
 * cpuinfo and soc0 of an MT6589 it still fails), and on failure it corrupts the process on purpose. Nothing here can be a real MediaTek chip,
 * so the check is cut on the Java side: checkMtk() returns at once and the native method is never called.
 *
 * Only the dex inside the jar is edited (same zip rewrite and header fix-up as [WatchdogPatch]). The class has to be there, to declare
 * a void checkMtk() with code and to carry the "not mtk" message (JpeException adds the "error - " prefix itself); anything else is left alone. No Android classes here, so it
 * runs on a plain JVM.
 */
object MtkNativeCheckPatch {
    const val CLASS_DESC = "Lcom/mediatek/common/jpe/NativeCheck;"
    const val METHOD = "checkMtk"
    const val MARK = "not mtk"

    /** Jars of system/framework that may carry the class (the one that has it is patched; the others are skipped untouched). */
    val JAR_NAMES = listOf("mediatek-common.jar", "mediatek-framework.jar")

    private const val RETURN_VOID: Byte = 0x0e

    private fun isDex(d: ByteArray) = d.size >= 112 && d[0] == 'd'.code.toByte() && d[1] == 'e'.code.toByte() &&
        d[2] == 'x'.code.toByte() && d[3] == '\n'.code.toByte()

    /** Patches [d] (a plain dex) in place; the outcomes are those of [WatchdogPatch]. */
    fun patchDex(d: ByteArray): WatchdogPatch.Result {
        if (!isDex(d)) return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT, "not a dex")
        val x = try { DexTools.Dex(d) } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable header: ${e.message}")
        }
        val found = try { DexTools.methodCode(x, METHOD, CLASS_DESC, voidOnly = true) } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable class data: ${e.message}")
        } ?: return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT)
        if (found.isEmpty()) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "no void $METHOD() with code in the class")
        if (found.size != 1) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "${found.size} methods called $METHOD")
        val marked = try { DexTools.stringsStartingWith(x, MARK).isNotEmpty() } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable string table: ${e.message}")
        }
        if (!marked) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "the dex has no \"$MARK\" message")
        val code = found[0]
        val insnsSize = DexTools.u4(d, code + 12)
        val start = code + 16
        if (insnsSize <= 0 || start + 2L * insnsSize > d.size) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "code item out of range")
        if (d[start] == RETURN_VOID && d[start + 1] == 0.toByte()) return WatchdogPatch.Result(WatchdogPatch.Outcome.ALREADY)
        // the first instruction may be wider than one code unit: the units left over become nops (never leave half an instruction behind)
        val len = DexTools.insnLength(d[start].toInt() and 0xff)
        if (len > insnsSize) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "first instruction runs past the code item")
        d[start] = RETURN_VOID; d[start + 1] = 0
        for (k in 2 until 2 * len) d[start + k] = 0
        DexTools.fixHeader(d)
        return WatchdogPatch.Result(WatchdogPatch.Outcome.PATCHED)
    }

    /** Patches every classes*.dex of [jar] that has the class; rewrites the jar only when something changed. */
    fun patchJar(jar: java.io.File, backup: java.io.File?): WatchdogPatch.Result =
        WatchdogPatch.patchJar(jar, backup) { patchDex(it) }

    /** Whether [jar] is exactly the stock jar [stock] with this patch applied and nothing else (true when the check cannot be made). */
    fun isStockPlusPatch(jar: java.io.File, stock: java.io.File): Boolean {
        val tmp = java.io.File(jar.parentFile, jar.name + ".aemu-chk")
        return try {
            stock.copyTo(tmp, overwrite = true)
            patchJar(tmp, null)
            tmp.readBytes().contentEquals(jar.readBytes())
        } catch (e: Exception) {
            true
        } finally {
            tmp.delete()
        }
    }
}
