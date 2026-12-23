// Clean-room GPLv3 synthetic conformance plugin: Adaptive UnMux + Range DASH + JSON3 + PlaybackTracker + XR180
source.enable = function(config) {
    source._base = config.constants.apiBase;
    source._trackedPositions = [];
};
source.getHome = function() {
    return new VideoPager([
        new PlatformVideo({
            id: new PlatformID("unmux", "u1", plugin.config.id),
            name: "VR180 Adaptive Sample",
            url: source._base + "/watch?v=u1",
            duration: 180,
            projection: "180",
            stereoMode: "sbs"
        })
    ], false);
};
source.getContentDetails = function(url) {
    return new PlatformVideoDetails({
        id: new PlatformID("unmux", "u1", plugin.config.id),
        name: "VR180 Adaptive Sample",
        url: url,
        duration: 180,
        projection: "180",
        stereoMode: "sbs",
        video: new UnMuxVideoSourceDescriptor(
            [
                new VideoUrlRangeSource({
                    name: "1080p",
                    url: source._base + "/video_1080.mp4",
                    width: 1920,
                    height: 1080,
                    bitrate: 4000000,
                    container: "video/mp4",
                    codec: "avc1.640028",
                    initStart: 0,
                    initEnd: 740,
                    indexStart: 741,
                    indexEnd: 1200
                })
            ],
            [
                new AudioUrlRangeSource({
                    name: "Opus",
                    url: source._base + "/audio.webm",
                    bitrate: 128000,
                    container: "audio/webm",
                    codec: "opus",
                    language: "en",
                    initStart: 0,
                    initEnd: 300,
                    indexStart: 301,
                    indexEnd: 600
                })
            ]
        ),
        subtitles: [new SubtitleSource({ name: "English JSON3", url: source._base + "/subs/u1.json3", format: "application/json3", language: "en" })]
    });
};
source.getPlaybackTracker = function(url) {
    const tr = new PlaybackTracker(10);
    tr.onProgress = function(sec) { source._trackedPositions.push(sec); };
    return tr;
};
