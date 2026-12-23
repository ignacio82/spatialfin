// Clean-room GPLv3 synthetic conformance plugin: Stateful JSON-RPC + saveState + Pager + Chapters + Subtitles
source.enable = function(config, settings, savedState) {
    source._base = config.constants.apiBase;
    source._state = savedState ? JSON.parse(savedState) : { visits: 0 };
    source._state.visits += 1;
};
source.saveState = function() {
    return JSON.stringify(source._state);
};
source.getHome = function() {
    function makePager(page) {
        const r = http.POST(source._base + "/rpc", JSON.stringify({ method: "list", page: page }), { "Content-Type": "application/json" });
        const data = JSON.parse(r.body);
        const items = data.items.map(function(v) {
            return new PlatformVideo({
                id: new PlatformID("rpc", v.id, plugin.config.id),
                name: v.title + " (v" + source._state.visits + ")",
                url: source._base + "/v/" + v.id,
                duration: v.duration
            });
        });
        const pager = new VideoPager(items, data.hasMore, { page: page });
        pager.nextPage = function() { return makePager(page + 1); };
        return pager;
    }
    return makePager(1);
};
source.getContentDetails = function(url) {
    return new PlatformVideoDetails({
        id: new PlatformID("rpc", "1", plugin.config.id),
        name: "Chaptered Video",
        url: url,
        duration: 120,
        video: new VideoSourceDescriptor([new VideoUrlSource(source._base + "/media/1.mp4", 1920, 1080, "video/mp4")]),
        subtitles: [new SubtitleSource({ name: "English", url: source._base + "/subs/en.vtt", format: "text/vtt", language: "en" })],
        chapters: [new Chapter("Intro", 0, 30), new Chapter("Main", 30, 120)]
    });
};
