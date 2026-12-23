package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginChannel
import dev.jdtech.jellyfin.plugins.contract.PluginChapter
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginHomeRow
import dev.jdtech.jellyfin.plugins.contract.PluginHomeRowEmission
import dev.jdtech.jellyfin.plugins.contract.PluginPagerPage
import dev.jdtech.jellyfin.plugins.contract.PluginPlaylist
import dev.jdtech.jellyfin.plugins.contract.PluginRequestModifier
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PluginSearchCapabilities
import dev.jdtech.jellyfin.plugins.contract.PluginSearchFilter
import dev.jdtech.jellyfin.plugins.contract.PluginSubtitle
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatch
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatchType
import dev.jdtech.jellyfin.plugins.contract.PluginVideoDetails
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.plugins.runtime.bridge.PluginBridgeBinder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Singleton
class PluginContentRepositoryImpl @Inject internal constructor(
    private val pluginRepository: PluginRepositoryImpl,
    private val runtimeManager: PluginRuntimeManager,
    bridgeBinder: PluginBridgeBinder,
) : PluginContentRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    }

    init {
        runtimeManager.bridgeBinder = bridgeBinder
    }

    override fun pinScreenRuntime(pluginId: String): () -> Unit =
        runtimeManager.pin(pluginRepository.currentScope(), pluginId)

    override fun getHomeByPlugin(): Flow<PluginHomeRowEmission> = channelFlow {
        val plugins = pluginRepository.getInstalledPlugins()
        val sem = Semaphore(runtimeManager.maxPoolSize)
        val jobs = mutableListOf<kotlinx.coroutines.Job>()
        for (plugin in plugins) {
            val pluginId = plugin.id ?: continue
            val rows = pluginRepository.getPluginHomeRows(plugin)
                .filter { pluginRepository.isPluginHomeRowEnabled(pluginId, it.id, it.defaultEnabled) }
            for (row in rows) {
                jobs += launch(Dispatchers.IO) {
                    sem.withPermit {
                        val res = getHome(pluginId, row, timeoutMs = HOME_ROW_TIMEOUT_MS)
                        val emission = res.fold(
                            onSuccess = { page ->
                                PluginHomeRowEmission(
                                    pluginId = pluginId,
                                    pluginName = plugin.name ?: pluginId,
                                    row = row,
                                    page = page,
                                )
                            },
                            onFailure = { err ->
                                val runtimeErr = err as? PluginRuntimeException
                                    ?: PluginRuntimeException(PluginErrorCode.JS_EXCEPTION, err.message ?: "Home load failed", pluginId, cause = err)
                                PluginHomeRowEmission(
                                    pluginId = pluginId,
                                    pluginName = plugin.name ?: pluginId,
                                    row = row,
                                    page = PluginPagerPage(emptyList(), hasMore = false),
                                    error = runtimeErr,
                                )
                            },
                        )
                        send(emission)
                    }
                }
            }
        }
        jobs.forEach { it.join() }
    }

    override suspend fun getHome(pluginId: String, row: PluginHomeRow?): Result<PluginPagerPage> =
        getHome(pluginId, row, timeoutMs = PluginRuntimeManager.BROWSE_TIMEOUT_MS)

    private suspend fun getHome(
        pluginId: String,
        row: PluginHomeRow?,
        timeoutMs: Long,
    ): Result<PluginPagerPage> = runCatching {
        val trust = pluginRepository.getTrustRecord(pluginId)
        val allowLan = trust?.allowLanAccess == true
        runtimeManager.withPluginRuntime(pluginId, operation = "getHome", timeoutMs = timeoutMs) { runtime, config, epoch ->
            val hasSpatialFinRows = config.homeRows.isNotEmpty() || config.homeRowTemplates.isNotEmpty()
            val rowArgExpr = if (hasSpatialFinRows && row != null) {
                "__spatialfinParseJson(${json.encodeToString(json.encodeToString(row))})"
            } else {
                "undefined"
            }
            val script = """
                (function() {
                    if (typeof source.getHome !== 'function') return JSON.stringify({ results: [], hasMore: false });
                    const pager = ${if (hasSpatialFinRows && row != null) "source.getHome($rowArgExpr)" else "source.getHome()"};
                    return __spatialfinSerializePager(pager);
                })()
            """.trimIndent()
            ensurePagerHelpers(runtime)
            val raw = runtime.evaluate(script, filename = "getHome.js", operation = "getHome", timeoutMs = timeoutMs) as? String
                ?: return@withPluginRuntime PluginPagerPage(emptyList(), hasMore = false, runtimeEpoch = epoch)
            parsePagerJson(raw, pluginId, config, row?.id, allowLan, epoch)
        }
    }

    override suspend fun nextPage(pluginId: String, pagerId: String, runtimeEpoch: Long): Result<PluginPagerPage> =
        runCatching {
            val trust = pluginRepository.getTrustRecord(pluginId)
            val allowLan = trust?.allowLanAccess == true
            runtimeManager.withPluginRuntime(pluginId, operation = "nextPage") { runtime, config, epoch ->
                if (epoch != runtimeEpoch) {
                    throw PluginRuntimeException(
                        code = PluginErrorCode.JS_EXCEPTION,
                        message = "Pager expired after runtime eviction; reload list",
                        pluginId = pluginId,
                    )
                }
                ensurePagerHelpers(runtime)
                val script = """
                    (function() {
                        return __spatialfinNextPage(${json.encodeToString(pagerId)});
                    })()
                """.trimIndent()
                val raw = runtime.evaluate(script, filename = "nextPage.js", operation = "nextPage") as? String
                    ?: return@withPluginRuntime PluginPagerPage(emptyList(), hasMore = false, runtimeEpoch = epoch)
                parsePagerJson(raw, pluginId, config, homeRowId = null, allowLan = allowLan, runtimeEpoch = epoch)
            }
        }

    override suspend fun getSearchCapabilities(pluginId: String): Result<PluginSearchCapabilities> = runCatching {
        runtimeManager.withPluginRuntime(pluginId, operation = "getSearchCapabilities") { runtime, _, _ ->
            val script = """
                (function() {
                    if (typeof source.getSearchCapabilities !== 'function') return '{}';
                    const cap = source.getSearchCapabilities();
                    return JSON.stringify(cap || {});
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "searchCaps.js", operation = "getSearchCapabilities") as? String ?: "{}"
            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
            val types = obj["types"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val sorts = obj["sorts"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val filters = obj["filters"]?.jsonArray?.mapNotNull { elem ->
                val fObj = elem as? JsonObject ?: return@mapNotNull null
                val name = fObj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val id = fObj["id"]?.jsonPrimitive?.contentOrNull ?: name
                val multi = fObj["isMultiSelect"]?.jsonPrimitive?.booleanOrNull ?: false
                val values = fObj["filters"]?.jsonArray?.mapNotNull { sub ->
                    (sub as? JsonObject)?.get("value")?.jsonPrimitive?.contentOrNull
                        ?: (sub as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                        ?: sub.jsonPrimitive.contentOrNull
                }.orEmpty()
                PluginSearchFilter(id = id, name = name, values = values, multiSelect = multi)
            }.orEmpty()
            PluginSearchCapabilities(types = types, sorts = sorts, filters = filters)
        }
    }

    override suspend fun search(
        pluginId: String,
        query: String,
        type: String?,
        sort: String?,
        filters: Map<String, List<String>>,
    ): Result<PluginPagerPage> = runCatching {
        val trust = pluginRepository.getTrustRecord(pluginId)
        val allowLan = trust?.allowLanAccess == true
        runtimeManager.withPluginRuntime(pluginId, operation = "search") { runtime, config, epoch ->
            ensurePagerHelpers(runtime)
            val filtersJson = json.encodeToString(filters)
            val script = """
                (function() {
                    if (typeof source.search !== 'function') return JSON.stringify({ results: [], hasMore: false });
                    const pager = source.search(
                        ${json.encodeToString(query)},
                        ${if (type != null) json.encodeToString(type) else "null"},
                        ${if (sort != null) json.encodeToString(sort) else "null"},
                        __spatialfinParseJson(${json.encodeToString(filtersJson)})
                    );
                    return __spatialfinSerializePager(pager);
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "search.js", operation = "search") as? String
                ?: return@withPluginRuntime PluginPagerPage(emptyList(), hasMore = false, runtimeEpoch = epoch)
            parsePagerJson(raw, pluginId, config, homeRowId = null, allowLan = allowLan, runtimeEpoch = epoch)
        }
    }

    override suspend fun getChannel(pluginId: String, channelUrl: String): Result<PluginChannel> = runCatching {
        runtimeManager.withPluginRuntime(pluginId, operation = "getChannel") { runtime, _, _ ->
            val script = """
                (function() {
                    if (typeof source.getChannel !== 'function') return '{}';
                    return JSON.stringify(source.getChannel(${json.encodeToString(channelUrl)}) || {});
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "getChannel.js", operation = "getChannel") as? String ?: "{}"
            val obj = json.parseToJsonElement(raw).jsonObject
            PluginChannel(
                id = extractId(obj["id"]) ?: channelUrl,
                pluginId = pluginId,
                name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Channel",
                url = obj["url"]?.jsonPrimitive?.contentOrNull ?: channelUrl,
                thumbnailUrl = extractUrlString(obj["thumbnail"]),
                bannerUrl = extractUrlString(obj["banner"]),
                subscribers = obj["subscribers"]?.jsonPrimitive?.longOrNull,
                description = obj["description"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }

    override suspend fun getChannelContents(
        pluginId: String,
        channelUrl: String,
        type: String?,
    ): Result<PluginPagerPage> = runCatching {
        val allowLan = pluginRepository.getTrustRecord(pluginId)?.allowLanAccess == true
        runtimeManager.withPluginRuntime(pluginId, operation = "getChannelContents") { runtime, config, epoch ->
            ensurePagerHelpers(runtime)
            val script = """
                (function() {
                    if (typeof source.getChannelContents !== 'function') return JSON.stringify({ results: [], hasMore: false });
                    const pager = source.getChannelContents(${json.encodeToString(channelUrl)}, ${if (type != null) json.encodeToString(type) else "null"});
                    return __spatialfinSerializePager(pager);
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "channelContents.js", operation = "getChannelContents") as? String
                ?: return@withPluginRuntime PluginPagerPage(emptyList(), hasMore = false, runtimeEpoch = epoch)
            parsePagerJson(raw, pluginId, config, null, allowLan, epoch)
        }
    }

    override suspend fun getChannelPlaylists(pluginId: String, channelUrl: String): Result<List<PluginPlaylist>> =
        runCatching {
            runtimeManager.withPluginRuntime(pluginId, operation = "getChannelPlaylists") { runtime, _, _ ->
                val script = """
                    (function() {
                        if (typeof source.getChannelPlaylists !== 'function') return '[]';
                        const res = source.getChannelPlaylists(${json.encodeToString(channelUrl)});
                        const list = (res && Array.isArray(res.results)) ? res.results : (Array.isArray(res) ? res : []);
                        return JSON.stringify(list);
                    })()
                """.trimIndent()
                val raw = runtime.evaluate(script, filename = "channelPlaylists.js", operation = "getChannelPlaylists") as? String ?: "[]"
                parsePlaylistList(raw, pluginId)
            }
        }

    override suspend fun getPlaylist(pluginId: String, playlistUrl: String): Result<PluginPlaylist> = runCatching {
        val allowLan = pluginRepository.getTrustRecord(pluginId)?.allowLanAccess == true
        runtimeManager.withPluginRuntime(pluginId, operation = "getPlaylist") { runtime, config, epoch ->
            ensurePagerHelpers(runtime)
            val script = """
                (function() {
                    if (typeof source.getPlaylist !== 'function') return '{}';
                    const pl = source.getPlaylist(${json.encodeToString(playlistUrl)});
                    if (!pl) return '{}';
                    const pagerJson = pl.contents ? JSON.parse(__spatialfinSerializePager(pl.contents)) : { results: [], hasMore: false };
                    return JSON.stringify({
                        id: pl.id,
                        name: pl.name,
                        url: pl.url,
                        author: pl.author,
                        thumbnail: pl.thumbnail,
                        videoCount: pl.videoCount,
                        pager: pagerJson
                    });
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "getPlaylist.js", operation = "getPlaylist") as? String ?: "{}"
            val obj = json.parseToJsonElement(raw).jsonObject
            val pagerObj = obj["pager"] as? JsonObject
            val page = if (pagerObj != null) {
                parsePagerObject(pagerObj, pluginId, config, null, allowLan, epoch)
            } else {
                PluginPagerPage(emptyList(), false, runtimeEpoch = epoch)
            }
            PluginPlaylist(
                id = extractId(obj["id"]) ?: playlistUrl,
                pluginId = pluginId,
                name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Playlist",
                url = obj["url"]?.jsonPrimitive?.contentOrNull ?: playlistUrl,
                authorName = (obj["author"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull,
                thumbnailUrl = extractUrlString(obj["thumbnail"]),
                videoCount = obj["videoCount"]?.jsonPrimitive?.intOrNull ?: page.items.size,
                items = page.items,
                hasMore = page.hasMore,
                pagerId = page.pagerId,
            )
        }
    }

    override suspend fun getUserPlaylists(pluginId: String): Result<List<PluginPlaylist>> = runCatching {
        runtimeManager.withPluginRuntime(pluginId, operation = "getUserPlaylists") { runtime, _, _ ->
            val script = """
                (function() {
                    if (typeof source.getUserPlaylists !== 'function') return '[]';
                    const res = source.getUserPlaylists();
                    const list = (res && Array.isArray(res.results)) ? res.results : (Array.isArray(res) ? res : []);
                    return JSON.stringify(list);
                })()
            """.trimIndent()
            val raw = runtime.evaluate(script, filename = "userPlaylists.js", operation = "getUserPlaylists") as? String ?: "[]"
            parsePlaylistList(raw, pluginId)
        }
    }

    /**
     * Pre-filters installed plugins in pure Kotlin against their cached `allowUrls` hosts
     * before booting any QuickJS VM.
     */
    override suspend fun matchUrl(url: String): List<PluginUrlMatch> = coroutineScope {
        val parsed = url.trim().toHttpUrlOrNull() ?: return@coroutineScope emptyList()
        val host = parsed.host
        val candidates = pluginRepository.getInstalledPlugins().filter { plugin ->
            plugin.allowUrls.isEmpty() || PluginNetworkClientFactory.matchesAllowUrls(host, plugin.allowUrls)
        }
        candidates.map { plugin ->
            async(Dispatchers.IO) {
                val pluginId = plugin.id ?: return@async null
                runCatching {
                    runtimeManager.withPluginRuntime(pluginId, operation = "matchUrl", timeoutMs = 5_000L) { runtime, _, _ ->
                        val u = json.encodeToString(url.trim())
                        val script = """
                            (function() {
                                if (typeof source.isContentDetailsUrl === 'function' && source.isContentDetailsUrl($u)) return 'CONTENT_DETAILS';
                                if (typeof source.isChannelUrl === 'function' && source.isChannelUrl($u)) return 'CHANNEL';
                                if (typeof source.isPlaylistUrl === 'function' && source.isPlaylistUrl($u)) return 'PLAYLIST';
                                return '';
                            })()
                        """.trimIndent()
                        val res = runtime.evaluate(script, filename = "matchUrl.js", operation = "matchUrl", timeoutMs = 5_000L) as? String
                        val type = runCatching { if (!res.isNullOrBlank()) PluginUrlMatchType.valueOf(res) else null }.getOrNull()
                        type?.let {
                            PluginUrlMatch(
                                pluginId = pluginId,
                                pluginName = plugin.name ?: pluginId,
                                url = url.trim(),
                                type = it,
                            )
                        }
                    }
                }.getOrNull()
            }
        }.awaitAll().filterNotNull()
    }

    override suspend fun resolveContentDetails(pluginId: String, videoUrl: String): Result<PluginVideoDetails> =
        runCatching {
            runtimeManager.withPluginRuntime(
                pluginId = pluginId,
                operation = "getContentDetails",
                timeoutMs = PluginRuntimeManager.RESOLVE_TIMEOUT_MS,
            ) { runtime, config, _ ->
                val u = json.encodeToString(videoUrl)
                val script = """
                    (function() {
                        if (typeof source.getContentDetails === 'function') {
                            const details = source.getContentDetails($u);
                            if (details && details.video) {
                                globalThis.__spatialfinTrackers = globalThis.__spatialfinTrackers || {};
                                if (typeof source.getPlaybackTracker === 'function') {
                                    try {
                                        const tr = source.getPlaybackTracker($u);
                                        if (tr) {
                                            globalThis.__spatialfinTrackers[$u] = tr;
                                            details.__hasPlaybackTracker = true;
                                            details.__trackerInterval = Number(tr.nextRequest) || 15;
                                            if (typeof tr.onInit === 'function') tr.onInit();
                                        }
                                    } catch (_) {}
                                }
                            }
                            return JSON.stringify(details || null);
                        }
                        if (typeof source.resolveVideoUrl === 'function') {
                            const resolved = source.resolveVideoUrl($u);
                            if (typeof resolved === 'string' && resolved.length > 0) {
                                return JSON.stringify({
                                    id: $u,
                                    name: '',
                                    url: $u,
                                    video: { videoSources: [{ _sourceType: 'VideoUrlSource', url: resolved, name: 'Default' }] }
                                });
                            }
                            if (resolved && typeof resolved === 'object') {
                                return JSON.stringify({
                                    id: $u,
                                    name: resolved.title || '',
                                    url: $u,
                                    video: { videoSources: [{ _sourceType: 'VideoUrlSource', url: resolved.url || '', name: 'Default', requestModifier: resolved.headers ? { headers: resolved.headers } : null }] }
                                });
                            }
                        }
                        return 'null';
                    })()
                """.trimIndent()
                val raw = runtime.evaluate(
                    script,
                    filename = "resolve.js",
                    operation = "getContentDetails",
                    timeoutMs = PluginRuntimeManager.RESOLVE_TIMEOUT_MS,
                ) as? String
                if (raw.isNullOrBlank() || raw == "null") {
                    throw PluginRuntimeException(
                        code = PluginErrorCode.RESOLVE_EMPTY,
                        message = "Plugin '$pluginId' returned empty content details",
                        pluginId = pluginId,
                    )
                }
                val obj = json.parseToJsonElement(raw).jsonObject
                parseVideoDetails(obj, pluginId, videoUrl, config)
            }
        }

    override suspend fun tickPlaybackTracker(pluginId: String, videoUrl: String, positionSeconds: Long) {
        runCatching {
            runtimeManager.withPluginRuntime(pluginId, operation = "playbackTracker", timeoutMs = 5_000L) { runtime, _, _ ->
                val u = json.encodeToString(videoUrl)
                val script = """
                    (function() {
                        const map = globalThis.__spatialfinTrackers;
                        const tr = map && map[$u];
                        if (tr && typeof tr.onProgress === 'function') {
                            tr.onProgress($positionSeconds, true);
                        }
                    })()
                """.trimIndent()
                runtime.evaluate(script, filename = "tracker.js", operation = "playbackTracker", timeoutMs = 5_000L)
            }
        }
    }

    private suspend fun ensurePagerHelpers(runtime: JsRuntime) {
        val helper = """
            (function() {
                if (typeof globalThis.__spatialfinSerializePager === 'function') return;
                globalThis.__spatialfinPagers = new Map();
                globalThis.__spatialfinPagerSeq = 1;
                globalThis.__spatialfinSerializePager = function(pager) {
                    if (!pager) return JSON.stringify({ results: [], hasMore: false });
                    let pagerId = null;
                    if (pager.hasMore && typeof pager.nextPage === 'function') {
                        pagerId = 'pager_' + (globalThis.__spatialfinPagerSeq++);
                        globalThis.__spatialfinPagers.set(pagerId, pager);
                        while (globalThis.__spatialfinPagers.size > 16) {
                            const oldest = globalThis.__spatialfinPagers.keys().next().value;
                            globalThis.__spatialfinPagers.delete(oldest);
                        }
                    }
                    return JSON.stringify({
                        results: Array.isArray(pager.results) ? pager.results : [],
                        hasMore: Boolean(pager.hasMore),
                        pagerId: pagerId
                    });
                };
                globalThis.__spatialfinNextPage = function(pagerId) {
                    const pager = globalThis.__spatialfinPagers.get(pagerId);
                    if (!pager) {
                        throw new Error('Pager handle evicted; reload list');
                    }
                    const next = pager.nextPage();
                    globalThis.__spatialfinPagers.delete(pagerId);
                    return globalThis.__spatialfinSerializePager(next);
                };
            })();
        """.trimIndent()
        runtime.evaluate(helper, filename = "pager_helpers.js", operation = "pager_init", timeoutMs = 5_000L)
    }

    private fun parsePagerJson(
        raw: String,
        pluginId: String,
        config: PluginConfig,
        homeRowId: String?,
        allowLan: Boolean,
        runtimeEpoch: Long,
    ): PluginPagerPage {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return PluginPagerPage(emptyList(), hasMore = false, runtimeEpoch = runtimeEpoch)
        return parsePagerObject(obj, pluginId, config, homeRowId, allowLan, runtimeEpoch)
    }

    private fun parsePagerObject(
        obj: JsonObject,
        pluginId: String,
        config: PluginConfig,
        homeRowId: String?,
        allowLan: Boolean,
        runtimeEpoch: Long,
    ): PluginPagerPage {
        val results = obj["results"] as? JsonArray ?: JsonArray(emptyList())
        val items = results.mapNotNull { elem ->
            val itemObj = elem as? JsonObject ?: return@mapNotNull null
            val url = itemObj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val id = extractId(itemObj["id"]) ?: url
            val title = itemObj["name"]?.jsonPrimitive?.contentOrNull
                ?: itemObj["title"]?.jsonPrimitive?.contentOrNull
                ?: "Untitled"
            val authorObj = itemObj["author"] as? JsonObject
            val durationSec = itemObj["duration"]?.jsonPrimitive?.longOrNull
            UniversalMediaItem(
                id = id,
                pluginId = pluginId,
                title = title,
                author = authorObj?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: itemObj["author"]?.jsonPrimitive?.contentOrNull,
                authorUrl = authorObj?.get("url")?.jsonPrimitive?.contentOrNull,
                description = itemObj["description"]?.jsonPrimitive?.contentOrNull,
                thumbnailUrl = extractThumbnailUrl(itemObj["thumbnails"]) ?: extractUrlString(itemObj["thumbnail"]),
                videoUrl = url,
                durationMs = durationSec?.takeIf { it > 0 }?.times(1000L),
                viewCount = itemObj["viewCount"]?.jsonPrimitive?.longOrNull,
                uploadDate = itemObj["datetime"]?.jsonPrimitive?.contentOrNull,
                isLive = itemObj["isLive"]?.jsonPrimitive?.booleanOrNull == true,
                homeRowId = homeRowId,
                presentation = itemObj["presentation"]?.jsonPrimitive?.contentOrNull ?: config.presentation,
                projection = itemObj["projection"]?.jsonPrimitive?.contentOrNull ?: config.projection,
                stereoMode = itemObj["stereoMode"]?.jsonPrimitive?.contentOrNull ?: config.stereoMode,
                allowLanAccess = allowLan,
            )
        }
        return PluginPagerPage(
            items = items,
            hasMore = obj["hasMore"]?.jsonPrimitive?.booleanOrNull == true,
            pagerId = obj["pagerId"]?.jsonPrimitive?.contentOrNull,
            runtimeEpoch = runtimeEpoch,
        )
    }

    private fun parseVideoDetails(
        obj: JsonObject,
        pluginId: String,
        videoUrl: String,
        config: PluginConfig,
    ): PluginVideoDetails {
        val videoDesc = obj["video"] as? JsonObject
        val rawVideoSources = (videoDesc?.get("videoSources") as? JsonArray).orEmpty()
        val rawAudioSources = (videoDesc?.get("audioSources") as? JsonArray).orEmpty()
        val liveSource = (obj["live"] as? JsonObject ?: videoDesc?.get("live") as? JsonObject)
            ?.let { parseVideoSource(it) }

        val parsedVideos = rawVideoSources.mapNotNull { elem -> parseVideoSource(elem as? JsonObject ?: return@mapNotNull null) }
        val videoSources = if (liveSource != null && parsedVideos.none { it.url == liveSource.url }) {
            if (obj["isLive"]?.jsonPrimitive?.booleanOrNull == true || parsedVideos.isEmpty()) {
                listOf(liveSource) + parsedVideos
            } else {
                parsedVideos + liveSource
            }
        } else {
            parsedVideos
        }
        val audioSources = rawAudioSources.mapNotNull { elem -> parseAudioSource(elem as? JsonObject ?: return@mapNotNull null) }
        val subtitles = (obj["subtitles"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val s = elem as? JsonObject ?: return@mapNotNull null
            val url = s["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PluginSubtitle(
                name = s["name"]?.jsonPrimitive?.contentOrNull ?: "Subtitles",
                url = url,
                format = s["format"]?.jsonPrimitive?.contentOrNull ?: "text/vtt",
                language = s["language"]?.jsonPrimitive?.contentOrNull,
                isAutoGenerated = s["isAutoGenerated"]?.jsonPrimitive?.booleanOrNull == true,
                useAuth = s["useAuth"]?.jsonPrimitive?.booleanOrNull == true,
                requestModifier = parseRequestModifier(s["requestModifier"] as? JsonObject),
            )
        }
        val chapters = (obj["chapters"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val c = elem as? JsonObject ?: return@mapNotNull null
            val startSec = c["timeStart"]?.jsonPrimitive?.doubleOrNull
                ?: c["startTime"]?.jsonPrimitive?.doubleOrNull
                ?: return@mapNotNull null
            val endSec = c["timeEnd"]?.jsonPrimitive?.doubleOrNull
                ?: c["endTime"]?.jsonPrimitive?.doubleOrNull
            PluginChapter(
                title = c["name"]?.jsonPrimitive?.contentOrNull ?: c["title"]?.jsonPrimitive?.contentOrNull ?: "Chapter",
                startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                endMs = endSec?.let { (it * 1000.0).toLong() },
            )
        }

        if (videoSources.isEmpty() && audioSources.isEmpty()) {
            throw PluginRuntimeException(
                code = PluginErrorCode.RESOLVE_EMPTY,
                message = "No playable stream available yet (this may be an upcoming event or no longer available)",
                pluginId = pluginId,
            )
        }

        val authorObj = obj["author"] as? JsonObject
        val trackerInterval = (obj["__trackerInterval"]?.jsonPrimitive?.intOrNull ?: 15).coerceAtLeast(5)
        return PluginVideoDetails(
            id = extractId(obj["id"]) ?: videoUrl,
            pluginId = pluginId,
            title = obj["name"]?.jsonPrimitive?.contentOrNull ?: obj["title"]?.jsonPrimitive?.contentOrNull ?: "Video",
            author = authorObj?.get("name")?.jsonPrimitive?.contentOrNull,
            authorUrl = authorObj?.get("url")?.jsonPrimitive?.contentOrNull,
            authorThumbnailUrl = extractUrlString(authorObj?.get("thumbnail")),
            description = obj["description"]?.jsonPrimitive?.contentOrNull,
            thumbnailUrl = extractThumbnailUrl(obj["thumbnails"]) ?: extractUrlString(obj["thumbnail"]),
            videoUrl = obj["url"]?.jsonPrimitive?.contentOrNull ?: videoUrl,
            durationSeconds = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L,
            isLive = obj["isLive"]?.jsonPrimitive?.booleanOrNull == true,
            viewCount = obj["viewCount"]?.jsonPrimitive?.longOrNull,
            uploadDateEpochSeconds = obj["datetime"]?.jsonPrimitive?.longOrNull,
            videoSources = videoSources,
            audioSources = audioSources,
            subtitles = subtitles,
            chapters = chapters,
            hasPlaybackTracker = obj["__hasPlaybackTracker"]?.jsonPrimitive?.booleanOrNull == true,
            playbackTrackerIntervalSeconds = trackerInterval,
            projection = obj["projection"]?.jsonPrimitive?.contentOrNull ?: config.projection,
            stereoMode = obj["stereoMode"]?.jsonPrimitive?.contentOrNull ?: config.stereoMode,
        )
    }

    private fun parseVideoSource(obj: JsonObject): PluginVideoSource? {
        val type = obj["_sourceType"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: ""
        val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: ""
        val width = obj["width"]?.jsonPrimitive?.intOrNull
        val height = obj["height"]?.jsonPrimitive?.intOrNull
        val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull
        val duration = obj["duration"]?.jsonPrimitive?.longOrNull
        val container = obj["container"]?.jsonPrimitive?.contentOrNull
        val codec = obj["codec"]?.jsonPrimitive?.contentOrNull
        val language = obj["language"]?.jsonPrimitive?.contentOrNull
        val useAuth = obj["useAuth"]?.jsonPrimitive?.booleanOrNull == true
        val modifier = parseRequestModifier(obj["requestModifier"] as? JsonObject)

        return when {
            type == "VideoUrlWidevineSource" || obj.containsKey("licenseUrl") -> {
                val licenseUrl = obj["licenseUrl"]?.jsonPrimitive?.contentOrNull ?: return null
                val drmHeaders = (obj["drmHeaders"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
                PluginVideoSource.Widevine(
                    name = name, url = url, licenseUrl = licenseUrl, drmHeaders = drmHeaders,
                    isDash = !url.contains(".m3u8", ignoreCase = true),
                    width = width, height = height, bitrate = bitrate, duration = duration,
                    container = container, codec = codec, language = language, useAuth = useAuth, requestModifier = modifier,
                )
            }
            type == "VideoUrlRangeSource" || (obj.containsKey("initStart") && obj.containsKey("indexStart")) -> {
                val initStart = obj["initStart"]?.jsonPrimitive?.longOrNull ?: return null
                val initEnd = obj["initEnd"]?.jsonPrimitive?.longOrNull ?: return null
                val indexStart = obj["indexStart"]?.jsonPrimitive?.longOrNull ?: return null
                val indexEnd = obj["indexEnd"]?.jsonPrimitive?.longOrNull ?: return null
                if (url.isBlank()) return null
                PluginVideoSource.UrlRange(
                    name = name, url = url,
                    initStart = initStart, initEnd = initEnd, indexStart = indexStart, indexEnd = indexEnd,
                    width = width, height = height, bitrate = bitrate, duration = duration,
                    container = container, codec = codec, language = language,
                    colorProfile = obj["colorProfile"]?.jsonPrimitive?.contentOrNull,
                    useAuth = useAuth, requestModifier = modifier,
                )
            }
            type == "DashManifestRawSource" || obj.containsKey("manifest") && container?.contains("dash", ignoreCase = true) == true -> {
                val xml = obj["manifest"]?.jsonPrimitive?.contentOrNull ?: return null
                PluginVideoSource.DashManifestRaw(
                    name = name, url = url, manifestXml = xml, width = width, height = height,
                    bitrate = bitrate, duration = duration, codec = codec, language = language,
                    useAuth = useAuth, requestModifier = modifier,
                )
            }
            type == "HLSManifestRawSource" || obj.containsKey("manifest") -> {
                val m3u8 = obj["manifest"]?.jsonPrimitive?.contentOrNull ?: return null
                PluginVideoSource.HlsManifestRaw(
                    name = name, url = url, manifestText = m3u8,
                    baseUrl = obj["baseUrl"]?.jsonPrimitive?.contentOrNull ?: url.takeIf { it.isNotBlank() },
                    width = width, height = height, bitrate = bitrate, duration = duration,
                    codec = codec, language = language, useAuth = useAuth, requestModifier = modifier,
                )
            }
            type == "DashManifestUrlSource" || type == "DashSource" || url.contains(".mpd", ignoreCase = true) -> {
                if (url.isBlank()) return null
                PluginVideoSource.DashManifestUrl(
                    name = name, url = url, width = width, height = height, bitrate = bitrate,
                    duration = duration, codec = codec, language = language, useAuth = useAuth, requestModifier = modifier,
                )
            }
            type == "HLSManifestUrlSource" || type == "HLSSource" || url.contains(".m3u8", ignoreCase = true) -> {
                if (url.isBlank()) return null
                PluginVideoSource.HlsManifestUrl(
                    name = name, url = url, width = width, height = height, bitrate = bitrate,
                    duration = duration, codec = codec, language = language, useAuth = useAuth, requestModifier = modifier,
                )
            }
            url.isNotBlank() -> PluginVideoSource.Url(
                name = name, url = url, width = width, height = height, bitrate = bitrate,
                duration = duration, container = container, codec = codec, language = language,
                useAuth = useAuth, requestModifier = modifier,
            )
            else -> null
        }
    }

    private fun parseAudioSource(obj: JsonObject): PluginAudioSource? {
        val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: ""
        val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull
        val duration = obj["duration"]?.jsonPrimitive?.longOrNull
        val container = obj["container"]?.jsonPrimitive?.contentOrNull
        val codec = obj["codec"]?.jsonPrimitive?.contentOrNull
        val language = obj["language"]?.jsonPrimitive?.contentOrNull
        val useAuth = obj["useAuth"]?.jsonPrimitive?.booleanOrNull == true
        val modifier = parseRequestModifier(obj["requestModifier"] as? JsonObject)
        val type = obj["_sourceType"]?.jsonPrimitive?.contentOrNull.orEmpty()

        return if (type == "AudioUrlRangeSource" || (obj.containsKey("initStart") && obj.containsKey("indexStart"))) {
            val initStart = obj["initStart"]?.jsonPrimitive?.longOrNull ?: return null
            val initEnd = obj["initEnd"]?.jsonPrimitive?.longOrNull ?: return null
            val indexStart = obj["indexStart"]?.jsonPrimitive?.longOrNull ?: return null
            val indexEnd = obj["indexEnd"]?.jsonPrimitive?.longOrNull ?: return null
            PluginAudioSource.UrlRange(
                name = name, url = url,
                initStart = initStart, initEnd = initEnd, indexStart = indexStart, indexEnd = indexEnd,
                bitrate = bitrate, duration = duration, container = container, codec = codec,
                language = language, useAuth = useAuth, requestModifier = modifier,
            )
        } else {
            PluginAudioSource.Url(
                name = name, url = url, bitrate = bitrate, duration = duration, container = container,
                codec = codec, language = language, useAuth = useAuth, requestModifier = modifier,
            )
        }
    }

    private fun parseRequestModifier(obj: JsonObject?): PluginRequestModifier? {
        if (obj == null) return null
        val headers = (obj["headers"] as? JsonObject)
            ?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }
            .orEmpty()
        return PluginRequestModifier(
            allowByteSkip = obj["allowByteSkip"]?.jsonPrimitive?.booleanOrNull == true,
            byteSkip = obj["byteSkip"]?.jsonPrimitive?.intOrNull ?: 0,
            headers = headers,
        )
    }

    private fun parsePlaylistList(raw: String, pluginId: String): List<PluginPlaylist> {
        val arr = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PluginPlaylist(
                id = extractId(obj["id"]) ?: url,
                pluginId = pluginId,
                name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Playlist",
                url = url,
                authorName = (obj["author"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull,
                thumbnailUrl = extractUrlString(obj["thumbnail"]),
                videoCount = obj["videoCount"]?.jsonPrimitive?.intOrNull,
            )
        }
    }

    private fun extractId(elem: JsonElement?): String? =
        when (elem) {
            is JsonPrimitive -> elem.contentOrNull
            is JsonObject -> elem["value"]?.jsonPrimitive?.contentOrNull ?: elem["id"]?.jsonPrimitive?.contentOrNull
            else -> null
        }

    private fun extractUrlString(elem: JsonElement?): String? =
        when (elem) {
            is JsonPrimitive -> elem.contentOrNull?.takeIf { it.isNotBlank() }
            is JsonObject -> elem["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            else -> null
        }

    private fun extractThumbnailUrl(elem: JsonElement?): String? {
        val obj = elem as? JsonObject ?: return extractUrlString(elem)
        val arr = (obj["sources"] as? JsonArray) ?: (obj["thumbnails"] as? JsonArray) ?: return null
        return arr.mapNotNull { it as? JsonObject }
            .maxByOrNull { it["quality"]?.jsonPrimitive?.intOrNull ?: it["width"]?.jsonPrimitive?.intOrNull ?: 0 }
            ?.get("url")?.jsonPrimitive?.contentOrNull
    }

    companion object {
        const val HOME_ROW_TIMEOUT_MS = 10_000L
    }
}
