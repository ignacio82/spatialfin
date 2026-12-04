package dev.spatialfin.tv

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val TvNavJson = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "entryType"
}

/**
 * Typed, process-death-resilient backstack entries for the Android TV shell.
 * Replaces scalar `selectedItemId`/`selectedShowId`/`selectedPersonId`/`selectedSeasonId` fields
 * so multi-hop detail stacks unwind accurately on `BACK`.
 */
@Serializable
internal sealed interface TvNavEntry {
    val route: TvRoute

    @Serializable
    data object SourcePicker : TvNavEntry {
        override val route: TvRoute get() = TvRoute.SourcePicker
    }

    @Serializable
    data class ConnectServer(val visitId: Int = 0) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.ConnectServer
    }

    @Serializable
    data object Servers : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Servers
    }

    @Serializable
    data class Login(
        val serverId: String = "",
        val serverName: String = "",
        val serverAddress: String = "",
        val prefilledUsername: String? = null,
        val lanSetupSessionId: String? = null,
        val initialFailureCodeWire: String? = null,
        val isPersistedServer: Boolean = true,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Login
    }

    @Serializable
    data object AddShare : TvNavEntry {
        override val route: TvRoute get() = TvRoute.AddShare
    }

    @Serializable
    data class SetUpFromDevice(
        val clearCompletedDrain: Boolean = true,
        val visitId: Int = 0,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.SetUpFromDevice
    }

    @Serializable
    data object Home : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Home
    }

    @Serializable
    data object Search : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Search
    }

    @Serializable
    data class Library(
        val libraryId: String? = null,
        val libraryName: String? = null,
        val libraryType: String? = null,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Library
    }

    @Serializable
    data object Plugins : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Plugins
    }

    @Serializable
    data class PluginBrowse(
        val pluginId: String,
        val rowId: String? = null,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.PluginBrowse
    }

    @Serializable
    data class Detail(val itemId: String) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Detail
    }

    @Serializable
    data class Show(
        val showId: String,
        val initialSeasonId: String? = null,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Show
    }

    @Serializable
    data class SeasonRedirect(val seasonId: String) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Season
    }

    @Serializable
    data class Person(val personId: String) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Person
    }

    @Serializable
    data object Settings : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Settings
    }

    @Serializable
    data class Users(
        val serverId: String = "",
        val serverName: String = "",
        val serverAddress: String = "",
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Users
    }

    @Serializable
    data object MaSearch : TvNavEntry {
        override val route: TvRoute get() = TvRoute.MaSearch
    }

    @Serializable
    data object MaDetail : TvNavEntry {
        override val route: TvRoute get() = TvRoute.MaDetail
    }

    @Serializable
    data class AudioDetail(
        val itemId: String,
        val title: String,
        val detailType: String,
        val parentId: String? = null,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.AudioDetail
    }

    @Serializable
    data class NetworkShare(val shareId: String) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.NetworkShare
    }

    @Serializable
    data class Photo(
        val photoId: String,
        val parentId: String? = null,
    ) : TvNavEntry {
        override val route: TvRoute get() = TvRoute.Photo
    }
}

internal fun pushTvEntry(
    stack: List<TvNavEntry>,
    entry: TvNavEntry,
): List<TvNavEntry> {
    if (entry is TvNavEntry.Home) return listOf(TvNavEntry.Home)
    if (stack.lastOrNull() == entry) return stack
    return stack + entry
}

internal fun replaceTvRoot(entry: TvNavEntry): List<TvNavEntry> = listOf(entry)

internal fun replaceTvTop(
    stack: List<TvNavEntry>,
    entry: TvNavEntry,
): List<TvNavEntry> =
    if (stack.isEmpty()) listOf(entry) else stack.dropLast(1) + entry

internal fun popTvEntry(
    stack: List<TvNavEntry>,
): List<TvNavEntry> =
    if (stack.size > 1) stack.dropLast(1) else stack

internal fun tvNavEntryForRootRoute(route: TvRoute): TvNavEntry =
    when (route) {
        TvRoute.Home -> TvNavEntry.Home
        TvRoute.Search -> TvNavEntry.Search
        TvRoute.Library -> TvNavEntry.Library()
        TvRoute.Plugins -> TvNavEntry.Plugins
        TvRoute.Settings -> TvNavEntry.Settings
        TvRoute.MaSearch -> TvNavEntry.MaSearch
        TvRoute.SourcePicker -> TvNavEntry.SourcePicker
        TvRoute.Servers -> TvNavEntry.Servers
        TvRoute.Users -> TvNavEntry.Users()
        TvRoute.ConnectServer -> TvNavEntry.ConnectServer()
        TvRoute.AddShare -> TvNavEntry.AddShare
        TvRoute.SetUpFromDevice -> TvNavEntry.SetUpFromDevice()
        TvRoute.Login -> TvNavEntry.Login()
        else -> TvNavEntry.Home
    }

internal fun encodeTvNavStack(stack: List<TvNavEntry>): List<String> =
    stack.map { TvNavJson.encodeToString<TvNavEntry>(it) }

internal fun decodeTvNavStack(encoded: List<String>): List<TvNavEntry> {
    val decoded =
        encoded.mapNotNull { raw ->
            runCatching { TvNavJson.decodeFromString<TvNavEntry>(raw) }.getOrNull()
        }
    return decoded.ifEmpty { listOf(TvNavEntry.Home) }
}

internal val TvNavBackstackSaver: Saver<List<TvNavEntry>, Any> =
    listSaver(
        save = { stack -> encodeTvNavStack(stack) },
        restore = { saved -> decodeTvNavStack(saved) },
    )
