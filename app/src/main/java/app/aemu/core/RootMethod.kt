package app.aemu.core

enum class RootMethod(val id: String) {
    NONE("none"),
    MAGISK("magisk"),
    SUPERSU("supersu"),
    CHAINSDD("chainsdd");

    companion object {
        fun fromId(id: String): RootMethod = entries.firstOrNull { it.id == id } ?: NONE
    }
}
