package com.example.ui.navigation

import kotlinx.serialization.Serializable

sealed interface KeepwiseRoute {
    @Serializable
    data object Dashboard : KeepwiseRoute

    @Serializable
    data object Overview : KeepwiseRoute

    @Serializable
    data object Items : KeepwiseRoute

    @Serializable
    data object Dates : KeepwiseRoute

    @Serializable
    data object More : KeepwiseRoute

    @Serializable
    data object Notifications : KeepwiseRoute

    @Serializable
    data object Settings : KeepwiseRoute

    @Serializable
    data object Documents : KeepwiseRoute

    @Serializable
    data object BackupRestore : KeepwiseRoute

    @Serializable
    data object Updates : KeepwiseRoute

    @Serializable
    data object AddItem : KeepwiseRoute

    @Serializable
    data class EditItem(val assetId: String) : KeepwiseRoute

    @Serializable
    data class ItemDetail(val assetId: String) : KeepwiseRoute
}
