package app.aemu.core

import kotlin.concurrent.thread

/**
 * Fingerprint emulation bridge for guest VMs.
 * Allows simulating fingerprint sensor events on the guest system:
 *  - touch(fingerId): simulates touching sensor with enrolled finger (authentication match)
 *  - touchReject(): simulates touching sensor with unrecognized finger (authentication failure)
 *  - enroll(fingerId): enrolls a new finger
 *  - remove(fingerId): removes an enrolled finger
 */
class FingerprintBridge(
    private val vm: GuestVm,
    private val log: (String) -> Unit
) {
    /**
     * Simulates touching the fingerprint sensor with [fingerId] (default 1).
     */
    fun touch(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint touch $fingerId || cmd biometrics finger touch $fingerId || cmd fingerprint fingerprint_touch $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: touch $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Simulates touching the sensor with an unrecognized finger (rejection/mismatch).
     */
    fun touchReject(onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint touch 0 || cmd biometrics finger touch 0"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: touch reject output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Enrolls finger [fingerId].
     */
    fun enroll(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint enroll $fingerId || cmd biometrics finger enroll $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: enroll $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }

    /**
     * Removes enrolled finger [fingerId].
     */
    fun remove(fingerId: Int = 1, onResult: ((Boolean) -> Unit)? = null) {
        thread {
            val cmd = "cmd fingerprint remove $fingerId || cmd biometrics finger remove $fingerId"
            val out = vm.guestShell(cmd, 15_000).trim()
            val ok = out.isNotEmpty() && !out.contains("Error", ignoreCase = true) && !out.contains("Unknown command", ignoreCase = true)
            log("fingerprint: remove $fingerId output='$out' ok=$ok")
            onResult?.invoke(ok)
        }
    }
}
