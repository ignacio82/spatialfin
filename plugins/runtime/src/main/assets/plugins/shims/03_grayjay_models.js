// SpatialFin Clean-Room Grayjay Source Contract Shims (GPLv3)
(function () {
    "use strict";

    function defineConst(name, value) {
        Object.defineProperty(globalThis, name, {
            value: value,
            writable: false,
            configurable: false,
            enumerable: true,
        });
    }

    defineConst("source", {});

    class PlatformID {
        constructor(platform, id, pluginId, claimType) {
            this.platform = platform;
            this.id = id;
            this.pluginId = pluginId;
            this.claimType = claimType;
        }
        get value() {
            return this.id;
        }
    }
    defineConst("PlatformID", PlatformID);

    class Thumbnail {
        constructor(url, qualityOrWidth, height) {
            this.url = url;
            if (height !== undefined) {
                this.width = qualityOrWidth;
                this.height = height;
                this.quality = qualityOrWidth;
            } else {
                this.quality = qualityOrWidth;
            }
        }
    }
    class Thumbnails {
        constructor(thumbnails) {
            this.sources = thumbnails || [];
            this.thumbnails = this.sources;
        }
    }
    defineConst("Thumbnail", Thumbnail);
    defineConst("ThumbnailSource", Thumbnail);
    defineConst("Thumbnails", Thumbnails);

    class PlatformAuthorLink {
        constructor(id, name, url, thumbnail, subscribers, membershipUrl) {
            if (
                arguments.length === 1 &&
                typeof id === "object" &&
                id !== null &&
                !(id instanceof PlatformID)
            ) {
                Object.assign(this, id);
            } else {
                this.id = id;
                this.name = name;
                this.url = url;
                this.thumbnail = thumbnail;
                this.subscribers = subscribers;
                this.membershipUrl = membershipUrl;
            }
        }
    }
    defineConst("PlatformAuthorLink", PlatformAuthorLink);

    class PlatformItem {
        constructor(obj) {
            if (obj && typeof obj === "object") Object.assign(this, obj);
        }
    }
    class PlatformContent extends PlatformItem {}
    class PlatformVideo extends PlatformContent {}
    class PlatformVideoDetails extends PlatformVideo {}
    class PlatformChannel extends PlatformItem {}
    class PlatformChannelDetails extends PlatformChannel {}
    class PlatformPlaylist extends PlatformContent {}
    class PlatformPlaylistDetails extends PlatformPlaylist {}
    class PlatformNestedMediaContent extends PlatformContent {}

    defineConst("PlatformItem", PlatformItem);
    defineConst("PlatformContent", PlatformContent);
    defineConst("PlatformVideo", PlatformVideo);
    defineConst("PlatformVideoDetails", PlatformVideoDetails);
    defineConst("PlatformChannel", PlatformChannel);
    defineConst("PlatformChannelDetails", PlatformChannelDetails);
    defineConst("PlatformPlaylist", PlatformPlaylist);
    defineConst("PlatformPlaylistDetails", PlatformPlaylistDetails);
    defineConst("PlatformNestedMediaContent", PlatformNestedMediaContent);

    class ContentPager {
        constructor(results, hasMore, context) {
            this.results = results || [];
            this.hasMore = Boolean(hasMore);
            this.context = context !== undefined ? context : null;
        }
        nextPage() {
            return new ContentPager([], false, this.context);
        }
        hasMorePagers() {
            return Boolean(this.hasMore);
        }
    }
    class VideoPager extends ContentPager {}
    class ChannelPager extends ContentPager {}
    class PlaylistPager extends ContentPager {}
    class LiveEventPager extends ContentPager {}
    class CommentPager extends ContentPager {}

    defineConst("ContentPager", ContentPager);
    defineConst("Pager", ContentPager);
    defineConst("VideoPager", VideoPager);
    defineConst("ChannelPager", ChannelPager);
    defineConst("PlaylistPager", PlaylistPager);
    defineConst("LiveEventPager", LiveEventPager);
    defineConst("CommentPager", CommentPager);

    class VideoSourceDescriptor {
        constructor(videoSources) {
            this.videoSources = videoSources || [];
        }
    }
    class UnMuxVideoSourceDescriptor extends VideoSourceDescriptor {
        constructor(videoSources, audioSources) {
            super(videoSources);
            this.audioSources = audioSources || [];
        }
    }
    defineConst("VideoSourceDescriptor", VideoSourceDescriptor);
    defineConst("UnMuxVideoSourceDescriptor", UnMuxVideoSourceDescriptor);

    class RequestModifier {
        constructor(obj) {
            this.allowByteSkip = false;
            this.byteSkip = 0;
            this.headers = {};
            if (obj && typeof obj === "object") Object.assign(this, obj);
        }
    }
    defineConst("RequestModifier", RequestModifier);

    class VideoSource {
        constructor(obj) {
            if (obj && typeof obj === "object") Object.assign(this, obj);
        }
    }
    class VideoUrlSource extends VideoSource {
        constructor(obj, width, height, container) {
            if (typeof obj === "string") {
                super({ url: obj, width: width, height: height, container: container });
            } else {
                super(obj);
            }
            this._sourceType = "VideoUrlSource";
        }
    }
    class VideoUrlRangeSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "VideoUrlRangeSource";
        }
    }
    class DashManifestRawSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "DashManifestRawSource";
        }
    }
    class DashManifestUrlSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "DashManifestUrlSource";
        }
    }
    class DashSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "DashSource";
        }
    }
    class HLSManifestRawSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "HLSManifestRawSource";
        }
    }
    class HLSManifestUrlSource extends VideoSource {
        constructor(nameOrObj, duration, url) {
            if (typeof nameOrObj === "object" && nameOrObj !== null) {
                super(nameOrObj);
            } else {
                super({ name: nameOrObj, duration: duration, url: url });
            }
            this._sourceType = "HLSManifestUrlSource";
        }
    }
    class HLSSource extends HLSManifestUrlSource {
        constructor(nameOrObj, duration, url) {
            super(nameOrObj, duration, url);
            this._sourceType = "HLSSource";
        }
    }
    class VideoUrlWidevineSource extends VideoSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "VideoUrlWidevineSource";
        }
    }

    defineConst("VideoSource", VideoSource);
    defineConst("VideoUrlSource", VideoUrlSource);
    defineConst("VideoUrlRangeSource", VideoUrlRangeSource);
    defineConst("DashManifestRawSource", DashManifestRawSource);
    defineConst("DashManifestUrlSource", DashManifestUrlSource);
    defineConst("DashSource", DashSource);
    defineConst("HLSManifestRawSource", HLSManifestRawSource);
    defineConst("HLSManifestUrlSource", HLSManifestUrlSource);
    defineConst("HLSSource", HLSSource);
    defineConst("VideoUrlWidevineSource", VideoUrlWidevineSource);

    class AudioSource {
        constructor(obj) {
            if (obj && typeof obj === "object") Object.assign(this, obj);
        }
    }
    class AudioUrlSource extends AudioSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "AudioUrlSource";
        }
    }
    class AudioUrlRangeSource extends AudioSource {
        constructor(obj) {
            super(obj);
            this._sourceType = "AudioUrlRangeSource";
        }
    }
    class DashManifestRawAudioSource extends AudioSource {
        constructor(obj) { super(obj); this._sourceType = "DashManifestRawAudioSource"; }
    }
    class DashManifestUrlAudioSource extends AudioSource {
        constructor(obj) { super(obj); this._sourceType = "DashManifestUrlAudioSource"; }
    }
    class HLSManifestRawAudioSource extends AudioSource {
        constructor(obj) { super(obj); this._sourceType = "HLSManifestRawAudioSource"; }
    }
    class HLSManifestUrlAudioSource extends AudioSource {
        constructor(obj) { super(obj); this._sourceType = "HLSManifestUrlAudioSource"; }
    }
    defineConst("AudioSource", AudioSource);
    defineConst("AudioUrlSource", AudioUrlSource);
    defineConst("AudioUrlRangeSource", AudioUrlRangeSource);
    defineConst("DashManifestRawAudioSource", DashManifestRawAudioSource);
    defineConst("DashManifestUrlAudioSource", DashManifestUrlAudioSource);
    defineConst("HLSManifestRawAudioSource", HLSManifestRawAudioSource);
    defineConst("HLSManifestUrlAudioSource", HLSManifestUrlAudioSource);

    class SubtitleSource {
        constructor(obj) {
            if (obj && typeof obj === "object") Object.assign(this, obj);
        }
    }
    class Chapter {
        constructor(name, timeStart, timeEnd) {
            if (typeof name === "object" && name !== null) {
                Object.assign(this, name);
            } else {
                this.name = name;
                this.timeStart = timeStart;
                this.timeEnd = timeEnd;
            }
        }
    }
    class PlaybackTracker {
        constructor(intervalSeconds) {
            this.nextRequest = intervalSeconds || 15;
        }
        onInit() {}
        onProgress(seconds, isPlaying) {}
    }
    class RatingLikes { constructor(likes) { this.likes = likes; this.type = 1; } }
    class RatingLikesDislikes { constructor(likes, dislikes) { this.likes = likes; this.dislikes = dislikes; this.type = 2; } }
    class FilterGroup {
        constructor(name, filters, isMultiSelect, id) {
            this.name = name;
            this.filters = filters || [];
            this.isMultiSelect = Boolean(isMultiSelect);
            this.id = id || name;
        }
    }
    class FilterCapability {
        constructor(name, value, id) {
            this.name = name;
            this.value = value;
            this.id = id || value;
        }
    }
    class ResultCapabilities {
        constructor(types, sorts, filters) {
            this.types = types || [];
            this.sorts = sorts || [];
            this.filters = filters || [];
        }
    }

    defineConst("SubtitleSource", SubtitleSource);
    defineConst("Chapter", Chapter);
    defineConst("PlaybackTracker", PlaybackTracker);
    defineConst("RatingLikes", RatingLikes);
    defineConst("RatingLikesDislikes", RatingLikesDislikes);
    defineConst("FilterGroup", FilterGroup);
    defineConst("FilterCapability", FilterCapability);
    defineConst("ResultCapabilities", ResultCapabilities);
    defineConst("Comment", class Comment { constructor(obj) { if (obj) Object.assign(this, obj); } });
    defineConst("VideoDetails", PlatformVideoDetails);
    defineConst("ChannelDetails", PlatformChannelDetails);
    defineConst("PlaylistDetails", PlatformPlaylistDetails);

    class ScriptException extends Error {
        constructor(msg) { super(msg); this.name = "ScriptException"; }
    }
    class ScriptLoginRequiredException extends ScriptException {
        constructor(msg) { super(msg || "Login required"); this.name = "ScriptLoginRequiredException"; }
    }
    class CaptchaRequiredException extends ScriptException {
        constructor(url, body) {
            super("CaptchaRequiredException: " + String(url || ""));
            this.name = "CaptchaRequiredException";
            this.url = url || "";
            this.body = body || "";
        }
    }
    class SourceException extends Error {
        constructor(msg) { super(msg); this.name = "SourceException"; }
    }
    class UnavailableException extends Error {
        constructor(msg) { super(msg); this.name = "UnavailableException"; }
    }
    class CriticalException extends Error {
        constructor(msg) { super(msg); this.name = "CriticalException"; }
    }
    class TimeoutException extends Error {
        constructor(msg) { super(msg); this.name = "TimeoutException"; }
    }
    class PluginException extends Error {
        constructor(msg) { super(msg); this.name = "PluginException"; }
    }

    defineConst("ScriptException", ScriptException);
    defineConst("ScriptLoginRequiredException", ScriptLoginRequiredException);
    defineConst("CaptchaRequiredException", CaptchaRequiredException);
    defineConst("SourceException", SourceException);
    defineConst("UnavailableException", UnavailableException);
    defineConst("CriticalException", CriticalException);
    defineConst("TimeoutException", TimeoutException);
    defineConst("PluginException", PluginException);

    defineConst("Type", {
        Feed: { Mixed: 0, Videos: 1, Channels: 2, Playlists: 3, Live: 4, Short: 5, Shorts: 5, Streams: 6 },
        Order: { Chronological: 0, Popular: 1 },
        Date: { LastHour: 0, Today: 1, Last24Hours: 1, LastWeek: 2, LastMonth: 3, LastYear: 4 },
        Duration: { Any: 0, Short: 1, Medium: 2, Long: 3 },
        Capability: { None: 0, Search: 1, Trending: 2, Comments: 4, Subtitles: 8, Rating: 16 },
    });

    defineConst("Language", {
        UNKNOWN: "unknown", ENGLISH: "en", SPANISH: "es", FRENCH: "fr", GERMAN: "de", HINDI: "hi",
        ARABIC: "ar", RUSSIAN: "ru", PORTUGUESE: "pt", INDONESIAN: "id", TURKISH: "tr",
        KOREAN: "ko", VIETNAMESE: "vi", THAI: "th", PORTBRAZIL: "pt-BR", JAPANESE: "ja", CHINESE: "zh",
    });

    defineConst("Batch", {
        POST: function (url, body, headers, useAuth) { return http.POST(url, body, headers, useAuth); },
        GET: function (url, headers, useAuth) { return http.GET(url, headers, useAuth); },
        DUMMY: function () { return { isOk: true, code: 200, url: "", body: "", headers: {}, base64: false }; },
    });
})();
