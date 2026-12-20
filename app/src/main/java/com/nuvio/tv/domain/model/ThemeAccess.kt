package com.nuvio.tv.domain.model

private val supporterThemes = linkedMapOf(
    AppTheme.GOLD to CosmeticEntitlement.GOLD_THEME,
    AppTheme.JADE to CosmeticEntitlement.JADE_THEME,
    AppTheme.ROSE_GOLD to CosmeticEntitlement.ROSE_GOLD_THEME,
    AppTheme.ARCTIC_BLUE to CosmeticEntitlement.ARCTIC_BLUE_THEME,
    AppTheme.GRAPHITE to CosmeticEntitlement.GRAPHITE_THEME
)

private val standardThemes = listOf(AppTheme.NACHOS, AppTheme.WHITE) + AppTheme.entries.filterNot {
    it == AppTheme.NACHOS || it == AppTheme.WHITE || it == AppTheme.CUSTOM || it in supporterThemes
}

fun availableAppThemes(entitlements: CosmeticEntitlements): List<AppTheme> {
    val unlockedSupporterThemes = supporterThemes
        .filterValues(entitlements::includes)
        .keys
        .toList()
    return listOf(AppTheme.NACHOS) + unlockedSupporterThemes + AppTheme.CUSTOM + standardThemes.filterNot { it == AppTheme.NACHOS }
}

fun resolveAppTheme(
    selectedTheme: AppTheme?,
    entitlements: CosmeticEntitlements
): AppTheme {
    // Nachos: a profile that never picked a theme always gets the Nachos palette.
    if (selectedTheme == null) return AppTheme.NACHOS
    return if (selectedTheme in availableAppThemes(entitlements)) {
        selectedTheme
    } else {
        AppTheme.NACHOS
    }
}

fun resolveCustomThemeColors(colors: CustomThemeColors, memberTier: MemberTier?): CustomThemeColors =
    if (memberTier == null) CustomThemeColors.solid(colors.second) else colors
