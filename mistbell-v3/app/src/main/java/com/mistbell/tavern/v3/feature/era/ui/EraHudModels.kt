@file:Suppress(
    "MagicNumber",
    "TooManyFunctions",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.runtime.getValue

internal data class EraHud(
    val date: String? = null,
    val clock: String? = null,
    val period: String? = null,
    val weather: String? = null,
    val temperature: String? = null,
    val place: String? = null,
    val stamina: String? = null,
    val mana: String? = null,
    val flags: List<String> = emptyList(),
    val characters: List<EraCharacter> = emptyList(),
    val money: String? = null,
    val selfBody: String? = null,
    val selfQi: String? = null,
    val selfMana: String? = null,
    val selfSpirit: String? = null,
    val selfTsp: String? = null,
    val target: EraTargetCard? = null,
    val portraitPack: String? = null,
    val portraitVariants: List<String> = emptyList(),
) {
    val emotion: Int
        get() = target?.emotion ?: 0

    val companions: List<EraCharacter>
        get() = characters.filter { it.isCompanion }

    val seasonCode: Int
        get() {
            val d = date.orEmpty()
            return when {
                d.contains("春") -> 1
                d.contains("夏") -> 2
                d.contains("秋") -> 3
                d.contains("冬") -> 4
                weather?.contains("雪") == true -> 4
                else -> 1
            }
        }

    val isEmpty: Boolean
        get() =
            date == null && clock == null && period == null && weather == null &&
                temperature == null && place == null && stamina == null && mana == null &&
                flags.isEmpty() && characters.isEmpty() && money == null
}

internal data class EraTargetCard(
    val name: String,
    val favor: String? = null,
    val trust: String? = null,
    val desire: String? = null,
    val battle: String? = null,
    val emotion: Int = 0,
    val reason: Int = 0,
    val body: String? = null,
    val qi: String? = null,
    val mana: String? = null,
    val spirit: String? = null,
    val clothesTop: String? = null,
    val clothesBottom: String? = null,
    val work: String? = null,
    val palams: List<Pair<String, Int>> = emptyList(),
    val marks: List<String> = emptyList(),
    val specialStates: List<String> = emptyList(),
    val lastActionResult: String? = null,
    val recentStatDeltas: List<String> = emptyList(),
)

internal data class EraCharacter(
    val name: String,
    val favor: String? = null,
    val isCompanion: Boolean = false,
)
