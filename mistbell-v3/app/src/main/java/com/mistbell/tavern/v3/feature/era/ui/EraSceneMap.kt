@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ui

import java.io.File

/** `backgrounds/map_<区域>.png|jpg|webp`，找不到返 null 用默认底色。 */
internal fun findSceneMapFile(
    gameDir: String?,
    region: String?,
): File? {
    if (gameDir == null || region.isNullOrBlank()) return null
    val dirs = listOf("backgrounds", "bg", "背景").map { File(gameDir, it) }.filter { it.isDirectory }
    for (dir in dirs) {
        val hit =
            dir.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp") }
                ?.firstOrNull { it.nameWithoutExtension.startsWith("map") && it.nameWithoutExtension.contains(region) }
        if (hit != null) return hit
    }
    return null
}
