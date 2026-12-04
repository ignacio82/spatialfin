package dev.spatialfin.beam

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val BeamNavJson = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "entryType"
}

/**
 * Typed, process-death-resilient backstack entries for the Beam (Phone/Tablet) shell.
 * Replaces scalar `*BackRoute` fields so multi-hop detail chains (`Show -> Episode -> Person -> Show`)
 * unwind faithfully on Back without clobbering origin state.
 */
@Serializable
internal sealed interface BeamNavEntry {
    val route: BeamRoute

    @Serializable
    data object Welcome : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Welcome
    }

    @Serializable
    data object SetUpFromDevice : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.SetUpFromDevice
    }

    @Serializable
    data class Servers(val allowBack: Boolean = false) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Servers
    }

    @Serializable
    data object AddServer : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.AddServer
    }

    @Serializable
    data class Users(
        val serverId: String = "",
        val serverName: String = "",
        val serverAddress: String = "",
        val allowBack: Boolean = false,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Users
    }

    @Serializable
    data class Login(
        val serverId: String = "",
        val serverName: String = "",
        val serverAddress: String = "",
        val prefilledUsername: String? = null,
        val initialFailureCodeWire: String? = null,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Login
    }

    @Serializable
    data object Home : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Home
    }

    @Serializable
    data object Search : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Search
    }

    @Serializable
    data class Library(
        val libraryId: String,
        val libraryName: String,
        val libraryType: String,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Library
    }

    @Serializable
    data class Show(
        val showId: String,
        val initialSeasonId: String? = null,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Show
    }

    @Serializable
    data class SeasonRedirect(val seasonId: String) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Season
    }

    @Serializable
    data class Detail(val itemId: String) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Detail
    }

    @Serializable
    data class Person(val personId: String) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Person
    }

    @Serializable
    data object Local : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Local
    }

    @Serializable
    data object Network : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Network
    }

    @Serializable
    data class NetworkShare(val shareId: String) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.NetworkShare
    }

    @Serializable
    data object NetworkAddShare : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.NetworkAddShare
    }

    @Serializable
    data object Downloads : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Downloads
    }

    @Serializable
    data object Plugins : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Plugins
    }

    @Serializable
    data class PluginBrowse(
        val pluginId: String,
        val rowId: String? = null,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.PluginBrowse
    }

    @Serializable
    data object Settings : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.Settings
    }

    @Serializable
    data object MaSearch : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.MaSearch
    }

    @Serializable
    data object MaDetail : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.MaDetail
    }

    @Serializable
    data class AudioDetail(
        val itemId: String,
        val title: String,
        val detailType: String,
        val parentId: String? = null,
    ) : BeamNavEntry {
        override val route: BeamRoute get() = BeamRoute.AudioDetail
    }
}

internal fun pushBeamEntry(
    stack: List<BeamNavEntry>,
    entry: BeamNavEntry,
): List<BeamNavEntry> {
    if (stack.lastOrNull() == entry) return stack
    return stack + entry
}

internal fun replaceBeamRoot(entry: BeamNavEntry): List<BeamNavEntry> = listOf(entry)

internal fun replaceBeamTop(
    stack: List<BeamNavEntry>,
    entry: BeamNavEntry,
): List<BeamNavEntry> =
    if (stack.isEmpty()) listOf(entry) else stack.dropLast(1) + entry

internal fun popBeamEntry(
    stack: List<BeamNavEntry>,
    fallback: BeamNavEntry,
): List<BeamNavEntry> =
    if (stack.size > 1) stack.dropLast(1) else listOf(fallback)

internal fun beamNavEntryForRootRoute(route: BeamRoute): BeamNavEntry =
    when (route) {
        BeamRoute.Home -> BeamNavEntry.Home
        BeamRoute.Search -> BeamNavEntry.Search
        BeamRoute.Downloads -> BeamNavEntry.Downloads
        BeamRoute.Plugins -> BeamNavEntry.Plugins
        BeamRoute.Settings -> BeamNavEntry.Settings
        BeamRoute.Local -> BeamNavEntry.Local
        BeamRoute.Network -> BeamNavEntry.Network
        BeamRoute.Servers -> BeamNavEntry.Servers(allowBack = false)
        BeamRoute.Users -> BeamNavEntry.Users(allowBack = false)
        BeamRoute.Login -> BeamNavEntry.Login()
        BeamRoute.AddServer -> BeamNavEntry.AddServer
        BeamRoute.SetUpFromDevice -> BeamNavEntry.SetUpFromDevice
        BeamRoute.MaSearch -> BeamNavEntry.MaSearch
        else -> BeamNavEntry.Welcome
    }

internal fun encodeBeamNavStack(stack: List<BeamNavEntry>): List<String> =
    stack.map { BeamNavJson.encodeToString<BeamNavEntry>(it) }

internal fun decodeBeamNavStack(encoded: List<String>): List<BeamNavEntry> {
    val decoded =
        encoded.mapNotNull { raw ->
            runCatching { BeamNavJson.decodeFromString<BeamNavEntry>(raw) }.getOrNull()
        }
    return decoded.ifEmpty { listOf(BeamNavEntry.Welcome) }
}

internal val BeamNavBackstackSaver: Saver<List<BeamNavEntry>, Any> =
    listSaver(
        save = { stack -> encodeBeamNavStack(stack) },
        restore = { saved -> decodeBeamNavStack(saved) },
    )
