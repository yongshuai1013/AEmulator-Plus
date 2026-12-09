package app.aemu.core

/**
 * Posture states for simulating folding a foldable screen for VM displays.
 *  - UNFOLDED: Device is fully open (flat, 180°).
 *  - HALF_OPENED: Device is in flex mode (partially folded, 90°).
 *  - FOLDED: Device is folded closed (0°).
 */
enum class FoldState(
    val id: String,
    val postureName: String,
    val hingeAngle: Float,
    val deviceStateCmd: String,
) {
    UNFOLDED("unfolded", "Unfolded (Flat)", 180f, "state 3"),
    HALF_OPENED("half_opened", "Half-opened (Flex)", 90f, "state 2"),
    FOLDED("folded", "Folded (Closed)", 0f, "state 0");

    fun next(): FoldState = when (this) {
        UNFOLDED -> HALF_OPENED
        HALF_OPENED -> FOLDED
        FOLDED -> UNFOLDED
    }

    /** Guest shell command string to update device posture on API 29+ (Android 10/11+). */
    fun guestCommand(): String = when (this) {
        FOLDED -> "cmd device_state state CLOSED 2>/dev/null || cmd device_state $deviceStateCmd 2>/dev/null"
        HALF_OPENED -> "cmd device_state state HALF_OPENED 2>/dev/null || cmd device_state $deviceStateCmd 2>/dev/null"
        UNFOLDED -> "cmd device_state state UNFOLDED 2>/dev/null || cmd device_state $deviceStateCmd 2>/dev/null || cmd device_state cancel-override 2>/dev/null"
    }
}
