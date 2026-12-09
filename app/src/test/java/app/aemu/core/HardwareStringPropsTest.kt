package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/** ro.boot.hardware.ddr / .ufs: the strings Inware-style info apps read for the memory and flash chips. */
class HardwareStringPropsTest {
    @Test fun ddrIsSizeMakerType() {
        assertEquals("8GB,Samsung,LPDDR5", RamSpoof.props(RamType.LPDDR5, 8192)["ro.boot.hardware.ddr"])
        assertEquals("6GB,Samsung,LPDDR4X", RamSpoof.props(RamType.LPDDR4X, 5800)["ro.boot.hardware.ddr"])   // rounded up to the marketing size
        assertNull(RamSpoof.props(RamType.LPDDR5, 0)["ro.boot.hardware.ddr"])
        assertTrue(RamSpoof.props(null, 8192).isEmpty())
    }
    @Test fun ufsOnlyForUfsWithASize() {
        assertEquals("256GB,SAMSUNG", StorageSpoof.props(StorageType.UFS, 256)["ro.boot.hardware.ufs"])
        assertEquals("1TB,SAMSUNG", StorageSpoof.props(StorageType.UFS, 1024)["ro.boot.hardware.ufs"])
        assertNull(StorageSpoof.props(StorageType.UFS, 0)["ro.boot.hardware.ufs"])
        assertNull(StorageSpoof.props(StorageType.EMMC51, 128)["ro.boot.hardware.ufs"])
        assertEquals("ufs", StorageSpoof.props(StorageType.UFS, 128)["ro.boot.storage_type"])
    }
}
